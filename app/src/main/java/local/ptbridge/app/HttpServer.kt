package local.ptbridge.app

import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Minimal HTTP/1.1 server for the two Stremio addons this app hosts:
 *
 *   /{token}/manifest.json                        PT Bridge
 *   /{token}/stream/{type}/{id}.json              type: movie or Porn
 *   /{token}/search/manifest.json                 Usenet Search (standalone)
 *   /{token}/search/catalog/movie/usenet-{source}/search={q}.json
 *   /{token}/search/catalog/movie/browse-{source}/genre={label}.json
 *   /{token}/search/catalog/movie/usenet-search/search={q}.json (legacy merged)
 *   /{token}/search/meta/movie/{id}.json
 *   /{token}/search/stream/movie/{id}.json
 *   /{token}/search/poster/{indexerId}.png        generated source art
 *   /{token}/img/{id}                             proxied preview image
 *   /{token}/debug/...                            diagnostics, no secrets
 *
 * Anything else is 404 except a plain root status page (no secrets, no
 * token). Search-addon ids are never written to the request log: a
 * fallback form can embed an enclosure URL (with API key) in base64.
 */
class HttpServer(
    private val prefs: Prefs,
    private val port: Int
) {
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()

    // Image-request log counters, reset on each search catalog.
    // A grid can fetch dozens of tiles; logging every one would
    // flood the 50-line log and bury catalog/meta/stream lines.
    // First request of each kind (plus every 25th) is logged, so a
    // log paste still shows whether the client fetches images.
    private val posterLogCount =
        java.util.concurrent.atomic.AtomicInteger(0)
    private val imgLogCount =
        java.util.concurrent.atomic.AtomicInteger(0)

    private fun resetImageLogCounters() {
        posterLogCount.set(0)
        imgLogCount.set(0)
    }

    private fun logImageRequest(
        counter: java.util.concurrent.atomic.AtomicInteger,
        message: String
    ) {
        val n = counter.incrementAndGet()
        if (n == 1 || n % 25 == 0) {
            LogBuffer.add(if (n == 1) message else "$message (x$n)")
        }
    }

    fun start(): Boolean {
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port), 50)
            serverSocket = socket
            running = true
            acceptThread = Thread({ acceptLoop() }, "ptbridge-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            LogBuffer.add("Failed to bind port $port: ${e.message}")
            false
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // already closed
        }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val client = serverSocket?.accept() ?: break
                pool.execute { handle(client) }
            } catch (e: Exception) {
                if (running) LogBuffer.add("Accept error: ${e.message}")
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 30000
            val input = BufferedInputStream(socket.getInputStream())
            val headerBytes = readHeaders(input)
            if (headerBytes == null) {
                socket.close()
                return
            }
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val requestLine = headerText.lineSequence().firstOrNull() ?: ""
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                respond(socket, 400, "text/plain", "bad request", false)
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            // Poster/logo URLs are built against this host; fall
            // back to the address the client connected to when the
            // Host header is missing, so they are never omitted.
            val host = BridgeLogic.effectiveHost(
                parseHost(headerText),
                socket.localAddress?.hostAddress,
                port
            )
            when (method) {
                "OPTIONS" -> respond(socket, 204, "text/plain", "", false)
                "GET" -> route(socket, target, host, headOnly = false)
                "HEAD" -> route(socket, target, host, headOnly = true)
                else -> respond(socket, 405, "application/json", "{\"streams\":[]}", false)
            }
        } catch (e: Exception) {
            try {
                respond(socket, 500, "application/json", "{\"streams\":[]}", false)
            } catch (ignored: Exception) {
                // client already gone
            }
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {
                // already closed
            }
        }
    }

    /** Read until the blank line ending the headers. Null on EOF/oversize. */
    private fun readHeaders(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var last4 = 0
        while (out.size() < 65536) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return out.toByteArray() // \r\n\r\n
            if ((last4 and 0xFFFF) == 0x0A0A) return out.toByteArray() // \n\n
        }
        return null
    }

    private fun parseHost(headerText: String): String? {
        for (line in headerText.lineSequence().drop(1)) {
            if (line.startsWith("host:", ignoreCase = true)) {
                val value = line.substring(5).trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    private fun route(socket: Socket, target: String, host: String, headOnly: Boolean) {
        val qIndex = target.indexOf('?')
        val path = if (qIndex >= 0) target.substring(0, qIndex) else target
        val queryString = if (qIndex >= 0) target.substring(qIndex + 1) else ""

        if (path == "/" || path == "/index.html") {
            LogBuffer.add("GET / -> status page")
            respond(
                socket, 200, "text/html",
                "<!doctype html><html><head><title>PT Bridge</title></head><body>" +
                    "<h1>PT Bridge ${BridgeLogic.VERSION}</h1>" +
                    "<p>Addon server is running (Bridge + Usenet Search). " +
                    "Open the PT Bridge app on the spare phone for the manifest " +
                    "URLs to paste into NuVio/VyseTV.</p></body></html>",
                headOnly
            )
            return
        }

        val segments = path.split('/').filter { it.isNotEmpty() }
        val token = prefs.token()
        if (segments.isEmpty() || segments[0] != token) {
            LogBuffer.add("404 $path")
            respond(socket, 404, "application/json", "{\"error\":\"not found\"}", headOnly)
            return
        }
        val rest = segments.drop(1)

        when {
            // ---- PT Bridge addon (unchanged from v1.0.0) ----
            rest == listOf("manifest.json") -> {
                LogBuffer.add("manifest.json -> 200")
                respond(
                    socket, 200, "application/json",
                    BridgeLogic.manifestJson(prefs).toString(), headOnly
                )
            }

            rest.size == 3 && rest[0] == "stream" &&
                rest[1].isNotEmpty() &&
                rest[2].endsWith(".json") -> {
                val id = Uri.decode(rest[2].removeSuffix(".json"))
                val diag = BridgeLogic.Diag(id)
                val body = BridgeLogic.handleStream(prefs, rest[1], id, diag)
                val count = body.optJSONArray("streams")?.length() ?: 0
                val reason = if (count == 0 && diag.outcomeReason != null) {
                    " (${diag.outcomeReason})"
                } else {
                    ""
                }
                LogBuffer.add(
                    "stream ${BridgeLogic.shortId(id)} -> $count streams$reason"
                )
                respond(socket, 200, "application/json", body.toString(), headOnly)
            }

            // Last stream request's diagnostics — no need to transcribe
            // a huge item id into a debug URL by hand.
            rest == listOf("debug", "last.json") -> {
                val last = BridgeLogic.lastStreamDiag
                val body = last?.toJson()?.toString(2)
                    ?: JSONObject()
                        .put("version", BridgeLogic.VERSION)
                        .put("error", "no stream request yet")
                        .toString(2)
                LogBuffer.add("debug/last -> ${last?.streamsReturned ?: 0} streams")
                respond(socket, 200, "application/json", body, headOnly)
            }

            rest.size == 3 && rest[0] == "debug" &&
                rest[1].isNotEmpty() && rest[1] != "search" &&
                rest[1] != "last.json" &&
                rest[2].endsWith(".json") -> {
                val id = Uri.decode(rest[2].removeSuffix(".json"))
                val diag = BridgeLogic.Diag(id)
                BridgeLogic.handleStream(prefs, rest[1], id, diag)
                LogBuffer.add(
                    "debug ${BridgeLogic.shortId(id)} -> ${diag.streamsReturned} streams"
                )
                respond(socket, 200, "application/json", diag.toJson().toString(2), headOnly)
            }

            rest == listOf("debug", "search") -> {
                val q = parseQuery(queryString)["q"] ?: ""
                val body = BridgeLogic.debugSearch(prefs, q)
                LogBuffer.add("debug/search q=$q")
                respond(socket, 200, "application/json", body.toString(2), headOnly)
            }

            // ---- Usenet Search addon ----
            rest == listOf("search", "manifest.json") -> {
                LogBuffer.add("search manifest.json -> 200")
                respond(
                    socket, 200, "application/json",
                    BridgeLogic.searchManifestJson(prefs, host, token).toString(),
                    headOnly
                )
            }

            isSearchCatalog(rest) -> {
                val catalogId = searchCatalogId(rest)
                val extras = catalogExtras(rest)
                val skip = extras["skip"]?.toIntOrNull() ?: 0
                if (catalogId.startsWith("browse-")) {
                    // Browse catalog: genre selects the category,
                    // skip is the page offset. The handler logs
                    // "browse catalog {source} cat={id} skip={n}".
                    val body = BridgeLogic.handleBrowseCatalog(
                        prefs, catalogId, extras["genre"], skip, host, token
                    )
                    resetImageLogCounters()
                    respond(
                        socket, 200, "application/json",
                        body.toString(), headOnly
                    )
                } else {
                    val query = extras["search"] ?: ""
                    val body = BridgeLogic.handleSearchCatalog(
                        prefs, catalogId, query, skip, host, token
                    )
                    val count = body.optJSONArray("metas")?.length() ?: 0
                    LogBuffer.add(
                        if (query.isBlank()) {
                            "search catalog $catalogId cached -> $count releases"
                        } else {
                            "search catalog $catalogId q=$query -> $count releases"
                        }
                    )
                    resetImageLogCounters()
                    respond(
                        socket, 200, "application/json",
                        body.toString(), headOnly
                    )
                }
            }

            // Movie is the current layout; series is accepted as an
            // alias so a client still holding the old manifest gets
            // answers instead of 404s until it refreshes.
            rest.size == 4 && rest[0] == "search" && rest[1] == "meta" &&
                (rest[2] == "movie" || rest[2] == "series") &&
                rest[3].endsWith(".json") -> {
                val id = Uri.decode(rest[3].removeSuffix(".json"))
                val body = BridgeLogic.handleSearchMeta(prefs, id, host, token)
                val source = BridgeLogic.searchReleaseSourceId(id)
                LogBuffer.add(
                    if (source != null) {
                        "search meta ($source) -> release"
                    } else {
                        "search meta -> bad id shape"
                    }
                )
                respond(socket, 200, "application/json", body.toString(), headOnly)
            }

            rest.size == 4 && rest[0] == "search" && rest[1] == "stream" &&
                (rest[2] == "movie" || rest[2] == "series") &&
                rest[3].endsWith(".json") -> {
                val id = Uri.decode(rest[3].removeSuffix(".json"))
                val result = BridgeLogic.handleSearchStream(prefs, id)
                val count = result.body.optJSONArray("streams")?.length() ?: 0
                val reason = if (count == 0 && result.reason != null) {
                    " (${result.reason})"
                } else {
                    ""
                }
                val resolved = if (result.resolvedVia > 0) {
                    " (resolved via ${result.resolvedVia} other indexer(s))"
                } else {
                    ""
                }
                LogBuffer.add(
                    "search stream -> $count streams$reason$resolved"
                )
                respond(
                    socket, 200, "application/json",
                    result.body.toString(), headOnly
                )
            }

            rest.size == 3 && rest[0] == "search" && rest[1] == "poster" &&
                rest[2].endsWith(".png") -> {
                val indexerId = Uri.decode(rest[2].removeSuffix(".png"))
                val name = if (indexerId == Easynews.SOURCE_ID) {
                    Easynews.SOURCE_NAME
                } else {
                    prefs.indexers().firstOrNull { it.id == indexerId }?.name
                        ?: indexerId
                }
                logImageRequest(posterLogCount, "poster -> 200")
                respondBytes(
                    socket, 200, "image/png", Poster.png(indexerId, name),
                    headOnly, cacheControl = "private, max-age=86400"
                )
            }

            // Proxied preview screenshot. The id is a hash; upstream
            // URLs and any keys/auth stay server-side. Unknown or
            // failed images fall back to generated source art so the
            // grid never shows a broken tile.
            rest.size == 2 && rest[0] == "img" -> {
                val proxied = ImageProxy.serve(prefs, rest[1])
                val image = proxied ?: ImageProxy.fallbackPoster(rest[1])
                logImageRequest(
                    imgLogCount,
                    if (proxied != null) {
                        "img -> 200 (proxied screenshot)"
                    } else {
                        "img -> 200 (fallback art: " +
                            (ImageProxy.lastFailure ?: "unknown") + ")"
                    }
                )
                respondBytes(
                    socket, 200, image.contentType, image.bytes,
                    headOnly, cacheControl = "private, max-age=86400"
                )
            }

            rest == listOf("search", "debug", "search") -> {
                val q = parseQuery(queryString)["q"] ?: ""
                val body = BridgeLogic.debugSearch(prefs, q)
                LogBuffer.add("search debug q=$q")
                respond(socket, 200, "application/json", body.toString(2), headOnly)
            }

            else -> {
                LogBuffer.add("404 (under token)")
                respond(socket, 404, "application/json", "{\"error\":\"not found\"}", headOnly)
            }
        }
    }

    /**
     * Catalog shapes (movie is current; series kept as an alias for
     * clients still holding the old manifest). One search catalog
     * per source ("usenet-{sourceId}"), one browse catalog per
     * indexer ("browse-{sourceId}"); "usenet-search" is the legacy
     * merged catalog, still answered for stale-manifest clients:
     *   search/catalog/movie/usenet-nzbfinder/search={q}.json
     *   search/catalog/movie/usenet-nzbfinder/skip=50.json
     *   search/catalog/movie/usenet-nzbfinder.json
     *   search/catalog/movie/browse-nzbfinder/genre={label}&skip=100.json
     *   search/catalog/movie/browse-nzbfinder.json
     * No-query search shapes serve the source's last search results
     * from cache (Discover/Home grid); they never trigger fetches.
     * Browse shapes fetch the category's latest releases (cached
     * 15m per page).
     */
    private fun isSearchCatalog(rest: List<String>): Boolean {
        fun isCatalogId(id: String): Boolean =
            id.startsWith("usenet-") || id.startsWith("browse-")
        if (rest.size == 5) {
            return rest[0] == "search" && rest[1] == "catalog" &&
                (rest[2] == "movie" || rest[2] == "series") &&
                isCatalogId(rest[3]) &&
                rest[4].endsWith(".json")
        }
        if (rest.size == 4) {
            return rest[0] == "search" && rest[1] == "catalog" &&
                (rest[2] == "movie" || rest[2] == "series") &&
                isCatalogId(rest[3].removeSuffix(".json")) &&
                rest[3].endsWith(".json")
        }
        return false
    }

    /** Catalog id from a catalog path (see isSearchCatalog). */
    private fun searchCatalogId(rest: List<String>): String =
        if (rest.size == 5) rest[3] else rest[3].removeSuffix(".json")

    /**
     * Catalog extras (search=/skip=/genre=, any combination/order)
     * from the extras segment; empty for the no-extras shape.
     */
    private fun catalogExtras(rest: List<String>): Map<String, String> {
        if (rest.size != 5) return emptyMap()
        return BridgeLogic.parseCatalogExtras(rest[4].removeSuffix(".json"))
    }

    private fun parseQuery(queryString: String): Map<String, String> {
        if (queryString.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in queryString.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                out[urlDecode(pair)] = ""
            } else {
                out[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
            }
        }
        return out
    }

    private fun urlDecode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }

    private fun respond(
        socket: Socket,
        code: Int,
        contentType: String,
        body: String,
        headOnly: Boolean
    ) {
        respondBytes(socket, code, contentType, body.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun respondBytes(
        socket: Socket,
        code: Int,
        contentType: String,
        bodyBytes: ByteArray,
        headOnly: Boolean,
        cacheControl: String = "no-store"
    ) {
        val headers = "HTTP/1.1 $code ${reason(code)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Cache-Control: $cacheControl\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(bodyBytes)
        out.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        500 -> "Internal Server Error"
        else -> "Status"
    }
}
