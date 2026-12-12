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
 *       &pno=1&sS=3&s1=dsize&s1d=-&s2=relevance&s2d=-&s3=dtime&s3d=-
 *       &pby=<max>&safeO=0&gps=<query>
 *   Authorization: Basic <base64 user:pass>
 * Response JSON: top-level downURL/dlFarm/dlPort + data[] where each
 * item's "0" is the post hash, "10" the filename without extension,
 * "11" the extension, "4" a size string, "14" a duration string,
 * rawSize the byte count, fullres the resolution, ts the post time.
 * Download URL: {downURL}/{dlFarm}/{dlPort}/{hash}{ext}/{title}{ext},
 * fetched with the same Basic Auth header.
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
    private const val CACHE_MS = 60L * 60L * 1000L // 1h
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
        val downloadUrl: String  // no credentials in this URL
    ) {
        val filename: String get() = title + ext
    }

    data class Outcome(
        val items: List<Item>,
        val status: Int,
        val error: String?
    )

    // normalized query -> (timestamp, items). Download URLs inside carry
    // no credentials; the cache never leaves the phone.
    private val cache = ConcurrentHashMap<String, Pair<Long, List<Item>>>()

    fun authHeader(username: String, password: String): String =
        "Basic " + Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    /**
     * One members search, cached 1h per query. Errors come back as
     * [Outcome.error] with no items; callers omit the Easynews item.
     */
    fun search(username: String, password: String, query: String): Outcome {
        val cacheKey = query.trim().lowercase().replace(Regex("\\s+"), " ")
        val cached = cache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.first < CACHE_MS) {
            return Outcome(cached.second, 200, null)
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
            "s1" to "dsize",
            "s1d" to "-",
            "s2" to "relevance",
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

        val res = httpGet(url, authHeader(username, password))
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
        val items = try {
            parseResponse(res.body)
        } catch (e: Exception) {
            return Outcome(emptyList(), res.status, "unparseable Easynews response")
        }
        cache[cacheKey] = System.currentTimeMillis() to items
        return Outcome(items, res.status, null)
    }

    /** Defensive parse: unknown/missing fields degrade, never crash. */
    private fun parseResponse(body: String): List<Item> {
        val root = JSONObject(body)
        val downUrl = root.optString("downURL").trim().trimEnd('/')
        val dlFarm = root.optString("dlFarm").trim()
        val dlPort = root.opt("dlPort")?.toString()?.trim() ?: ""
        val data = root.optJSONArray("data") ?: return emptyList()
        val items = mutableListOf<Item>()
        for (i in 0 until data.length()) {
            val file = data.optJSONObject(i) ?: continue
            val hash = file.optString("0").trim()
            val title = file.optString("10").trim()
            var ext = file.optString("11").trim()
            if (ext.isEmpty()) ext = file.optString("2").trim()
            if (hash.isEmpty() || title.isEmpty()) continue
            if (ext.isNotEmpty() && !ext.startsWith(".")) ext = ".$ext"
            if (downUrl.isEmpty() || dlFarm.isEmpty() || dlPort.isEmpty()) continue
            val downloadUrl = downUrl + "/" + dlFarm + "/" + dlPort + "/" +
                NntpConfig.pctEncode(hash + ext) + "/" +
                NntpConfig.pctEncode(title + ext)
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
                    downloadUrl = downloadUrl
                )
            )
        }
        return items
    }

    // ------------------------------------------------------------------
    // Outbound HTTP (Basic Auth; ~8s budget like the indexers)
    // ------------------------------------------------------------------

    private data class HttpResult(val status: Int, val body: String, val error: String?)

    private fun httpGet(url: String, authorization: String): HttpResult {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "pt-bridge-app/" + BridgeLogic.VERSION)
            conn.setRequestProperty("Accept", "application/json, */*")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Authorization", authorization)
            val status = conn.responseCode
            val stream: InputStream? =
                if (status in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) stream.use { readCapped(it) } else ""
            conn.disconnect()
            HttpResult(status, body, null)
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
