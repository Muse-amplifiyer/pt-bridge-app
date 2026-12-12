package local.ptbridge.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stream resolution, ported from the Cloudflare Worker bridge (v1.7.1)
 * and adapted to NZBFinder. The difference that matters: this runs on the
 * spare phone, so requests to NZBFinder come from the home IP instead of a
 * blocked cloud egress pool.
 *
 * Flow: PornTube meta (its name is the release filename) -> clean into
 * search queries -> NZBFinder Newznab search (t=search, cat=6000,
 * apikey=...) -> rank by scene-title word match -> download top NZBs and
 * parse out fileIdx (index of the largest video file) -> Stremio NZB
 * streams. NEVER emits fileMustInclude.
 */
object BridgeLogic {

    const val VERSION = "1.0.0"

    private const val NZBFINDER_API = "https://nzbfinder.ws/api"

    // NZBFinder's docs ask for a User-Agent that represents the application.
    private const val UA_APP = "pt-bridge-app/1.0"
    private const val UA_BROWSER =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val MAX_RESULTS = 5
    private const val SEARCH_CACHE_MS = 60L * 60L * 1000L        // 1h
    private const val NZB_FILE_CACHE_MS = 24L * 60L * 60L * 1000L // 24h
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    // query -> (timestamp, xml). In-memory only; keys never leave the phone.
    private val searchCache = ConcurrentHashMap<String, Pair<Long, String>>()
    // nzbUrl -> (timestamp, resolved file). NZBs are immutable.
    private val nzbFileCache = ConcurrentHashMap<String, Pair<Long, NzbFile>>()

    private val resolvePool = Executors.newFixedThreadPool(MAX_RESULTS)

    data class NzbItem(
        val title: String,
        val nzbUrl: String,
        val size: Long,
        val pubDate: String
    )

    data class NzbFile(
        val index: Int,
        val name: String,
        val size: Long
    )

    /** Diagnostics for /debug endpoints. Booleans, counts, statuses — no secrets. */
    class Diag(val id: String) {
        var hasKey: Boolean = false
        var hasBase: Boolean = false
        var hasNntp: Boolean = false
        var metaOk: Boolean = false
        var releaseName: String? = null
        var queries: List<String> = emptyList()
        val perQuery = LinkedHashMap<String, Int>()
        val indexerStatus = LinkedHashMap<String, Int>()
        var indexerError: String? = null
        var itemsFound: Int = 0
        var streamsReturned: Int = 0
        var streamsWithFileIdx: Int = 0
        var streamsWithServers: Int = 0
        val notes = mutableListOf<String>()

        fun toJson(): JSONObject {
            val o = JSONObject()
            o.put("version", VERSION)
            o.put("id", id)
            o.put("hasNzbFinderKey", hasKey)
            o.put("hasPorntubeBase", hasBase)
            o.put("hasNntpServer", hasNntp)
            o.put("metaOk", metaOk)
            releaseName?.let { o.put("releaseName", it) }
            o.put("queries", JSONArray(queries))
            o.put("perQuery", JSONObject(perQuery as Map<*, *>))
            o.put("indexerStatus", JSONObject(indexerStatus as Map<*, *>))
            indexerError?.let { o.put("indexerError", it) }
            o.put("itemsFound", itemsFound)
            o.put("streamsReturned", streamsReturned)
            o.put("streamsWithFileIdx", streamsWithFileIdx)
            o.put("streamsWithServers", streamsWithServers)
            o.put("notes", JSONArray(notes))
            return o
        }
    }

    fun manifestJson(): JSONObject {
        val o = JSONObject()
        o.put("id", "local.ptbridge")
        o.put("version", VERSION)
        o.put("name", "PornTube Usenet (local)")
        o.put(
            "description",
            "Usenet (NZBFinder) streams for PornTube items, hosted on your spare phone. " +
                "Enter your NZBFinder key and PornTube manifest URL in the PT Bridge app."
        )
        o.put("logo", "https://ptube.ers.pw/ptube-logo.png")
        o.put("resources", JSONArray(listOf("stream")))
        o.put("types", JSONArray(listOf("movie")))
        o.put("idPrefixes", JSONArray(listOf("pt", "porndb")))
        o.put("catalogs", JSONArray())
        val hints = JSONObject()
        hints.put("adult", true)
        hints.put("configurable", false)
        o.put("behaviorHints", hints)
        return o
    }

    fun handleStream(prefs: Prefs, id: String, diag: Diag?): JSONObject {
        val empty = JSONObject().put("streams", JSONArray())
        if (!id.startsWith("pt:", ignoreCase = true) &&
            !id.startsWith("porndb:", ignoreCase = true)
        ) {
            diag?.notes?.add("id is not pt:/porndb:")
            return empty
        }
        val apiKey = prefs.nzbFinderKey.trim()
        val base = prefs.porntubeBase.trim().trimEnd('/')
        val nntp = prefs.nntpServer.trim()
        if (diag != null) {
            diag.hasKey = apiKey.isNotEmpty()
            diag.hasBase = base.isNotEmpty()
            diag.hasNntp = nntp.isNotEmpty()
        }
        if (apiKey.isEmpty() || base.isEmpty()) {
            diag?.notes?.add("NZBFinder key or PornTube URL not set in the app")
            return empty
        }

        // 1. PornTube meta — its name IS the release filename.
        val metaUrl = base + "/meta/movie/" + enc(id) + ".json"
        val metaRes = httpGet(metaUrl, UA_BROWSER, null)
        if (metaRes.error != null) {
            diag?.notes?.add("PornTube meta fetch failed: ${metaRes.error}")
            return empty
        }
        if (metaRes.status !in 200..299) {
            diag?.notes?.add(
                "PornTube meta fetch failed: HTTP ${metaRes.status} " +
                    "(PornTube URL in the app is probably wrong — paste the full manifest URL)"
            )
            return empty
        }
        val releaseName = try {
            val meta = JSONObject(metaRes.body).optJSONObject("meta")
            val name = meta?.optString("name") ?: ""
            if (name.isNotEmpty()) name else (meta?.optString("title") ?: "")
        } catch (e: Exception) {
            ""
        }
        if (releaseName.isEmpty()) {
            diag?.notes?.add("PornTube meta had no name/title")
            return empty
        }
        if (diag != null) {
            diag.metaOk = true
            diag.releaseName = releaseName
        }

        // 2. Clean filename -> query candidates, most specific first,
        //    stop at first hits, then a studio-only fallback kept only
        //    if its items actually match the scene title.
        val queries = cleanTitle(releaseName)
        diag?.queries = queries
        val studio = queries.firstOrNull()?.split(' ')?.firstOrNull() ?: ""
        val titleTailWords = queries.lastOrNull()?.split(' ')?.filter { it.isNotEmpty() }
            ?: emptyList()
        val mustWords = LinkedHashSet<String>()
        if (studio.isNotEmpty()) mustWords.add(studio.lowercase())
        for (w in titleTailWords) mustWords.add(w.lowercase())
        mustWords.removeAll { it.length < 2 }

        fun scoreItem(title: String): Int {
            val norm = " " + title.lowercase().replace(Regex("[^a-z0-9]+"), " ") + " "
            return mustWords.count { w -> norm.contains(" $w ") }
        }

        val allQueries = queries.toMutableList()
        if (studio.isNotEmpty() && studio !in allQueries) allQueries.add(studio)

        val seen = HashSet<String>()
        var found: List<NzbItem> = emptyList()
        for (q in allQueries) {
            val cacheKey = q + "|" + apiKey.hashCode()
            var xml: String? = null
            val cached = searchCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.first < SEARCH_CACHE_MS) {
                xml = cached.second
            } else {
                // apikey=... per NZBFinder's own docs (api_token was a wrong turn).
                val url = NZBFINDER_API + "?t=search&q=" + enc(q) +
                    "&cat=6000&apikey=" + enc(apiKey) + "&limit=50"
                val res = httpGet(url, UA_APP, "application/xml, text/xml, */*")
                if (res.error != null) {
                    diag?.notes?.add("NZBFinder search failed for \"$q\": ${res.error}")
                    continue
                }
                diag?.indexerStatus?.put(q, res.status)
                if (res.status == 429) {
                    // Rate limited: stop immediately, retrying makes it worse.
                    diag?.notes?.add("NZBFinder returned 429 (rate limited)")
                    return empty
                }
                if (res.status !in 200..299) continue
                xml = res.body
                searchCache[cacheKey] = System.currentTimeMillis() to res.body
            }
            val xmlText = xml ?: continue
            // Newznab reports errors as HTTP 200 with an <error> element.
            val err = parseNewznabError(xmlText)
            if (err != null && diag != null && diag.indexerError == null) {
                diag.indexerError = err
            }
            var items = parseNewznabXml(xmlText).filter { seen.add(it.nzbUrl) }
            diag?.perQuery?.put(q, items.size)
            if (diag != null) diag.itemsFound += items.size
            if (q == studio) {
                items = items.filter { scoreItem(it.title) >= 2 }
            }
            if (items.isNotEmpty()) {
                found = items.sortedByDescending { scoreItem(it.title) }
                break
            }
        }

        // 3. Resolve the video file inside each NZB (fileIdx), in parallel.
        val chosen = found.take(MAX_RESULTS)
        val futures = chosen.map { item ->
            resolvePool.submit(object : Callable<NzbFile?> {
                override fun call(): NzbFile? = resolveNzbFile(item.nzbUrl)
            })
        }
        val resolved = futures.map { f ->
            try {
                f.get(35, TimeUnit.SECONDS)
            } catch (e: Exception) {
                null
            }
        }

        val streams = JSONArray()
        var withFileIdx = 0
        var withServers = 0
        chosen.forEachIndexed { i, item ->
            val res = resolutionOf(item.title)
            val file = resolved[i]
            val stream = JSONObject()
            stream.put("name", "PT Usenet" + if (res.isNotEmpty()) " $res" else "")
            val sizeLine = if (item.size > 0) "\n📦 " + fmtSize(item.size) else ""
            val dateLine = if (item.pubDate.isNotEmpty()) "\n📅 " + item.pubDate else ""
            stream.put("title", item.title + sizeLine + dateLine)
            stream.put("description", item.title + sizeLine)
            stream.put("nzbUrl", item.nzbUrl)
            if (file != null) {
                stream.put("fileIdx", file.index)
                val hints = JSONObject()
                hints.put("filename", file.name)
                hints.put("videoSize", file.size)
                stream.put("behaviorHints", hints)
                withFileIdx++
            }
            // VyseTV falls back to its own configured provider when servers
            // is absent, so only send it if the user entered one.
            if (nntp.isNotEmpty()) {
                stream.put("servers", JSONArray(listOf(nntp)))
                withServers++
            }
            streams.put(stream)
        }
        if (diag != null) {
            diag.streamsReturned = streams.length()
            diag.streamsWithFileIdx = withFileIdx
            diag.streamsWithServers = withServers
            if (streams.length() == 0) {
                diag.notes.add(
                    "NZBFinder returned no items for any query " +
                        "(scene may not be indexed, or not under these words)"
                )
            }
        }
        return JSONObject().put("streams", streams)
    }

    /**
     * Raw NZBFinder test, no PornTube involved. t=caps needs no credentials,
     * so it separates "blocked/unreachable" from "key problem".
     * Output contains no secrets (titles only).
     */
    fun debugSearch(prefs: Prefs, q: String): JSONObject {
        val apiKey = prefs.nzbFinderKey.trim()
        val out = JSONObject()
        out.put("version", VERSION)
        out.put("q", q)
        out.put("hasNzbFinderKey", apiKey.isNotEmpty())
        val caps = httpGet(NZBFINDER_API + "?t=caps", UA_APP, "application/xml, text/xml, */*")
        out.put("capsStatus", if (caps.error != null) "fetch failed: ${caps.error}" else caps.status)
        val tries = JSONArray()
        for (cat in listOf("6000", "")) {
            val t = JSONObject()
            t.put("cat", if (cat.isEmpty()) "(none)" else cat)
            val url = NZBFINDER_API + "?t=search&q=" + enc(q) +
                (if (cat.isNotEmpty()) "&cat=$cat" else "") +
                "&apikey=" + enc(apiKey) + "&limit=10"
            val res = httpGet(url, UA_APP, "application/xml, text/xml, */*")
            if (res.error != null) {
                t.put("error", "fetch failed: ${res.error}")
            } else {
                t.put("status", res.status)
                val err = parseNewznabError(res.body)
                t.put("error", err ?: JSONObject.NULL)
                val items = parseNewznabXml(res.body)
                t.put("count", items.size)
                t.put("titles", JSONArray(items.take(5).map { it.title }))
            }
            tries.put(t)
        }
        out.put("tries", tries)
        return out
    }

    // ------------------------------------------------------------------
    // NZB resolution
    // ------------------------------------------------------------------

    private fun resolveNzbFile(nzbUrl: String): NzbFile? {
        val cached = nzbFileCache[nzbUrl]
        if (cached != null && System.currentTimeMillis() - cached.first < NZB_FILE_CACHE_MS) {
            return cached.second
        }
        val res = httpGet(nzbUrl, UA_APP, "application/xml, text/xml, */*")
        if (res.error != null || res.status !in 200..299) return null
        val files = parseNzbFiles(res.body)
        var best: NzbFile? = null
        files.forEachIndexed { i, f ->
            if (VIDEO_EXT_RE.containsMatchIn(f.second) &&
                (best == null || f.third > best!!.size)
            ) {
                best = NzbFile(i, f.second, f.third)
            }
        }
        if (best != null) {
            nzbFileCache[nzbUrl] = System.currentTimeMillis() to best!!
        }
        return best
    }

    /** Files in the NZB as (subject, name, total segment bytes), in document order. */
    private fun parseNzbFiles(xml: String): List<Triple<String, String, Long>> {
        val files = mutableListOf<Triple<String, String, Long>>()
        for (m in FILE_RE.findAll(xml)) {
            val subject = unescapeXml(m.groupValues[1])
            val body = m.groupValues[2]
            var bytes = 0L
            for (s in SEG_RE.findAll(body)) {
                bytes += s.groupValues[1].toLongOrNull() ?: 0L
            }
            val quoted = QUOTED_RE.find(subject)?.groupValues?.get(1)
            val extTok = EXT_TOKEN_RE.find(subject)?.groupValues?.get(1)
            val name = (quoted ?: extTok ?: subject.split(Regex("\\s+")).firstOrNull() ?: subject)
                .trim()
            files.add(Triple(subject, name, bytes))
        }
        return files
    }

    // ------------------------------------------------------------------
    // Title cleaning + Newznab parsing (ported from worker.js)
    // ------------------------------------------------------------------

    private val TRAILING_JUNK = Regex(
        "^(xxx|prt|hevc|h\\.?265|x265|x264|avc|h\\.?264|1080p|720p|2160p|4k|" +
            "web-?dl|webrip|blu-?ray|hdr|dolby|dts|aac|ac3|10bit|8bit|proper|repack)$",
        RegexOption.IGNORE_CASE
    )
    private val DATE_PART = Regex("^\\d{2}$")
    private val FULL_DATE = Regex("^\\d{4}[-.]\\d{2}[-.]\\d{2}$")

    fun cleanTitle(releaseName: String): List<String> {
        // "HouseHumpers.26.11.27.Lulu.Chu.And.Liora.Vane.Newlywed.Open.House.XXX.1080p.HEVC.x265.PRT"
        var tokens = releaseName.replace('_', '.')
            .split('.')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        while (tokens.isNotEmpty() && TRAILING_JUNK.matches(tokens.last())) {
            tokens.removeAt(tokens.lastIndex)
        }
        // Strip a YY.MM.DD date triple wherever it sits (usually token 1).
        var i = 0
        while (i + 2 < tokens.size) {
            if (DATE_PART.matches(tokens[i]) &&
                DATE_PART.matches(tokens[i + 1]) &&
                DATE_PART.matches(tokens[i + 2])
            ) {
                tokens.subList(i, i + 3).clear()
                break
            }
            i++
        }
        tokens = tokens.filter { !FULL_DATE.matches(it) }.toMutableList()
        val studio = tokens.firstOrNull() ?: ""
        val rest = tokens.drop(1).filter { !it.equals("and", ignoreCase = true) }
        val titleTail = rest.takeLast(3)
        val queries = listOf(
            (listOf(studio) + rest).joinToString(" "),
            rest.joinToString(" "),
            (listOf(studio) + titleTail).joinToString(" "),
            titleTail.joinToString(" ")
        )
        val seen = HashSet<String>()
        return queries
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() && it.split(' ').size >= 2 && seen.add(it) }
    }

    private val ITEM_RE = Regex(
        "<item>(.*?)</item>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val TITLE_RE = Regex(
        "<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val ENCLOSURE_RE = Regex("<enclosure[^>]*url=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val SIZE_ATTR_RE = Regex(
        "<newznab:attr[^>]*name=\"size\"[^>]*value=\"(\\d+)\"",
        RegexOption.IGNORE_CASE
    )
    private val SIZE_EL_RE = Regex("<enclosure[^>]*length=\"(\\d+)\"", RegexOption.IGNORE_CASE)
    private val PUBDATE_RE = Regex("<pubDate>([^<]+)</pubDate>", RegexOption.IGNORE_CASE)
    private val ERROR_RE = Regex("<error[^>]*>", RegexOption.IGNORE_CASE)
    private val ERROR_CODE_RE = Regex("code=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val ERROR_DESC_RE = Regex("description=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val FILE_RE = Regex(
        "<file[^>]*subject=\"([^\"]*)\"[^>]*>(.*?)</file>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val SEG_RE = Regex("<segment[^>]*bytes=\"(\\d+)\"[^>]*>", RegexOption.IGNORE_CASE)
    private val QUOTED_RE = Regex("\"([^\"]+)\"")
    private val EXT_TOKEN_RE = Regex(
        "([^\\s\"]+\\.(?:mkv|mp4|avi|m2ts|ts|wmv|mov))",
        RegexOption.IGNORE_CASE
    )
    private val VIDEO_EXT_RE = Regex(
        "\\.(mkv|mp4|avi|m2ts|ts|wmv|mov)$",
        RegexOption.IGNORE_CASE
    )
    private val RESOLUTION_RE = Regex(
        "\\b(2160p|1440p|1080p|720p|576p|480p|4K)\\b",
        RegexOption.IGNORE_CASE
    )

    private fun parseNewznabXml(xml: String): List<NzbItem> {
        val items = mutableListOf<NzbItem>()
        for (m in ITEM_RE.findAll(xml)) {
            val body = m.groupValues[1]
            val title = TITLE_RE.find(body)?.groupValues?.get(1)
            val enclosure = ENCLOSURE_RE.find(body)?.groupValues?.get(1)
            if (title == null || enclosure == null) continue
            val size = SIZE_ATTR_RE.find(body)?.groupValues?.get(1)?.toLongOrNull()
                ?: SIZE_EL_RE.find(body)?.groupValues?.get(1)?.toLongOrNull()
                ?: 0L
            val pubDate = PUBDATE_RE.find(body)?.groupValues?.get(1) ?: ""
            items.add(
                NzbItem(
                    title = unescapeXml(title).trim(),
                    nzbUrl = unescapeXml(enclosure).trim(),
                    size = size,
                    pubDate = pubDate
                )
            )
        }
        return items
    }

    private fun parseNewznabError(xml: String): String? {
        val tag = ERROR_RE.find(xml)?.value ?: return null
        val code = ERROR_CODE_RE.find(tag)?.groupValues?.get(1) ?: "?"
        val desc = ERROR_DESC_RE.find(tag)?.groupValues?.get(1) ?: ""
        return "$code: $desc"
    }

    private fun unescapeXml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun resolutionOf(title: String): String =
        RESOLUTION_RE.find(title)?.groupValues?.get(1)?.uppercase() ?: ""

    private fun fmtSize(bytes: Long): String {
        if (bytes <= 0) return ""
        val gb = bytes / 1e9
        return if (gb >= 1) {
            String.format(Locale.US, "%.1f GB", gb)
        } else {
            Math.round(bytes / 1e6).toString() + " MB"
        }
    }

    /** Percent-encode like JS encodeURIComponent (space -> %20, ':' -> %3A). */
    private fun enc(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(c.toString(16).uppercase().padStart(2, '0'))
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // Outbound HTTP
    // ------------------------------------------------------------------

    private data class HttpResult(val status: Int, val body: String, val error: String?)

    private fun httpGet(url: String, userAgent: String, accept: String?): HttpResult {
        var current = url
        try {
            for (hop in 0..5) {
                val conn = URL(current).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", userAgent)
                if (accept != null) conn.setRequestProperty("Accept", accept)
                conn.setRequestProperty("Accept-Encoding", "identity")
                val status = conn.responseCode
                if (status == 301 || status == 302 || status == 303 ||
                    status == 307 || status == 308
                ) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrEmpty()) return HttpResult(status, "", null)
                    current = URL(URL(current), location).toString()
                    continue
                }
                val stream: InputStream? =
                    if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { readCapped(it) }
                } else {
                    ""
                }
                conn.disconnect()
                return HttpResult(status, body, null)
            }
            return HttpResult(0, "", "too many redirects")
        } catch (e: Exception) {
            return HttpResult(0, "", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun readCapped(input: InputStream): String {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BODY_BYTES) {
                out.write(buffer, 0, n - (total - MAX_BODY_BYTES))
                break
            }
            out.write(buffer, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
