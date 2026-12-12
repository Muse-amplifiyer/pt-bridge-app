package local.ptbridge.app

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Screenshot/thumbnail proxy for search results.
 *
 * Indexers and Easynews may attach preview images to releases, but
 * their URLs can embed API keys or need the account's Basic Auth.
 * The client must never see those: catalog items carry only a
 * bridge-local /{token}/img/{id} URL, where {id} is a hash of the
 * upstream URL. The app fetches upstream server-side (adding the
 * key/auth from settings at fetch time), caches the bytes in memory
 * and in a bounded on-disk cache, and serves them back. Upstream
 * URLs and credentials are never logged or put in debug output.
 */
object ImageProxy {

    enum class AuthKind { NONE, EASYNEWS, INDEXER }

    private data class Entry(
        // Ordered upstream constructions to try (usually one).
        val urls: List<String>,
        val sourceId: String,
        val sourceName: String,
        val authKind: AuthKind
    ) {
        val url: String get() = urls.first()
    }

    data class Image(val bytes: ByteArray, val contentType: String)

    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    private const val MEMORY_CAP_BYTES = 24L * 1024 * 1024
    private const val DISK_CAP_BYTES = 48L * 1024 * 1024
    private const val REGISTRY_CAP = 4000

    private val registry = ConcurrentHashMap<String, Entry>()

    // Diagnostics: last upstream failure reason (status / redirect /
    // content-type / exception class — never a URL or credential)
    // plus upstream outcome counters, surfaced in the request log
    // and debug search so "fallback art" is explainable.
    @Volatile
    var lastFailure: String? = null
        private set

    private val okCount = AtomicInteger(0)
    private val failCount = AtomicInteger(0)

    fun imgOk(): Int = okCount.get()
    fun imgFail(): Int = failCount.get()

    // Which construction variant last succeeded per source (index
    // only, never a URL), so later fetches try it first and debug
    // can say a fallback variant was the one that worked.
    private val preferredVariant = ConcurrentHashMap<String, Int>()

    @Volatile
    var lastVariantNote: String? = null
        private set

    /**
     * Per-variant attempt outcomes of the last upstream image fetch
     * ("v1 auth -> 404", "v1 no-auth -> 404", …) with the source
     * they belong to, for debug. Statuses only — never URLs.
     */
    data class LastAttempts(val sourceId: String, val attempts: List<String>)

    @Volatile
    var lastAttempts: LastAttempts? = null
        private set

    private fun noteFailure(reason: String) {
        lastFailure = reason
        failCount.incrementAndGet()
    }

    // Access-ordered memory cache, guarded by its own lock.
    private val memory = LinkedHashMap<String, Image>(64, 0.75f, true)
    private var memoryBytes = 0L

    @Volatile
    private var diskDir: File? = null

    /** Called by the service so images survive restarts on disk. */
    fun init(cacheDir: File) {
        try {
            val dir = File(cacheDir, "imgproxy")
            dir.mkdirs()
            diskDir = dir
        } catch (e: Exception) {
            // Disk cache is best-effort; memory cache still works.
        }
    }

    /**
     * Register an upstream image URL and return its proxy id, or ""
     * when the URL is not a usable http(s) URL. The id is a hash, so
     * nothing about the upstream URL (or any key inside it) leaks.
     */
    fun register(
        url: String,
        sourceId: String,
        sourceName: String,
        authKind: AuthKind
    ): String = register(listOf(url), sourceId, sourceName, authKind)

    /**
     * Register ordered upstream constructions for one image. The id
     * hashes the first construction; on upstream failure the proxy
     * tries the rest in order (bounded by the list the caller
     * built) and remembers the working index for the source.
     */
    fun register(
        urls: List<String>,
        sourceId: String,
        sourceName: String,
        authKind: AuthKind
    ): String {
        val cleaned = urls.map { it.trim() }.filter {
            it.startsWith("http://") || it.startsWith("https://")
        }.distinct()
        if (cleaned.isEmpty()) return ""
        val id = sha256Hex(cleaned.first() + "|" + authKind.name).take(24)
        if (registry.size > REGISTRY_CAP) registry.clear()
        registry[id] = Entry(cleaned, sourceId, sourceName, authKind)
        return id
    }

    /** True when this id was registered in this process run. */
    fun known(id: String): Boolean = registry.containsKey(id)

    /**
     * Serve an image by proxy id: memory cache, then disk cache,
     * then upstream fetch. Null when the id is unknown and nothing
     * is cached, or the upstream fetch fails / is not an image.
     */
    fun serve(prefs: Prefs, id: String): Image? {
        if (!id.matches(Regex("[0-9a-f]{24}"))) return null
        synchronized(memory) {
            memory[id]?.let { return it }
        }
        readDisk(id)?.let { image ->
            putMemory(id, image)
            return image
        }
        val entry = registry[id]
        if (entry == null) {
            noteFailure("unknown image id")
            return null
        }
        val image = fetchVariants(prefs, entry) ?: return null
        okCount.incrementAndGet()
        putMemory(id, image)
        writeDisk(id, image)
        return image
    }

    /** Generated source poster, for unknown/failed image ids. */
    fun fallbackPoster(id: String): Image {
        val entry = registry[id]
        val sourceId = entry?.sourceId ?: "search"
        val sourceName = entry?.sourceName ?: "Usenet Search"
        return Image(Poster.png(sourceId, sourceName), "image/png")
    }

    /**
     * Try the entry's constructions in order, preferred variant for
     * the source first. Each failure already recorded its reason;
     * the final reason stands when all fail. For Easynews, the
     * reference construction (v1) failing 4xx with Basic Auth also
     * retries without auth (auth need is unverified; a public
     * thumbnail host may reject the header, and 404-with-auth vs
     * 200-without discriminates that from a wrong pattern).
     * Bounded: at most the caller's list + one retry.
     */
    private fun fetchVariants(prefs: Prefs, entry: Entry): Image? {
        val preferred = preferredVariant[entry.sourceId]
        val order = entry.urls.indices.sortedBy {
            if (it == preferred) 0 else 1
        }
        val attempts = mutableListOf<String>()
        fun record(index: Int, auth: Boolean, result: FetchResult) {
            attempts.add(
                "v${index + 1} ${if (auth) "auth" else "no-auth"} -> " +
                    result.statusText
            )
        }
        for (index in order) {
            val url = entry.urls[index]
            val first = fetchUpstream(prefs, entry, url, sendAuth = true)
            record(index, auth = true, first)
            if (first.image != null) {
                lastAttempts = LastAttempts(entry.sourceId, attempts.toList())
                noteVariant(entry, index, auth = true)
                return first.image
            }
            if (entry.authKind == AuthKind.EASYNEWS &&
                index == 0 && first.status in 400..499
            ) {
                val retry = fetchUpstream(
                    prefs, entry, url, sendAuth = false
                )
                record(index, auth = false, retry)
                if (retry.image != null) {
                    lastAttempts =
                        LastAttempts(entry.sourceId, attempts.toList())
                    noteVariant(entry, index, auth = false)
                    return retry.image
                }
            }
        }
        lastAttempts = LastAttempts(entry.sourceId, attempts.toList())
        return null
    }

    private fun noteVariant(entry: Entry, index: Int, auth: Boolean) {
        if (entry.urls.size > 1 || !auth) {
            preferredVariant[entry.sourceId] = index
            lastVariantNote = "variant ${index + 1}/${entry.urls.size}" +
                if (auth) "" else ", no auth"
        }
    }

    /** One upstream attempt: image on success, else status + reason. */
    private data class FetchResult(
        val image: Image?,
        val status: Int,
        val statusText: String
    )

    private fun fetchUpstream(
        prefs: Prefs,
        entry: Entry,
        startUrl: String,
        sendAuth: Boolean
    ): FetchResult {
        var current = startUrl
        // Indexer image URLs sometimes need the API key the search
        // used; add it server-side when the URL is on the indexer's
        // own host and does not already carry a key. The key never
        // reaches the client either way.
        if (entry.authKind == AuthKind.INDEXER &&
            !current.contains("apikey=", ignoreCase = true)
        ) {
            val indexer = prefs.indexers().firstOrNull { it.id == entry.sourceId }
            val key = indexer?.apiKey?.trim().orEmpty()
            if (indexer != null && key.isNotEmpty() &&
                sameHost(current, indexer.apiUrl)
            ) {
                current += (if (current.contains('?')) "&" else "?") +
                    "apikey=" + pctEncode(key)
            }
        }
        val authorization = if (sendAuth &&
            entry.authKind == AuthKind.EASYNEWS &&
            prefs.easynewsSearchReady()
        ) {
            Easynews.authHeader(
                prefs.easynewsUsername.trim(), prefs.easynewsPassword
            )
        } else {
            null
        }
        try {
            var redirects = 0
            for (hop in 0..3) {
                val conn = URL(current).openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 6000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty(
                    "User-Agent", "pt-bridge-app/" + BridgeLogic.VERSION
                )
                conn.setRequestProperty("Accept", "image/*")
                // Auth only travels to the original host; a redirect
                // elsewhere (CDN) goes without credentials.
                if (authorization != null && sameHost(current, startUrl)) {
                    conn.setRequestProperty("Authorization", authorization)
                }
                val status = conn.responseCode
                if (status == 301 || status == 302 || status == 303 ||
                    status == 307 || status == 308
                ) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrEmpty()) {
                        noteFailure("upstream $status redirect, no location")
                        return FetchResult(null, status, "$status redirect-no-location")
                    }
                    redirects++
                    current = URL(URL(current), location).toString()
                    continue
                }
                if (status !in 200..299) {
                    conn.disconnect()
                    noteFailure(
                        "upstream $status" +
                            if (redirects > 0) {
                                " after $redirects redirect(s)"
                            } else {
                                ""
                            }
                    )
                    return FetchResult(null, status, status.toString())
                }
                val contentType = conn.contentType
                    ?.substringBefore(';')?.trim()?.lowercase()
                val bytes = conn.inputStream.use { readCapped(it) }
                conn.disconnect()
                if (bytes == null) {
                    noteFailure("upstream image oversize")
                    return FetchResult(null, status, "$status oversize")
                }
                if (bytes.isEmpty()) {
                    noteFailure("upstream empty body")
                    return FetchResult(null, status, "$status empty-body")
                }
                val sniffed = sniffContentType(bytes)
                val type = when {
                    contentType != null && contentType.startsWith("image/") ->
                        contentType
                    sniffed != null -> sniffed
                    else -> {
                        // Not an image (login page etc.).
                        noteFailure(
                            "not an image (${contentType ?: "no content-type"})"
                        )
                        return FetchResult(
                            null, status,
                            "$status not-image(${contentType ?: "none"})"
                        )
                    }
                }
                return FetchResult(Image(bytes, type), status, status.toString())
            }
            noteFailure("too many redirects")
            return FetchResult(null, 0, "too-many-redirects")
        } catch (e: Exception) {
            // Upstream image failures are routine; caller falls back
            // to the generated poster. Never log the URL.
            noteFailure("fetch ${e.javaClass.simpleName}")
            return FetchResult(null, 0, "error:${e.javaClass.simpleName}")
        }
    }

    private fun readCapped(input: InputStream): ByteArray? {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_IMAGE_BYTES) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Magic-byte content type, for servers that mislabel images. */
    internal fun sniffContentType(bytes: ByteArray): String? {
        fun starts(vararg sig: Int): Boolean =
            bytes.size >= sig.size && sig.indices.all {
                (bytes[it].toInt() and 0xFF) == sig[it]
            }
        return when {
            starts(0xFF, 0xD8, 0xFF) -> "image/jpeg"
            starts(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            starts(0x47, 0x49, 0x46, 0x38) -> "image/gif"
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" ->
                "image/webp"
            else -> null
        }
    }

    private fun putMemory(id: String, image: Image) {
        synchronized(memory) {
            memory.remove(id)?.let { memoryBytes -= it.bytes.size }
            memory[id] = image
            memoryBytes += image.bytes.size
            val it = memory.entries.iterator()
            while (memoryBytes > MEMORY_CAP_BYTES && it.hasNext()) {
                val eldest = it.next()
                memoryBytes -= eldest.value.bytes.size
                it.remove()
            }
        }
    }

    private fun readDisk(id: String): Image? {
        val dir = diskDir ?: return null
        return try {
            val file = File(dir, id)
            if (!file.isFile || file.length() > MAX_IMAGE_BYTES) return null
            val bytes = file.readBytes()
            val type = sniffContentType(bytes) ?: return null
            file.setLastModified(System.currentTimeMillis())
            Image(bytes, type)
        } catch (e: Exception) {
            null
        }
    }

    private fun writeDisk(id: String, image: Image) {
        val dir = diskDir ?: return
        try {
            File(dir, id).writeBytes(image.bytes)
            pruneDisk(dir)
        } catch (e: Exception) {
            // Best-effort cache.
        }
    }

    private fun pruneDisk(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_CAP_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_CAP_BYTES) break
            total -= file.length()
            file.delete()
        }
    }

    private fun sameHost(a: String, b: String): Boolean = try {
        URL(a).host.equals(URL(b).host, ignoreCase = true)
    } catch (e: Exception) {
        false
    }

    private fun pctEncode(s: String): String {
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

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
