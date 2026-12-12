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
 * 1. PT Bridge (/{token}/manifest.json) — resolves items from the
 *    configured source addons to NZB streams by searching Usenet for
 *    each item's title. Ported from the Cloudflare Worker
 *    bridge (v1.7.1); running on the spare phone means indexer requests
 *    come from the home IP instead of a blocked cloud egress pool.
 *
 * 2. Usenet Search (/{token}/search/manifest.json) — standalone search:
 *    the client's search bar queries a search catalog here, every enabled
 *    indexer is searched, and results come back as ONE series item per
 *    indexer whose "episodes" are that indexer's releases. Tapping a
 *    release requests its stream: the exact NZB, fileIdx resolved.
 *
 * Streams NEVER carry fileMustInclude. `servers` carries every enabled
 * NNTP provider in fallback order (see NntpConfig — strings are
 * validated/normalized, never passed through raw; VyseTV falls back to
 * its own provider, NuVio does not, so NuVio playback needs at least
 * one provider filled in).
 *
 * Search results (both addons, plus Easynews) pass a relevance filter
 * (see Relevance): indexers partial-match aggressively, and no results
 * beats wrong-title results — without demanding exact title equality.
 * Easynews is a third source in the search addon: members search with
 * direct HTTPS downloads, auth carried in stream headers.
 */
object BridgeLogic {

    const val VERSION = "1.3.4"

    // Indexers ask for a User-Agent that represents the application.
    private const val UA_APP = "pt-bridge-app/1.3.4"
    private const val UA_BROWSER =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val MAX_PER_INDEXER = 5
    private const val MAX_STREAMS = 12
    private const val SEARCH_LIMIT = 100
    private const val DEBUG_TITLES_SHOWN = 10
    private const val SEARCH_CACHE_MS = 60L * 60L * 1000L        // 1h for hits
    private const val EMPTY_SEARCH_CACHE_MS = 2L * 60L * 1000L   // empties expire fast
    private const val SEARCH_DEADLINE_MS = 7000L                 // NuVio-facing catalog/meta budget
    private const val NZB_FILE_CACHE_MS = 24L * 60L * 60L * 1000L // 24h
    private const val RATE_LIMIT_COOLDOWN_MS = 10L * 60L * 1000L // 10m
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    // "indexerId|category|normalized query" -> (timestamp, items).
    // In-memory only; nzbUrls inside contain keys and never leave the phone.
    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<NzbItem>>>()
    // nzbUrl -> (timestamp, classification). NZBs are immutable.
    private val nzbFileCache = ConcurrentHashMap<String, Pair<Long, NzbResolution>>()
    // indexerId -> epoch ms until which the indexer is skipped (429 seen).
    private val rateLimitedUntil = ConcurrentHashMap<String, Long>()
    // "indexerId|guid" (or enclosure URL) -> item, for stream title/size.
    private val itemByRef = ConcurrentHashMap<String, NzbItem>()
    // Last invalid NNTP setting warned about, so the log warns once per
    // distinct bad value instead of on every stream request.
    private val lastNntpWarned =
        java.util.concurrent.atomic.AtomicReference<String?>(null)
    // sourceId (indexer id or "easynews") -> (epoch ms, status text).
    // Shown in the app UI so a source missing from NuVio results is
    // explainable without opening the debug URL. No secrets in text.
    private val sourceStatus = ConcurrentHashMap<String, Pair<Long, String>>()
    // "sourceIndex|baseHash|metaId" -> (timestamp, parsed meta).
    // Source meta is stable; caching avoids a meta fetch on every
    // stream request. The whole meta (name + videos list) is kept
    // so episode titles inside a pack/series resolve from cache too.
    private val metaCache = ConcurrentHashMap<String, Pair<Long, MetaInfo>>()
    private const val META_TITLE_CACHE_MS = 24L * 60L * 60L * 1000L // 24h
    // Last NuVio-facing search timing per source+addon, for debug.
    private val sourceTiming = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    /** Record a source's last outcome for one addon ("search"/"bridge"). */
    private fun recordStatus(sourceId: String, text: String, addon: String = "search") {
        sourceStatus["$sourceId:$addon"] = System.currentTimeMillis() to text
    }

    /** (epoch ms, text) of a source+addon's last outcome, or null. */
    fun statusOf(sourceId: String, addon: String = "search"): Pair<Long, String>? =
        sourceStatus["$sourceId:$addon"]

    private fun recordTiming(sourceId: String, addon: String, latencyMs: Long, cutOff: Boolean) {
        sourceTiming["$sourceId:$addon"] = latencyMs to cutOff
    }

    /**
     * Status text for a completed search: error, rate limit, zero, or
     * relevant-of-raw counts. A zero with a category set gets the
     * no-category probe result folded in when debug ran one: results
     * without the category mean that category may not exist on the
     * indexer (Althub's caps have no 6000 at all) or simply has no
     * matches; zero both ways points at key/IP limits instead.
     */
    private fun outcomeStatus(
        sourceId: String,
        rawCount: Int,
        keptCount: Int?,
        error: String?,
        rateLimited: Boolean,
        category: String? = null,
        countNoCat: Int? = null,
        fallbackUsed: Boolean = false
    ): String = when {
        rateLimited -> "rate limited — cooling down, try again in a few minutes"
        error != null -> "error: $error"
        rawCount == 0 && countNoCat != null && countNoCat > 0 &&
            !category.isNullOrBlank() && sourceId == "althub" ->
            "0 in category $category — $countNoCat results without " +
                "category; category $category is not available on " +
                "this indexer, so clear its category or leave its " +
                "PT Bridge switch off"
        rawCount == 0 && countNoCat != null && countNoCat > 0 &&
            !category.isNullOrBlank() ->
            "0 in category $category — $countNoCat results without " +
                "category; that category may not exist on this indexer " +
                "or has no matches — clear/check the category setting"
        rawCount == 0 && countNoCat == 0 && sourceId == "althub" ->
            "0 results — check key / indexer IP limits (Althub: 2-IP slots)"
        rawCount == 0 && countNoCat == 0 ->
            "0 results — check key / indexer IP limits"
        rawCount == 0 && sourceId == "althub" && category?.trim() == "6000" ->
            "0 results — category 6000 is not available on this " +
                "indexer; clear its category or leave its PT Bridge " +
                "switch off"
        rawCount == 0 && sourceId == "althub" ->
            "0 results — check key / indexer IP limits (Althub: 2-IP slots)"
        rawCount == 0 -> "0 results"
        keptCount == null -> "$rawCount results"
        fallbackUsed && keptCount != null && keptCount > 0 ->
            "$keptCount closest matches of $rawCount (relaxed filter — no exact-enough titles)"
        keptCount == 0 -> "0 relevant of $rawCount (wrong titles filtered out)"
        keptCount == rawCount -> "$keptCount results"
        else -> "$keptCount relevant of $rawCount"
    }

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

    enum class NzbKind { STREAMABLE, PACKED, UNRESOLVED, FETCH_FAILED }

    data class NzbResolution(
        val file: NzbFile?,
        val kind: NzbKind
    ) {
        val packedLabel: Boolean
            get() = kind == NzbKind.PACKED || kind == NzbKind.UNRESOLVED
    }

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
        var hasSourceBase: Boolean = false
        var hasSecondSourceBase: Boolean = false
        // Counts only — configured URLs never appear in debug.
        var secondSourceUrlCount: Int = 0
        var declaredTypeCount: Int = 0
        var declaredPrefixCount: Int = 0
        var routedSource: String? = null
        var hasNntp: Boolean = false
        // Per-provider shape only (name/scheme/host/port/connections,
        // enabled, error) — never credentials.
        var nntpProviders: List<JSONObject> = emptyList()
        var metaOk: Boolean = false
        // Where the title came from: "embedded" (decoded from the
        // item id itself), "meta" (source addon meta lookup), or
        // "meta-episode" (the requested video's own title from the
        // meta videos list, for pack/series items).
        var titleSource: String? = null
        var releaseName: String? = null
        // For pack/series items: the episode's own title and the
        // containing pack/series name, when known.
        var episodeTitle: String? = null
        var packName: String? = null
        var queries: List<String> = emptyList()
        val perIndexer = LinkedHashMap<String, JSONObject>()
        var itemsFound: Int = 0
        var streamsReturned: Int = 0
        var streamsWithFileIdx: Int = 0
        var streamsWithServers: Int = 0
        // Short plain-language reason when zero streams came back
        // ("title lookup failed", "no indexer hits", "all filtered",
        // …), shown in the request log and the app summary.
        var outcomeReason: String? = null
        var requestedAtMs: Long = 0L
        val notes = mutableListOf<String>()

        fun toJson(): JSONObject {
            val o = JSONObject()
            o.put("version", VERSION)
            o.put("id", id)
            o.put("hasNzbFinderKey", hasNzbFinderKey)
            o.put("enabledIndexers", enabledIndexers)
            o.put("hasSourceBase", hasSourceBase)
            o.put("hasSecondSourceBase", hasSecondSourceBase)
            o.put("secondSourceUrlCount", secondSourceUrlCount)
            o.put("declaredTypeCount", declaredTypeCount)
            o.put("declaredPrefixCount", declaredPrefixCount)
            o.put("routedSource", routedSource ?: JSONObject.NULL)
            o.put("hasNntpServer", hasNntp)
            o.put("nntpProviders", JSONArray(nntpProviders))
            o.put("metaOk", metaOk)
            o.put("titleSource", titleSource ?: JSONObject.NULL)
            releaseName?.let { o.put("releaseName", it) }
            episodeTitle?.let { o.put("episodeTitle", it) }
            packName?.let { o.put("packName", it) }
            o.put("queries", JSONArray(queries))
            val per = JSONObject()
            for ((name, info) in perIndexer) per.put(name, info)
            o.put("perIndexer", per)
            o.put("itemsFound", itemsFound)
            o.put("streamsReturned", streamsReturned)
            o.put("streamsWithFileIdx", streamsWithFileIdx)
            o.put("streamsWithServers", streamsWithServers)
            o.put("outcomeReason", outcomeReason ?: JSONObject.NULL)
            o.put("notes", JSONArray(notes))
            return o
        }
    }

    /**
     * Diag of the most recent Bridge stream request (real or debug),
     * kept in memory so the app can show it and /debug/last.json can
     * serve it — item ids can be huge base64 blobs nobody can
     * transcribe into a debug URL by hand. No secrets: Diag never
     * holds keys or configured URLs.
     */
    @Volatile
    var lastStreamDiag: Diag? = null
        private set

    /**
     * Readable form of an item id for log lines: short ids pass
     * through; long ones keep their prefix plus the first 12 payload
     * chars ("jstrm:eyJoIjoiYjU4…"). The full id stays available in
     * the last-stream debug.
     */
    fun shortId(id: String): String {
        if (id.length <= 28) return id
        val sep = id.indexOfFirst { it == ':' || it == '-' }
        return if (sep in 1..10) {
            id.substring(0, sep + 1) + id.substring(sep + 1).take(12) + "…"
        } else {
            id.take(16) + "…"
        }
    }

    /** Plain-text summary of the last stream request, for the app UI. */
    fun lastStreamSummary(): String? {
        val d = lastStreamDiag ?: return null
        val sb = StringBuilder()
        if (d.requestedAtMs > 0) {
            sb.append(
                SimpleDateFormat("HH:mm:ss", Locale.US)
                    .format(Date(d.requestedAtMs))
            ).append("  ")
        }
        sb.append(shortId(d.id)).append(" -> ")
            .append(d.streamsReturned).append(" streams")
        d.outcomeReason?.let { sb.append(" (").append(it).append(")") }
        d.routedSource?.let { sb.append("\nrouted: ").append(it) }
        d.titleSource?.let { sb.append("\ntitle source: ").append(it) }
        d.releaseName?.let { sb.append("\ntitle: ").append(it) }
        d.episodeTitle?.let { sb.append("\nepisode title: ").append(it) }
        d.packName?.let { sb.append("\npack: ").append(it) }
        if (d.queries.isNotEmpty()) {
            sb.append("\nqueries: ").append(d.queries.joinToString(" | "))
        }
        for ((name, info) in d.perIndexer) {
            sb.append("\n").append(name).append(": ")
                .append(info.optInt("rawFound")).append(" raw, ")
                .append(info.optInt("streams")).append(" streams")
            val err = info.optString("error")
            if (err.isNotEmpty() && err != "null") {
                sb.append(" (error: ").append(err).append(")")
            }
        }
        for (note in d.notes) sb.append("\n- ").append(note)
        return sb.toString()
    }

    /**
     * Drop in-memory results tied to the previous settings after an
     * import. NZB file classifications are immutable and stay cached.
     */
    fun clearSettingsCaches() {
        searchCache.clear()
        rateLimitedUntil.clear()
        itemByRef.clear()
        sourceStatus.clear()
        metaCache.clear()
        sourceTiming.clear()
        lastStreamDiag = null
        synchronized(declaredLock) {
            declaredCache = null
        }
        Easynews.clearCache()
    }

    /**
     * The canonical `servers` values for streams: every enabled NNTP
     * provider that parses valid, in list (fallback) order — first is
     * primary. Invalid enabled entries are skipped and logged once per
     * distinct value (error text only, no secrets) instead of being
     * emitted broken for the player to report as exhaustion. Empty
     * list means no `servers` field (VyseTV uses its own provider).
     */
    private fun nntpServersList(prefs: Prefs): List<String> {
        val urls = mutableListOf<String>()
        for (provider in prefs.nntpProviders()) {
            if (!provider.enabled) continue
            val parse = NntpConfig.parse(provider.serverString)
            val server = parse.server
            when {
                server == null -> {
                    if (parse.error != null &&
                        lastNntpWarned.getAndSet(provider.serverString) !=
                        provider.serverString
                    ) {
                        LogBuffer.add(
                            "NNTP provider '${provider.name}' invalid — " +
                                "left out of streams. ${parse.error}"
                        )
                    }
                }
                server.username == "user" && server.password == "pass" -> {
                    if (lastNntpWarned.getAndSet(provider.serverString) !=
                        provider.serverString
                    ) {
                        LogBuffer.add(
                            "NNTP provider '${provider.name}' still has the " +
                                "template login user:pass — left out of streams " +
                                "until real credentials are entered."
                        )
                    }
                }
                else -> urls.add(server.toUrl())
            }
        }
        return urls
    }

    /** Per-provider shape for debug output — never credentials. */
    private fun nntpProvidersDiag(prefs: Prefs): List<JSONObject> =
        prefs.nntpProviders().map { provider ->
            val parse = NntpConfig.parse(provider.serverString)
            val o = JSONObject()
            o.put("name", provider.name)
            o.put("enabled", provider.enabled)
            val server = parse.server
            if (server != null) {
                o.put("scheme", server.scheme)
                o.put("host", server.host)
                o.put("port", server.port)
                o.put("connections", server.connections)
                if (server.username == "user" && server.password == "pass") {
                    o.put("error", "template login user:pass not replaced yet")
                }
            }
            parse.error?.let { o.put("error", it) }
            o
        }

    // ------------------------------------------------------------------
    // Manifests
    // ------------------------------------------------------------------

    // Static declaration, used as the floor for the dynamic union
    // below and as the fallback when manifest fetches fail. Second
    // source live-stream prefixes (sc:/cb:) are excluded: a Usenet
    // title search for a live item is meaningless quota burn.
    private val STATIC_TYPES = listOf("movie", "Porn")
    private val STATIC_PREFIXES = listOf(
        "pt", "porndb",
        "jstrm:", "jstrg:", "stash:", "javstash:", "mal:",
        "un:", "hs:", "hmm-", "mp-", "mprd-", "mptb-", "cx-"
    )
    private val LIVE_PREFIXES = setOf("sc:", "cb:")

    data class Declared(val types: List<String>, val prefixes: List<String>)

    // Union of what the configured second-source manifests declare,
    // cached against the exact configured URL list it was built
    // from. Some addons split into many manifest URLs (catalog
    // slices) whose item families differ per slice; a static
    // declaration misses the families the public default manifest
    // doesn't list, and the client then never asks the Bridge for
    // those items. The user provides ONE url; when its path carries
    // a /p/<number>/ segment, sibling parts are discovered by
    // probing p/1, p/2, ... upward (contiguous, capped) and keeping
    // those that answer with a parseable manifest. Configured URLs
    // embed the user's config key: never logged, counts only.
    private data class DeclaredCache(
        val configured: List<String>,
        val atMs: Long,
        val declared: Declared,
        val partBases: List<String>
    )

    @Volatile
    private var declaredCache: DeclaredCache? = null
    private val declaredLock = Any()
    private const val DECLARED_TTL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_PART_PROBES = 32
    private val PART_SEGMENT_RE = Regex("^(.*/p/)(\\d+)(/.*)?$")

    fun declared(prefs: Prefs): Declared {
        val configured = prefs.secondSourceBases()
        val cached = declaredCache
        if (cached != null && cached.configured == configured &&
            System.currentTimeMillis() - cached.atMs < DECLARED_TTL_MS
        ) {
            return cached.declared
        }
        // Stale, missing, or the URL changed: refresh now (parallel,
        // bounded) so the manifest the client is about to cache
        // already includes every configured family.
        return refreshDeclared(prefs)
    }

    /** Discovered second-source part bases (meta lookup order). */
    fun secondSourcePartBases(prefs: Prefs): List<String> {
        declared(prefs)
        return declaredCache?.partBases ?: prefs.secondSourceBases()
    }

    /** Cached discovered-parts count for the UI, or null if unknown. */
    fun cachedPartCount(): Int? = declaredCache?.partBases?.size

    private fun fetchDeclared(base: String): Declared? {
        val res = httpGet(
            base.trimEnd('/') + "/manifest.json",
            UA_BROWSER, "application/json",
            connectMs = 4000, readMs = 8000
        )
        if (res.error != null || res.status !in 200..299) return null
        return try {
            val m = JSONObject(res.body)
            fun strings(key: String): List<String> {
                val arr = m.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length())
                    .map { arr.optString(it).trim() }
                    .filter { it.isNotEmpty() }
            }
            Declared(strings("types"), strings("idPrefixes"))
        } catch (e: Exception) {
            null
        }
    }

    /** Fetch + union second-source declarations, expanding a
     *  /p/<number>/ URL into its sibling parts. Failures tolerated:
     *  a manifest that doesn't answer contributes nothing, and the
     *  static floor always remains. URLs are never logged. */
    fun refreshDeclared(prefs: Prefs, force: Boolean = false): Declared {
        val configured = prefs.secondSourceBases()
        synchronized(declaredLock) {
            val cached = declaredCache
            if (!force && cached != null && cached.configured == configured &&
                System.currentTimeMillis() - cached.atMs < DECLARED_TTL_MS
            ) {
                return cached.declared
            }
            val types = LinkedHashSet(STATIC_TYPES)
            val prefixes = LinkedHashSet(STATIC_PREFIXES)
            val partBases = mutableListOf<String>()
            var answered = 0

            fun absorb(base: String, d: Declared?) {
                if (d == null) return
                answered++
                partBases.add(base)
                types.addAll(d.types)
                prefixes.addAll(
                    d.prefixes.filter { it.lowercase() !in LIVE_PREFIXES }
                )
            }

            val partMatch = configured.singleOrNull()
                ?.let { PART_SEGMENT_RE.matchEntire(it.trimEnd('/')) }
            if (partMatch != null) {
                // Probe p/1, p/2, ... in parallel batches; numbering
                // is contiguous, so stop at the first failure after
                // the last success. Hard cap on probes.
                val prefix = partMatch.groupValues[1]
                val suffix = partMatch.groupValues[3]
                var n = 1
                var stopped = false
                while (n <= MAX_PART_PROBES && !stopped) {
                    val batch = (n until minOf(n + 8, MAX_PART_PROBES + 1))
                        .map { prefix + it + suffix }
                    val futures = batch.map { base ->
                        ioPool.submit(object : Callable<Declared?> {
                            override fun call(): Declared? =
                                fetchDeclared(base)
                        })
                    }
                    val results = futures.map { f ->
                        try {
                            f.get(20, TimeUnit.SECONDS)
                        } catch (e: Exception) {
                            null
                        }
                    }
                    for ((base, d) in batch.zip(results)) {
                        if (d == null) {
                            if (partBases.isNotEmpty()) {
                                stopped = true
                                break
                            }
                            // No success yet: keep probing upward.
                        } else {
                            absorb(base, d)
                        }
                    }
                    n += batch.size
                }
                if (partBases.isEmpty()) {
                    // Nothing answered: keep the configured URL as
                    // the sole part so meta lookup still tries it.
                    partBases.add(configured.single())
                }
            } else if (configured.isNotEmpty()) {
                val futures = configured.map { base ->
                    ioPool.submit(object : Callable<Declared?> {
                        override fun call(): Declared? = fetchDeclared(base)
                    })
                }
                val results = futures.map { f ->
                    try {
                        f.get(20, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        null
                    }
                }
                for ((base, d) in configured.zip(results)) absorb(base, d)
                if (partBases.isEmpty()) partBases.addAll(configured)
            }
            if (configured.isNotEmpty()) {
                LogBuffer.add(
                    "second-source parts: ${partBases.size} found " +
                        "($answered manifests answered); declaring " +
                        "${types.size} types, ${prefixes.size} prefixes"
                )
            }
            val union = Declared(types.toList(), prefixes.toList())
            declaredCache = DeclaredCache(
                configured, System.currentTimeMillis(), union, partBases
            )
            return union
        }
    }

    /** Refresh declarations off the caller's thread (save/startup). */
    fun refreshDeclaredAsync(
        prefs: Prefs,
        onDone: ((Int) -> Unit)? = null
    ) {
        ioPool.submit(object : Callable<Unit> {
            override fun call() {
                refreshDeclared(prefs, force = true)
                onDone?.invoke(declaredCache?.partBases?.size ?: 0)
            }
        })
    }

    fun manifestJson(prefs: Prefs): JSONObject {
        val declared = declared(prefs)
        val o = JSONObject()
        o.put("id", "local.ptbridge")
        o.put("version", VERSION)
        o.put("name", "PT Bridge (local)")
        o.put(
            "description",
            "Usenet streams for items from your source addons, hosted " +
                "on your spare phone. Add indexers and source addon " +
                "manifest URLs in the PT Bridge app."
        )
        o.put("resources", JSONArray(listOf("stream")))
        o.put("types", JSONArray(declared.types))
        o.put("idPrefixes", JSONArray(declared.prefixes))
        o.put("catalogs", JSONArray())
        val hints = JSONObject()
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
            "Search your Usenet indexers (and Easynews) straight from the " +
                "search bar. One result per source; open it to see that " +
                "source's releases. Hosted on your spare phone — add " +
                "indexers in the PT Bridge app."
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
        hints.put("configurable", false)
        o.put("behaviorHints", hints)
        return o
    }

    // ------------------------------------------------------------------
    // PT Bridge addon: source item -> NZB streams (all indexers)
    // ------------------------------------------------------------------

    // Routing is by id shape + request type (see handleStream);
    // declared types/prefixes for the manifest come from the
    // configured second-source manifests (see declared()).

    private data class SourceAddon(
        val index: Int,          // 1 = source, 2 = second source
        val label: String,       // neutral, for debug notes
        // Configured bases (everything before /manifest.json). The
        // second source may have many (split catalog installs);
        // meta lookup tries them in order.
        val bases: List<String>
    )

    /** One entry of a meta videos list (an episode/video in a pack). */
    internal data class MetaVideo(
        val id: String,
        val title: String,
        val season: Int?,
        val episode: Int?
    )

    /** Parsed source meta: display name plus its videos list. */
    internal data class MetaInfo(
        val name: String,
        val videos: List<MetaVideo>
    )

    /**
     * Parse a source meta response. Standard shape:
     * {"meta": {"name": ..., "videos": [{"id", "title", "season",
     * "episode"}, ...]}}. Returns null when there is no meta object
     * or it carries neither a name nor any videos.
     */
    internal fun parseMeta(body: String): MetaInfo? {
        val meta = try {
            JSONObject(body).optJSONObject("meta")
        } catch (e: Exception) {
            null
        } ?: return null
        val name = meta.optString("name").ifEmpty { meta.optString("title") }
            .trim()
        val videos = mutableListOf<MetaVideo>()
        val arr = meta.optJSONArray("videos")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                fun num(field: String): Int? {
                    val n = v.optInt(field, Int.MIN_VALUE)
                    if (n != Int.MIN_VALUE) return n
                    return v.optString(field).trim().toIntOrNull()
                }
                videos.add(
                    MetaVideo(
                        id = v.optString("id").trim(),
                        title = v.optString("title")
                            .ifEmpty { v.optString("name") }.trim(),
                        season = num("season"),
                        episode = num("episode")
                    )
                )
            }
        }
        if (name.isEmpty() && videos.isEmpty()) return null
        return MetaInfo(name, videos)
    }

    /** Trailing ":number" segments of an id ("mp-x:1:1" -> 2). */
    internal fun trailingNumericSegments(id: String): Int {
        var count = 0
        var rest = id
        while (true) {
            val tail = rest.substringAfterLast(':', "")
            if (tail.isEmpty() || !tail.all { it.isDigit() }) break
            count++
            rest = rest.substringBeforeLast(':')
            if (rest.isEmpty()) break
        }
        return count
    }

    /**
     * Parent ids for episode-style ids, nearest first: strip one
     * trailing numeric segment, then two ("mp-x:1:1" -> "mp-x:1",
     * "mp-x"). Only numeric segments are stripped, and a parent must
     * still look like an id (letters plus a ':' or '-'), so a plain
     * "porndb:12345" never degrades to "porndb".
     */
    internal fun parentIds(id: String): List<String> {
        val parents = mutableListOf<String>()
        var rest = id
        repeat(2) {
            val tail = rest.substringAfterLast(':', "")
            if (tail.isEmpty() || !tail.all { it.isDigit() }) return parents
            rest = rest.substringBeforeLast(':')
            if (rest.length >= 3 && rest.any { it.isLetter() } &&
                (rest.contains(':') || rest.contains('-'))
            ) {
                parents.add(rest)
            }
        }
        return parents
    }

    /**
     * The requested video's own title from a meta videos list:
     * exact id match first, then season/episode numbers parsed from
     * the requested id's trailing segments matched against each
     * video's season/episode fields (or its own id's trailing
     * numbers). Null when nothing matches — searching the pack name
     * instead would return generic pack results, not this episode.
     */
    internal fun episodeTitleFor(meta: MetaInfo, requestedId: String): String? {
        if (meta.videos.isEmpty()) return null
        meta.videos.firstOrNull {
            it.id == requestedId && it.title.isNotEmpty()
        }?.let { return it.title }
        val numeric = requestedId.split(':')
            .takeLastWhile { seg -> seg.isNotEmpty() && seg.all { it.isDigit() } }
            .mapNotNull { it.toIntOrNull() }
        if (numeric.isEmpty()) return null
        val wantSeason = if (numeric.size >= 2) numeric[numeric.size - 2] else null
        val wantEpisode = numeric.last()
        fun matches(v: MetaVideo): Boolean {
            val vNumeric = v.id.split(':')
                .takeLastWhile { seg ->
                    seg.isNotEmpty() && seg.all { it.isDigit() }
                }
                .mapNotNull { it.toIntOrNull() }
            val vSeason = v.season
                ?: if (vNumeric.size >= 2) vNumeric[vNumeric.size - 2] else null
            val vEpisode = v.episode ?: vNumeric.lastOrNull()
            if (vEpisode != wantEpisode) return false
            return wantSeason == null || vSeason == null || vSeason == wantSeason
        }
        return meta.videos.firstOrNull { it.title.isNotEmpty() && matches(it) }
            ?.title
    }

    // Pack-naming words: they describe the container, not the scene,
    // so they must not become search terms ("Mega Pack" alone
    // matches every pack on the indexer).
    private val PACK_WORDS = setOf("mega", "pack", "megapack")

    /**
     * Search title for an episode inside a pack/series: the
     * episode's own title, prefixed with the pack's first token
     * (usually the studio) when the episode title doesn't already
     * carry it. cleanTitle then yields studio+episode, episode-only
     * and tail variants from this one string.
     */
    internal fun episodeSearchTitle(packName: String?, episodeTitle: String): String {
        val studio = packName?.let { titleTokens(it) }
            ?.firstOrNull { it.lowercase() !in PACK_WORDS }
            ?: return episodeTitle
        if (studio.length < 3) return episodeTitle
        val episodeTokens = titleTokens(episodeTitle).map { it.lowercase() }
        if (studio.lowercase() in episodeTokens) return episodeTitle
        return "$studio $episodeTitle"
    }

    /**
     * Fetch and parse an item's meta from a source addon (cached
     * 24h). Returns null on any failure; the reason is added to
     * [diag] notes only when [noteFailures] (fallback attempts stay
     * quiet so notes don't fill with repeated failures). The base
     * URL is never logged or reported.
     */
    private fun fetchSourceMeta(
        source: SourceAddon,
        base: String,
        metaType: String,
        metaId: String,
        diag: Diag?,
        noteFailures: Boolean
    ): MetaInfo? {
        val cacheKey = "${source.index}|${base.hashCode()}|$metaType|$metaId"
        val cached = metaCache[cacheKey]
        if (cached != null &&
            System.currentTimeMillis() - cached.first < META_TITLE_CACHE_MS
        ) {
            return cached.second
        }
        val metaUrl = base + "/meta/" + metaType + "/" +
            enc(metaId) + ".json"
        val metaRes = httpGet(metaUrl, UA_BROWSER, null)
        if (metaRes.error != null) {
            if (noteFailures) {
                diag?.notes?.add(
                    "${source.label} meta fetch failed: ${metaRes.error}"
                )
            }
            return null
        }
        if (metaRes.status !in 200..299) {
            if (noteFailures) {
                diag?.notes?.add(
                    "${source.label} meta fetch failed: HTTP ${metaRes.status} " +
                        "(the ${source.label.lowercase()} URL in the app is " +
                        "probably wrong — paste the full manifest URL)"
                )
            }
            return null
        }
        val meta = parseMeta(metaRes.body)
        if (meta == null) {
            if (noteFailures) {
                diag?.notes?.add("${source.label} meta had no name/title")
            }
            return null
        }
        metaCache[cacheKey] = System.currentTimeMillis() to meta
        return meta
    }

    /**
     * Some second-source item ids embed the release title directly:
     * "jstrm:"/"jstrg:" + base64url(JSON) with a "t" title field (and
     * a "u" file URL as backup). Decoding it here means no meta
     * lookup is needed for those items at all — one less dependency
     * on the source addon's configuration. Returns null when the id
     * carries no usable embedded title; meta lookup covers the rest.
     */
    private fun embeddedTitle(id: String): String? {
        val lower = id.lowercase()
        val prefix = when {
            lower.startsWith("jstrm:") -> "jstrm:"
            lower.startsWith("jstrg:") -> "jstrg:"
            else -> return null
        }
        val payload = id.substring(prefix.length).trim()
        if (payload.isEmpty()) return null
        val json = try {
            val padded = payload +
                "=".repeat((4 - payload.length % 4) % 4)
            JSONObject(
                String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
            )
        } catch (e: Exception) {
            return null
        }
        fun usable(s: String): String? {
            val t = s.trim()
            return if (t.length in 3..300 && t.any { it.isLetter() }) t else null
        }
        usable(json.optString("t"))?.let { return it }
        // Fallback: filename from the embedded file URL.
        val url = json.optString("u").trim()
        if (url.isNotEmpty()) {
            val fileName = url.substringBefore('?').substringAfterLast('/')
            val decoded = try {
                java.net.URLDecoder.decode(fileName, "UTF-8")
            } catch (e: Exception) {
                fileName
            }
            usable(decoded.removeSuffix(".torrent"))?.let { return it }
        }
        return null
    }

    fun handleStream(prefs: Prefs, type: String, id: String, diag: Diag?): JSONObject {
        // Always diagnose: the last request's Diag feeds the app
        // summary, /debug/last.json and the log's outcome reason.
        val diag = diag ?: Diag(id)
        diag.requestedAtMs = System.currentTimeMillis()
        fun finish(body: JSONObject, reason: String?): JSONObject {
            if (body.optJSONArray("streams")?.length() == 0) {
                diag.outcomeReason = reason
            }
            lastStreamDiag = diag
            return body
        }
        val empty = JSONObject().put("streams", JSONArray())
        val firstBase = prefs.sourceBase.trim().trimEnd('/')
        val first = SourceAddon(
            1, "Source addon",
            if (firstBase.isEmpty()) emptyList() else listOf(firstBase)
        )
        val second = SourceAddon(
            2, "Second source addon",
            secondSourcePartBases(prefs).map { it.trim().trimEnd('/') }
                .filter { it.isNotEmpty() }
        )
        // Routing: first-source ids (pt:, and porndb: asked as movie)
        // go to the first source; everything else goes to the second
        // source, whose declared families come from its configured
        // manifests (see declared()). The other source remains a
        // meta fallback for porndb: overlap.
        val firstRouted = id.startsWith("pt:", ignoreCase = true) ||
            (id.startsWith("porndb:", ignoreCase = true) &&
                type.equals("movie", ignoreCase = true))
        val ordered = if (firstRouted) listOf(first, second)
            else listOf(second, first)
        val servers = nntpServersList(prefs)
        val indexers = prefs.bridgeIndexers()
        diag.hasNzbFinderKey =
            prefs.indexers().any { it.id == "nzbfinder" && it.apiKey.trim().isNotEmpty() }
        diag.enabledIndexers = indexers.size
        diag.hasSourceBase = first.bases.isNotEmpty()
        diag.hasSecondSourceBase = second.bases.isNotEmpty()
        diag.secondSourceUrlCount = second.bases.size
        val declaredNow = declaredCache?.declared
        diag.declaredTypeCount = declaredNow?.types?.size ?: STATIC_TYPES.size
        diag.declaredPrefixCount =
            declaredNow?.prefixes?.size ?: STATIC_PREFIXES.size
        diag.hasNntp = servers.isNotEmpty()
        diag.nntpProviders = nntpProvidersDiag(prefs)
        if (indexers.isEmpty()) {
            diag.notes.add("No PT Bridge-enabled indexer with an API key in the app")
            return finish(empty, "no indexer enabled")
        }

        // 1. Title to search Usenet for (a release filename or a
        //    scene-style title; cleanTitle handles both). An embedded
        //    title in the id itself wins — no meta lookup needed.
        //    Otherwise source meta: routed source first (every
        //    configured base in order), then the fallback source.
        //    Pack/series items resolve to the requested video's own
        //    title from the meta videos list (exact id, then
        //    season/episode numbers), retrying parent ids when the
        //    full id's meta fails or carries no matching video —
        //    searching the pack name alone returns generic pack
        //    results, not the episode.
        var releaseName: String? = null
        val embedded = embeddedTitle(id)
        if (embedded != null) {
            releaseName = embedded
            diag.titleSource = "embedded"
            diag.routedSource =
                if (ordered.first().index == 1) "source" else "second-source"
            diag.notes.add("title taken from the item id itself; no meta lookup needed")
        } else {
            if (ordered.all { it.bases.isEmpty() }) {
                diag.notes.add(
                    ordered.first().label + " URL not set in the app"
                )
                return finish(empty, "source URL not set")
            }
            // An id ending in :season:episode (or a meta that turns
            // out to carry a videos list) is an episode inside a
            // pack/series: only its own title is worth searching.
            val trailingNumeric = trailingNumericSegments(id)
            var sawVideos = false
            var packFallback: String? = null
            var packFallbackSource: SourceAddon? = null
            var firstAttempt = true
            for (source in ordered) {
                if (releaseName != null) break
                // Meta type: the type the client asked for, with the
                // source's home type as a second attempt (porndb:
                // asked as movie may live under the other type).
                val metaTypes = LinkedHashSet<String>()
                if (source.index == 1) {
                    metaTypes.add("movie")
                    if (!type.equals("movie", ignoreCase = true)) {
                        metaTypes.add(type)
                    }
                } else {
                    metaTypes.add(type)
                    if (!type.equals("Porn", ignoreCase = true)) {
                        metaTypes.add("Porn")
                    }
                }
                for (metaType in metaTypes) {
                    if (releaseName != null) break
                    for (base in source.bases) {
                        var answered = false
                        for (metaId in listOf(id) + parentIds(id)) {
                            val meta = fetchSourceMeta(
                                source, base, metaType, metaId, diag,
                                noteFailures = firstAttempt
                            )
                            firstAttempt = false
                            if (meta == null) continue
                            answered = true
                            if (meta.videos.isNotEmpty()) sawVideos = true
                            val episode = episodeTitleFor(meta, id)
                            if (episode != null) {
                                diag.episodeTitle = episode
                                diag.packName = meta.name.ifEmpty { null }
                                diag.titleSource = "meta-episode"
                                diag.routedSource =
                                    if (source.index == 1) "source"
                                    else "second-source"
                                diag.notes.add(
                                    "episode title from pack contents" +
                                        (diag.packName?.let { "; pack: $it" }
                                            ?: "")
                                )
                                releaseName =
                                    episodeSearchTitle(meta.name, episode)
                                break
                            }
                            if (meta.name.isNotEmpty() &&
                                packFallback == null
                            ) {
                                packFallback = meta.name
                                packFallbackSource = source
                            }
                            // A plain item (no videos list, not an
                            // episode-style id): the meta name is the
                            // title, done. Episode-style ids keep
                            // trying parent ids for the videos list.
                            if (meta.videos.isEmpty() &&
                                trailingNumeric < 2 &&
                                meta.name.isNotEmpty()
                            ) {
                                releaseName = meta.name
                                diag.titleSource = "meta"
                                diag.routedSource =
                                    if (source.index == 1) "source"
                                    else "second-source"
                                break
                            }
                        }
                        if (releaseName != null) break
                        // A base that answered is authoritative for
                        // this source+type; only failed bases fall
                        // through to the next configured base.
                        if (answered) break
                    }
                }
            }
            if (releaseName == null) {
                val episodeStyle = trailingNumeric >= 2 ||
                    (sawVideos && trailingNumeric >= 1)
                if (episodeStyle) {
                    // Searching the pack name would return generic
                    // pack results, not this episode. No streams
                    // beats wrong streams; say why in debug.
                    diag.packName = packFallback
                    diag.notes.add(
                        "episode title not found in pack contents" +
                            (packFallback?.let { " (pack: $it)" } ?: "") +
                            "; not searching the pack name alone"
                    )
                    return finish(empty, "episode title not found")
                }
                if (packFallback != null) {
                    releaseName = packFallback
                    diag.titleSource = "meta"
                    diag.routedSource =
                        if (packFallbackSource?.index == 1) "source"
                        else "second-source"
                }
            }
        }
        if (releaseName == null) return finish(empty, "title lookup failed")
        diag.metaOk = true
        diag.releaseName = diag.episodeTitle ?: releaseName

        // 2. Clean filename -> query candidates, most specific first.
        //    Each indexer tries them in order, stops at first hits, then a
        //    studio-only fallback kept only if items match the scene title.
        val queries = cleanTitle(releaseName)
        diag.queries = queries
        if (queries.isEmpty()) {
            // cleanTitle falls back to the raw title, so this only
            // happens for a title with no searchable characters at
            // all. Say so honestly instead of "no indexer hits" for
            // a search that never ran.
            diag.notes.add(
                "title had no searchable terms; no indexer search was sent"
            )
            return finish(empty, "no searchable terms in title")
        }
        val studio = queries.firstOrNull()?.split(' ')?.firstOrNull() ?: ""
        val titleTailWords = queries.lastOrNull()?.split(' ')?.filter { it.isNotEmpty() }
            ?: emptyList()
        val mustWords = LinkedHashSet<String>()
        if (studio.isNotEmpty()) mustWords.add(studio.lowercase())
        for (w in titleTailWords) mustWords.add(w.lowercase())
        mustWords.removeAll { it.length < 2 && it.none { c -> Relevance.isCjk(c) } }

        fun scoreItem(title: String): Int {
            val titleTerms = Relevance.terms(title).toHashSet()
            val joined = titleTerms.joinToString("")
            return mustWords.count { w ->
                w in titleTerms || (w.length >= 3 && joined.contains(w)) ||
                    (w.length >= 2 && w.any { Relevance.isCjk(it) } &&
                        joined.contains(w))
            }
        }

        val allQueries = queries.toMutableList()
        if (studio.isNotEmpty() && studio !in allQueries) allQueries.add(studio)

        // Relevance floor: whatever query found an item, its title must
        // actually match the cleaned scene title (term overlap, not
        // exact). Wrong-scene results from the same studio die here;
        // no streams beats wrong streams.
        val relevanceTerms = Relevance.terms(queries.firstOrNull() ?: releaseName)
            .filter { it !in PACK_WORDS }
            .ifEmpty { Relevance.terms(queries.firstOrNull() ?: releaseName) }

        // 3. Query every enabled indexer in parallel.
        data class Scored(val indexer: Indexer, val item: NzbItem, val score: Int)
        data class IndexerRun(
            val indexer: Indexer,
            val scored: List<Scored>,
            val info: JSONObject,
            val itemsFound: Int,
            val keptCount: Int,
            val error: String?,
            val rateLimited: Boolean,
            val fallbackUsed: Boolean
        )

        // Per-indexer run state, accumulated across the primary round
        // and (only when every primary query returned raw zero
        // everywhere) a broader second round.
        class RunState(val indexer: Indexer) {
            val perQuery = JSONObject()
            var error: String? = null
            var rateLimited = false
            var fallbackUsed = false
            var foundCount = 0
            var droppedCount = 0
            val droppedTitles = mutableListOf<String>()
            val seen = HashSet<String>()
            var found: List<NzbItem> = emptyList()

            fun toRun(): IndexerRun {
                val info = JSONObject()
                info.put("perQuery", perQuery)
                info.put("rawFound", foundCount)
                info.put("droppedByRelevance", droppedCount)
                info.put("droppedTitles", JSONArray(droppedTitles))
                info.put("error", error ?: JSONObject.NULL)
                info.put("bridgeCategory", indexer.bridgeCategory)
                info.put("relevanceFallback", fallbackUsed)
                val scored = found
                    .map { Scored(indexer, it, scoreItem(it.title)) }
                    .sortedWith(
                        compareByDescending<Scored> { it.score }
                            .thenByDescending { it.item.size }
                    )
                    .take(MAX_PER_INDEXER)
                info.put("streams", scored.size)
                return IndexerRun(
                    indexer, scored, info, foundCount, found.size,
                    error, rateLimited, fallbackUsed
                )
            }
        }

        fun runRound(
            states: List<RunState>,
            roundQueries: List<String>,
            round: Int
        ) {
            val futures = states.map { state ->
                ioPool.submit(object : Callable<Unit> {
                    override fun call() {
                        val indexer = state.indexer
                        if (state.found.isNotEmpty() || state.rateLimited) return
                        for (q in roundQueries) {
                            val outcome = searchIndexer(
                                indexer, q,
                                category = indexer.bridgeCategory,
                                addon = "bridge"
                            )
                            if (outcome.error != null && state.error == null) {
                                state.error = outcome.error
                            }
                            if (outcome.rateLimited) state.rateLimited = true
                            val rawItems =
                                outcome.items.filter { state.seen.add(it.nzbUrl) }
                            state.foundCount += rawItems.size
                            val required =
                                Relevance.requiredMatches(relevanceTerms.size)
                            val scoredItems = rawItems.map {
                                it to Relevance.matchedCount(relevanceTerms, it.title)
                            }
                            var keptItems = scoredItems
                                .filter { it.second >= required }
                                .map { it.first }
                            var usedFallback = false
                            if (keptItems.isEmpty() && relevanceTerms.size >= 3 &&
                                rawItems.isNotEmpty()
                            ) {
                                val fallbackRequired =
                                    kotlin.math.ceil(0.5 * relevanceTerms.size).toInt()
                                keptItems = scoredItems
                                    .filter { it.second >= fallbackRequired }
                                    .sortedByDescending { it.second }
                                    .take(20)
                                    .map { it.first }
                                usedFallback = keptItems.isNotEmpty()
                            }
                            if (usedFallback) state.fallbackUsed = true
                            val keptSet = keptItems.toHashSet()
                            for (item in rawItems) {
                                if (item !in keptSet) {
                                    state.droppedCount++
                                    if (state.droppedTitles.size < 3) {
                                        state.droppedTitles.add(item.title)
                                    }
                                }
                            }
                            var items: List<NzbItem> = keptItems
                            val perQueryKey =
                                if (round > 1) "round$round: $q" else q
                            state.perQuery.put(perQueryKey, items.size)
                            if (q == studio) {
                                items = items.filter { scoreItem(it.title) >= 2 }
                            }
                            if (items.isNotEmpty()) {
                                state.found = items
                                break
                            }
                            if (outcome.rateLimited) break
                        }
                    }
                })
            }
            futures.forEach { f ->
                try {
                    f.get(60, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    // State keeps whatever completed; error surfaces
                    // via counts/reason below.
                }
            }
        }

        val states = indexers.map { RunState(it) }
        runRound(states, allQueries, round = 1)
        if (states.sumOf { it.foundCount } == 0) {
            // Nothing raw came back anywhere: try broader variants
            // (concatenated names, first token alone) before giving
            // up. Capped at 3 extra queries per indexer by
            // broaderQueries; cache and cooldowns still apply inside
            // searchIndexer.
            val broader = broaderQueries(releaseName, allQueries)
            if (broader.isNotEmpty()) {
                diag.queries = queries + broader.map { "round2: $it" }
                diag.notes.add(
                    "primary queries returned nothing; tried broader " +
                        "second-round queries"
                )
                runRound(states, broader, round = 2)
            }
        }
        val runs = states.map { it.toRun() }

        val merged = mutableListOf<Scored>()
        val seenMerged = HashSet<String>()
        for (run in runs) {
            diag.perIndexer.put(run.indexer.name, run.info)
            recordStatus(
                run.indexer.id,
                outcomeStatus(
                    run.indexer.id, run.itemsFound, run.keptCount,
                    run.error, run.rateLimited,
                    category = run.indexer.bridgeCategory,
                    fallbackUsed = run.fallbackUsed
                ),
                addon = "bridge"
            )
            diag.itemsFound += run.itemsFound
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

        // 4. Resolve/classify each NZB in parallel. Direct-video
        //    releases are preferred: packed/unresolved ones are dropped
        //    when any streamable release exists, because NuVio errors
        //    on them. If none is streamable, packed ones are returned
        //    clearly labelled rather than silently failing.
        val resolveFutures = chosen.map { s ->
            resolvePool.submit(object : Callable<NzbResolution> {
                override fun call(): NzbResolution = resolveNzbFile(s.item.nzbUrl)
            })
        }
        val resolved = resolveFutures.map { f ->
            try {
                f.get(35, TimeUnit.SECONDS)
            } catch (e: Exception) {
                NzbResolution(null, NzbKind.FETCH_FAILED)
            }
        }
        val anyStreamable = resolved.any { it.kind == NzbKind.STREAMABLE }
        val streams = JSONArray()
        var withFileIdx = 0
        var withServers = 0
        var packedDropped = 0
        chosen.forEachIndexed { i, s ->
            val resolution = resolved[i]
            if (anyStreamable && resolution.kind != NzbKind.STREAMABLE) {
                packedDropped++
                return@forEachIndexed
            }
            val stream = streamJson(
                name = s.indexer.name,
                item = s.item,
                nzbUrl = s.item.nzbUrl,
                file = resolution.file,
                servers = servers,
                packedLabel = resolution.packedLabel
            )
            if (resolution.file != null) withFileIdx++
            if (servers.isNotEmpty()) withServers++
            streams.put(stream)
        }
        if (packedDropped > 0) {
            diag.notes.add(
                "$packedDropped packed/unresolved release(s) hidden because " +
                    "streamable releases were available"
            )
        }
        diag.streamsReturned = streams.length()
        diag.streamsWithFileIdx = withFileIdx
        diag.streamsWithServers = withServers
        if (streams.length() == 0) {
            diag.notes.add(
                "No relevant items survived on any indexer (scene may " +
                    "not be indexed, or only wrong-title results came " +
                    "back and were filtered out — see droppedTitles)"
            )
        }
        val anyIndexerError = runs.any { it.error != null }
        return finish(
            JSONObject().put("streams", streams),
            when {
                diag.itemsFound > 0 -> "all filtered"
                anyIndexerError -> "indexer error"
                else -> "no indexer hits"
            }
        )
    }

    /** One Stremio NZB stream object. Never emits fileMustInclude. */
    private fun streamJson(
        name: String,
        item: NzbItem?,
        nzbUrl: String,
        file: NzbFile?,
        servers: List<String>,
        fallbackTitle: String = "",
        packedLabel: Boolean = false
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
        val packedLine = if (packedLabel) {
            "📦 packed — may not stream\n"
        } else {
            ""
        }
        stream.put("title", packedLine + title + sizeLine + dateLine)
        stream.put("description", packedLine + title + sizeLine)
        stream.put("nzbUrl", nzbUrl)
        if (file != null) {
            stream.put("fileIdx", file.index)
            val hints = JSONObject()
            hints.put("filename", file.name)
            hints.put("videoSize", file.size)
            stream.put("behaviorHints", hints)
        }
        // VyseTV falls back to its own configured provider when servers is
        // absent; NuVio does not, so send every enabled provider (fallback
        // order, first is primary) whenever at least one is valid. The
        // values arrive here already validated/normalized.
        if (servers.isNotEmpty()) {
            stream.put("servers", JSONArray(servers))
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
        val indexers = prefs.searchIndexers()
        val easynewsReady = prefs.easynewsSearchReady()
        if (indexers.isEmpty() && !easynewsReady) {
            return JSONObject().put("metas", metas)
        }

        // All sources run in parallel under ONE overall deadline.
        // NuVio TV appears to give up sooner than the old per-source
        // 15s waits, so a single slow source (Easynews especially)
        // could blank the whole catalog. Sources that miss the
        // deadline are omitted this time; the rest still answer.
        val startedNs = System.nanoTime()
        val indexerFutures = indexers.map { indexer ->
            ioPool.submit(object : Callable<SearchOutcome> {
                override fun call(): SearchOutcome = searchIndexer(
                    indexer, q,
                    category = indexer.searchCategory,
                    addon = "search"
                )
            })
        }
        val easynewsFuture = if (easynewsReady) {
            ioPool.submit(object : Callable<Easynews.Outcome> {
                override fun call(): Easynews.Outcome = Easynews.search(
                    prefs.easynewsUsername.trim(), prefs.easynewsPassword, q
                )
            })
        } else {
            null
        }
        val allFutures: List<java.util.concurrent.Future<*>> =
            indexerFutures + listOfNotNull(easynewsFuture)
        val deadlineNs = startedNs + SEARCH_DEADLINE_MS * 1_000_000L
        val completedMs = HashMap<java.util.concurrent.Future<*>, Long>()
        fun noteCompleted() {
            val nowMs = (System.nanoTime() - startedNs) / 1_000_000L
            for (future in allFutures) {
                if (future.isDone && future !in completedMs) {
                    completedMs[future] = nowMs
                }
            }
        }
        noteCompleted()
        while (System.nanoTime() < deadlineNs && allFutures.any { !it.isDone }) {
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            noteCompleted()
        }
        noteCompleted()
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

        indexers.forEachIndexed { i, indexer ->
            val future = indexerFutures[i]
            val cutOff = !future.isDone
            if (cutOff) future.cancel(true)
            recordTiming(indexer.id, "search", completedMs[future] ?: elapsedMs, cutOff)
            val outcome = if (cutOff) {
                null
            } else {
                try {
                    future.get()
                } catch (e: Exception) {
                    null
                }
            }
            if (cutOff) {
                recordStatus(
                    indexer.id,
                    "timed out after ${SEARCH_DEADLINE_MS / 1000}s — omitted this time",
                    addon = "search"
                )
                LogBuffer.add(
                    "search catalog ${indexer.name}: cut off by " +
                        "${SEARCH_DEADLINE_MS / 1000}s deadline"
                )
                return@forEachIndexed
            }
            val filtered = if (outcome == null) {
                null
            } else {
                Relevance.filter(q, outcome.items) { it.title }
            }
            val kept = filtered?.kept ?: emptyList()
            if (outcome != null) {
                recordStatus(
                    indexer.id,
                    outcomeStatus(
                        indexer.id, outcome.items.size, kept.size,
                        outcome.error, outcome.rateLimited,
                        category = indexer.searchCategory,
                        fallbackUsed = filtered?.fallbackUsed == true
                    ),
                    addon = "search"
                )
            }
            if (kept.isEmpty()) {
                LogBuffer.add(
                    "search catalog ${indexer.name}: " +
                        (outcome?.error
                            ?: "${outcome?.items?.size ?: 0} raw, 0 relevant")
                )
                return@forEachIndexed
            }
            metas.put(
                searchSourceMeta(
                    sourceId = indexer.id,
                    sourceName = indexer.name,
                    query = q,
                    count = kept.size,
                    host = host,
                    token = token
                )
            )
        }

        if (easynewsFuture != null) {
            val cutOff = !easynewsFuture.isDone
            if (cutOff) easynewsFuture.cancel(true)
            recordTiming(
                Easynews.SOURCE_ID, "search",
                completedMs[easynewsFuture] ?: elapsedMs, cutOff
            )
            val outcome = if (cutOff) {
                null
            } else {
                try {
                    easynewsFuture.get()
                } catch (e: Exception) {
                    null
                }
            }
            if (cutOff) {
                recordStatus(
                    Easynews.SOURCE_ID,
                    "timed out after ${SEARCH_DEADLINE_MS / 1000}s — omitted this time",
                    addon = "search"
                )
                LogBuffer.add(
                    "search catalog Easynews: cut off by " +
                        "${SEARCH_DEADLINE_MS / 1000}s deadline"
                )
            } else {
                val filtered = if (outcome == null) {
                    null
                } else {
                    Relevance.filter(q, outcome.items) { it.filename }
                }
                val kept = filtered?.kept ?: emptyList()
                if (outcome != null) {
                    recordStatus(
                        Easynews.SOURCE_ID,
                        outcomeStatus(
                            Easynews.SOURCE_ID, outcome.rawDataCount, kept.size,
                            outcome.error, rateLimited = false,
                            fallbackUsed = filtered?.fallbackUsed == true
                        ),
                        addon = "search"
                    )
                }
                if (kept.isEmpty()) {
                    LogBuffer.add(
                        "search catalog Easynews: " +
                            (outcome?.error
                                ?: "${outcome?.rawDataCount ?: 0} raw, 0 relevant")
                    )
                } else {
                    metas.put(
                        searchSourceMeta(
                            sourceId = Easynews.SOURCE_ID,
                            sourceName = Easynews.SOURCE_NAME,
                            query = q,
                            count = kept.size,
                            host = host,
                            token = token
                        )
                    )
                }
            }
        }
        return JSONObject().put("metas", metas)
    }

    /** One catalog item per source: "NZBFinder: {query}", count in text. */
    private fun searchSourceMeta(
        sourceId: String,
        sourceName: String,
        query: String,
        count: Int,
        host: String?,
        token: String
    ): JSONObject {
        val meta = JSONObject()
        meta.put("id", "ptsearch:$sourceId:${b64url(query)}")
        meta.put("type", "series")
        meta.put("name", "$sourceName: $query")
        if (!host.isNullOrEmpty()) {
            meta.put("poster", "http://$host/$token/search/poster/$sourceId.png")
        }
        meta.put(
            "description",
            "$count relevant results for '$query' on $sourceName. " +
                "Open to see the releases; tap one to play it."
        )
        return meta
    }

    /**
     * Run one source search under the NuVio-facing deadline. Returns
     * (outcome, cutOff); timing is recorded for debug either way.
     */
    private fun <T> awaitSearch(
        sourceId: String,
        block: () -> T
    ): Pair<T?, Boolean> {
        val startedNs = System.nanoTime()
        val future = ioPool.submit(object : Callable<T> {
            override fun call(): T = block()
        })
        return try {
            val value = future.get(SEARCH_DEADLINE_MS, TimeUnit.MILLISECONDS)
            recordTiming(
                sourceId, "search",
                (System.nanoTime() - startedNs) / 1_000_000L, false
            )
            value to false
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            recordTiming(sourceId, "search", SEARCH_DEADLINE_MS, true)
            LogBuffer.add(
                "search meta $sourceId: cut off by " +
                    "${SEARCH_DEADLINE_MS / 1000}s deadline"
            )
            null to true
        } catch (e: Exception) {
            recordTiming(
                sourceId, "search",
                (System.nanoTime() - startedNs) / 1_000_000L, false
            )
            null to false
        }
    }

    private val CONTAINER_TITLE_RE = Regex(
        "(\\.(mp4|mkv|wmv|avi)\\b|\\b(mp4|mkv|wmv|avi)\\b)",
        RegexOption.IGNORE_CASE
    )

    /**
     * Within relevance order, releases that explicitly name a video
     * container come first — they are likelier to stream directly
     * than packed releases. Stable; no NZBs are pre-downloaded.
     */
    private fun <T> containerFirst(items: List<T>, titleOf: (T) -> String): List<T> =
        items.sortedBy { if (CONTAINER_TITLE_RE.containsMatchIn(titleOf(it))) 0 else 1 }

    fun handleSearchMeta(
        prefs: Prefs,
        id: String,
        host: String?,
        token: String
    ): JSONObject {
        val parsed = parseSearchId(id)
        val sourceId = parsed?.first ?: ""
        val query = parsed?.second ?: ""
        val isEasynews = sourceId == Easynews.SOURCE_ID
        val indexer = if (isEasynews) {
            null
        } else {
            prefs.indexers().firstOrNull { it.id == sourceId }
        }
        val sourceName = when {
            isEasynews -> Easynews.SOURCE_NAME
            indexer != null -> indexer.name
            else -> sourceId
        }

        val meta = JSONObject()
        meta.put("id", id)
        meta.put("type", "series")
        meta.put("name", if (query.isEmpty()) sourceName else "$sourceName: $query")
        if (sourceId.isNotEmpty() && !host.isNullOrEmpty()) {
            meta.put("poster", "http://$host/$token/search/poster/$sourceId.png")
        }

        val videos = JSONArray()
        when {
            isEasynews && prefs.easynewsSearchReady() && query.isNotEmpty() -> {
                val (found, cutOff) = awaitSearch(Easynews.SOURCE_ID) {
                    Easynews.search(
                        prefs.easynewsUsername.trim(), prefs.easynewsPassword, query
                    )
                }
                val outcome = found ?: Easynews.Outcome(
                    emptyList(), 0,
                    if (cutOff) "timed out — try again" else "search failed"
                )
                val filtered = Relevance.filter(query, outcome.items) { it.filename }
                val kept = containerFirst(filtered.kept) { it.filename }
                recordStatus(
                    Easynews.SOURCE_ID,
                    if (cutOff) {
                        "timed out after ${SEARCH_DEADLINE_MS / 1000}s — omitted this time"
                    } else {
                        outcomeStatus(
                            Easynews.SOURCE_ID, outcome.rawDataCount, kept.size,
                            outcome.error, rateLimited = false,
                            fallbackUsed = filtered.fallbackUsed
                        )
                    },
                    addon = "search"
                )
                meta.put(
                    "description",
                    "${kept.size} relevant results for '$query' on Easynews." +
                        (outcome.error?.let { " ($it)" } ?: "")
                )
                kept.take(SEARCH_LIMIT).forEachIndexed { i, item ->
                    val video = JSONObject()
                    // Self-contained payload (download URL + display info,
                    // no credentials) so playback survives an app restart.
                    val payload = JSONObject()
                    payload.put("u", item.downloadUrl)
                    payload.put("t", item.filename)
                    payload.put("s", item.sizeBytes)
                    video.put(
                        "id",
                        "ptsearch:${Easynews.SOURCE_ID}:rel:${b64url("e:" + payload.toString())}"
                    )
                    video.put("title", item.filename)
                    video.put("season", 1)
                    video.put("episode", i + 1)
                    if (item.ts > 0) {
                        video.put("released", epochToIso(item.ts))
                    }
                    val overviewParts = mutableListOf<String>()
                    if (item.sizeBytes > 0) {
                        overviewParts.add(fmtSize(item.sizeBytes))
                    } else if (item.sizeText.isNotEmpty()) {
                        overviewParts.add(item.sizeText)
                    }
                    if (item.durationText.isNotEmpty()) {
                        overviewParts.add(item.durationText)
                    }
                    if (item.fullres.isNotEmpty()) overviewParts.add(item.fullres)
                    if (overviewParts.isNotEmpty()) {
                        video.put("overview", overviewParts.joinToString(" · "))
                    }
                    videos.put(video)
                }
            }

            indexer != null && indexer.apiKey.trim().isNotEmpty() && query.isNotEmpty() -> {
                val (found, cutOff) = awaitSearch(indexer.id) {
                    searchIndexer(
                        indexer, query,
                        category = indexer.searchCategory,
                        addon = "search"
                    )
                }
                val outcome = found ?: SearchOutcome(
                    emptyList(), 0,
                    if (cutOff) "timed out — try again" else "search failed",
                    false
                )
                val filtered = Relevance.filter(query, outcome.items) { it.title }
                val kept = containerFirst(filtered.kept) { it.title }
                recordStatus(
                    indexer.id,
                    if (cutOff) {
                        "timed out after ${SEARCH_DEADLINE_MS / 1000}s — omitted this time"
                    } else {
                        outcomeStatus(
                            indexer.id, outcome.items.size, kept.size,
                            outcome.error, outcome.rateLimited,
                            category = indexer.searchCategory,
                            fallbackUsed = filtered.fallbackUsed
                        )
                    },
                    addon = "search"
                )
                meta.put(
                    "description",
                    "${kept.size} relevant results for '$query' on ${indexer.name}." +
                        (outcome.error?.let { " ($it)" } ?: "")
                )
                kept.take(SEARCH_LIMIT).forEachIndexed { i, item ->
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
            }

            else -> {
                meta.put(
                    "description",
                    if (isEasynews) {
                        "Easynews search is not set up in the PT Bridge app."
                    } else {
                        "Indexer not configured in the PT Bridge app."
                    }
                )
            }
        }
        meta.put("videos", videos)
        return JSONObject().put("meta", meta)
    }

    fun handleSearchStream(prefs: Prefs, videoId: String): JSONObject {
        val empty = JSONObject().put("streams", JSONArray())
        val parts = videoId.split(':')
        if (parts.size != 4 || parts[0] != "ptsearch" || parts[2] != "rel") return empty
        val payload = unb64url(parts[3]) ?: return empty

        // Easynews: direct HTTPS download, auth in stream headers.
        if (parts[1] == Easynews.SOURCE_ID) {
            if (!payload.startsWith("e:")) return empty
            if (!prefs.easynewsSearchReady()) return empty
            val data = try {
                JSONObject(payload.substring(2))
            } catch (e: Exception) {
                return empty
            }
            val downloadUrl = data.optString("u")
            if (!downloadUrl.startsWith("https://")) return empty
            val filename = data.optString("t").ifEmpty { "Easynews release" }
            val sizeBytes = data.optLong("s", 0L)
            val auth = Easynews.authHeader(
                prefs.easynewsUsername.trim(), prefs.easynewsPassword
            )
            val res = resolutionOf(filename)
            val stream = JSONObject()
            stream.put("name", Easynews.SOURCE_NAME + if (res.isNotEmpty()) " $res" else "")
            val sizeLine = if (sizeBytes > 0) "\n📦 " + fmtSize(sizeBytes) else ""
            stream.put("title", filename + sizeLine)
            stream.put("description", filename + sizeLine)
            stream.put("url", downloadUrl)
            // VyseTV reads behaviorHints.proxyHeaders.request; other
            // clients read top-level headers. Emit both — the password
            // itself is never in the URL.
            val requestHeaders = JSONObject()
            requestHeaders.put("Authorization", auth)
            val hints = JSONObject()
            hints.put("filename", filename)
            if (sizeBytes > 0) hints.put("videoSize", sizeBytes)
            val proxyHeaders = JSONObject()
            proxyHeaders.put("request", requestHeaders)
            hints.put("proxyHeaders", proxyHeaders)
            stream.put("behaviorHints", hints)
            stream.put("headers", requestHeaders)
            return JSONObject().put("streams", JSONArray(listOf(stream)))
        }

        val indexer = prefs.indexers().firstOrNull { it.id == parts[1] } ?: return empty
        if (indexer.apiKey.trim().isEmpty()) return empty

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
        val resolution = resolveNzbFile(nzbUrl)
        // He tapped this exact release: return it even when packed,
        // but label it. A transient NZB fetch failure stays unlabelled.
        val stream = streamJson(
            name = indexer.name,
            item = item,
            nzbUrl = nzbUrl,
            file = resolution.file,
            servers = nntpServersList(prefs),
            fallbackTitle = fallbackTitle,
            packedLabel = resolution.packedLabel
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
     * One Newznab search against one indexer. Hits cache 1h; empty
     * results only 2 minutes, so one transient empty cannot stick to
     * a query. A 429 puts the
     * indexer in a 10-minute cooldown instead of hammering it. apikey=
     * per the indexers' own docs (api_token was a wrong turn).
     */
    fun searchIndexer(
        indexer: Indexer,
        query: String,
        category: String,
        addon: String = "search",
        updateStatus: Boolean = true
    ): SearchOutcome {
        val category = category.trim()
        // Debug's no-category probe passes updateStatus=false so it
        // doesn't overwrite the real (categorized) outcome; debug then
        // records one combined status.
        fun recordOutcome(text: String) {
            if (updateStatus) recordStatus(indexer.id, text, addon = addon)
        }
        val cacheKey = indexer.id + "|" + category + "|" + normalizeQuery(query)
        val cached = searchCache[cacheKey]
        if (cached != null) {
            val ttl = if (cached.second.isEmpty()) {
                EMPTY_SEARCH_CACHE_MS
            } else {
                SEARCH_CACHE_MS
            }
            if (System.currentTimeMillis() - cached.first < ttl) {
                return SearchOutcome(cached.second, 200, null, false)
            }
        }
        val cooldownUntil = rateLimitedUntil[indexer.id] ?: 0L
        if (System.currentTimeMillis() < cooldownUntil) {
            recordOutcome(
                outcomeStatus(indexer.id, 0, null, null, rateLimited = true)
            )
            return SearchOutcome(emptyList(), 429, "rate limited (cooling down)", true)
        }
        val url = indexer.apiUrl.trim().trimEnd('/') +
            "?t=search&q=" + enc(query) +
            (if (category.isNotEmpty()) "&cat=" + enc(category) else "") +
            "&apikey=" + enc(indexer.apiKey.trim()) +
            "&limit=" + SEARCH_LIMIT
        val res = httpGet(
            url, UA_APP, "application/xml, text/xml, */*",
            connectMs = 3000, readMs = 6000
        )
        if (res.error != null) {
            recordOutcome(
                outcomeStatus(indexer.id, 0, null, "fetch failed: ${res.error}", false)
            )
            return SearchOutcome(emptyList(), 0, "fetch failed: ${res.error}", false)
        }
        if (res.status == 429) {
            rateLimitedUntil[indexer.id] =
                System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
            recordOutcome(
                outcomeStatus(indexer.id, 0, null, null, rateLimited = true)
            )
            return SearchOutcome(emptyList(), 429, "rate limited (HTTP 429)", true)
        }
        if (res.status !in 200..299) {
            recordOutcome(
                outcomeStatus(indexer.id, 0, null, "HTTP ${res.status}", false)
            )
            return SearchOutcome(emptyList(), res.status, "HTTP ${res.status}", false)
        }
        // Newznab reports errors as HTTP 200 with an <error> element.
        val error = parseNewznabError(res.body)
        val items = parseNewznabXml(res.body)
        if (error == null) {
            searchCache[cacheKey] = System.currentTimeMillis() to items
        }
        rememberItems(indexer, items)
        recordOutcome(
            outcomeStatus(
                indexer.id, items.size, null, error, false,
                category = category
            )
        )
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
     * Raw per-indexer test, no source addon involved. t=caps needs no
     * credentials, so it separates "blocked/unreachable" from "key
     * problem". Output contains no secrets (counts and titles only,
     * never URLs with keys).
     */
    fun debugSearch(prefs: Prefs, q: String): JSONObject {
        val out = JSONObject()
        out.put("version", VERSION)
        out.put("q", q)
        out.put("queryTerms", JSONArray(Relevance.terms(q)))
        out.put("searchLimit", SEARCH_LIMIT)
        out.put("titlesShownPerSource", DEBUG_TITLES_SHOWN)
        out.put(
            "note",
            "rawCount is everything the source returned (up to " +
                "searchLimit); relevantCount/count is what survived " +
                "relevance filtering. titles lists only the first " +
                "$DEBUG_TITLES_SHOWN relevant titles — titlesShown says " +
                "how many are listed, it is not the total. latencyMs " +
                "is this debug search; lastCatalogLatencyMs/" +
                "lastCatalogDeadlineCutOff describe the last NuVio " +
                "search-catalog/meta request for that source."
        )
        out.put("searchDeadlineMs", SEARCH_DEADLINE_MS)
        // NNTP providers, shape only — never credentials.
        out.put("nntpProviders", JSONArray(nntpProvidersDiag(prefs)))
        val indexersJson = JSONObject()
        val configured = prefs.indexers().filter { it.apiUrl.trim().isNotEmpty() }
        for (indexer in configured) {
            val info = JSONObject()
            info.put("enabled", indexer.searchEnabled || indexer.bridgeEnabled)
            info.put("hasKey", indexer.apiKey.trim().isNotEmpty())
            info.put("searchEnabled", indexer.searchEnabled)
            info.put("searchCategory", indexer.searchCategory.trim())
            info.put("bridgeEnabled", indexer.bridgeEnabled)
            info.put("bridgeCategory", indexer.bridgeCategory.trim())
            // The search below tests the Search-addon configuration.
            info.put("category", indexer.searchCategory.trim())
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
                val searchStartedNs = System.nanoTime()
                val outcome = searchIndexer(
                    indexer, q,
                    category = indexer.searchCategory,
                    addon = "search"
                )
                val latencyMs =
                    (System.nanoTime() - searchStartedNs) / 1_000_000L
                val filtered = Relevance.filter(q, outcome.items) { it.title }
                // Zero with a category set: probe once without the
                // category. Results there separate "category doesn't
                // exist / no matches in it" (e.g. Althub has no
                // 6000) from key/IP-limit problems, in one paste.
                val category = indexer.searchCategory.trim()
                val probe = if (
                    outcome.items.isEmpty() && outcome.error == null &&
                    !outcome.rateLimited && category.isNotEmpty()
                ) {
                    searchIndexer(
                        indexer, q,
                        category = "",
                        addon = "search",
                        updateStatus = false
                    )
                } else {
                    null
                }
                recordStatus(
                    indexer.id,
                    outcomeStatus(
                        indexer.id, outcome.items.size, filtered.kept.size,
                        outcome.error, outcome.rateLimited,
                        category = category,
                        // Only a clean probe counts as evidence; an
                        // errored/rate-limited probe proves nothing.
                        countNoCat = probe
                            ?.takeIf { it.error == null && !it.rateLimited }
                            ?.items?.size,
                        fallbackUsed = filtered.fallbackUsed
                    ),
                    addon = "search"
                )
                info.put("searchStatus", outcome.status)
                info.put("error", outcome.error ?: JSONObject.NULL)
                info.put("latencyMs", latencyMs)
                info.put("deadlineCutOff", false)
                val lastTiming = sourceTiming["${indexer.id}:search"]
                info.put(
                    "lastCatalogLatencyMs",
                    lastTiming?.first ?: JSONObject.NULL
                )
                info.put(
                    "lastCatalogDeadlineCutOff",
                    lastTiming?.second ?: JSONObject.NULL
                )
                info.put("relevanceFallback", filtered.fallbackUsed)
                info.put("rawCount", outcome.items.size)
                info.put("relevantCount", filtered.kept.size)
                info.put("filteredCount", filtered.kept.size)
                info.put("count", filtered.kept.size)
                val shownTitles = filtered.kept
                    .take(DEBUG_TITLES_SHOWN).map { it.title }
                info.put("titlesShown", shownTitles.size)
                info.put("titles", JSONArray(shownTitles))
                info.put(
                    "droppedTitles",
                    JSONArray(filtered.dropped.take(3).map { it.title })
                )
                if (probe != null) {
                    info.put("countNoCat", probe.items.size)
                    info.put("searchStatusNoCat", probe.status)
                    info.put("errorNoCat", probe.error ?: JSONObject.NULL)
                    val shownNoCat = probe.items
                        .take(DEBUG_TITLES_SHOWN).map { it.title }
                    info.put("titlesNoCatShown", shownNoCat.size)
                    info.put("titlesNoCat", JSONArray(shownNoCat))
                } else {
                    info.put("countNoCat", JSONObject.NULL)
                }
            }
            indexersJson.put(indexer.name, info)
        }
        out.put("indexers", indexersJson)

        // Easynews: enabled/credentials booleans + counts, never secrets.
        val easy = JSONObject()
        easy.put("enabled", prefs.easynewsEnabled)
        easy.put(
            "hasCredentials",
            prefs.easynewsUsername.trim().isNotEmpty() &&
                prefs.easynewsPassword.isNotEmpty()
        )
        if (prefs.easynewsSearchReady()) {
            val searchStartedNs = System.nanoTime()
            // Debug gets the reference implementation's 20s budget;
            // a slow-but-working Easynews answers here and warms the
            // cache for the 7s catalog deadline.
            val outcome = Easynews.search(
                prefs.easynewsUsername.trim(), prefs.easynewsPassword, q,
                timeoutMs = 20_000
            )
            val latencyMs =
                (System.nanoTime() - searchStartedNs) / 1_000_000L
            val filtered = Relevance.filter(q, outcome.items) { it.filename }
            recordStatus(
                Easynews.SOURCE_ID,
                outcomeStatus(
                    Easynews.SOURCE_ID, outcome.rawDataCount, filtered.kept.size,
                    outcome.error, rateLimited = false,
                    fallbackUsed = filtered.fallbackUsed
                ),
                addon = "search"
            )
            easy.put("searchStatus", outcome.status)
            easy.put("error", outcome.error ?: JSONObject.NULL)
            easy.put("latencyMs", latencyMs)
            easy.put("deadlineCutOff", false)
            val lastTiming = sourceTiming["${Easynews.SOURCE_ID}:search"]
            easy.put("lastCatalogLatencyMs", lastTiming?.first ?: JSONObject.NULL)
            easy.put(
                "lastCatalogDeadlineCutOff",
                lastTiming?.second ?: JSONObject.NULL
            )
            easy.put("relevanceFallback", filtered.fallbackUsed)
            easy.put("rawCount", outcome.rawDataCount)
            easy.put("parsedCount", outcome.items.size)
            easy.put("resultsTotal", outcome.resultsTotal)
            easy.put("returned", outcome.returned)
            easy.put("hidden", outcome.hidden)
            easy.put("fromCache", outcome.fromCache)
            easy.put("shapeHint", outcome.shapeHint ?: JSONObject.NULL)
            easy.put("relevantCount", filtered.kept.size)
            easy.put("filteredCount", filtered.kept.size)
            easy.put("count", filtered.kept.size)
            val shownTitles = filtered.kept
                .take(DEBUG_TITLES_SHOWN).map { it.filename }
            easy.put("titlesShown", shownTitles.size)
            easy.put("titles", JSONArray(shownTitles))
            easy.put(
                "droppedTitles",
                JSONArray(filtered.dropped.take(3).map { it.filename })
            )
        }
        out.put("easynews", easy)
        return out
    }

    // ------------------------------------------------------------------
    // NZB resolution
    // ------------------------------------------------------------------

    /**
     * Download and classify an NZB. A direct video file (or one
     * dominant non-archive file with an obfuscated name) is
     * STREAMABLE and gets fileIdx. Archive-only releases are PACKED:
     * NuVio reports those as damaged / not streamable, so callers
     * hide or label them. Fetch failures are kept distinct so a
     * transient quota/network error is not mislabelled as packed.
     */
    private fun resolveNzbFile(nzbUrl: String): NzbResolution {
        val cached = nzbFileCache[nzbUrl]
        if (cached != null && System.currentTimeMillis() - cached.first < NZB_FILE_CACHE_MS) {
            return cached.second
        }
        val res = httpGet(nzbUrl, UA_APP, "application/xml, text/xml, */*")
        if (res.error != null || res.status !in 200..299) {
            return NzbResolution(null, NzbKind.FETCH_FAILED)
        }
        val files = parseNzbFiles(res.body)
        val totalBytes = files.sumOf { it.third }
        var best: NzbFile? = null
        var sawArchive = false
        files.forEachIndexed { i, f ->
            val name = f.second
            if (ARCHIVE_EXT_RE.containsMatchIn(name)) sawArchive = true
            if (VIDEO_EXT_RE.containsMatchIn(name) &&
                !SAMPLE_RE.containsMatchIn(name) &&
                !SAMPLE_RE.containsMatchIn(f.first) &&
                (best == null || f.third > best!!.size)
            ) {
                best = NzbFile(i, name, f.third)
            }
        }
        if (best == null && totalBytes > 0) {
            // Obfuscated filename: no video extension anywhere, but
            // one non-archive, non-sidecar file is essentially the
            // whole release. That file is the video.
            files.forEachIndexed { i, f ->
                val name = f.second
                if (!ARCHIVE_EXT_RE.containsMatchIn(name) &&
                    !OTHER_EXT_RE.containsMatchIn(name) &&
                    !SAMPLE_RE.containsMatchIn(name) &&
                    !SAMPLE_RE.containsMatchIn(f.first) &&
                    f.third * 5 >= totalBytes * 4 &&
                    (best == null || f.third > best!!.size)
                ) {
                    best = NzbFile(i, name, f.third)
                }
            }
        }
        val resolution = when {
            best != null -> NzbResolution(best, NzbKind.STREAMABLE)
            sawArchive -> NzbResolution(null, NzbKind.PACKED)
            else -> NzbResolution(null, NzbKind.UNRESOLVED)
        }
        nzbFileCache[nzbUrl] = System.currentTimeMillis() to resolution
        return resolution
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
            val dotted = subject.split(Regex("\\s+"))
                .firstOrNull { it.contains('.') && !it.startsWith("[") }
            val name = (quoted ?: extTok ?: dotted
                ?: subject.split(Regex("\\s+")).firstOrNull() ?: subject)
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

    /**
     * Title tokens for query building. Release filenames are
     * dot/underscore separated; scene and forum titles use spaces and
     * commas (including CJK punctuation). Hyphens stay inside tokens
     * so codes like "ABC-123" survive as one token. Quality/date
     * tokens are stripped by [cleanTitle], not here.
     */
    fun titleTokens(releaseName: String): List<String> =
        releaseName.split(Regex("[._\\s,，、;；:：|/\\\\]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun cleanTitle(releaseName: String): List<String> {
        // "Studio.26.11.27.First.Last.And.Other.Name.Scene.Title.1080p.HEVC.x265.PRT"
        var tokens = titleTokens(releaseName).toMutableList()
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
        // Pack-naming words describe the container, not the scene;
        // as query terms they match every pack on the indexer.
        val withoutPackWords =
            tokens.filter { it.lowercase() !in PACK_WORDS }
        if (withoutPackWords.isNotEmpty()) {
            tokens = withoutPackWords.toMutableList()
        }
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
        val cleaned = queries
            .map { it.replace(Regex("\\s+"), " ").trim() }
            // A lone token is a usable query when it is distinctive
            // (a code like ABC-123, a long CJK segment); a lone short
            // Latin word is not.
            .filter {
                it.isNotEmpty() && seen.add(it) &&
                    (it.split(' ').size >= 2 || it.length >= 4 ||
                        it.any { c -> Relevance.isCjk(c) })
            }
        if (cleaned.isNotEmpty()) return cleaned
        // Never silently search for nothing: a non-empty title always
        // yields at least the raw title (length-capped) and, when it
        // has segments, its first segment.
        val raw = releaseName.replace(Regex("\\s+"), " ").trim()
        if (raw.isEmpty()) return emptyList()
        val fallback = mutableListOf(raw.take(120))
        val firstSegment = titleTokens(raw).firstOrNull()
        if (!firstSegment.isNullOrEmpty() && firstSegment != fallback.first()) {
            fallback.add(firstSegment.take(120))
        }
        return fallback
    }

    /**
     * Broader second-round variants for when every primary query
     * returned raw zero: first token alone when distinctive (a long
     * CJK segment, a studio), concatenated tail tokens (performer
     * names are often concatenated in release titles, which defeats
     * word-by-word indexer search), studio + concatenated tail, and
     * the concatenated rest. Deduped against [primary], capped at 3
     * to bound extra API calls.
     */
    fun broaderQueries(releaseName: String, primary: List<String>): List<String> {
        var tokens = titleTokens(releaseName)
        while (tokens.isNotEmpty() && TRAILING_JUNK.matches(tokens.last())) {
            tokens = tokens.dropLast(1)
        }
        tokens = tokens.filter { !FULL_DATE.matches(it) }
        val withoutPackWords =
            tokens.filter { it.lowercase() !in PACK_WORDS }
        if (withoutPackWords.isNotEmpty()) tokens = withoutPackWords
        // Drop a YY.MM.DD triple so it cannot pollute concatenations.
        val dateIdx = (0 until tokens.size - 2).firstOrNull { idx ->
            DATE_PART.matches(tokens[idx]) &&
                DATE_PART.matches(tokens[idx + 1]) &&
                DATE_PART.matches(tokens[idx + 2])
        }
        if (dateIdx != null) {
            tokens = tokens.filterIndexed { idx, _ -> idx !in dateIdx..dateIdx + 2 }
        }
        if (tokens.isEmpty()) return emptyList()
        val studio = tokens.first()
        val rest = tokens.drop(1).filter { !it.equals("and", ignoreCase = true) }
        val tail = rest.takeLast(3)
        val candidates = mutableListOf<String>()
        if (studio.length >= 4 || studio.any { Relevance.isCjk(it) }) {
            candidates.add(studio)
        }
        if (tail.size >= 2) candidates.add(tail.joinToString(""))
        if (tail.size >= 2) {
            candidates.add(studio + " " + tail.takeLast(2).joinToString(""))
        }
        if (rest.size >= 2) candidates.add(rest.joinToString("").take(80))
        if (tokens.size >= 3) candidates.add(tokens.take(3).joinToString(" "))
        val primarySet = primary.map { it.lowercase() }.toHashSet()
        val seen = HashSet<String>()
        return candidates
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter {
                it.length >= 3 && it.lowercase() !in primarySet &&
                    seen.add(it.lowercase())
            }
            .take(3)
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
        "([^\\s\"]+\\.(?:mkv|mp4|avi|m2ts|ts|wmv|mov|m4v|mpg|mpeg|webm|flv|divx|" +
            "rar|r\\d{2}|zip|7z|tar|gz|par2|nfo|sfv|srr|txt|jpg|jpeg|png|gif|srt|sub|idx|rev|\\d{3}))",
        RegexOption.IGNORE_CASE
    )
    private val VIDEO_EXT_RE = Regex(
        "\\.(mkv|mp4|avi|m2ts|ts|wmv|mov|m4v|mpg|mpeg|webm|flv|divx)$",
        RegexOption.IGNORE_CASE
    )
    private val ARCHIVE_EXT_RE = Regex(
        "\\.(rar|r\\d{2}|zip|7z|tar|gz|bz2|xz|\\d{3})$",
        RegexOption.IGNORE_CASE
    )
    private val OTHER_EXT_RE = Regex(
        "\\.(par2|nfo|sfv|srr|txt|jpg|jpeg|png|gif|srt|sub|idx|rev)$",
        RegexOption.IGNORE_CASE
    )
    private val SAMPLE_RE = Regex(
        "(^|[^a-z0-9])sample([^a-z0-9]|$)",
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

    /** Epoch seconds -> ISO 8601 for Stremio `released`. */
    private fun epochToIso(epochSeconds: Long): String {
        val out = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        out.timeZone = TimeZone.getTimeZone("UTC")
        return out.format(Date(epochSeconds * 1000))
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
