package local.ptbridge.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Addon logic for both addons this app hosts:
 *
 * 1. PT Bridge (/{token}/manifest.json) — resolves PornTube items
 *    (pt:/porndb:) to NZB streams. Ported from the Cloudflare Worker
 *    bridge (v1.7.1); running on the spare phone means indexer requests
 *    come from the home IP instead of a blocked cloud egress pool.
 *
 * 2. Usenet Search (/{token}/search/manifest.json) — standalone search:
 *    the client's search bar queries a search catalog here, every enabled
 *    indexer is searched, and results come back as ONE series item per
 *    indexer whose "episodes" are that indexer's releases. Tapping a
 *    release requests its stream: the exact NZB, fileIdx resolved.
 *
 * Streams NEVER carry fileMustInclude. `servers` is only sent when the
 * user entered a valid NNTP server (see NntpConfig — the string is
 * validated/normalized, never passed through raw; VyseTV falls back to
 * its own provider, NuVio does not, so NuVio playback needs it filled in).
 */
object BridgeLogic {

    const val VERSION = "1.1.1"

    // Indexers ask for a User-Agent that represents the application.
    private const val UA_APP = "pt-bridge-app/1.1.1"
    private const val UA_BROWSER =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val MAX_PER_INDEXER = 5
    private const val MAX_STREAMS = 12
    private const val SEARCH_LIMIT = 100
    private const val SEARCH_CACHE_MS = 60L * 60L * 1000L        // 1h
    private const val NZB_FILE_CACHE_MS = 24L * 60L * 60L * 1000L // 24h
    private const val RATE_LIMIT_COOLDOWN_MS = 10L * 60L * 1000L // 10m
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    // "indexerId|category|normalized query" -> (timestamp, items).
    // In-memory only; nzbUrls inside contain keys and never leave the phone.
    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<NzbItem>>>()
    // nzbUrl -> (timestamp, resolved file). NZBs are immutable.
    private val nzbFileCache = ConcurrentHashMap<String, Pair<Long, NzbFile>>()
    // indexerId -> epoch ms until which the indexer is skipped (429 seen).
    private val rateLimitedUntil = ConcurrentHashMap<String, Long>()
    // "indexerId|guid" (or enclosure URL) -> item, for stream title/size.
    private val itemByRef = ConcurrentHashMap<String, NzbItem>()
    // Last invalid NNTP setting warned about, so the log warns once per
    // distinct bad value instead of on every stream request.
    private val lastNntpWarned =
        java.util.concurrent.atomic.AtomicReference<String?>(null)

    private val ioPool = Executors.newCachedThreadPool()
    private val resolvePool = Executors.newFixedThreadPool(MAX_STREAMS)

    data class NzbItem(
        val title: String,
        val guid: String,
        val nzbUrl: String,
        val size: Long,
        val pubDate: String,
        val category: String
    )

    data class NzbFile(
        val index: Int,
        val name: String,
        val size: Long
    )

    data class SearchOutcome(
        val items: List<NzbItem>,
        val status: Int,
        val error: String?,
        val rateLimited: Boolean
    )

    /** Diagnostics for /debug endpoints. Booleans, counts, statuses — no secrets. */
    class Diag(val id: String) {
        var hasNzbFinderKey: Boolean = false
        var enabledIndexers: Int = 0
        var hasBase: Boolean = false
        var hasNntp: Boolean = false
        // NNTP shape only (scheme/host/port/connections) — never credentials.
        var nntpScheme: String? = null
        var nntpHost: String? = null
        var nntpPort: Int? = null
        var nntpConnections: Int? = null
        var nntpError: String? = null
        var metaOk: Boolean = false
        var releaseName: String? = null
        var queries: List<String> = emptyList()
        val perIndexer = LinkedHashMap<String, JSONObject>()
        var itemsFound: Int = 0
        var streamsReturned: Int = 0
        var streamsWithFileIdx: Int = 0
        var streamsWithServers: Int = 0
        val notes = mutableListOf<String>()

        fun toJson(): JSONObject {
            val o = JSONObject()
            o.put("version", VERSION)
            o.put("id", id)
            o.put("hasNzbFinderKey", hasNzbFinderKey)
            o.put("enabledIndexers", enabledIndexers)
            o.put("hasPorntubeBase", hasBase)
            o.put("hasNntpServer", hasNntp)
            nntpScheme?.let { o.put("nntpScheme", it) }
            nntpHost?.let { o.put("nntpHost", it) }
            nntpPort?.let { o.put("nntpPort", it) }
            nntpConnections?.let { o.put("nntpConnections", it) }
            nntpError?.let { o.put("nntpError", it) }
            o.put("metaOk", metaOk)
            releaseName?.let { o.put("releaseName", it) }
            o.put("queries", JSONArray(queries))
            val per = JSONObject()
            for ((name, info) in perIndexer) per.put(name, info)
            o.put("perIndexer", per)
            o.put("itemsFound", itemsFound)
            o.put("streamsReturned", streamsReturned)
            o.put("streamsWithFileIdx", streamsWithFileIdx)
            o.put("streamsWithServers", streamsWithServers)
            o.put("notes", JSONArray(notes))
            return o
        }
    }

    /**
     * The canonical `servers` value for streams, or "" when the NNTP
     * setting is unset or invalid. An invalid setting is logged once per
     * distinct value (error text only, no secrets) and streams go out
     * without servers instead of with a broken value that the player
     * would report as an exhausted provider.
     */
    private fun nntpServersValue(
        prefs: Prefs,
        parse: NntpParse = NntpConfig.parse(prefs.nntpServer)
    ): String {
        val server = parse.server
        if (server != null) return server.toUrl()
        if (parse.error != null && lastNntpWarned.getAndSet(prefs.nntpServer) != prefs.nntpServer) {
            LogBuffer.add(
                "NNTP server setting invalid — streams sent without servers. ${parse.error}"
            )
        }
        return ""
    }

    private fun fillNntpDiag(diag: Diag, parse: NntpParse) {
        val server = parse.server
        if (server != null) {
            diag.nntpScheme = server.scheme
            diag.nntpHost = server.host
            diag.nntpPort = server.port
            diag.nntpConnections = server.connections
        }
        diag.nntpError = parse.error
    }

    // ------------------------------------------------------------------
    // Manifests
    // ------------------------------------------------------------------

    fun manifestJson(): JSONObject {
        val o = JSONObject()
        o.put("id", "local.ptbridge")
        o.put("version", VERSION)
        o.put("name", "PornTube Usenet (local)")
        o.put(
            "description",
            "Usenet streams for PornTube items, hosted on your spare phone. " +
                "Add indexers and your PornTube manifest URL in the PT Bridge app."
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

    fun searchManifestJson(host: String?, token: String): JSONObject {
        val o = JSONObject()
        o.put("id", "local.ptsearch")
        o.put("version", VERSION)
        o.put("name", "Usenet Search (local)")
        o.put(
            "description",
            "Search your Usenet indexers straight from the search bar. " +
                "One result per indexer; open it to see that indexer's releases. " +
                "Hosted on your spare phone — add indexers in the PT Bridge app."
        )
        if (!host.isNullOrEmpty()) {
            o.put("logo", "http://$host/$token/search/poster/nzbfinder.png")
        }
        o.put("resources", JSONArray(listOf("catalog", "meta", "stream")))
        o.put("types", JSONArray(listOf("series")))
        o.put("idPrefixes", JSONArray(listOf("ptsearch")))
        val extra = JSONArray()
        val searchExtra = JSONObject()
        searchExtra.put("name", "search")
        searchExtra.put("isRequired", true)
        extra.put(searchExtra)
        val catalog = JSONObject()
        catalog.put("type", "series")
        catalog.put("id", "usenet-search")
        catalog.put("name", "Usenet Indexers")
        catalog.put("extra", extra)
        o.put("catalogs", JSONArray(listOf(catalog)))
        val hints = JSONObject()
        hints.put("adult", true)
        hints.put("configurable", false)
        o.put("behaviorHints", hints)
        return o
    }

    // ------------------------------------------------------------------
    // PT Bridge addon: PornTube item -> NZB streams (all indexers)
    // ------------------------------------------------------------------

    fun handleStream(prefs: Prefs, id: String, diag: Diag?): JSONObject {
        val empty = JSONObject().put("streams", JSONArray())
        if (!id.startsWith("pt:", ignoreCase = true) &&
            !id.startsWith("porndb:", ignoreCase = true)
        ) {
            diag?.notes?.add("id is not pt:/porndb:")
            return empty
        }
        val base = prefs.porntubeBase.trim().trimEnd('/')
        val nntpParse = NntpConfig.parse(prefs.nntpServer)
        val nntp = nntpServersValue(prefs, nntpParse)
        val indexers = prefs.enabledIndexers()
        if (diag != null) {
            diag.hasNzbFinderKey =
                prefs.indexers().any { it.id == "nzbfinder" && it.apiKey.trim().isNotEmpty() }
            diag.enabledIndexers = indexers.size
            diag.hasBase = base.isNotEmpty()
            diag.hasNntp = prefs.nntpServer.trim().isNotEmpty()
            fillNntpDiag(diag, nntpParse)
        }
        if (base.isEmpty()) {
            diag?.notes?.add("PornTube URL not set in the app")
            return empty
        }
        if (indexers.isEmpty()) {
            diag?.notes?.add("No enabled indexer with an API key in the app")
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

        // 2. Clean filename -> query candidates, most specific first.
        //    Each indexer tries them in order, stops at first hits, then a
        //    studio-only fallback kept only if items match the scene title.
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

        // 3. Query every enabled indexer in parallel.
        data class Scored(val indexer: Indexer, val item: NzbItem, val score: Int)
        data class IndexerRun(
            val indexer: Indexer,
            val scored: List<Scored>,
            val info: JSONObject,
            val itemsFound: Int
        )

        val futures = indexers.map { indexer ->
            ioPool.submit(object : Callable<IndexerRun> {
                override fun call(): IndexerRun {
                    val info = JSONObject()
                    val perQuery = JSONObject()
                    var error: String? = null
                    var foundCount = 0
                    val seen = HashSet<String>()
                    var found: List<NzbItem> = emptyList()
                    for (q in allQueries) {
                        val outcome = searchIndexer(indexer, q)
                        if (outcome.error != null && error == null) error = outcome.error
                        var items = outcome.items.filter { seen.add(it.nzbUrl) }
                        perQuery.put(q, items.size)
                        foundCount += items.size
                        if (q == studio) {
                            items = items.filter { scoreItem(it.title) >= 2 }
                        }
                        if (items.isNotEmpty()) {
                            found = items
                            break
                        }
                        if (outcome.rateLimited) break
                    }
                    info.put("perQuery", perQuery)
                    info.put("error", error ?: JSONObject.NULL)
                    val scored = found
                        .map { Scored(indexer, it, scoreItem(it.title)) }
                        .sortedWith(
                            compareByDescending<Scored> { it.score }
                                .thenByDescending { it.item.size }
                        )
                        .take(MAX_PER_INDEXER)
                    info.put("streams", scored.size)
                    return IndexerRun(indexer, scored, info, foundCount)
                }
            })
        }
        val runs = futures.map { f ->
            try {
                f.get(60, TimeUnit.SECONDS)
            } catch (e: Exception) {
                null
            }
        }

        val merged = mutableListOf<Scored>()
        val seenMerged = HashSet<String>()
        for (run in runs) {
            if (run == null) continue
            diag?.perIndexer?.put(run.indexer.name, run.info)
            if (diag != null) diag.itemsFound += run.itemsFound
            for (s in run.scored) {
                val key = s.indexer.id + "|" +
                    s.item.guid.ifEmpty { s.item.nzbUrl }
                if (seenMerged.add(key)) merged.add(s)
            }
        }
        val chosen = merged
            .sortedWith(
                compareByDescending<Scored> { it.score }
                    .thenByDescending { it.item.size }
            )
            .take(MAX_STREAMS)

        // 4. Resolve the video file inside each NZB (fileIdx), in parallel.
        val resolveFutures = chosen.map { s ->
            resolvePool.submit(object : Callable<NzbFile?> {
                override fun call(): NzbFile? = resolveNzbFile(s.item.nzbUrl)
            })
        }
        val resolved = resolveFutures.map { f ->
            try {
                f.get(35, TimeUnit.SECONDS)
            } catch (e: Exception) {
                null
            }
        }

        val streams = JSONArray()
        var withFileIdx = 0
        var withServers = 0
        chosen.forEachIndexed { i, s ->
            val stream = streamJson(
                name = s.indexer.name,
                item = s.item,
                nzbUrl = s.item.nzbUrl,
                file = resolved[i],
                nntp = nntp
            )
            if (resolved[i] != null) withFileIdx++
            if (nntp.isNotEmpty()) withServers++
            streams.put(stream)
        }
        if (diag != null) {
            diag.streamsReturned = streams.length()
            diag.streamsWithFileIdx = withFileIdx
            diag.streamsWithServers = withServers
            if (streams.length() == 0) {
                diag.notes.add(
                    "No indexer returned items for any query " +
                        "(scene may not be indexed, or not under these words)"
                )
            }
        }
        return JSONObject().put("streams", streams)
    }

    /** One Stremio NZB stream object. Never emits fileMustInclude. */
    private fun streamJson(
        name: String,
        item: NzbItem?,
        nzbUrl: String,
        file: NzbFile?,
        nntp: String,
        fallbackTitle: String = ""
    ): JSONObject {
        val title = item?.title?.ifEmpty { fallbackTitle } ?: fallbackTitle
        val res = resolutionOf(title)
        val stream = JSONObject()
        stream.put("name", name + if (res.isNotEmpty()) " $res" else "")
        val sizeLine = if (item != null && item.size > 0) "\n📦 " + fmtSize(item.size) else ""
        val dateLine = if (item != null && item.pubDate.isNotEmpty()) {
            "\n📅 " + item.pubDate
        } else {
            ""
        }
        stream.put("title", title + sizeLine + dateLine)
        stream.put("description", title + sizeLine)
        stream.put("nzbUrl", nzbUrl)
        if (file != null) {
            stream.put("fileIdx", file.index)
            val hints = JSONObject()
            hints.put("filename", file.name)
            hints.put("videoSize", file.size)
            stream.put("behaviorHints", hints)
        }
        // VyseTV falls back to its own configured provider when servers is
        // absent; NuVio does not, so send it whenever a valid one is set.
        // The value arrives here already validated/normalized (or empty).
        if (nntp.isNotEmpty()) {
            stream.put("servers", JSONArray(listOf(nntp)))
        }
        return stream
    }

    // ------------------------------------------------------------------
    // Usenet Search addon: search bar -> one series item per indexer,
    // its episodes are the releases, tapping one plays that exact NZB.
    // ------------------------------------------------------------------

    fun handleSearchCatalog(
        prefs: Prefs,
        query: String,
        host: String?,
        token: String
    ): JSONObject {
        val metas = JSONArray()
        val q = query.trim()
        if (q.isEmpty()) return JSONObject().put("metas", metas)
        val indexers = prefs.enabledIndexers()
        if (indexers.isEmpty()) return JSONObject().put("metas", metas)

        val futures = indexers.map { indexer ->
            ioPool.submit(object : Callable<SearchOutcome> {
                override fun call(): SearchOutcome = searchIndexer(indexer, q)
            })
        }
        // Collect in indexer-list order so the rows are stable.
        indexers.forEachIndexed { i, indexer ->
            val outcome = try {
                futures[i].get(15, TimeUnit.SECONDS)
            } catch (e: Exception) {
                null
            }
            if (outcome == null || outcome.items.isEmpty()) {
                LogBuffer.add(
                    "search catalog ${indexer.name}: " +
                        (outcome?.error ?: "timeout/no results")
                )
                return@forEachIndexed
            }
            val meta = JSONObject()
            meta.put("id", "ptsearch:${indexer.id}:${b64url(q)}")
            meta.put("type", "series")
            meta.put("name", "${indexer.name}: $q")
            if (!host.isNullOrEmpty()) {
                meta.put("poster", "http://$host/$token/search/poster/${indexer.id}.png")
            }
            meta.put(
                "description",
                "${outcome.items.size} results for '$q' on ${indexer.name}. " +
                    "Open to see the releases; tap one to play it."
            )
            metas.put(meta)
        }
        return JSONObject().put("metas", metas)
    }

    fun handleSearchMeta(
        prefs: Prefs,
        id: String,
        host: String?,
        token: String
    ): JSONObject {
        val parsed = parseSearchId(id)
        val indexer = parsed?.let { (indexerId, _) ->
            prefs.indexers().firstOrNull { it.id == indexerId }
        }
        val query = parsed?.second ?: ""
        val name = if (indexer != null) "${indexer.name}: $query" else query

        val meta = JSONObject()
        meta.put("id", id)
        meta.put("type", "series")
        meta.put("name", name)
        if (indexer != null && !host.isNullOrEmpty()) {
            meta.put("poster", "http://$host/$token/search/poster/${indexer.id}.png")
        }

        val videos = JSONArray()
        if (indexer != null && indexer.apiKey.trim().isNotEmpty() && query.isNotEmpty()) {
            val outcome = searchIndexer(indexer, query)
            meta.put(
                "description",
                "${outcome.items.size} results for '$query' on ${indexer.name}." +
                    (outcome.error?.let { " ($it)" } ?: "")
            )
            outcome.items.take(SEARCH_LIMIT).forEachIndexed { i, item ->
                val video = JSONObject()
                val payload = if (item.guid.isNotEmpty()) {
                    "g:" + item.guid
                } else {
                    "u:" + item.nzbUrl
                }
                video.put("id", "ptsearch:${indexer.id}:rel:${b64url(payload)}")
                video.put("title", item.title)
                video.put("season", 1)
                video.put("episode", i + 1)
                pubDateToIso(item.pubDate)?.let { video.put("released", it) }
                val overviewParts = mutableListOf<String>()
                if (item.size > 0) overviewParts.add(fmtSize(item.size))
                if (item.category.isNotEmpty()) overviewParts.add(item.category)
                if (overviewParts.isNotEmpty()) {
                    video.put("overview", overviewParts.joinToString(" · "))
                }
                videos.put(video)
            }
        } else {
            meta.put("description", "Indexer not configured in the PT Bridge app.")
        }
        meta.put("videos", videos)
        return JSONObject().put("meta", meta)
    }

    fun handleSearchStream(prefs: Prefs, videoId: String): JSONObject {
        val empty = JSONObject().put("streams", JSONArray())
        val parts = videoId.split(':')
        if (parts.size != 4 || parts[0] != "ptsearch" || parts[2] != "rel") return empty
        val indexer = prefs.indexers().firstOrNull { it.id == parts[1] } ?: return empty
        if (indexer.apiKey.trim().isEmpty()) return empty
        val payload = unb64url(parts[3]) ?: return empty

        val nzbUrl: String
        val refKey: String
        val fallbackTitle: String
        when {
            payload.startsWith("g:") -> {
                val guid = payload.substring(2)
                if (guid.isEmpty()) return empty
                nzbUrl = indexer.apiUrl.trim().trimEnd('/') +
                    "?t=get&id=" + enc(guid) + "&apikey=" + enc(indexer.apiKey.trim())
                refKey = indexer.id + "|" + guid
                fallbackTitle = guid
            }
            payload.startsWith("u:") -> {
                nzbUrl = payload.substring(2)
                if (!nzbUrl.startsWith("http")) return empty
                refKey = indexer.id + "|" + nzbUrl
                fallbackTitle = "Usenet release"
            }
            else -> return empty
        }

        val item = itemByRef[refKey]
        val file = resolveNzbFile(nzbUrl)
        val stream = streamJson(
            name = indexer.name,
            item = item,
            nzbUrl = nzbUrl,
            file = file,
            nntp = nntpServersValue(prefs),
            fallbackTitle = fallbackTitle
        )
        return JSONObject().put("streams", JSONArray(listOf(stream)))
    }

    /** "ptsearch:{indexerId}:{base64url(query)}" -> (indexerId, query). */
    private fun parseSearchId(id: String): Pair<String, String>? {
        val parts = id.split(':')
        if (parts.size != 3 || parts[0] != "ptsearch") return null
        val query = unb64url(parts[2]) ?: return null
        return parts[1] to query
    }

    private fun b64url(s: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun unb64url(s: String): String? = try {
        String(Base64.getUrlDecoder().decode(s), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Indexer search (shared by both addons)
    // ------------------------------------------------------------------

    /**
     * One Newznab search against one indexer, cached 1h. A 429 puts the
     * indexer in a 10-minute cooldown instead of hammering it. apikey=
     * per the indexers' own docs (api_token was a wrong turn).
     */
    fun searchIndexer(indexer: Indexer, query: String): SearchOutcome {
        val category = indexer.category.trim()
        val cacheKey = indexer.id + "|" + category + "|" + normalizeQuery(query)
        val cached = searchCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.first < SEARCH_CACHE_MS) {
            return SearchOutcome(cached.second, 200, null, false)
        }
        val cooldownUntil = rateLimitedUntil[indexer.id] ?: 0L
        if (System.currentTimeMillis() < cooldownUntil) {
            return SearchOutcome(emptyList(), 429, "rate limited (cooling down)", true)
        }
        val url = indexer.apiUrl.trim().trimEnd('/') +
            "?t=search&q=" + enc(query) +
            (if (category.isNotEmpty()) "&cat=" + enc(category) else "") +
            "&apikey=" + enc(indexer.apiKey.trim()) +
            "&limit=" + SEARCH_LIMIT
        val res = httpGet(
            url, UA_APP, "application/xml, text/xml, */*",
            connectMs = 4000, readMs = 8000
        )
        if (res.error != null) {
            return SearchOutcome(emptyList(), 0, "fetch failed: ${res.error}", false)
        }
        if (res.status == 429) {
            rateLimitedUntil[indexer.id] =
                System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
            return SearchOutcome(emptyList(), 429, "rate limited (HTTP 429)", true)
        }
        if (res.status !in 200..299) {
            return SearchOutcome(emptyList(), res.status, "HTTP ${res.status}", false)
        }
        // Newznab reports errors as HTTP 200 with an <error> element.
        val error = parseNewznabError(res.body)
        val items = parseNewznabXml(res.body)
        if (error == null) {
            searchCache[cacheKey] = System.currentTimeMillis() to items
        }
        rememberItems(indexer, items)
        return SearchOutcome(items, res.status, error, false)
    }

    private fun rememberItems(indexer: Indexer, items: List<NzbItem>) {
        if (itemByRef.size > 5000) itemByRef.clear()
        for (item in items) {
            if (item.guid.isNotEmpty()) {
                itemByRef[indexer.id + "|" + item.guid] = item
            }
            itemByRef[indexer.id + "|" + item.nzbUrl] = item
        }
    }

    private fun normalizeQuery(q: String): String =
        q.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * Raw per-indexer test, no PornTube involved. t=caps needs no
     * credentials, so it separates "blocked/unreachable" from "key
     * problem". Output contains no secrets (counts and titles only,
     * never URLs with keys).
     */
    fun debugSearch(prefs: Prefs, q: String): JSONObject {
        val out = JSONObject()
        out.put("version", VERSION)
        out.put("q", q)
        // NNTP shape only — scheme/host/port/connections, never credentials.
        val nntpParse = NntpConfig.parse(prefs.nntpServer)
        val nntpJson = JSONObject()
        nntpJson.put("set", prefs.nntpServer.trim().isNotEmpty())
        val nntpServer = nntpParse.server
        if (nntpServer != null) {
            nntpJson.put("scheme", nntpServer.scheme)
            nntpJson.put("host", nntpServer.host)
            nntpJson.put("port", nntpServer.port)
            nntpJson.put("connections", nntpServer.connections)
        }
        nntpParse.error?.let { nntpJson.put("error", it) }
        out.put("nntp", nntpJson)
        val indexersJson = JSONObject()
        val configured = prefs.indexers().filter { it.apiUrl.trim().isNotEmpty() }
        for (indexer in configured) {
            val info = JSONObject()
            info.put("enabled", indexer.enabled)
            info.put("hasKey", indexer.apiKey.trim().isNotEmpty())
            val apiBase = indexer.apiUrl.trim().trimEnd('/')
            val caps = httpGet(
                apiBase + "?t=caps", UA_APP, "application/xml, text/xml, */*",
                connectMs = 4000, readMs = 8000
            )
            info.put(
                "capsStatus",
                if (caps.error != null) "fetch failed: ${caps.error}" else caps.status
            )
            if (indexer.apiKey.trim().isNotEmpty()) {
                val category = indexer.category.trim()
                val url = apiBase + "?t=search&q=" + enc(q) +
                    (if (category.isNotEmpty()) "&cat=" + enc(category) else "") +
                    "&apikey=" + enc(indexer.apiKey.trim()) + "&limit=10"
                val res = httpGet(
                    url, UA_APP, "application/xml, text/xml, */*",
                    connectMs = 4000, readMs = 8000
                )
                if (res.error != null) {
                    info.put("searchError", "fetch failed: ${res.error}")
                } else {
                    info.put("searchStatus", res.status)
                    info.put("error", parseNewznabError(res.body) ?: JSONObject.NULL)
                    val items = parseNewznabXml(res.body)
                    info.put("count", items.size)
                    info.put("titles", JSONArray(items.take(5).map { it.title }))
                }
            }
            indexersJson.put(indexer.name, info)
        }
        out.put("indexers", indexersJson)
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
    private val GUID_ATTR_RE = Regex(
        "<newznab:attr[^>]*name=\"guid\"[^>]*value=\"([^\"]*)\"",
        RegexOption.IGNORE_CASE
    )
    private val GUID_EL_RE = Regex("<guid[^>]*>([^<]+)</guid>", RegexOption.IGNORE_CASE)
    private val CATEGORY_EL_RE = Regex("<category>([^<]+)</category>", RegexOption.IGNORE_CASE)
    private val CATEGORY_ATTR_RE = Regex(
        "<newznab:attr[^>]*name=\"category\"[^>]*value=\"([^\"]*)\"",
        RegexOption.IGNORE_CASE
    )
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
            val category = CATEGORY_EL_RE.find(body)?.groupValues?.get(1)
                ?.let { unescapeXml(it).trim() }
                ?: CATEGORY_ATTR_RE.find(body)?.groupValues?.get(1)?.trim()
                ?: ""
            items.add(
                NzbItem(
                    title = unescapeXml(title).trim(),
                    guid = parseGuid(body),
                    nzbUrl = unescapeXml(enclosure).trim(),
                    size = size,
                    pubDate = pubDate,
                    category = category
                )
            )
        }
        return items
    }

    /**
     * The release id for t=get. Prefer the newznab guid attr; the <guid>
     * element is often a details-page URL, whose last path segment is the
     * id on NZBFinder/Crawler/Althub. Empty when nothing usable is found
     * (callers then fall back to the enclosure URL).
     */
    private fun parseGuid(itemBody: String): String {
        val attr = GUID_ATTR_RE.find(itemBody)?.groupValues?.get(1)?.trim()
        if (!attr.isNullOrEmpty()) return unescapeXml(attr)
        val element = GUID_EL_RE.find(itemBody)?.groupValues?.get(1)?.trim()
            ?.let { unescapeXml(it) } ?: return ""
        val candidate = if (element.contains("://")) {
            element.trimEnd('/').substringAfterLast('/')
        } else {
            element
        }
        return if (candidate.isNotEmpty() && !candidate.contains(' ')) candidate else ""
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

    /** RFC 822 pubDate -> ISO 8601 for Stremio `released`, null if unparseable. */
    private fun pubDateToIso(pubDate: String): String? {
        if (pubDate.isBlank()) return null
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "dd MMM yyyy HH:mm:ss Z"
        )
        for (pattern in patterns) {
            try {
                val parsed: Date = SimpleDateFormat(pattern, Locale.US).parse(pubDate.trim())
                    ?: continue
                val out = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                out.timeZone = TimeZone.getTimeZone("UTC")
                return out.format(parsed)
            } catch (e: Exception) {
                // try the next pattern
            }
        }
        return null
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

    private fun httpGet(
        url: String,
        userAgent: String,
        accept: String?,
        connectMs: Int = 10000,
        readMs: Int = 20000
    ): HttpResult {
        var current = url
        try {
            for (hop in 0..5) {
                val conn = URL(current).openConnection() as HttpURLConnection
                conn.connectTimeout = connectMs
                conn.readTimeout = readMs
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
