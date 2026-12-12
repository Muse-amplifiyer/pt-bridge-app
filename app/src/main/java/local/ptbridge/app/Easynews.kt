package local.ptbridge.app

import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Easynews members search: direct HTTPS downloads, no NZB involved.
 *
 * API shape verified against the Easynews++ Stremio addon source
 * (github.com/panteLx/easynews-plus-plus, packages/api):
 *   GET https://members.easynews.com/2.0/search/solr-search/advanced
 *       ?st=adv&sb=1&fex=<video exts>&fty[]=VIDEO&spamf=1&u=1&gx=1
 *       &pno=1&sS=3&s1=relevance&s1d=-&s2=dsize&s2d=-&s3=dtime&s3d=-
 *       &pby=<max>&safeO=0&gps=<query>
 *   Authorization: Basic <base64 user:pass>
 * Response JSON: top-level downURL/dlFarm/dlPort + data[] where each
 * item's "0" is the post hash, "10" the filename without extension,
 * "11" the extension, "4" a size string, "14" a duration string,
 * rawSize the byte count, fullres the resolution, ts the post time.
 * Download URL: {downURL}/{dlFarm}/{dlPort}/{hash}{ext}/{title}{ext},
 * fetched with the same Basic Auth header.
 *
 * Thumbnails: the response carries a top-level "thumbURL" base
 * (live shape: https://<2-char label>.easynews.com/thumbnails- ,
 * a dash-prefix the hash shard completes). Per the reference
 * addons' createThumbnailUrl (Easynews++ dead code; the original
 * sleeyax addon, which does use it for episode thumbnails) the
 * preview is {thumbURL}{first 3 chars of hash}/pr-{hash}.jpg/
 * th-{slug}.jpg with hash field "0" (45 chars live) and slug
 * field "10", concatenated directly, slug RAW/unencoded. Earlier
 * builds never actually tried the raw slug (strict/loose encoding
 * only) and got upstream 400/404, so the proxy now tries ordered
 * constructions: reference-exact raw first, encoding permutations,
 * hash forms (field "0" minus a 4-char suffix; field "0" plus the
 * separate "id" suffix that download URLs append), pr-only,
 * th-only, alternate segment order, id-field-as-hash. Auth need
 * is unverified; the proxy sends Basic Auth server-side and
 * retries the reference construction without it on 4xx.
 * When thumbURL is absent, parsing falls back to defensive: any
 * item field whose name hints thumbnail/preview/image/poster and
 * whose value is an http(s) URL. Thumbnail URLs are only ever
 * fetched server-side through ImageProxy; they never reach the
 * client and are never logged.
 *
 * Credentials are entered by the user in the app and stored only in
 * app-private storage. They are never logged; the download URL itself
 * carries no credentials (auth travels in the stream's headers).
 */
object Easynews {

    const val SOURCE_ID = "easynews"
    const val SOURCE_NAME = "Easynews"

    private const val SEARCH_URL =
        "https://members.easynews.com/2.0/search/solr-search/advanced"
    private const val VIDEO_EXTS =
        "m4v,3gp,mov,divx,xvid,wmv,avi,mpg,mpeg,mp4,mkv,avc,flv,webm"
    private const val MAX_RESULTS = 100
    private const val CACHE_MS = 60L * 60L * 1000L // 1h for hits
    private const val EMPTY_CACHE_MS = 2L * 60L * 1000L // transient empties expire fast
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    data class Item(
        val hash: String,
        val title: String,       // filename without extension
        val ext: String,         // e.g. ".mkv"
        val sizeBytes: Long,
        val sizeText: String,
        val durationText: String,
        val fullres: String,
        val ts: Long,            // post time, epoch seconds (0 if unknown)
        val downloadUrl: String, // no credentials in this URL
        val thumbnailUrl: String = "", // preview image, proxy-only
        // Ordered preview constructions for the proxy to try.
        val thumbnailVariants: List<String> = emptyList()
    ) {
        val filename: String get() = title + ext
    }

    data class Outcome(
        val items: List<Item>,
        val status: Int,
        val error: String?,
        // Redacted diagnostics for debug/status: counts and response
        // shape only, never credentials or download URLs.
        val rawDataCount: Int = items.size,
        val resultsTotal: Long = -1,
        val returned: Long = -1,
        val hidden: Long = -1,
        val shapeHint: String? = null,
        val fromCache: Boolean = false,
        // Field names of the first data item (names only, no values),
        // so debug can confirm the live response shape.
        val itemKeys: List<String> = emptyList(),
        // Whether the response carried the top-level thumbURL base
        // (boolean only; the value never leaves the phone).
        val hasThumbUrl: Boolean = false,
        // Masked structural shape of thumbURL (scheme, masked host,
        // segment lengths, trailing char class) — never the value.
        val thumbUrlShape: String? = null,
        // Lengths of the first item's hash (field "0") and slug
        // (field "10"); lengths only, never the values.
        val firstHashLength: Int = 0,
        val firstSlugLength: Int = 0,
        // Length of the first item's "id" suffix field; length only.
        val firstIdLength: Int = 0
    )

    // normalized query -> (timestamp, items). Download URLs inside carry
    // no credentials; the cache never leaves the phone.
    private val cache = ConcurrentHashMap<String, Pair<Long, Outcome>>()

    /** Drop cached searches after settings import changes credentials. */
    fun clearCache() {
        cache.clear()
    }

    fun authHeader(username: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString(
            "${username.trim()}:${password.trim()}".toByteArray(Charsets.UTF_8)
        )

    /**
     * One members search, cached 1h per query. Errors come back as
     * [Outcome.error] with no items; callers omit the Easynews item.
     */
    fun search(
        username: String,
        password: String,
        query: String,
        timeoutMs: Int = 6500
    ): Outcome {
        val cacheKey = query.trim().lowercase().replace(Regex("\\s+"), " ")
        val cached = cache[cacheKey]
        if (cached != null) {
            val ttl = if (cached.second.items.isEmpty()) EMPTY_CACHE_MS else CACHE_MS
            if (System.currentTimeMillis() - cached.first < ttl) {
                return cached.second.copy(fromCache = true)
            }
        }

        val params = linkedMapOf(
            "st" to "adv",
            "sb" to "1",
            "fex" to VIDEO_EXTS,
            "fty[]" to "VIDEO",
            "spamf" to "1",
            "u" to "1",
            "gx" to "1",
            "pno" to "1",
            "sS" to "3",
            // Easynews++'s addon searches relevance-first (its API
            // default is size-first); relevance-first keeps the
            // matching releases inside the first page.
            "s1" to "relevance",
            "s1d" to "-",
            "s2" to "dsize",
            "s2d" to "-",
            "s3" to "dtime",
            "s3d" to "-",
            "pby" to MAX_RESULTS.toString(),
            "safeO" to "0",
            "gps" to query
        )
        val url = SEARCH_URL + "?" + params.entries.joinToString("&") { (k, v) ->
            NntpConfig.pctEncode(k) + "=" + NntpConfig.pctEncode(v)
        }

        val res = httpGet(url, authHeader(username, password), timeoutMs)
        if (res.error != null) {
            return Outcome(emptyList(), 0, "fetch failed: ${res.error}")
        }
        if (res.status == 401 || res.status == 403) {
            return Outcome(
                emptyList(), res.status,
                "Easynews login rejected (HTTP ${res.status}) — check the " +
                    "username/password in the app"
            )
        }
        if (res.status !in 200..299) {
            return Outcome(emptyList(), res.status, "HTTP ${res.status}")
        }
        val parsed = try {
            parseResponse(res.body)
        } catch (e: Exception) {
            return Outcome(
                emptyList(), res.status,
                "unparseable Easynews response",
                rawDataCount = 0,
                shapeHint = shapeHint(res.body, res.contentType)
            )
        }
        val outcome = Outcome(
            items = parsed.items,
            status = res.status,
            // A 200 with rows we cannot parse is a failure, not a
            // genuine empty search — say so in the status line.
            error = when {
                parsed.rawDataCount > 0 && parsed.items.isEmpty() ->
                    "Easynews returned ${parsed.rawDataCount} rows but " +
                        "none could be parsed — see debug shape hint"
                parsed.rawDataCount == 0 && parsed.resultsTotal > 0 ->
                    "Easynews reports ${parsed.resultsTotal} results but " +
                        "returned no rows — see debug shape hint"
                else -> null
            },
            rawDataCount = parsed.rawDataCount,
            resultsTotal = parsed.resultsTotal,
            returned = parsed.returned,
            hidden = parsed.hidden,
            shapeHint = parsed.shapeHint,
            itemKeys = parsed.itemKeys,
            hasThumbUrl = parsed.hasThumbUrl,
            thumbUrlShape = parsed.thumbUrlShape,
            firstHashLength = parsed.firstHashLength,
            firstSlugLength = parsed.firstSlugLength,
            firstIdLength = parsed.firstIdLength
        )
        cache[cacheKey] = System.currentTimeMillis() to outcome
        return outcome
    }

    internal data class Parsed(
        val items: List<Item>,
        val rawDataCount: Int,
        val resultsTotal: Long,
        val returned: Long,
        val hidden: Long,
        val shapeHint: String?,
        val itemKeys: List<String> = emptyList(),
        val hasThumbUrl: Boolean = false,
        val thumbUrlShape: String? = null,
        val firstHashLength: Int = 0,
        val firstSlugLength: Int = 0,
        val firstIdLength: Int = 0
    )

    private val THUMB_KEY_HINTS = listOf(
        "thumb", "preview", "image", "poster", "screenshot", "cover"
    )

    /**
     * Defensive thumbnail extraction: the first field whose name
     * hints at a preview image and whose value is an http(s) URL.
     * Relative/protocol-relative values are resolved against the
     * members host. Empty when nothing plausible is present.
     */
    internal fun thumbnailOf(file: JSONObject): String {
        val keys = file.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val lower = key.lowercase()
            if (THUMB_KEY_HINTS.none { lower.contains(it) }) continue
            var value = file.optString(key).trim()
            if (value.startsWith("//")) value = "https:$value"
            if (value.startsWith("/")) {
                value = "https://members.easynews.com$value"
            }
            if (value.startsWith("http://") ||
                value.startsWith("https://")
            ) {
                return value
            }
        }
        return ""
    }

    /**
     * Ordered preview URL constructions from the top-level thumbURL
     * base (live shape ".../thumbnails-", a dash-prefix the shard
     * completes). Reference clients concatenate directly with the
     * slug RAW: {thumbURL}{hash[0..3]}/pr-{hash}.jpg/th-{slug}.jpg.
     * Encoded-slug forms returned upstream 400/404 live, and the
     * raw form was never tried, so it leads. Hash identity is the
     * other unknown: field "0" is 45 chars live, while download
     * URLs append a separate 4-char "id" suffix to the hash, so
     * hash-minus-4 and hash-plus-id forms follow, then pr-only,
     * th-only, alternate segment order, and id-as-hash. Bounded
     * at 10; the proxy tries in order, caches bytes, and
     * remembers the working variant per source.
     */
    internal fun thumbnailVariants(
        thumbBase: String,
        hash: String,
        slug: String,
        idSuffix: String = ""
    ): List<String> {
        if (thumbBase.isEmpty() || hash.length < 3 || slug.isEmpty()) {
            return emptyList()
        }
        val base = thumbBase.trim()
        val shard = hash.take(3)
        val enc = NntpConfig.pctEncode(slug)
        val loose = looseEncode(slug)
        val shortHash = if (hash.length > 20) hash.dropLast(4) else ""
        val longHash = if (idSuffix.isNotEmpty() &&
            !hash.endsWith(idSuffix)
        ) {
            hash + idSuffix
        } else {
            ""
        }
        fun full(h: String, s: String): String =
            "$base${h.take(3)}/pr-$h.jpg/th-$s.jpg"
        val variants = mutableListOf(
            full(hash, slug),          // v1 reference-exact, raw slug
            full(hash, enc),           // v2 strict-encoded slug
            full(hash, loose),         // v3 loose-encoded slug
            "$base$shard/pr-$hash.jpg" // v6 pr-only (filled below)
        )
        // Insert hash-form variants before pr-only, keeping the
        // documented order: v4 short hash, v5 hash+id.
        val hashForms = mutableListOf<String>()
        if (shortHash.isNotEmpty()) hashForms.add(full(shortHash, slug))
        if (longHash.isNotEmpty()) hashForms.add(full(longHash, slug))
        variants.addAll(3, hashForms)
        if (shortHash.isNotEmpty()) {
            variants.add("$base${shortHash.take(3)}/pr-$shortHash.jpg")
        }
        variants.add("$base$shard/th-$slug.jpg") // th-only
        variants.add(
            "$base$shard/th-$slug.jpg/pr-$hash.jpg"
        ) // alternate segment order
        if (idSuffix.length >= 3 && idSuffix != hash) {
            variants.add(full(idSuffix, slug)) // id field as hash
        }
        return variants.distinct().take(10)
    }

    /** First (reference-exact) construction, or "" when missing. */
    internal fun constructedThumbnail(
        thumbBase: String,
        hash: String,
        slug: String
    ): String = thumbnailVariants(thumbBase, hash, slug).firstOrNull() ?: ""

    /**
     * Slug encoding that only escapes characters that cannot travel
     * raw in a path segment; parentheses, apostrophes, brackets and
     * similar title punctuation stay literal, as in the reference.
     */
    internal fun looseEncode(slug: String): String {
        val sb = StringBuilder()
        for (b in slug.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (c < 0x21 || c > 0x7E || ch in "\"#%<>\\^`{|}") {
                sb.append('%')
                sb.append(c.toString(16).uppercase().padStart(2, '0'))
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private val GENERIC_HOST_LABELS = setOf(
        "www", "members", "dl", "download", "downloads", "thumb",
        "thumbs", "thumbnail", "thumbnails", "images", "img", "cdn",
        "static", "media", "api"
    )

    /**
     * Masked structural shape of the thumbURL base for debug:
     * scheme, host (first label masked unless it is a generic word
     * like "members"; IP hosts fully masked), path segments with
     * alphanumeric runs replaced by <length> markers, query
     * presence/count, total length, and the trailing character
     * class (slash/dash/underscore/dot/alnum/other) — the class
     * decides whether the hash shard completes a prefix. The raw
     * value, and any account-like label inside it, never appear.
     */
    internal fun thumbUrlShape(rawBase: String): String? {
        val base = rawBase.trim()
        if (base.isEmpty()) return null
        val scheme = base.substringBefore("://", "")
            .lowercase().takeIf { it in setOf("http", "https") }
            ?: "other"
        val afterScheme = if (base.contains("://")) {
            base.substringAfter("://")
        } else {
            base
        }
        val authority = afterScheme.substringBefore('/')
            .substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        val hostPort = authority.removePrefix("[").removeSuffix("]")
        val host = hostPort.substringBefore(':')
        val portPart = hostPort.substringAfter(':', "")
        val maskedHost = when {
            host.isEmpty() -> "<none>"
            host.all { it.isDigit() || it == '.' } ->
                host.split('.').joinToString(".") { "<${it.length}>" }
            else -> host.split('.').mapIndexed { i, label ->
                if (i == 0 && label.lowercase() !in GENERIC_HOST_LABELS) {
                    "<label:${label.length}>"
                } else {
                    label.lowercase()
                }
            }.joinToString(".")
        }
        val pathAndQuery = afterScheme.substringAfter(authority, "")
        val path = pathAndQuery.substringBefore('?').substringBefore('#')
        val query = pathAndQuery.substringAfter('?', "")
            .substringBefore('#')
        fun maskSegment(segment: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < segment.length) {
                val c = segment[i]
                if (c.isLetterOrDigit()) {
                    var j = i
                    while (j < segment.length &&
                        segment[j].isLetterOrDigit()
                    ) {
                        j++
                    }
                    sb.append('<').append(j - i).append('>')
                    i = j
                } else if (c in "-._~") {
                    sb.append(c)
                    i++
                } else {
                    sb.append("<punct>")
                    i++
                }
            }
            return sb.toString()
        }
        val maskedPath = if (path.isEmpty()) {
            "<none>"
        } else {
            path.split('/').joinToString("/") { maskSegment(it) }
        }
        val trailing = when (base.last()) {
            '/' -> "slash"
            '-' -> "dash"
            '_' -> "underscore"
            '.' -> "dot"
            else -> if (base.last().isLetterOrDigit()) "alnum" else "other"
        }
        return "scheme=$scheme host=$maskedHost" +
            (if (portPart.isNotEmpty()) " port=<${portPart.length}>" else "") +
            " path=$maskedPath" +
            " queryParams=" +
            (if (query.isEmpty()) 0 else query.split('&').size) +
            " length=${base.length} trailing=$trailing"
    }

    /** Defensive parse: unknown/missing fields degrade, never crash. */
    internal fun parseResponse(body: String): Parsed {
        val root = JSONObject(body)
        var downUrl = root.optString("downURL").trim().trimEnd('/')
        if (downUrl.startsWith("//")) downUrl = "https:$downUrl"
        if (downUrl.isNotEmpty() && !downUrl.startsWith("http")) {
            downUrl = "https://$downUrl"
        }
        var thumbBase = root.optString("thumbURL").trim()
        if (thumbBase.startsWith("//")) thumbBase = "https:$thumbBase"
        if (thumbBase.isNotEmpty() && !thumbBase.startsWith("http")) {
            thumbBase = "https://$thumbBase"
        }
        val dlFarm = root.optString("dlFarm").trim()
        val dlPort = root.opt("dlPort")?.toString()?.trim() ?: ""
        val data = root.optJSONArray("data")
        val rawCount = data?.length() ?: 0
        val items = mutableListOf<Item>()
        if (data != null) {
            for (i in 0 until data.length()) {
                val file = data.optJSONObject(i) ?: continue
                val hash = file.optString("0").trim()
                var title = file.optString("10").trim()
                var ext = file.optString("11").trim()
                if (ext.isEmpty()) ext = file.optString("2").trim()
                if (title.isEmpty()) {
                    // Field 1 is the full filename in some responses.
                    title = file.optString("1").trim()
                    if (ext.isNotEmpty() && title.endsWith(ext, ignoreCase = true)) {
                        title = title.dropLast(ext.length)
                    }
                }
                if (hash.isEmpty() || title.isEmpty()) continue
                if (ext.isNotEmpty() && !ext.startsWith(".")) ext = ".$ext"
                if (downUrl.isEmpty() || dlFarm.isEmpty() || dlPort.isEmpty()) continue
                val downloadUrl = downUrl + "/" + dlFarm + "/" + dlPort + "/" +
                    NntpConfig.pctEncode(hash + ext) + "/" +
                    NntpConfig.pctEncode(title + ext)
                val variants = thumbnailVariants(
                    thumbBase, hash,
                    file.optString("10").trim().ifEmpty { title },
                    file.optString("id").trim()
                ).ifEmpty { listOf(thumbnailOf(file)).filter { it.isNotEmpty() } }
                items.add(
                    Item(
                        hash = hash,
                        title = title,
                        ext = ext,
                        sizeBytes = file.optLong("rawSize", 0L),
                        sizeText = file.optString("4").trim(),
                        durationText = file.optString("14").trim(),
                        fullres = file.optString("fullres").trim(),
                        ts = file.optLong("ts", 0L),
                        downloadUrl = downloadUrl,
                        thumbnailUrl = variants.firstOrNull() ?: "",
                        thumbnailVariants = variants
                    )
                )
            }
        }
        val hint = if (items.isEmpty()) {
            val keys = mutableListOf<String>()
            val it = root.keys()
            while (it.hasNext() && keys.size < 30) keys.add(it.next())
            "top-level keys=${keys.sorted()}; dataLength=$rawCount; " +
                "downURL present=${downUrl.isNotEmpty()}; " +
                "dlFarm present=${dlFarm.isNotEmpty()}; " +
                "dlPort present=${dlPort.isNotEmpty()}"
        } else {
            null
        }
        val firstItemKeys = data?.optJSONObject(0)?.let { first ->
            val names = mutableListOf<String>()
            val it = first.keys()
            while (it.hasNext() && names.size < 40) names.add(it.next())
            names.sorted()
        } ?: emptyList()
        val firstItem = data?.optJSONObject(0)
        return Parsed(
            items = items,
            rawDataCount = rawCount,
            resultsTotal = root.optLong("results", -1),
            returned = root.optLong("returned", -1),
            hidden = root.optLong("hidden", -1),
            shapeHint = hint,
            itemKeys = firstItemKeys,
            hasThumbUrl = thumbBase.isNotEmpty(),
            thumbUrlShape = thumbUrlShape(thumbBase),
            firstHashLength = firstItem?.optString("0")?.trim()?.length ?: 0,
            firstSlugLength = firstItem?.optString("10")?.trim()?.length ?: 0,
            firstIdLength = firstItem?.optString("id")?.trim()?.length ?: 0
        )
    }

    /** Redacted shape for a non-JSON body (e.g. an HTML login page). */
    private fun shapeHint(body: String, contentType: String?): String {
        val first = body.trimStart().firstOrNull()?.toString() ?: "(empty)"
        return "contentType=${contentType ?: "unknown"}; " +
            "bodyBytes=${body.toByteArray(Charsets.UTF_8).size}; " +
            "firstChar=$first"
    }

    // ------------------------------------------------------------------
    // Outbound HTTP (Basic Auth; kept inside the catalog deadline)
    // ------------------------------------------------------------------

    private data class HttpResult(
        val status: Int,
        val body: String,
        val error: String?,
        val contentType: String? = null
    )

    private fun httpGet(
        url: String,
        authorization: String,
        timeoutMs: Int
    ): HttpResult {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            // Catalog searches get ~6.5s total so they can answer
            // inside the 7s deadline; debug passes 20s (the
            // Easynews++ reference timeout) and warms the cache.
            conn.connectTimeout = minOf(3000, timeoutMs / 2)
            conn.readTimeout = maxOf(1000, timeoutMs - conn.connectTimeout)
            conn.setRequestProperty("User-Agent", "pt-bridge-app/" + BridgeLogic.VERSION)
            conn.setRequestProperty("Accept", "application/json, */*")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Authorization", authorization)
            val status = conn.responseCode
            val stream: InputStream? =
                if (status in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) stream.use { readCapped(it) } else ""
            val contentType = conn.contentType
            conn.disconnect()
            HttpResult(status, body, null, contentType)
        } catch (e: Exception) {
            HttpResult(0, "", e.message ?: e.javaClass.simpleName)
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
