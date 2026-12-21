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
 *    indexer is searched, and each release comes back as its own
 *    movie item in one merged grid (poster = the source's preview
 *    screenshot via ImageProxy when available, generated art
 *    otherwise). Tapping a release requests its stream: the exact
 *    NZB, fileIdx resolved.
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

    const val VERSION = "1.5.0"

    /**
     * Search release id prefix. Must NOT start with another addon's
     * declared idPrefix: clients match addons by raw startsWith with
     * no separator boundary, so the old "ptsearch" prefix collided
     * with the "pt" prefix other addons declare and they were
     * queried for meta/streams on search items. Legacy ids are
     * still accepted on meta/stream for cached items.
     */
    const val SEARCH_ID_PREFIX = "nzbsearch"
    private const val LEGACY_SEARCH_ID_PREFIX = "ptsearch"

    private fun isSearchIdPrefix(prefix: String): Boolean =
        prefix == SEARCH_ID_PREFIX || prefix == LEGACY_SEARCH_ID_PREFIX

    // Indexers ask for a User-Agent that represents the application.
    private const val UA_APP = "pt-bridge-app/1.5.0"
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
    private const val CAPS_CACHE_MS = 24L * 60L * 60L * 1000L    // 24h category tree
    private const val BROWSE_CACHE_MS = 15L * 60L * 1000L        // 15m browse page
    private const val BROWSE_PACE_MS = 500L                      // <=2 browse req/s/indexer
    private const val RESOLUTION_CACHE_MS = 15L * 60L * 1000L    // 15m title resolution
    private const val RESOLUTION_DEADLINE_MS = 7000L             // cross-indexer search budget
    private const val MAX_SEARCH_STREAMS = 6                     // own + resolved cap

    // "indexerId|category|normalized query" -> (timestamp, items).
    // In-memory only; nzbUrls inside contain keys and never leave the phone.
    private val searchCache =
        ConcurrentHashMap<String, Pair<Long, CachedSearch>>()
    // nzbUrl -> (timestamp, classification). NZBs are immutable.
    private val nzbFileCache = ConcurrentHashMap<String, Pair<Long, NzbResolution>>()
    // nzbUrl -> (timestamp, census classification JSON). Debug only;
    // NZBs are immutable, so classifications cache like resolutions.
    private val censusCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    private const val CENSUS_MAX_ITEMS = 10
    private const val CENSUS_BUDGET_MS = 12_000L
    private const val CENSUS_PACE_MS = 300L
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
    // indexerId -> (timestamp, category tree from t=caps). Persisted
    // copy lives in Prefs; this is the in-memory front.
    private val capsCache =
        ConcurrentHashMap<String, Pair<Long, List<BrowseCategory>>>()
    // indexerIds with a caps refresh already in flight.
    private val capsRefreshing =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    // "sourceId|catId|offset" -> (timestamp, items). Browse pages;
    // nzbUrls inside contain keys and never leave the phone.
    private val browseCache =
        ConcurrentHashMap<String, Pair<Long, List<NzbItem>>>()
    // indexerId -> last browse fetch epoch ms, for request pacing.
    private val lastBrowseFetchMs = ConcurrentHashMap<String, Long>()
    // "normalized title|size" -> (timestamp, resolved (indexer, item)
    // pairs from grab-enabled indexers). NZB urls inside contain
    // keys and never leave the phone.
    private val resolutionCache =
        ConcurrentHashMap<String, Pair<Long, List<Pair<Indexer, NzbItem>>>>()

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
        val category: String,
        // Preview screenshot URL from the indexer, when it provides
        // one. May embed a key — only ever fetched server-side
        // through ImageProxy, never sent to the client or logged.
        val imageUrl: String = ""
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
        val rateLimited: Boolean,
        // newznab:attr name histogram from the response (names and
        // counts only, never values) for debug poster diagnostics.
        val attrNames: Map<String, Int> = emptyMap()
    )

    /** Cached search: items plus the attr-name histogram. */
    private data class CachedSearch(
        val items: List<NzbItem>,
        val attrNames: Map<String, Int>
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
        browseCache.clear()
        resolutionCache.clear()
        capsCache.clear()
        lastBrowseFetchMs.clear()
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

    /**
     * Host to build client-visible URLs (posters, logo) against:
     * the request's Host header when present, else the address the
     * client actually connected to (socket local address + server
     * port — LAN IP for another device, 127.0.0.1 same-device),
     * else loopback. Never empty, so poster URLs are never omitted.
     */
    internal fun effectiveHost(
        hostHeader: String?,
        localAddress: String?,
        port: Int
    ): String {
        val header = hostHeader?.trim().orEmpty()
        if (header.isNotEmpty()) return header
        val local = localAddress?.trim().orEmpty()
        if (local.isNotEmpty()) {
            return if (local.contains(':') && !local.startsWith("[")) {
                "[$local]:$port"
            } else {
                "$local:$port"
            }
        }
        return "127.0.0.1:$port"
    }

    /**
     * Search manifest, built from current settings: ONE catalog per
     * search-enabled source (catalog id "usenet-{sourceId}", named
     * after the source), so clients group results by source — one
     * row per indexer, opening a row shows that source's grid. The
     * old merged catalog id "usenet-search" is still answered by the
     * catalog handler for clients holding a stale manifest; with no
     * source configured yet it is also the only catalog declared, so
     * the addon stays installable before setup. Changing the source
     * switches changes this list — clients need a manifest refresh
     * (restart or remove/re-add) to see it.
     */
    fun searchManifestJson(prefs: Prefs, host: String, token: String): JSONObject {
        val sources = searchSources(prefs)
        val o = JSONObject()
        o.put("id", "local.ptsearch")
        o.put("version", VERSION)
        o.put("name", "Usenet Search (local)")
        o.put(
            "description",
            "Search your Usenet indexers (and Easynews) straight from the " +
                "search bar, or browse each indexer's categories in " +
                "Discover/Home. One search catalog per source plus a " +
                "browse catalog per indexer; every release is its own " +
                "item, with a preview screenshot when the source " +
                "provides one. Hosted on your spare phone — add " +
                "indexers in the PT Bridge app."
        )
        val logoSource = sources.firstOrNull()?.first ?: "nzbfinder"
        o.put("logo", "http://$host/$token/search/poster/$logoSource.png")
        o.put("resources", JSONArray(listOf("catalog", "meta", "stream")))
        o.put("types", JSONArray(listOf("movie")))
        o.put("idPrefixes", JSONArray(listOf(SEARCH_ID_PREFIX)))
        val catalogs = searchCatalogs(
            sources.ifEmpty { listOf("search" to "Usenet Indexers") }
        )
        // Browse catalogs: one per browse-enabled indexer, category
        // tree as genre options. No search extra, so Discover/Home
        // list them and the grid scrolls the indexer's latest
        // releases per category.
        for (indexer in prefs.browseIndexers()) {
            catalogs.put(
                browseCatalog(indexer, browseCategories(prefs, indexer))
            )
        }
        o.put("catalogs", catalogs)
        val hints = JSONObject()
        hints.put("configurable", false)
        o.put("behaviorHints", hints)
        return o
    }

    /** Search-enabled sources as (sourceId, display name), in order. */
    internal fun searchSources(prefs: Prefs): List<Pair<String, String>> {
        val sources = prefs.searchIndexers()
            .map { it.id to it.name }
            .toMutableList()
        if (prefs.easynewsSearchReady()) {
            sources.add(Easynews.SOURCE_ID to Easynews.SOURCE_NAME)
        }
        return sources
    }

    /**
     * Catalog objects for the search manifest, one per source.
     *
     * The "search" extra is deliberately NOT required: clients only
     * list a catalog in Discover/Home when it has no required
     * extras, and those surfaces render the poster grid the search
     * rows lack. A no-query catalog request serves the source's
     * last search results from cache (see handleSearchCatalog), so
     * the flow is: search, clear the query, open the catalog in
     * Discover (or its Home row's View All) for the grid. Search
     * still works because the extra is present. "skip" is declared
     * for grid pagination.
     */
    internal fun searchCatalogs(
        sources: List<Pair<String, String>>
    ): JSONArray {
        val catalogs = JSONArray()
        for ((sourceId, name) in sources) {
            val searchExtra = JSONObject()
            searchExtra.put("name", "search")
            val skipExtra = JSONObject()
            skipExtra.put("name", "skip")
            val catalog = JSONObject()
            catalog.put("type", "movie")
            catalog.put("id", "usenet-$sourceId")
            catalog.put("name", name)
            catalog.put("extra", JSONArray(listOf(searchExtra, skipExtra)))
            catalogs.put(catalog)
        }
        return catalogs
    }

    /**
     * Parse a catalog extras segment ("search=love&skip=50",
     * "genre=All&skip=0", any order/combination) into key -> value.
     * Values are URL-decoded; unknown keys are kept for the caller
     * to ignore.
     */
    internal fun parseCatalogExtras(segment: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in segment.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = try {
                java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            } catch (e: Exception) {
                pair.substring(0, eq)
            }
            val value = try {
                java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            } catch (e: Exception) {
                pair.substring(eq + 1)
            }
            out[key] = value
        }
        return out
    }

    // ------------------------------------------------------------------
    // Browse catalogs: each indexer's full category tree in
    // Discover/Home. The tree comes from the indexer's t=caps
    // (cached 24h, persisted; standard Newznab tree as fallback),
    // declared as genre options on a per-indexer catalog with NO
    // search extra, so Discover/Home list it and the poster grid
    // scrolls the category's latest releases (skip = offset).
    // Category labels are shown exactly as the indexer names them.
    // ------------------------------------------------------------------

    /** One caps category with its subcategories (one level deep). */
    data class BrowseCategory(
        val id: String,
        val name: String,
        val subcategories: List<BrowseCategory> = emptyList()
    )

    /** One genre option: display label -> Newznab category id. */
    data class BrowseOption(val label: String, val categoryId: String)

    private val CAPS_TAG_RE = Regex(
        "<(/?)(category|subcat)\\b([^>]*?)(/?)>",
        RegexOption.IGNORE_CASE
    )
    private val CAPS_ID_RE = Regex(
        "\\bid\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE
    )
    private val CAPS_NAME_RE = Regex(
        "\\bname\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE
    )

    /**
     * Parse the category tree from a t=caps response:
     * <category id="6000" name="XXX"><subcat id="6040" name="HD"/>
     * </category>. Attribute order varies by indexer; ids must be
     * numeric. Empty when the response carries no usable tree.
     */
    internal fun parseCapsCategories(xml: String): List<BrowseCategory> {
        val roots = mutableListOf<BrowseCategory>()
        var currentId: String? = null
        var currentName: String? = null
        var currentSubs = mutableListOf<BrowseCategory>()
        fun flush() {
            val id = currentId
            val name = currentName
            if (id != null && name != null &&
                roots.none { it.id == id }
            ) {
                roots.add(BrowseCategory(id, name, currentSubs.toList()))
            }
            currentId = null
            currentName = null
            currentSubs = mutableListOf()
        }
        for (m in CAPS_TAG_RE.findAll(xml)) {
            val closing = m.groupValues[1] == "/"
            val tag = m.groupValues[2].lowercase()
            val attrs = m.groupValues[3]
            val selfClosing = m.groupValues[4] == "/"
            if (tag == "category") {
                if (closing) {
                    flush()
                    continue
                }
                flush()
                val id = CAPS_ID_RE.find(attrs)?.groupValues?.get(1)?.trim()
                val name = CAPS_NAME_RE.find(attrs)?.groupValues?.get(1)
                    ?.let { unescapeXml(it).trim() }
                if (id.isNullOrEmpty() || name.isNullOrEmpty() ||
                    !id.all { it.isDigit() }
                ) {
                    continue
                }
                currentId = id
                currentName = name
                if (selfClosing) flush()
            } else if (!closing && currentId != null) {
                val id = CAPS_ID_RE.find(attrs)?.groupValues?.get(1)?.trim()
                val name = CAPS_NAME_RE.find(attrs)?.groupValues?.get(1)
                    ?.let { unescapeXml(it).trim() }
                if (!id.isNullOrEmpty() && !name.isNullOrEmpty() &&
                    id.all { it.isDigit() } &&
                    currentSubs.none { it.id == id }
                ) {
                    currentSubs.add(BrowseCategory(id, name))
                }
            }
        }
        flush()
        return roots
    }

    /**
     * Standard Newznab category tree, used until caps answers (or
     * when it never does). The XXX branch matches NZBFinder's caps.
     */
    internal fun fallbackCategories(): List<BrowseCategory> = listOf(
        BrowseCategory(
            "1000", "Console",
            listOf(
                BrowseCategory("1030", "Wii"),
                BrowseCategory("1040", "Xbox"),
                BrowseCategory("1050", "Xbox 360"),
                BrowseCategory("1080", "PS3"),
                BrowseCategory("1090", "PS4")
            )
        ),
        BrowseCategory(
            "2000", "Movies",
            listOf(
                BrowseCategory("2030", "SD"),
                BrowseCategory("2040", "HD"),
                BrowseCategory("2045", "UHD"),
                BrowseCategory("2060", "3D")
            )
        ),
        BrowseCategory(
            "3000", "Audio",
            listOf(
                BrowseCategory("3010", "MP3"),
                BrowseCategory("3040", "Lossless")
            )
        ),
        BrowseCategory(
            "4000", "PC",
            listOf(
                BrowseCategory("4020", "ISO"),
                BrowseCategory("4030", "Mac"),
                BrowseCategory("4040", "Mobile-Other"),
                BrowseCategory("4050", "Games")
            )
        ),
        BrowseCategory(
            "5000", "TV",
            listOf(
                BrowseCategory("5030", "SD"),
                BrowseCategory("5040", "HD"),
                BrowseCategory("5045", "UHD"),
                BrowseCategory("5060", "Sport"),
                BrowseCategory("5070", "Anime"),
                BrowseCategory("5080", "Documentary")
            )
        ),
        BrowseCategory(
            "6000", "XXX",
            listOf(
                BrowseCategory("6010", "DVD"),
                BrowseCategory("6030", "SD"),
                BrowseCategory("6040", "HD"),
                BrowseCategory("6045", "UHD"),
                BrowseCategory("6046", "VR"),
                BrowseCategory("6047", "OnlyFans"),
                BrowseCategory("6048", "JAV"),
                BrowseCategory("6050", "Pack"),
                BrowseCategory("6060", "Imageset"),
                BrowseCategory("6999", "Other")
            )
        ),
        BrowseCategory(
            "7000", "Books",
            listOf(
                BrowseCategory("7010", "Mags"),
                BrowseCategory("7020", "Ebook"),
                BrowseCategory("7030", "Comics"),
                BrowseCategory("7040", "Technical")
            )
        ),
        BrowseCategory("8000", "Other")
    )

    /**
     * Flatten a category tree into genre options: "XXX",
     * "XXX · HD", "Movies", ... The default category (6000 when
     * present, else the first root) is moved first, because
     * clients open Discover on the first genre option — that is
     * what makes the XXX section the landing view. Duplicate
     * labels get their category id appended so the label -> id
     * mapping stays unambiguous.
     */
    internal fun browseOptions(
        categories: List<BrowseCategory>
    ): List<BrowseOption> {
        val flat = mutableListOf<BrowseOption>()
        for (root in categories) {
            flat.add(BrowseOption(root.name, root.id))
            for (sub in root.subcategories) {
                flat.add(
                    BrowseOption("${root.name} · ${sub.name}", sub.id)
                )
            }
        }
        val seenLabels = HashSet<String>()
        val deduped = flat.map { option ->
            if (seenLabels.add(option.label)) {
                option
            } else {
                BrowseOption(
                    "${option.label} (${option.categoryId})",
                    option.categoryId
                )
            }
        }
        val defaultIndex = deduped.indexOfFirst { it.categoryId == "6000" }
        return if (defaultIndex > 0) {
            listOf(deduped[defaultIndex]) +
                deduped.filterIndexed { i, _ -> i != defaultIndex }
        } else {
            deduped
        }
    }

    /** The option a no-genre browse request lands on. */
    internal fun defaultBrowseOption(
        categories: List<BrowseCategory>
    ): BrowseOption? = browseOptions(categories).firstOrNull()

    /** Genre label -> category id; unknown/absent label = default. */
    internal fun browseCategoryId(
        categories: List<BrowseCategory>,
        genre: String?
    ): String? {
        val options = browseOptions(categories)
        val wanted = genre?.trim().orEmpty()
        if (wanted.isNotEmpty()) {
            options.firstOrNull { it.label == wanted }?.let {
                return it.categoryId
            }
        }
        return options.firstOrNull()?.categoryId
    }

    /** One browse catalog object for the search manifest. */
    internal fun browseCatalog(
        indexer: Indexer,
        categories: List<BrowseCategory>
    ): JSONObject {
        val genreExtra = JSONObject()
        genreExtra.put("name", "genre")
        genreExtra.put(
            "options",
            JSONArray(browseOptions(categories).map { it.label })
        )
        val skipExtra = JSONObject()
        skipExtra.put("name", "skip")
        val catalog = JSONObject()
        catalog.put("type", "movie")
        catalog.put("id", "browse-${indexer.id}")
        catalog.put("name", "${indexer.name} Browse")
        catalog.put("extra", JSONArray(listOf(genreExtra, skipExtra)))
        return catalog
    }

    /** Categories JSON for the persisted caps cache. */
    internal fun categoriesToJson(categories: List<BrowseCategory>): String {
        val arr = JSONArray()
        for (root in categories) {
            val o = JSONObject()
            o.put("id", root.id)
            o.put("name", root.name)
            val subs = JSONArray()
            for (sub in root.subcategories) {
                val s = JSONObject()
                s.put("id", sub.id)
                s.put("name", sub.name)
                subs.put(s)
            }
            o.put("subs", subs)
            arr.put(o)
        }
        return arr.toString()
    }

    /** Inverse of [categoriesToJson]; empty on any parse problem. */
    internal fun categoriesFromJson(json: String): List<BrowseCategory> {
        return try {
            val arr = JSONArray(json)
            val out = mutableListOf<BrowseCategory>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val name = o.optString("name").trim()
                if (id.isEmpty() || name.isEmpty()) continue
                val subs = mutableListOf<BrowseCategory>()
                val subArr = o.optJSONArray("subs")
                if (subArr != null) {
                    for (j in 0 until subArr.length()) {
                        val s = subArr.optJSONObject(j) ?: continue
                        val subId = s.optString("id").trim()
                        val subName = s.optString("name").trim()
                        if (subId.isNotEmpty() && subName.isNotEmpty()) {
                            subs.add(BrowseCategory(subId, subName))
                        }
                    }
                }
                out.add(BrowseCategory(id, name, subs))
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Total categories + subcategories in a tree (debug/UI counts). */
    internal fun categoryCount(categories: List<BrowseCategory>): Int =
        categories.size + categories.sumOf { it.subcategories.size }

    /**
     * The category tree to declare/serve for an indexer right now:
     * in-memory caps, else the persisted caps, else the standard
     * fallback tree. Never blocks on the network; a stale or
     * missing tree kicks off an async refresh so the next manifest
     * carries the indexer's real categories.
     */
    fun browseCategories(prefs: Prefs, indexer: Indexer): List<BrowseCategory> {
        val now = System.currentTimeMillis()
        capsCache[indexer.id]?.let { (at, categories) ->
            if (now - at >= CAPS_CACHE_MS) refreshCapsAsync(prefs)
            return categories
        }
        prefs.capsCache(indexer.id)?.let { (at, json) ->
            val categories = categoriesFromJson(json)
            if (categories.isNotEmpty()) {
                capsCache[indexer.id] = at to categories
                if (now - at >= CAPS_CACHE_MS) refreshCapsAsync(prefs)
                return categories
            }
        }
        refreshCapsAsync(prefs)
        return fallbackCategories()
    }

    /** Cached caps category count for debug/UI, or null if no caps yet. */
    fun cachedCapsCategoryCount(prefs: Prefs, sourceId: String): Int? {
        capsCache[sourceId]?.let { return categoryCount(it.second) }
        val persisted = prefs.capsCache(sourceId) ?: return null
        val categories = categoriesFromJson(persisted.second)
        return if (categories.isEmpty()) null else categoryCount(categories)
    }

    /** Store a freshly fetched caps tree (memory + persisted). */
    private fun storeCaps(prefs: Prefs, sourceId: String, categories: List<BrowseCategory>) {
        if (categories.isEmpty()) return
        val now = System.currentTimeMillis()
        capsCache[sourceId] = now to categories
        prefs.saveCapsCache(sourceId, now, categoriesToJson(categories))
    }

    /**
     * Refresh stale/missing category trees for browse-enabled
     * indexers in the background. Called on server start, settings
     * save, and whenever a manifest/browse request finds no fresh
     * tree. Never blocks the caller; caps URLs/keys never logged.
     */
    fun refreshCapsAsync(prefs: Prefs, force: Boolean = false) {
        val now = System.currentTimeMillis()
        for (indexer in prefs.browseIndexers()) {
            val cachedAt = capsCache[indexer.id]?.first
                ?: prefs.capsCache(indexer.id)?.first
            if (!force && cachedAt != null &&
                now - cachedAt < CAPS_CACHE_MS
            ) {
                continue
            }
            if (!capsRefreshing.add(indexer.id)) continue
            ioPool.submit(object : Callable<Unit> {
                override fun call() {
                    try {
                        fetchCaps(prefs, indexer)?.let {
                            storeCaps(prefs, indexer.id, it)
                        }
                    } finally {
                        capsRefreshing.remove(indexer.id)
                    }
                }
            })
        }
    }

    /**
     * Fetch one indexer's category tree. t=caps needs no key on
     * most indexers; when the keyless request fails or carries no
     * tree, retry once with the key. Null when neither works —
     * the fallback tree keeps browsing usable meanwhile.
     */
    private fun fetchCaps(prefs: Prefs, indexer: Indexer): List<BrowseCategory>? {
        val base = indexer.apiUrl.trim().trimEnd('/')
        val keyless = httpGet(
            "$base?t=caps", UA_APP, "application/xml, text/xml, */*",
            connectMs = 4000, readMs = 8000
        )
        if (keyless.error == null && keyless.status in 200..299) {
            val categories = parseCapsCategories(keyless.body)
            if (categories.isNotEmpty()) return categories
        }
        val key = indexer.apiKey.trim()
        if (key.isEmpty()) return null
        val keyed = httpGet(
            "$base?t=caps&apikey=" + enc(key),
            UA_APP, "application/xml, text/xml, */*",
            connectMs = 4000, readMs = 8000
        )
        if (keyed.error != null || keyed.status !in 200..299) return null
        return parseCapsCategories(keyed.body).ifEmpty { null }
    }

    /** Browse page URL: latest in category, no query term. */
    internal fun browseSearchUrl(
        apiUrl: String,
        categoryId: String,
        offset: Int,
        limit: Int,
        apiKey: String
    ): String = apiUrl.trim().trimEnd('/') +
        "?t=search&cat=" + enc(categoryId) +
        "&extended=1&limit=" + limit +
        "&offset=" + offset.coerceAtLeast(0) +
        "&apikey=" + enc(apiKey.trim())

    /** Browse page cache key (source, category, offset). */
    internal fun browseCacheKey(
        sourceId: String,
        categoryId: String,
        offset: Int
    ): String = "$sourceId|$categoryId|${offset.coerceAtLeast(0)}"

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
    // Usenet Search addon: search bar -> one catalog per source,
    // one movie item per release (preview screenshot via ImageProxy
    // when the source provides one, generated source art otherwise).
    // Tapping a release requests its stream: the exact NZB, fileIdx
    // resolved. The pre-1.4.1 merged catalog id "usenet-search" is
    // still answered (all sources merged) for stale-manifest clients.
    // ------------------------------------------------------------------

    private const val SEARCH_GRID_CAP = 100
    private const val SEARCH_SOURCE_CAP = 50

    // Release id -> catalog meta preview, so the meta endpoint can
    // answer without re-searching. Display fields only, no secrets
    // (poster URLs are bridge-local proxy/poster URLs).
    private val releaseMetaById = ConcurrentHashMap<String, JSONObject>()

    internal data class SearchCandidate(
        val sourceId: String,
        val sourceOrder: Int,
        val score: Int,
        val container: Boolean,
        val order: Int,
        val dedupeKey: String,
        val meta: JSONObject
    )

    /**
     * Merge per-source candidates into one grid: dedupe clearly
     * identical releases (same normalized title and byte size),
     * order by relevance score, then explicit-container titles,
     * then source and original order. Cap the total with per-source
     * fairness so one indexer cannot flood the grid, backfilling
     * from skipped items when other sources run short.
     */
    internal fun mergeSearchCandidates(
        candidates: List<SearchCandidate>,
        cap: Int = SEARCH_GRID_CAP
    ): List<SearchCandidate> {
        val sorted = candidates.sortedWith(
            compareByDescending<SearchCandidate> { it.score }
                .thenByDescending { it.container }
                .thenBy { it.sourceOrder }
                .thenBy { it.order }
        )
        val seen = HashSet<String>()
        val deduped = sorted.filter { seen.add(it.dedupeKey) }
        if (deduped.size <= cap) return deduped
        val sourceCount = deduped.map { it.sourceId }.distinct().size
        val perSourceCap = if (sourceCount <= 1) {
            cap
        } else {
            maxOf(20, (cap + sourceCount - 1) / sourceCount)
        }
        val taken = mutableListOf<SearchCandidate>()
        val skipped = mutableListOf<SearchCandidate>()
        val perSource = HashMap<String, Int>()
        for (candidate in deduped) {
            val count = perSource[candidate.sourceId] ?: 0
            if (taken.size < cap && count < perSourceCap) {
                taken.add(candidate)
                perSource[candidate.sourceId] = count + 1
            } else {
                skipped.add(candidate)
            }
        }
        for (candidate in skipped) {
            if (taken.size >= cap) break
            taken.add(candidate)
        }
        // Backfilled items rejoin in relevance order, not at the end.
        val takenSet = taken.toHashSet()
        return deduped.filter { it in takenSet }
    }

    /** Clearly-identical key: normalized title + exact byte size. */
    internal fun dedupeKey(
        sourceId: String,
        title: String,
        size: Long,
        order: Int
    ): String {
        val normalized = title.lowercase().filter { it.isLetterOrDigit() }
        return if (size > 0 && normalized.isNotEmpty()) {
            "$normalized|$size"
        } else {
            // Unknown size: never dedupe across sources on title alone.
            "$sourceId|$normalized|$order"
        }
    }

    private val CONTAINER_TITLE_RE = Regex(
        "(\\.(mp4|mkv|wmv|avi)\\b|\\b(mp4|mkv|wmv|avi)\\b)",
        RegexOption.IGNORE_CASE
    )

    /**
     * One release as a catalog/meta item. Poster is the proxied
     * preview screenshot (landscape) when the source provided one,
     * else the generated per-source art. Name/overview carry the
     * source, size and date so grid tiles stay readable.
     */
    /** Strong quality/format tokens: everything from the first one
     *  onward is release-tail noise (codec, source, group). */
    private val DISPLAY_TAIL_JUNK = setOf(
        "xxx", "1080p", "720p", "480p", "2160p", "4320p", "4k", "8k",
        "uhd", "hevc", "x265", "x264", "h264", "h265", "avc", "av1",
        "web-dl", "webdl", "webrip", "web-rip", "bluray", "blu-ray",
        "bdrip", "brrip", "dvdrip", "hdtv", "hdr", "hdr10", "dv",
        "dolby", "atmos", "dts", "aac", "ac3", "eac3", "ddp5", "dd5",
        "mp3", "flac"
    )

    /** Weak junk: dropped as a token, does not truncate the title. */
    private val DISPLAY_DROP_JUNK = setOf(
        "proper", "repack", "internal", "limited", "multi", "subs",
        "subbed", "dubbed", "hc", "amzn", "nf", "dsnp", "hmax",
        "atvp", "pmtp", "dl", "rip"
    )

    private val DISPLAY_EXT = Regex(
        "(?i)\\.(mkv|mp4|avi|wmv|m4v|mov|webm|mpg|mpeg|ts)$"
    )
    private val DISPLAY_YEAR = Regex("^(19|20)\\d{2}$")

    /**
     * Readable tile name from a release name: separators become
     * spaces, the quality/codec/group tail is cut, a trailing year
     * is parenthesized. Studio, date, performers and scene title
     * (the identifying front) survive in original case.
     * "Love.is.in.the.web.2002.mkv" -> "Love is in the web (2002)".
     */
    internal fun displayName(rawTitle: String): String {
        var text = rawTitle.trim()
        text = DISPLAY_EXT.replace(text, "")
        // Bracketed segments are tags, not title.
        text = text.replace(Regex("\\[[^\\]]*\\]"), " ")
        var tokens = text.split(Regex("[._\\s]+"))
            .map { it.trim(',', ';', ':', '|') }
            .filter { it.isNotEmpty() }
        // Trailing "-GROUP" suffix on the last token.
        if (tokens.isNotEmpty()) {
            val last = tokens.last()
            val dash = last.lastIndexOf('-')
            if (dash > 0) {
                val suffix = last.substring(dash + 1)
                val head = last.substring(0, dash)
                if (suffix.length in 2..12 &&
                    (head.lowercase() in DISPLAY_TAIL_JUNK ||
                        suffix == suffix.uppercase())
                ) {
                    tokens = tokens.dropLast(1) + head
                }
            }
        }
        val kept = mutableListOf<String>()
        var year: String? = null
        for (token in tokens) {
            val lower = token.lowercase()
            if (lower in DISPLAY_TAIL_JUNK && kept.size >= 2) break
            if (lower in DISPLAY_TAIL_JUNK ||
                lower in DISPLAY_DROP_JUNK
            ) {
                continue
            }
            if (DISPLAY_YEAR.matches(token) && kept.isNotEmpty()) {
                if (year == null) year = token
                continue
            }
            kept.add(token)
        }
        if (kept.isEmpty()) return rawTitle.trim()
        val name = kept.joinToString(" ")
        return if (year != null) "$name ($year)" else name
    }

    private fun releaseMeta(
        id: String,
        sourceId: String,
        sourceName: String,
        title: String,
        overviewParts: List<String>,
        imageId: String,
        host: String,
        token: String,
        releasedIso: String?
    ): JSONObject {
        val meta = JSONObject()
        meta.put("id", id)
        meta.put("type", "movie")
        // Tile titles truncate hard on mobile: front-load the
        // identifying text, strip the quality tail. The full
        // original release name stays in the description (and in
        // the stream title, built elsewhere from the raw name).
        meta.put("name", displayName(title))
        // Poster is never omitted: the server passes an effective
        // host (Host header, else the socket's local address), and
        // loopback is the last-resort fallback. A tile with no
        // poster field at all renders blank in clients.
        val effectiveHost = host.ifEmpty { "127.0.0.1" }
        if (imageId.isNotEmpty()) {
            val imageUrl = "http://$effectiveHost/$token/img/$imageId"
            meta.put("poster", imageUrl)
            meta.put("background", imageUrl)
            meta.put("posterShape", "landscape")
        } else {
            val posterUrl =
                "http://$effectiveHost/$token/search/poster/$sourceId.png"
            meta.put("poster", posterUrl)
            meta.put("background", posterUrl)
            // Landscape like screenshot tiles: wider mobile tiles
            // fit more title characters.
            meta.put("posterShape", "landscape")
        }
        val description = (listOf(sourceName) + overviewParts + title)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        meta.put("description", description)
        releasedIso?.take(4)?.toIntOrNull()?.let {
            meta.put("releaseInfo", it.toString())
        }
        val hints = JSONObject()
        hints.put("defaultVideoId", id)
        meta.put("behaviorHints", hints)
        if (releaseMetaById.size > 2000) releaseMetaById.clear()
        releaseMetaById[id] = meta
        return meta
    }

    /**
     * One source's search catalog ("usenet-{sourceId}"), or — for
     * the legacy merged catalog id "usenet-search" — every source
     * merged. An unknown/disabled source id answers empty.
     */
    // ------------------------------------------------------------------
    // Last-search cache: no-query catalog requests (Discover/Home
    // grid surfaces) serve each source's most recent search results
    // instead of fetching. Home refetches catalogs on load, so these
    // requests must never trigger indexer calls (rate limits).
    // Persisted in app-private storage so the grid survives an app
    // restart; poster URLs are host-rewritten on serve because the
    // LAN/loopback host may differ from search time.
    // ------------------------------------------------------------------

    /** sourceId -> (query, metas JSON array string). */
    private val lastSearchBySource =
        ConcurrentHashMap<String, Pair<String, String>>()

    private fun storeLastSearch(
        prefs: Prefs,
        sourceId: String,
        query: String,
        metas: JSONArray
    ) {
        if (metas.length() == 0) return
        val json = metas.toString()
        lastSearchBySource[sourceId] = query to json
        prefs.saveLastSearch(sourceId, query, json)
    }

    /** Cached metas for one source, host-rewritten; empty if none. */
    internal fun cachedSearchMetas(
        prefs: Prefs,
        sourceId: String,
        host: String
    ): List<JSONObject> {
        val entry = lastSearchBySource[sourceId]
            ?: prefs.lastSearch(sourceId)?.also {
                lastSearchBySource[sourceId] = it
            }
            ?: return emptyList()
        val arr = try {
            JSONArray(entry.second)
        } catch (e: Exception) {
            return emptyList()
        }
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val meta = arr.optJSONObject(i) ?: continue
            val copy = JSONObject(meta.toString())
            for (key in listOf("poster", "background")) {
                val url = copy.optString(key)
                if (url.startsWith("http://")) {
                    copy.put(key, rewriteUrlHost(url, host))
                }
            }
            out.add(copy)
        }
        return out
    }

    /** Replace the host[:port] of an http URL, keeping the path. */
    internal fun rewriteUrlHost(url: String, host: String): String {
        val pathStart = url.indexOf('/', "http://".length)
        return if (pathStart < 0) {
            "http://$host/"
        } else {
            "http://$host" + url.substring(pathStart)
        }
    }

    /** Page of metas starting at [skip], at most [cap] items. */
    internal fun sliceMetas(
        metas: List<JSONObject>,
        skip: Int,
        cap: Int
    ): JSONArray {
        val out = JSONArray()
        val from = skip.coerceAtLeast(0)
        for (i in from until minOf(metas.size, from + cap)) {
            out.put(metas[i])
        }
        return out
    }

    /**
     * One indexer release as a catalog/meta item — shared by the
     * search catalogs and the browse catalogs, so both produce the
     * same nzbsearch: id, display-name cleaning, landscape tile and
     * tap-to-stream shape. Self-contained payload (display info +
     * guid or enclosure URL) so meta/stream survive a restart. The
     * image travels as a proxy id only — the upstream URL, which
     * may embed a key, never reaches the client.
     */
    private fun indexerReleaseMeta(
        indexer: Indexer,
        item: NzbItem,
        host: String,
        token: String
    ): JSONObject {
        val imageId = if (item.imageUrl.isNotEmpty()) {
            ImageProxy.register(
                item.imageUrl, indexer.id, indexer.name,
                ImageProxy.AuthKind.INDEXER
            )
        } else {
            ""
        }
        val payload = JSONObject()
        if (item.guid.isNotEmpty()) {
            payload.put("g", item.guid)
        } else {
            payload.put("u", item.nzbUrl)
        }
        payload.put("t", item.title)
        payload.put("s", item.size)
        payload.put("d", item.pubDate)
        payload.put("c", item.category)
        payload.put("img", imageId)
        val id = "$SEARCH_ID_PREFIX:${indexer.id}:rel:" +
            b64url("j:" + payload.toString())
        val overviewParts = mutableListOf<String>()
        if (item.size > 0) overviewParts.add(fmtSize(item.size))
        if (item.category.isNotEmpty()) {
            overviewParts.add(item.category)
        }
        if (item.pubDate.isNotEmpty()) {
            overviewParts.add(item.pubDate)
        }
        return releaseMeta(
            id = id,
            sourceId = indexer.id,
            sourceName = indexer.name,
            title = item.title,
            overviewParts = overviewParts,
            imageId = imageId,
            host = host,
            token = token,
            releasedIso = pubDateToIso(item.pubDate)
        )
    }

    /**
     * One browse catalog page ("browse-{sourceId}"): the latest
     * releases in the genre-selected category, skip mapping to the
     * Newznab offset so the Discover/Home grid scrolls endlessly.
     * Pages cache 15 minutes; a 429 starts the shared indexer
     * cooldown; uncached fetches are paced per indexer. Unknown or
     * browse-disabled sources answer empty.
     */
    fun handleBrowseCatalog(
        prefs: Prefs,
        catalogId: String,
        genre: String?,
        skip: Int,
        host: String,
        token: String
    ): JSONObject {
        val sourceId = catalogId.removePrefix("browse-")
        val offset = skip.coerceAtLeast(0)
        val indexer = prefs.browseIndexers()
            .firstOrNull { it.id == sourceId }
        if (indexer == null) {
            LogBuffer.add(
                "browse catalog $sourceId cat=none skip=$offset -> 0 releases"
            )
            return JSONObject().put("metas", JSONArray())
        }
        val categories = browseCategories(prefs, indexer)
        val categoryId = browseCategoryId(categories, genre)
            ?: fallbackCategories().first().id
        val items = browseItems(indexer, categoryId, offset)
        val metas = JSONArray()
        for (item in items) {
            metas.put(indexerReleaseMeta(indexer, item, host, token))
        }
        LogBuffer.add(
            "browse catalog ${indexer.id} cat=$categoryId " +
                "skip=$offset -> ${metas.length()} releases"
        )
        return JSONObject().put("metas", metas)
    }

    /** One browse page of items, cached/paced/cooldown-aware. */
    private fun browseItems(
        indexer: Indexer,
        categoryId: String,
        offset: Int
    ): List<NzbItem> {
        val cacheKey = browseCacheKey(indexer.id, categoryId, offset)
        browseCache[cacheKey]?.let { (at, items) ->
            if (System.currentTimeMillis() - at < BROWSE_CACHE_MS) {
                return items
            }
        }
        val cooldownUntil = rateLimitedUntil[indexer.id] ?: 0L
        if (System.currentTimeMillis() < cooldownUntil) {
            recordStatus(
                indexer.id,
                outcomeStatus(indexer.id, 0, null, null, rateLimited = true),
                addon = "browse"
            )
            return emptyList()
        }
        paceBrowseFetch(indexer.id)
        val url = browseSearchUrl(
            indexer.apiUrl, categoryId, offset, SEARCH_LIMIT, indexer.apiKey
        )
        val res = httpGet(
            url, UA_APP, "application/xml, text/xml, */*",
            connectMs = 3000, readMs = 8000
        )
        if (res.error != null) {
            recordStatus(
                indexer.id, "error: fetch failed: ${res.error}",
                addon = "browse"
            )
            return emptyList()
        }
        if (res.status == 429) {
            rateLimitedUntil[indexer.id] =
                System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
            recordStatus(
                indexer.id,
                outcomeStatus(indexer.id, 0, null, null, rateLimited = true),
                addon = "browse"
            )
            return emptyList()
        }
        if (res.status !in 200..299) {
            recordStatus(
                indexer.id, "error: HTTP ${res.status}", addon = "browse"
            )
            return emptyList()
        }
        val error = parseNewznabError(res.body)
        val items = parseNewznabXml(res.body)
        if (error == null) {
            if (browseCache.size > 500) browseCache.clear()
            browseCache[cacheKey] = System.currentTimeMillis() to items
        }
        rememberItems(indexer, items)
        recordStatus(
            indexer.id,
            outcomeStatus(
                indexer.id, items.size, null, error, false,
                category = categoryId
            ),
            addon = "browse"
        )
        return items
    }

    /** Keep uncached browse fetches at most ~2/s per indexer. */
    private fun paceBrowseFetch(sourceId: String) {
        val now = System.currentTimeMillis()
        val last = lastBrowseFetchMs[sourceId] ?: 0L
        val waitMs = BROWSE_PACE_MS - (now - last)
        if (waitMs > 0) {
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        lastBrowseFetchMs[sourceId] = System.currentTimeMillis()
    }

    fun handleSearchCatalog(
        prefs: Prefs,
        catalogId: String,
        query: String,
        skip: Int,
        host: String,
        token: String
    ): JSONObject {
        val metas = JSONArray()
        val q = query.trim()
        val sourceFilter = catalogId.removePrefix("usenet-")
            .takeIf { it.isNotEmpty() && it != "search" }
        if (q.isEmpty()) {
            // Discover/Home grid surface: serve the last search
            // results from cache, never fetch. Empty before the
            // first search.
            val cap = if (sourceFilter == null) {
                SEARCH_GRID_CAP
            } else {
                SEARCH_SOURCE_CAP
            }
            val sourceIds = if (sourceFilter != null) {
                listOf(sourceFilter)
            } else {
                searchSources(prefs).map { it.first }
            }
            val cached = sourceIds.flatMap {
                cachedSearchMetas(prefs, it, host)
            }
            return JSONObject().put("metas", sliceMetas(cached, skip, cap))
        }
        val indexers = prefs.searchIndexers().filter {
            sourceFilter == null || it.id == sourceFilter
        }
        val easynewsReady = prefs.easynewsSearchReady() &&
            (sourceFilter == null || sourceFilter == Easynews.SOURCE_ID)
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

        val candidates = mutableListOf<SearchCandidate>()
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
            val queryTerms = filtered?.queryTerms ?: emptyList()
            kept.forEachIndexed { order, item ->
                candidates.add(
                    SearchCandidate(
                        sourceId = indexer.id,
                        sourceOrder = i,
                        score = Relevance.matchedCount(queryTerms, item.title),
                        container = CONTAINER_TITLE_RE
                            .containsMatchIn(item.title),
                        order = order,
                        dedupeKey = dedupeKey(
                            indexer.id, item.title, item.size, order
                        ),
                        meta = indexerReleaseMeta(indexer, item, host, token)
                    )
                )
            }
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
                    val queryTerms = filtered?.queryTerms ?: emptyList()
                    kept.forEachIndexed { order, item ->
                        val imageId = if (item.thumbnailVariants.isNotEmpty()) {
                            ImageProxy.register(
                                item.thumbnailVariants,
                                Easynews.SOURCE_ID,
                                Easynews.SOURCE_NAME,
                                ImageProxy.AuthKind.EASYNEWS
                            )
                        } else {
                            ""
                        }
                        // Self-contained payload (download URL +
                        // display info, no credentials) so playback
                        // survives an app restart.
                        val payload = JSONObject()
                        payload.put("u", item.downloadUrl)
                        payload.put("t", item.filename)
                        payload.put("s", item.sizeBytes)
                        payload.put("dur", item.durationText)
                        payload.put("res", item.fullres)
                        payload.put("ts", item.ts)
                        payload.put("img", imageId)
                        val id = "$SEARCH_ID_PREFIX:${Easynews.SOURCE_ID}:rel:" +
                            b64url("e:" + payload.toString())
                        val overviewParts = mutableListOf<String>()
                        if (item.sizeBytes > 0) {
                            overviewParts.add(fmtSize(item.sizeBytes))
                        } else if (item.sizeText.isNotEmpty()) {
                            overviewParts.add(item.sizeText)
                        }
                        if (item.durationText.isNotEmpty()) {
                            overviewParts.add(item.durationText)
                        }
                        if (item.fullres.isNotEmpty()) {
                            overviewParts.add(item.fullres)
                        }
                        candidates.add(
                            SearchCandidate(
                                sourceId = Easynews.SOURCE_ID,
                                sourceOrder = indexers.size,
                                score = Relevance.matchedCount(
                                    queryTerms, item.filename
                                ),
                                container = CONTAINER_TITLE_RE
                                    .containsMatchIn(item.filename),
                                order = order,
                                dedupeKey = dedupeKey(
                                    Easynews.SOURCE_ID,
                                    item.filename,
                                    item.sizeBytes,
                                    order
                                ),
                                meta = releaseMeta(
                                    id = id,
                                    sourceId = Easynews.SOURCE_ID,
                                    sourceName = Easynews.SOURCE_NAME,
                                    title = item.filename,
                                    overviewParts = overviewParts,
                                    imageId = imageId,
                                    host = host,
                                    token = token,
                                    releasedIso = if (item.ts > 0) {
                                        epochToIso(item.ts)
                                    } else {
                                        null
                                    }
                                )
                            )
                        )
                    }
                }
            }
        }

        val cap = if (sourceFilter == null) {
            SEARCH_GRID_CAP
        } else {
            SEARCH_SOURCE_CAP
        }
        val merged = mergeSearchCandidates(candidates, cap)
        // Remember each source's results so the no-query catalog
        // (Discover/Home grid) can serve them without fetching.
        for ((sourceId, group) in merged.groupBy { it.sourceId }) {
            val arr = JSONArray()
            for (candidate in group) arr.put(candidate.meta)
            storeLastSearch(prefs, sourceId, q, arr)
        }
        return JSONObject().put(
            "metas", sliceMetas(merged.map { it.meta }, skip, cap)
        )
    }

    /** "nzbsearch:{sourceId}:rel:{base64url(payload)}" (legacy
     *  "ptsearch:..." accepted) -> (sourceId, payload). */
    private fun parseReleaseId(id: String): Pair<String, String>? {
        val parts = id.split(':')
        if (parts.size != 4 || !isSearchIdPrefix(parts[0]) ||
            parts[2] != "rel"
        ) {
            return null
        }
        val payload = unb64url(parts[3]) ?: return null
        return parts[1] to payload
    }

    /**
     * Meta for one search release: the catalog preview plus a
     * single video whose id is the release id itself, with
     * defaultVideoId set — the tap-to-stream shape clients handle
     * best. Display fields come from the in-memory preview when
     * present, else from the self-contained id payload (restart).
     */
    /** Source id of a well-formed release id, else null (for logs). */
    internal fun searchReleaseSourceId(id: String): String? =
        parseReleaseId(id)?.first

    fun handleSearchMeta(
        prefs: Prefs,
        id: String,
        host: String,
        token: String
    ): JSONObject {
        val parsed = parseReleaseId(id)
        val sourceId = parsed?.first ?: ""
        val payload = parsed?.second ?: ""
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

        val cached = releaseMetaById[id]
        val meta = if (cached != null) {
            JSONObject(cached.toString())
        } else {
            // Rebuild from the payload: "j:{...}" (indexer) or
            // "e:{...}" (Easynews); legacy "g:"/"u:" carry no title.
            val data = if (payload.length > 2 &&
                (payload.startsWith("j:") || payload.startsWith("e:"))
            ) {
                try {
                    JSONObject(payload.substring(2))
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            val title = data?.optString("t")?.ifEmpty { null }
                ?: "Usenet release"
            val overviewParts = mutableListOf<String>()
            val size = data?.optLong("s", 0L) ?: 0L
            if (size > 0) overviewParts.add(fmtSize(size))
            data?.optString("c")?.takeIf { it.isNotEmpty() }
                ?.let { overviewParts.add(it) }
            data?.optString("d")?.takeIf { it.isNotEmpty() }
                ?.let { overviewParts.add(it) }
            data?.optString("dur")?.takeIf { it.isNotEmpty() }
                ?.let { overviewParts.add(it) }
            data?.optString("res")?.takeIf { it.isNotEmpty() }
                ?.let { overviewParts.add(it) }
            val ts = data?.optLong("ts", 0L) ?: 0L
            releaseMeta(
                id = id,
                sourceId = sourceId,
                sourceName = sourceName,
                title = title,
                overviewParts = overviewParts,
                imageId = data?.optString("img") ?: "",
                host = host,
                token = token,
                releasedIso = when {
                    ts > 0 -> epochToIso(ts)
                    else -> data?.optString("d")
                        ?.let { pubDateToIso(it) }
                }
            )
        }

        val video = JSONObject()
        video.put("id", id)
        video.put("title", meta.optString("name"))
        meta.optString("description").takeIf { it.isNotEmpty() }
            ?.let { video.put("overview", it) }
        val videos = JSONArray()
        videos.put(video)
        meta.put("videos", videos)
        return JSONObject().put("meta", meta)
    }

    /** Search stream answer plus, when empty, why (for the log). */
    data class SearchStreamResult(
        val body: JSONObject,
        val reason: String? = null,
        // How many streams came from OTHER grab-enabled indexers
        // (cross-indexer resolution), for the request log.
        val resolvedVia: Int = 0
    )

    /**
     * Shape check for a release id, before any source lookup:
     * "nzbsearch:{sourceId}:rel:{base64url(payload)}" (legacy
     * "ptsearch:..." accepted). The video id
     * in meta is the meta id itself, so a stream request for either
     * lands here unchanged. Returns the failure reason, or null.
     */
    internal fun searchStreamShapeError(videoId: String): String? {
        val parts = videoId.split(':')
        if (parts.size != 4 || !isSearchIdPrefix(parts[0]) ||
            parts[2] != "rel"
        ) {
            return "bad id shape"
        }
        if (unb64url(parts[3]) == null) return "bad payload encoding"
        return null
    }

    fun handleSearchStream(prefs: Prefs, videoId: String): SearchStreamResult {
        fun empty(reason: String) = SearchStreamResult(
            JSONObject().put("streams", JSONArray()), reason
        )
        searchStreamShapeError(videoId)?.let { return empty(it) }
        val parts = videoId.split(':')
        val payload = unb64url(parts[3]) ?: return empty("bad payload encoding")

        // Easynews: direct HTTPS download, auth in stream headers.
        if (parts[1] == Easynews.SOURCE_ID) {
            if (!payload.startsWith("e:")) return empty("payload mismatch")
            if (!prefs.easynewsSearchReady()) {
                return empty("Easynews not configured")
            }
            val data = try {
                JSONObject(payload.substring(2))
            } catch (e: Exception) {
                return empty("payload parse failed")
            }
            val downloadUrl = data.optString("u")
            if (!downloadUrl.startsWith("https://")) {
                return empty("no download URL in payload")
            }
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
            return SearchStreamResult(
                JSONObject().put("streams", JSONArray(listOf(stream)))
            )
        }

        val indexer = prefs.indexers().firstOrNull { it.id == parts[1] }
            ?: return empty("unknown source")

        val nzbUrl: String
        val refKey: String
        val fallbackTitle: String
        var releaseTitle = ""
        var releaseSize = 0L
        when {
            // Current payload: JSON with guid or enclosure URL plus
            // display fields (title survives an app restart).
            payload.startsWith("j:") -> {
                val data = try {
                    JSONObject(payload.substring(2))
                } catch (e: Exception) {
                    return empty("payload parse failed")
                }
                val guid = data.optString("g").trim()
                val url = data.optString("u").trim()
                releaseTitle = data.optString("t").trim()
                releaseSize = data.optLong("s", 0L)
                fallbackTitle = releaseTitle.ifEmpty { "Usenet release" }
                when {
                    guid.isNotEmpty() -> {
                        nzbUrl = indexer.apiUrl.trim().trimEnd('/') +
                            "?t=get&id=" + enc(guid) +
                            "&apikey=" + enc(indexer.apiKey.trim())
                        refKey = indexer.id + "|" + guid
                    }
                    url.startsWith("http") -> {
                        nzbUrl = url
                        refKey = indexer.id + "|" + url
                    }
                    else -> return empty("no guid or URL in payload")
                }
            }
            // Legacy payloads from the series/episode layout.
            // No title travels with them, so cross-indexer
            // resolution cannot run for these.
            payload.startsWith("g:") -> {
                val guid = payload.substring(2)
                if (guid.isEmpty()) return empty("no guid in payload")
                nzbUrl = indexer.apiUrl.trim().trimEnd('/') +
                    "?t=get&id=" + enc(guid) + "&apikey=" + enc(indexer.apiKey.trim())
                refKey = indexer.id + "|" + guid
                fallbackTitle = guid
            }
            payload.startsWith("u:") -> {
                nzbUrl = payload.substring(2)
                if (!nzbUrl.startsWith("http")) {
                    return empty("no URL in payload")
                }
                refKey = indexer.id + "|" + nzbUrl
                fallbackTitle = "Usenet release"
            }
            else -> return empty("payload mismatch")
        }

        // Stream candidates: (indexer, item-or-null, nzbUrl).
        // (a) The item's own indexer, only when grabs are allowed
        // there. (b) The same release resolved on other
        // grab-enabled indexers by exact title — this is what
        // makes a browse-only indexer (free tier, no grabs)
        // playable: browse there, grab via NZBFinder.
        data class Candidate(
            val source: Indexer,
            val item: NzbItem?,
            val url: String
        )
        val candidates = mutableListOf<Candidate>()
        val ownGrabbable = indexer.grabEnabled &&
            indexer.apiKey.trim().isNotEmpty()
        if (ownGrabbable) {
            candidates.add(Candidate(indexer, itemByRef[refKey], nzbUrl))
        }
        var resolvedVia = 0
        if (releaseTitle.isNotEmpty()) {
            val resolved = resolveViaOtherIndexers(
                prefs, indexer.id, releaseTitle, releaseSize
            )
            for ((other, otherItem) in resolved) {
                if (candidates.size >= MAX_SEARCH_STREAMS) break
                candidates.add(
                    Candidate(other, otherItem, otherItem.nzbUrl)
                )
                resolvedVia++
            }
        }
        if (candidates.isEmpty()) {
            return empty(
                if (!indexer.grabEnabled) {
                    "no grab-capable indexer has this release"
                } else {
                    "indexer key missing"
                }
            )
        }

        // Resolve/classify each candidate NZB in parallel. He
        // tapped this exact release: packed ones are returned
        // labelled rather than hidden. Same stream shape as the
        // Bridge addon (name/title/nzbUrl/fileIdx when resolved/
        // servers; never fileMustInclude), labelled by indexer.
        val servers = nntpServersList(prefs)
        val resolveFutures = candidates.map { candidate ->
            resolvePool.submit(object : Callable<NzbResolution> {
                override fun call(): NzbResolution =
                    resolveNzbFile(candidate.url)
            })
        }
        val streams = JSONArray()
        candidates.forEachIndexed { i, candidate ->
            val resolution = try {
                resolveFutures[i].get(35, TimeUnit.SECONDS)
            } catch (e: Exception) {
                NzbResolution(null, NzbKind.FETCH_FAILED)
            }
            streams.put(
                streamJson(
                    name = candidate.source.name,
                    item = candidate.item,
                    nzbUrl = candidate.url,
                    file = resolution.file,
                    servers = servers,
                    fallbackTitle = fallbackTitle,
                    packedLabel = resolution.packedLabel
                )
            )
        }
        return SearchStreamResult(
            JSONObject().put("streams", streams),
            resolvedVia = resolvedVia
        )
    }

    /** Normalized exact-title key: letters/digits only, lowercase. */
    internal fun exactTitleKey(title: String): String =
        title.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Rank one indexer's hits for cross-indexer resolution: keep
     * only relevance-floor survivors, prefer exact title match,
     * then closest size, then relevance score. At most [limit].
     */
    internal fun rankResolvedItems(
        releaseTitle: String,
        releaseSize: Long,
        items: List<NzbItem>,
        limit: Int = 2
    ): List<NzbItem> {
        val terms = Relevance.terms(releaseTitle)
        val required = Relevance.requiredMatches(terms.size)
        val exactKey = exactTitleKey(releaseTitle)
        return items
            .map { item ->
                Triple(
                    item,
                    Relevance.matchedCount(terms, item.title),
                    exactTitleKey(item.title) == exactKey &&
                        exactKey.isNotEmpty()
                )
            }
            .filter { it.third || it.second >= required }
            .sortedWith(
                compareByDescending<Triple<NzbItem, Int, Boolean>> { it.third }
                    .thenBy {
                        if (releaseSize > 0 && it.first.size > 0) {
                            kotlin.math.abs(it.first.size - releaseSize)
                        } else {
                            Long.MAX_VALUE
                        }
                    }
                    .thenByDescending { it.second }
                    .thenByDescending { it.first.size }
            )
            .take(limit)
            .map { it.first }
    }

    /**
     * Find the same release on other grab-enabled indexers:
     * title-cleaned query variants (most specific first, stop at
     * first hits), relevance floor, exact title/size preferred.
     * Parallel under one deadline; results cache 15 minutes per
     * title+size; searchIndexer cache/cooldowns apply throughout.
     */
    private fun resolveViaOtherIndexers(
        prefs: Prefs,
        ownSourceId: String,
        releaseTitle: String,
        releaseSize: Long
    ): List<Pair<Indexer, NzbItem>> {
        val others = prefs.grabIndexers().filter { it.id != ownSourceId }
        if (others.isEmpty()) return emptyList()
        val cacheKey = exactTitleKey(releaseTitle) + "|" + releaseSize
        resolutionCache[cacheKey]?.let { (at, resolved) ->
            if (System.currentTimeMillis() - at < RESOLUTION_CACHE_MS) {
                return resolved.filter { it.first.id != ownSourceId }
            }
        }
        val queries = cleanTitle(releaseTitle).take(2)
            .ifEmpty { listOf(releaseTitle) }
        val futures = others.map { other ->
            ioPool.submit(object : Callable<List<Pair<Indexer, NzbItem>>> {
                override fun call(): List<Pair<Indexer, NzbItem>> {
                    for (query in queries) {
                        val outcome = searchIndexer(
                            other, query,
                            category = "",
                            addon = "search",
                            updateStatus = false
                        )
                        if (outcome.rateLimited) break
                        val ranked = rankResolvedItems(
                            releaseTitle, releaseSize, outcome.items
                        )
                        if (ranked.isNotEmpty()) {
                            return ranked.map { other to it }
                        }
                    }
                    return emptyList()
                }
            })
        }
        val deadlineNs = System.nanoTime() +
            RESOLUTION_DEADLINE_MS * 1_000_000L
        val resolved = mutableListOf<Pair<Indexer, NzbItem>>()
        for (future in futures) {
            val remainingMs =
                (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) {
                future.cancel(true)
                continue
            }
            try {
                resolved.addAll(
                    future.get(remainingMs, TimeUnit.MILLISECONDS)
                )
            } catch (e: Exception) {
                future.cancel(true)
            }
        }
        // Exact matches first across indexers, then closest size.
        val exactKey = exactTitleKey(releaseTitle)
        val sorted = resolved.sortedWith(
            compareByDescending<Pair<Indexer, NzbItem>> {
                exactTitleKey(it.second.title) == exactKey
            }.thenBy {
                if (releaseSize > 0 && it.second.size > 0) {
                    kotlin.math.abs(it.second.size - releaseSize)
                } else {
                    Long.MAX_VALUE
                }
            }
        )
        if (resolutionCache.size > 500) resolutionCache.clear()
        resolutionCache[cacheKey] = System.currentTimeMillis() to sorted
        return sorted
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
        val cacheKey = indexer.id + "|" + category + "|ext1|" +
            normalizeQuery(query)
        val cached = searchCache[cacheKey]
        if (cached != null) {
            val ttl = if (cached.second.items.isEmpty()) {
                EMPTY_SEARCH_CACHE_MS
            } else {
                SEARCH_CACHE_MS
            }
            if (System.currentTimeMillis() - cached.first < ttl) {
                return SearchOutcome(
                    cached.second.items, 200, null, false,
                    cached.second.attrNames
                )
            }
        }
        val cooldownUntil = rateLimitedUntil[indexer.id] ?: 0L
        if (System.currentTimeMillis() < cooldownUntil) {
            recordOutcome(
                outcomeStatus(indexer.id, 0, null, null, rateLimited = true)
            )
            return SearchOutcome(emptyList(), 429, "rate limited (cooling down)", true)
        }
        // extended=1 asks for extended attributes (coverurl etc.)
        // at zero extra API hits; whether any indexer actually
        // returns preview attrs is what the debug histogram shows.
        val url = indexer.apiUrl.trim().trimEnd('/') +
            "?t=search&q=" + enc(query) +
            (if (category.isNotEmpty()) "&cat=" + enc(category) else "") +
            "&extended=1" +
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
        val attrNames = attrNameHistogram(res.body)
        if (error == null) {
            searchCache[cacheKey] = System.currentTimeMillis() to
                CachedSearch(items, attrNames)
        }
        rememberItems(indexer, items)
        recordOutcome(
            outcomeStatus(
                indexer.id, items.size, null, error, false,
                category = category
            )
        )
        return SearchOutcome(items, res.status, error, false, attrNames)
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
        var censusIndexer: Indexer? =
            configured.firstOrNull { it.id == "nzbfinder" }
        var censusRelevant: List<NzbItem> = emptyList()
        var censusRateLimited = false
        for (indexer in configured) {
            val info = JSONObject()
            info.put("enabled", indexer.searchEnabled || indexer.bridgeEnabled)
            info.put("hasKey", indexer.apiKey.trim().isNotEmpty())
            info.put("searchEnabled", indexer.searchEnabled)
            info.put("searchCategory", indexer.searchCategory.trim())
            info.put("bridgeEnabled", indexer.bridgeEnabled)
            info.put("bridgeCategory", indexer.bridgeCategory.trim())
            info.put("browseEnabled", indexer.browseEnabled)
            info.put("grabEnabled", indexer.grabEnabled)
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
            // The debug caps fetch doubles as a browse-tree refresh.
            if (caps.error == null && caps.status in 200..299) {
                storeCaps(prefs, indexer.id, parseCapsCategories(caps.body))
            }
            info.put(
                "capsCategoryCount",
                cachedCapsCategoryCount(prefs, indexer.id) ?: JSONObject.NULL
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
                if (indexer.id == "nzbfinder") {
                    censusIndexer = indexer
                    censusRelevant = filtered.kept
                    censusRateLimited = outcome.rateLimited
                }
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
                // How many results carried a preview screenshot
                // (counts only — image URLs never appear in debug).
                info.put(
                    "imageCount",
                    outcome.items.count { it.imageUrl.isNotEmpty() }
                )
                info.put(
                    "relevantImageCount",
                    filtered.kept.count { it.imageUrl.isNotEmpty() }
                )
                // extended=1 probe: which attr names actually
                // arrive (names + counts only, never values).
                info.put("extended", true)
                val attrJson = JSONObject()
                for ((name, count) in outcome.attrNames.entries
                    .sortedByDescending { it.value }) {
                    attrJson.put(name, count)
                }
                info.put("attrNames", attrJson)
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
        out.put(
            "census",
            nzbCensus(censusIndexer, censusRelevant, censusRateLimited)
        )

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
            easy.put(
                "imageCount",
                outcome.items.count { it.thumbnailUrl.isNotEmpty() }
            )
            easy.put(
                "relevantImageCount",
                filtered.kept.count { it.thumbnailUrl.isNotEmpty() }
            )
            easy.put("hasThumbUrl", outcome.hasThumbUrl)
            easy.put(
                "thumbUrlShape",
                outcome.thumbUrlShape ?: JSONObject.NULL
            )
            easy.put("firstHashLength", outcome.firstHashLength)
            easy.put("firstSlugLength", outcome.firstSlugLength)
            easy.put("firstIdLength", outcome.firstIdLength)
            val attempts = ImageProxy.lastAttempts
            easy.put(
                "imgVariantAttempts",
                if (attempts != null &&
                    attempts.sourceId == Easynews.SOURCE_ID
                ) {
                    JSONArray(attempts.attempts)
                } else {
                    JSONArray()
                }
            )
            // Screenshot proxy outcomes (reason only, never URLs).
            easy.put("lastImgError", ImageProxy.lastFailure ?: JSONObject.NULL)
            easy.put("imgOk", ImageProxy.imgOk())
            easy.put("imgFail", ImageProxy.imgFail())
            easy.put(
                "imgVariant",
                ImageProxy.lastVariantNote ?: JSONObject.NULL
            )
            easy.put("itemKeys", JSONArray(outcome.itemKeys))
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
        val totalBytes = files.sumOf { it.bytes }
        var best: NzbFile? = null
        var sawArchive = false
        files.forEachIndexed { i, f ->
            val name = f.name
            if (ARCHIVE_EXT_RE.containsMatchIn(name)) sawArchive = true
            if (VIDEO_EXT_RE.containsMatchIn(name) &&
                !SAMPLE_RE.containsMatchIn(name) &&
                !SAMPLE_RE.containsMatchIn(f.subject) &&
                (best == null || f.bytes > best!!.size)
            ) {
                best = NzbFile(i, name, f.bytes)
            }
        }
        if (best == null && totalBytes > 0) {
            // Obfuscated filename: no video extension anywhere, but
            // one non-archive, non-sidecar file is essentially the
            // whole release. That file is the video.
            files.forEachIndexed { i, f ->
                val name = f.name
                if (!ARCHIVE_EXT_RE.containsMatchIn(name) &&
                    !OTHER_EXT_RE.containsMatchIn(name) &&
                    !SAMPLE_RE.containsMatchIn(name) &&
                    !SAMPLE_RE.containsMatchIn(f.subject) &&
                    f.bytes * 5 >= totalBytes * 4 &&
                    (best == null || f.bytes > best!!.size)
                ) {
                    best = NzbFile(i, name, f.bytes)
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

    /** One file entry in an NZB: subject, derived name, segment totals. */
    internal data class NzbEntry(
        val subject: String,
        val name: String,
        val bytes: Long,
        val segments: Int
    )

    /** Files in the NZB, in document order. */
    internal fun parseNzbFiles(xml: String): List<NzbEntry> {
        val files = mutableListOf<NzbEntry>()
        for (m in FILE_RE.findAll(xml)) {
            val subject = unescapeXml(m.groupValues[1])
            val body = m.groupValues[2]
            var bytes = 0L
            var segments = 0
            for (s in SEG_RE.findAll(body)) {
                bytes += s.groupValues[1].toLongOrNull() ?: 0L
                segments++
            }
            val quoted = QUOTED_RE.find(subject)?.groupValues?.get(1)
            val extTok = EXT_TOKEN_RE.find(subject)?.groupValues?.get(1)
            val dotted = subject.split(Regex("\\s+"))
                .firstOrNull { it.contains('.') && !it.startsWith("[") }
            val name = (quoted ?: extTok ?: dotted
                ?: subject.split(Regex("\\s+")).firstOrNull() ?: subject)
                .trim()
            files.add(NzbEntry(subject, name, bytes, segments))
        }
        return files
    }

    private val LOOSE_IMAGE_EXT_RE = Regex(
        "\\.(jpg|jpeg|png)$", RegexOption.IGNORE_CASE
    )
    private val OTHER_IMAGE_EXT_RE = Regex(
        "\\.(gif|webp|bmp)$", RegexOption.IGNORE_CASE
    )
    private val IMAGE_HINT_RE = Regex(
        "(screenshot|preview|cover|sample|thumb|poster|\\.(jpg|jpeg|png)\\b)",
        RegexOption.IGNORE_CASE
    )

    /**
     * Classify one NZB's file list for the debug census: loose
     * image files (count/bytes/segments), other images, archives
     * (and archives whose names hint they hold images — contents
     * are not visible from filenames), video presence. Counts and
     * sizes only; no filenames leave the phone.
     */
    internal fun classifyNzbCensus(xml: String): JSONObject {
        val files = parseNzbFiles(xml)
        val o = JSONObject()
        o.put("fileCount", files.size)
        val loose = files.filter { LOOSE_IMAGE_EXT_RE.containsMatchIn(it.name) }
        o.put("looseImageCount", loose.size)
        o.put("looseImageBytes", loose.sumOf { it.bytes })
        o.put("looseImageSegments", loose.sumOf { it.segments })
        o.put(
            "otherImageCount",
            files.count { OTHER_IMAGE_EXT_RE.containsMatchIn(it.name) }
        )
        val archives = files.filter { ARCHIVE_EXT_RE.containsMatchIn(it.name) }
        o.put("archiveCount", archives.size)
        o.put(
            "imageNamedArchiveCount",
            archives.count {
                IMAGE_HINT_RE.containsMatchIn(it.name) ||
                    IMAGE_HINT_RE.containsMatchIn(it.subject)
            }
        )
        val videos = files.filter { VIDEO_EXT_RE.containsMatchIn(it.name) }
        o.put("videoCount", videos.size)
        o.put("videoPresent", videos.isNotEmpty())
        o.put("par2Count", files.count {
            it.name.endsWith(".par2", ignoreCase = true)
        })
        return o
    }

    /**
     * Debug census: fetch the NZB file lists of the top relevant
     * NZBFinder results (file lists only, no article downloads) and
     * classify loose-image presence, to decide whether extracting
     * screenshots from NZBs is worth building. Bounded: at most
     * [CENSUS_MAX_ITEMS] fetches, paced, inside a total budget,
     * cached 24h per NZB, skipped entirely on rate-limit cooldown.
     * Per-item rows carry the title index only — no titles, no URLs.
     */
    private fun nzbCensus(
        indexer: Indexer?,
        relevant: List<NzbItem>,
        rateLimited: Boolean
    ): JSONObject {
        val out = JSONObject()
        out.put("source", "NZBFinder")
        out.put("maxItems", CENSUS_MAX_ITEMS)
        fun skipped(reason: String): JSONObject {
            out.put("skippedReason", reason)
            out.put("attempted", 0)
            out.put("fetched", 0)
            out.put("items", JSONArray())
            return out
        }
        if (indexer == null) return skipped("NZBFinder not configured")
        if (indexer.apiKey.trim().isEmpty()) {
            return skipped("NZBFinder key missing")
        }
        val cooldownUntil = rateLimitedUntil[indexer.id] ?: 0L
        if (rateLimited || System.currentTimeMillis() < cooldownUntil) {
            return skipped("rate limited (cooling down)")
        }
        if (relevant.isEmpty()) {
            return skipped("no relevant NZBFinder results")
        }
        val startedNs = System.nanoTime()
        val rows = JSONArray()
        var attempted = 0
        var fetched = 0
        var cachedCount = 0
        var withLoose = 0
        var looseFiles = 0
        var looseBytes = 0L
        var withVideo = 0
        var withArchive = 0
        var imageNamedArchives = 0
        var stoppedReason: String? = null
        val targets = relevant.take(CENSUS_MAX_ITEMS)
        for ((index, item) in targets.withIndex()) {
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            if (elapsedMs >= CENSUS_BUDGET_MS) {
                stoppedReason = "census time budget reached"
                break
            }
            val row = JSONObject()
            row.put("index", index)
            val cached = censusCache[item.nzbUrl]
            if (cached != null &&
                System.currentTimeMillis() - cached.first < NZB_FILE_CACHE_MS
            ) {
                val copy = JSONObject(cached.second.toString())
                val keys = copy.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    row.put(k, copy.opt(k))
                }
                row.put("cached", true)
                cachedCount++
                fetched++
            } else {
                if (attempted > 0) {
                    try {
                        Thread.sleep(CENSUS_PACE_MS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        stoppedReason = "interrupted"
                        break
                    }
                }
                attempted++
                val remainingMs = (CENSUS_BUDGET_MS -
                    (System.nanoTime() - startedNs) / 1_000_000L)
                    .coerceIn(1_000L, 5_000L).toInt()
                val res = httpGet(
                    item.nzbUrl, UA_APP,
                    "application/xml, text/xml, */*",
                    connectMs = minOf(2000, remainingMs / 2),
                    readMs = remainingMs
                )
                row.put("fetchStatus", res.status)
                if (res.error != null) {
                    // Generic only: exception text can embed hosts.
                    row.put("fetchError", "fetch failed")
                } else if (res.status == 429) {
                    row.put("fetchError", "rate limited (HTTP 429)")
                    rows.put(row)
                    stoppedReason = "rate limited (HTTP 429)"
                    break
                } else if (res.status in 200..299) {
                    val classified = classifyNzbCensus(res.body)
                    if (classified.optInt("fileCount") == 0) {
                        row.put("fetchError", "not an NZB file list")
                    } else {
                        val keys = classified.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            row.put(k, classified.opt(k))
                        }
                        censusCache[item.nzbUrl] =
                            System.currentTimeMillis() to
                                JSONObject(classified.toString())
                        fetched++
                    }
                } else {
                    row.put("fetchError", "HTTP ${res.status}")
                }
            }
            if (row.optInt("looseImageCount") > 0) withLoose++
            looseFiles += row.optInt("looseImageCount")
            looseBytes += row.optLong("looseImageBytes")
            if (row.optBoolean("videoPresent")) withVideo++
            if (row.optInt("archiveCount") > 0) withArchive++
            imageNamedArchives += row.optInt("imageNamedArchiveCount")
            rows.put(row)
        }
        out.put("skippedReason", JSONObject.NULL)
        out.put("stoppedReason", stoppedReason ?: JSONObject.NULL)
        out.put("attempted", attempted)
        out.put("fetched", fetched)
        out.put("cachedCount", cachedCount)
        out.put("withLooseImage", withLoose)
        out.put("looseImageFiles", looseFiles)
        out.put("looseImageBytes", looseBytes)
        out.put("withVideo", withVideo)
        out.put("withArchive", withArchive)
        out.put("imageNamedArchives", imageNamedArchives)
        out.put(
            "elapsedMs",
            (System.nanoTime() - startedNs) / 1_000_000L
        )
        out.put("items", rows)
        return out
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
    private val ENCLOSURE_TAG_RE = Regex("<enclosure\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ATTR_NAME_RE = Regex("\\bname=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val ATTR_VALUE_RE = Regex("\\bvalue=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val ATTR_URL_RE = Regex("\\burl=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val ATTR_TYPE_RE = Regex("\\btype=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val NEWZNAB_ATTR_TAG_RE =
        Regex("<newznab:attr\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val MEDIA_THUMB_RE = Regex(
        "<media:thumbnail\\b[^>]*\\burl=\"([^\"]+)\"",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_CONTENT_TAG_RE =
        Regex("<media:content\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val IMG_SRC_RE = Regex(
        "<img\\b[^>]*\\bsrc=\"([^\"]+)\"",
        RegexOption.IGNORE_CASE
    )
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

    // Preview-image attr names, most screenshot-like first. Indexers
    // vary: some attach cover/preview URLs, many attach nothing.
    private val IMAGE_ATTR_PRIORITY = listOf(
        "preview", "thumbnail", "thumb", "screenshot", "sampleimage",
        "coverurl", "backdropcoverurl", "image", "poster", "cover"
    )

    /**
     * Preview screenshot URL from one Newznab item body, or "".
     * Generic by design: newznab:attr image-ish names (either
     * attribute order), media:thumbnail / media:content image
     * elements, image enclosures, and an <img> embedded in the
     * description as a last resort. Values must be http(s) URLs.
     * The URL may embed a key — callers must only fetch it
     * server-side through ImageProxy.
     */
    internal fun extractImageUrl(itemBody: String): String {
        fun usable(raw: String?): String {
            val value = raw?.let { unescapeXml(it).trim() } ?: return ""
            return if (value.startsWith("http://") ||
                value.startsWith("https://")
            ) {
                value
            } else {
                ""
            }
        }
        // newznab:attr image fields, screenshot-like names first.
        val attrs = HashMap<String, String>()
        for (tag in NEWZNAB_ATTR_TAG_RE.findAll(itemBody)) {
            val name = ATTR_NAME_RE.find(tag.value)
                ?.groupValues?.get(1)?.trim()?.lowercase() ?: continue
            val value = ATTR_VALUE_RE.find(tag.value)
                ?.groupValues?.get(1) ?: continue
            if (name !in attrs) attrs[name] = value
        }
        for (name in IMAGE_ATTR_PRIORITY) {
            usable(attrs[name]).takeIf { it.isNotEmpty() }?.let { return it }
        }
        for ((name, value) in attrs) {
            if (IMAGE_ATTR_PRIORITY.any { name.contains(it) }) {
                usable(value).takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        usable(MEDIA_THUMB_RE.find(itemBody)?.groupValues?.get(1))
            .takeIf { it.isNotEmpty() }?.let { return it }
        for (tag in MEDIA_CONTENT_TAG_RE.findAll(itemBody)) {
            val type = ATTR_TYPE_RE.find(tag.value)
                ?.groupValues?.get(1)?.lowercase() ?: ""
            val medium = Regex("\\bmedium=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
                .find(tag.value)?.groupValues?.get(1)?.lowercase() ?: ""
            if (type.startsWith("image/") || medium == "image") {
                usable(ATTR_URL_RE.find(tag.value)?.groupValues?.get(1))
                    .takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        for (tag in ENCLOSURE_TAG_RE.findAll(itemBody)) {
            val type = ATTR_TYPE_RE.find(tag.value)
                ?.groupValues?.get(1)?.lowercase() ?: ""
            if (type.startsWith("image/")) {
                usable(ATTR_URL_RE.find(tag.value)?.groupValues?.get(1))
                    .takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        // Description-embedded <img>, often XML-escaped in the feed.
        return usable(
            IMG_SRC_RE.find(unescapeXml(itemBody))?.groupValues?.get(1)
        )
    }

    /**
     * The NZB enclosure URL from one item body. Items can carry an
     * extra image enclosure; prefer an enclosure that looks like an
     * NZB (type or .nzb/get URL), else the first non-image one.
     */
    internal fun enclosureUrl(itemBody: String): String? {
        var firstNonImage: String? = null
        for (tag in ENCLOSURE_TAG_RE.findAll(itemBody)) {
            val url = ATTR_URL_RE.find(tag.value)
                ?.groupValues?.get(1)?.let { unescapeXml(it).trim() }
                ?: continue
            val type = ATTR_TYPE_RE.find(tag.value)
                ?.groupValues?.get(1)?.lowercase() ?: ""
            if (type.contains("nzb") || url.contains(".nzb", true) ||
                url.contains("t=get", true)
            ) {
                return url
            }
            if (!type.startsWith("image/") && firstNonImage == null) {
                firstNonImage = url
            }
        }
        return firstNonImage
            ?: ENCLOSURE_RE.find(itemBody)?.groupValues?.get(1)
                ?.let { unescapeXml(it).trim() }
    }

    /**
     * Histogram of newznab:attr names across a search response
     * (names and counts only, never values), for debug poster
     * diagnostics: does extended=1 ever yield coverurl/preview?
     * Names are sanitized to a structural charset; anything else
     * buckets as "<other>" so a hostile/buggy feed cannot smuggle
     * arbitrary strings into debug output.
     */
    internal fun attrNameHistogram(xml: String): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (tag in NEWZNAB_ATTR_TAG_RE.findAll(xml)) {
            val raw = ATTR_NAME_RE.find(tag.value)
                ?.groupValues?.get(1)?.trim()?.lowercase() ?: continue
            val name = if (raw.matches(Regex("[a-z0-9_-]{1,40}"))) {
                raw
            } else {
                "<other>"
            }
            if (name !in counts && counts.size >= 100) continue
            counts[name] = (counts[name] ?: 0) + 1
        }
        return counts
    }

    internal fun parseNewznabXml(xml: String): List<NzbItem> {
        val items = mutableListOf<NzbItem>()
        for (m in ITEM_RE.findAll(xml)) {
            val body = m.groupValues[1]
            val title = TITLE_RE.find(body)?.groupValues?.get(1)
            val enclosure = enclosureUrl(body)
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
                    nzbUrl = enclosure,
                    size = size,
                    pubDate = pubDate,
                    category = category,
                    imageUrl = extractImageUrl(body)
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
