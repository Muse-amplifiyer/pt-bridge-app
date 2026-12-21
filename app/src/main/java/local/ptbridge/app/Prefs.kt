package local.ptbridge.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * One Newznab indexer the addon can search. The API key is entered by the
 * user in the app and stored only in app-private storage.
 */
data class Indexer(
    val id: String,
    var name: String,
    var apiUrl: String,
    var apiKey: String,
    // Legacy single-addon fields, retained for migration/downgrade.
    // The per-addon fields below are authoritative from v1.2.1.
    var category: String = "6000",
    var enabled: Boolean = false,
    var searchEnabled: Boolean = enabled,
    var searchCategory: String = "",
    var bridgeEnabled: Boolean = enabled,
    var bridgeCategory: String = "6000",
    // Browse catalog (category tree in Discover/Home). Default ON
    // for every indexer; the catalog is only declared once the
    // indexer has a key, and the user can switch it off per indexer.
    var browseEnabled: Boolean = true,
    // Whether NZBs may be grabbed from this indexer. Browse/search
    // work regardless; a browse-only indexer (free tier with no
    // grabs) has this off and its releases resolve via other
    // grab-enabled indexers at stream time.
    var grabEnabled: Boolean = true
) {
    /** Built-in presets are always shown; they can be disabled, not deleted. */
    val isPreset: Boolean get() = id in PRESET_IDS

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("name", name)
        o.put("apiUrl", apiUrl)
        o.put("apiKey", apiKey)
        // Keep legacy fields mirroring a usable configuration so a
        // downgrade does not lose the indexer entirely.
        o.put("category", bridgeCategory)
        o.put("enabled", searchEnabled || bridgeEnabled)
        o.put("searchEnabled", searchEnabled)
        o.put("searchCategory", searchCategory)
        o.put("bridgeEnabled", bridgeEnabled)
        o.put("bridgeCategory", bridgeCategory)
        o.put("browseEnabled", browseEnabled)
        o.put("grabEnabled", grabEnabled)
        return o
    }

    companion object {
        val PRESET_IDS = setOf("nzbfinder", "crawler", "althub", "drunkenslug")

        fun fromJson(o: JSONObject): Indexer? {
            val id = o.optString("id").trim()
            if (id.isEmpty()) return null
            val legacyEnabled = o.optBoolean("enabled", false)
            return Indexer(
                id = id,
                name = o.optString("name", id),
                apiUrl = o.optString("apiUrl"),
                apiKey = o.optString("apiKey"),
                category = o.optString("category", "6000"),
                enabled = legacyEnabled,
                // Migration defaults requested for v1.2.1: Search sees
                // all categories, PT Bridge uses category 6000. Each addon
                // starts with the old single enabled state.
                searchEnabled = if (o.has("searchEnabled")) {
                    o.optBoolean("searchEnabled", legacyEnabled)
                } else legacyEnabled,
                searchCategory = if (o.has("searchCategory")) {
                    o.optString("searchCategory", "")
                } else "",
                bridgeEnabled = if (o.has("bridgeEnabled")) {
                    o.optBoolean("bridgeEnabled", legacyEnabled)
                } else legacyEnabled,
                bridgeCategory = if (o.has("bridgeCategory")) {
                    o.optString("bridgeCategory", "6000")
                } else "6000",
                // Absent in pre-1.5.0 settings: browse defaults on.
                browseEnabled = o.optBoolean("browseEnabled", true),
                // Absent in older settings: grabs default on,
                // except the browse-only DrunkenSlug preset.
                grabEnabled = if (o.has("grabEnabled")) {
                    o.optBoolean("grabEnabled", true)
                } else {
                    id != "drunkenslug"
                }
            )
        }

        /** Built-in presets; the user just adds a key and enables. */
        fun presets(): List<Indexer> = listOf(
            Indexer("nzbfinder", "NZBFinder", "https://nzbfinder.ws/api", ""),
            Indexer("crawler", "Usenet-Crawler", "https://www.usenet-crawler.com/api", ""),
            // Search defaults to all categories and PT Bridge to
            // 6000 for every preset. Althub has no 6000 category, so
            // its bridge searches will explain that in the status line
            // if enabled; it is not silently special-cased.
            Indexer("althub", "Althub", "https://api.althub.co.za/api", ""),
            // Browse-only by default: the free tier browses and
            // searches but cannot grab NZBs, so streams for its
            // releases resolve via other grab-enabled indexers.
            // Search stays optional (off until switched on).
            Indexer(
                id = "drunkenslug",
                name = "DrunkenSlug",
                apiUrl = "https://drunkenslug.com/api",
                apiKey = "",
                browseEnabled = true,
                grabEnabled = false
            )
        )
    }
}

/**
 * One NNTP provider the player may use, in fallback order (first entry
 * is primary). The server string is stored canonical when valid (see
 * NntpConfig); credentials live only in app-private storage.
 */
data class NntpProvider(
    val id: String,
    var name: String,
    var serverString: String,
    var enabled: Boolean = true
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("name", name)
        o.put("serverString", serverString)
        o.put("enabled", enabled)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): NntpProvider? {
            val id = o.optString("id").trim()
            if (id.isEmpty()) return null
            return NntpProvider(
                id = id,
                name = o.optString("name", id),
                serverString = o.optString("serverString"),
                enabled = o.optBoolean("enabled", true)
            )
        }

        /** Add-flow presets; the user replaces user:pass with their login. */
        fun presets(): List<NntpProvider> = listOf(
            NntpProvider(
                "tweaknews", "Tweaknews",
                "nntps://user:pass@news.tweaknews.eu:563/10"
            ),
            NntpProvider(
                "easynews", "Easynews",
                "nntps://user:pass@news.easynews.com:563/10"
            )
        )

        /** "news.tweaknews.eu" -> "Tweaknews", for naming a migrated entry. */
        fun nameFromHost(host: String): String {
            val labels = host.lowercase().split('.').filter { it.isNotEmpty() }
            val core = labels.firstOrNull { it != "news" && it != "ssl" }
                ?: labels.firstOrNull()
                ?: "Provider"
            return core.replaceFirstChar { it.uppercase() }
        }
    }
}

/**
 * App-private settings. Indexer keys and source-addon bases live only here,
 * entered by the user in the app. Nothing secret is ever in code or logs.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("ptbridge", Context.MODE_PRIVATE)

    /**
     * v1.0.0's standalone NZBFinder key. Kept for migration and as a
     * shortcut field in the UI; the indexer list is the source of truth.
     */
    var nzbFinderKey: String
        get() = sp.getString(KEY_NZBFINDER, "") ?: ""
        set(value) = sp.edit().putString(KEY_NZBFINDER, value).apply()

    /** Source addon base: everything before "/manifest.json". */
    var sourceBase: String
        get() = sp.getString(KEY_SOURCE_BASE, "") ?: ""
        set(value) = sp.edit().putString(KEY_SOURCE_BASE, value).apply()

    /**
     * Second source addon bases (optional), same shape as [sourceBase].
     * A list because some addons split into many manifest URLs
     * (catalog slices); the Bridge unions what they declare. Migrates
     * the old single value to a one-item list.
     */
    fun secondSourceBases(): List<String> {
        val raw = sp.getString(KEY_SECOND_SOURCE_BASES, null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty() && v !in list) list.add(v)
                }
                return list
            } catch (e: Exception) {
                // Corrupt value: fall through to the legacy single value.
            }
        }
        val legacy = (sp.getString(KEY_SECOND_SOURCE_BASE, "") ?: "").trim()
        return if (legacy.isEmpty()) emptyList() else listOf(legacy)
    }

    fun saveSecondSourceBases(bases: List<String>) {
        val clean = bases.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        sp.edit()
            .putString(KEY_SECOND_SOURCE_BASES, JSONArray(clean).toString())
            .apply()
    }

    /**
     * Optional NNTP server in Stremio form, e.g. nntps://user:pass@host:563/5.
     * Stored in canonical form when valid (see NntpConfig); kept as entered
     * when invalid so the user can fix it — streams then omit `servers`.
     */
    var nntpServer: String
        get() = sp.getString(KEY_NNTP, "") ?: ""
        set(value) = sp.edit().putString(KEY_NNTP, value).apply()

    /**
     * The NNTP provider list, in fallback order (first = primary).
     * First run after updating from <= v1.1.1 migrates the single NNTP
     * string into entry #1, named from its host.
     */
    fun nntpProviders(): List<NntpProvider> {
        val raw = sp.getString(KEY_NNTP_PROVIDERS, null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                val list = mutableListOf<NntpProvider>()
                for (i in 0 until arr.length()) {
                    NntpProvider.fromJson(arr.optJSONObject(i) ?: continue)?.let { list.add(it) }
                }
                return list
            } catch (e: Exception) {
                // Corrupt value: fall through and reseed from the legacy field.
            }
        }
        val seeded = mutableListOf<NntpProvider>()
        val legacy = nntpServer.trim()
        if (legacy.isNotEmpty()) {
            val parsed = NntpConfig.parse(legacy).server
            seeded.add(
                NntpProvider(
                    id = "provider-1",
                    name = parsed?.let { NntpProvider.nameFromHost(it.host) }
                        ?: "Provider 1",
                    serverString = legacy,
                    enabled = true
                )
            )
        }
        saveNntpProviders(seeded)
        return seeded
    }

    fun saveNntpProviders(list: List<NntpProvider>) {
        val arr = JSONArray()
        for (provider in list) arr.put(provider.toJson())
        sp.edit().putString(KEY_NNTP_PROVIDERS, arr.toString()).apply()
        // Keep the legacy single-string field mirroring the first enabled
        // provider, so a downgrade to v1.1.1 keeps working.
        val firstEnabled = list.firstOrNull { it.enabled }
        nntpServer = firstEnabled?.serverString ?: ""
    }

    /**
     * Canonical `servers` values for streams: every enabled provider
     * whose string parses valid, in list (fallback) order. Placeholder
     * credentials (user:pass from a preset template) never count.
     */
    fun enabledNntpServerUrls(): List<String> =
        nntpProviders()
            .filter { it.enabled }
            .mapNotNull { provider ->
                val server = NntpConfig.parse(provider.serverString).server
                    ?: return@mapNotNull null
                if (server.username == "user" && server.password == "pass") {
                    null
                } else {
                    server.toUrl()
                }
            }

    // ---- Easynews search (separate from the NNTP provider list) ----

    var easynewsUsername: String
        get() = sp.getString(KEY_EASYNEWS_USER, "") ?: ""
        set(value) = sp.edit().putString(KEY_EASYNEWS_USER, value).apply()

    var easynewsPassword: String
        get() = sp.getString(KEY_EASYNEWS_PASS, "") ?: ""
        set(value) = sp.edit().putString(KEY_EASYNEWS_PASS, value).apply()

    var easynewsEnabled: Boolean
        get() = sp.getBoolean(KEY_EASYNEWS_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_EASYNEWS_ENABLED, value).apply()

    /** Easynews search is usable only when switched on with credentials. */
    fun easynewsSearchReady(): Boolean =
        easynewsEnabled &&
            easynewsUsername.trim().isNotEmpty() &&
            easynewsPassword.isNotEmpty()

    var port: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = sp.edit().putInt(KEY_PORT, value).apply()

    /** Restart the server after reboot (only if it was left running). */
    var autostart: Boolean
        get() = sp.getBoolean(KEY_AUTOSTART, true)
        set(value) = sp.edit().putBoolean(KEY_AUTOSTART, value).apply()

    /** True while the user has the server switched on. */
    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * The indexer list. All presets (NZBFinder, Usenet-Crawler,
     * Althub, DrunkenSlug)
     * are always present as rows on the main screen — missing ones are
     * merged back in disabled, so a preset is never hidden behind an
     * "Add" flow (presets are disabled, not deleted). First run after
     * updating from v1.0.0 also migrates the old NZBFinder key into
     * its preset entry.
     */
    fun indexers(): List<Indexer> {
        val raw = sp.getString(KEY_INDEXERS, null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                val list = mutableListOf<Indexer>()
                for (i in 0 until arr.length()) {
                    Indexer.fromJson(arr.optJSONObject(i) ?: continue)?.let { list.add(it) }
                }
                val missing = Indexer.presets().filter { preset ->
                    list.none { it.id == preset.id }
                }
                if (missing.isNotEmpty()) {
                    list.addAll(missing)
                    saveIndexers(list)
                }
                return list
            } catch (e: Exception) {
                // Corrupt value: fall through and reseed.
            }
        }
        val seeded = Indexer.presets().toMutableList()
        val migratedKey = nzbFinderKey.trim()
        if (migratedKey.isNotEmpty()) {
            seeded[0].apiKey = migratedKey
            seeded[0].enabled = true
            seeded[0].searchEnabled = true
            seeded[0].bridgeEnabled = true
        }
        saveIndexers(seeded)
        return seeded
    }

    fun saveIndexers(list: List<Indexer>) {
        val arr = JSONArray()
        for (indexer in list) arr.put(indexer.toJson())
        sp.edit().putString(KEY_INDEXERS, arr.toString()).apply()
    }

    private fun usable(indexer: Indexer): Boolean =
        indexer.apiKey.trim().isNotEmpty() && indexer.apiUrl.trim().isNotEmpty()

    /** Indexers enabled for the Usenet Search addon. */
    fun searchIndexers(): List<Indexer> = indexers().filter {
        it.searchEnabled && usable(it)
    }

    /**
     * Indexers enabled for the PT Bridge addon. Grab-disabled
     * indexers are excluded: Bridge streams are NZB grabs, so a
     * browse-only indexer must never be a stream source there.
     */
    fun bridgeIndexers(): List<Indexer> = indexers().filter {
        it.bridgeEnabled && it.grabEnabled && usable(it)
    }

    /** Indexers whose browse catalog is declared in the manifest. */
    fun browseIndexers(): List<Indexer> = indexers().filter {
        it.browseEnabled && usable(it)
    }

    /** Indexers NZBs may be grabbed from (cross-indexer resolution). */
    fun grabIndexers(): List<Indexer> = indexers().filter {
        it.grabEnabled && usable(it)
    }

    /** Indexers enabled for either addon and actually usable. */
    fun enabledIndexers(): List<Indexer> = indexers().filter {
        (it.searchEnabled || it.bridgeEnabled) && usable(it)
    }

    /** Random path prefix; every addon endpoint lives under /{token}/... */
    fun token(): String {
        var t = sp.getString(KEY_TOKEN, null)
        if (t.isNullOrEmpty()) {
            t = generateToken()
            sp.edit().putString(KEY_TOKEN, t).apply()
        }
        return t
    }

    fun regenerateToken(): String {
        val t = generateToken()
        sp.edit().putString(KEY_TOKEN, t).apply()
        return t
    }

    /** Complete settings snapshot for export. Contains secrets. */
    fun snapshotForExport(): SettingsSnapshot = SettingsSnapshot(
        indexers = indexers(),
        nntpProviders = nntpProviders(),
        easynewsUsername = easynewsUsername,
        easynewsPassword = easynewsPassword,
        easynewsEnabled = easynewsEnabled,
        sourceBase = sourceBase,
        secondSourceBases = secondSourceBases(),
        token = token(),
        port = port,
        autostart = autostart
    )

    /**
     * Replace all transferable settings in one editor commit. The
     * snapshot has already been fully validated by SettingsTransfer,
     * so a malformed file never reaches this point or partially
     * overwrites the current setup.
     */
    fun applyImportedSettings(snapshot: SettingsSnapshot): Boolean {
        val indexerArray = JSONArray()
        for (indexer in snapshot.indexers) indexerArray.put(indexer.toJson())
        val providerArray = JSONArray()
        for (provider in snapshot.nntpProviders) {
            providerArray.put(provider.toJson())
        }
        val secondBases = snapshot.secondSourceBases
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .distinct()
        val editor = sp.edit()
            .putString(KEY_INDEXERS, indexerArray.toString())
            .putString(KEY_NNTP_PROVIDERS, providerArray.toString())
            .putString(KEY_EASYNEWS_USER, snapshot.easynewsUsername)
            .putString(KEY_EASYNEWS_PASS, snapshot.easynewsPassword)
            .putBoolean(KEY_EASYNEWS_ENABLED, snapshot.easynewsEnabled)
            .putString(KEY_SOURCE_BASE, snapshot.sourceBase)
            .putString(
                KEY_SECOND_SOURCE_BASES,
                JSONArray(secondBases).toString()
            )
            .putString(KEY_TOKEN, snapshot.token)
            .putInt(KEY_PORT, snapshot.port)
            .putBoolean(KEY_AUTOSTART, snapshot.autostart)
            // Legacy mirrors for downgrade compatibility.
            .putString(
                KEY_NZBFINDER,
                snapshot.indexers.firstOrNull { it.id == "nzbfinder" }
                    ?.apiKey ?: ""
            )
            .putString(
                KEY_NNTP,
                snapshot.nntpProviders.firstOrNull { it.enabled }
                    ?.serverString ?: ""
            )
        if (secondBases.isEmpty()) {
            editor.remove(KEY_SECOND_SOURCE_BASE)
        } else {
            editor.putString(KEY_SECOND_SOURCE_BASE, secondBases.first())
        }
        return editor.commit()
    }

    /**
     * Last search results per source (query + metas JSON), so the
     * no-query catalog behind the Discover/Home grid survives an
     * app restart. App-private storage; bounded — oversize payloads
     * stay in memory only. Metas carry no credentials (image proxy
     * ids and self-contained release payloads only).
     */
    fun saveLastSearch(sourceId: String, query: String, metasJson: String) {
        if (metasJson.length > MAX_LAST_SEARCH_CHARS) return
        val o = JSONObject()
        o.put("q", query)
        o.put("metas", metasJson)
        sp.edit().putString(lastSearchKey(sourceId), o.toString()).apply()
    }

    /** (query, metas JSON) for a source, or null if never searched. */
    fun lastSearch(sourceId: String): Pair<String, String>? {
        val raw = sp.getString(lastSearchKey(sourceId), null) ?: return null
        return try {
            val o = JSONObject(raw)
            val metas = o.optString("metas")
            if (metas.isEmpty()) null else o.optString("q") to metas
        } catch (e: Exception) {
            null
        }
    }

    private fun lastSearchKey(sourceId: String): String =
        KEY_LAST_SEARCH_PREFIX +
            sourceId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    /**
     * Cached indexer category tree (from t=caps) for the browse
     * catalog: fetch timestamp + categories JSON. Category ids and
     * names only — no credentials. Persisted so the manifest can
     * declare the real tree immediately after an app restart.
     */
    fun saveCapsCache(sourceId: String, fetchedAtMs: Long, categoriesJson: String) {
        if (categoriesJson.length > MAX_CAPS_CHARS) return
        val o = JSONObject()
        o.put("at", fetchedAtMs)
        o.put("categories", categoriesJson)
        sp.edit().putString(capsKey(sourceId), o.toString()).apply()
    }

    /** (fetch timestamp, categories JSON), or null if never fetched. */
    fun capsCache(sourceId: String): Pair<Long, String>? {
        val raw = sp.getString(capsKey(sourceId), null) ?: return null
        return try {
            val o = JSONObject(raw)
            val categories = o.optString("categories")
            if (categories.isEmpty()) {
                null
            } else {
                o.optLong("at", 0L) to categories
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun capsKey(sourceId: String): String =
        KEY_CAPS_PREFIX + sourceId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun generateToken(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { b ->
            (b.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    companion object {
        const val DEFAULT_PORT = 8977
        private const val KEY_NZBFINDER = "nzbfinder_key"
        // Storage key name kept from earlier versions so the saved
        // value carries over; it is never shown in the UI.
        private const val KEY_SOURCE_BASE = "porntube_base"
        private const val KEY_SECOND_SOURCE_BASE = "second_source_base"
        private const val KEY_SECOND_SOURCE_BASES = "second_source_bases_json"
        private const val KEY_NNTP = "nntp_server"
        private const val KEY_NNTP_PROVIDERS = "nntp_providers_json"
        private const val KEY_EASYNEWS_USER = "easynews_username"
        private const val KEY_EASYNEWS_PASS = "easynews_password"
        private const val KEY_EASYNEWS_ENABLED = "easynews_enabled"
        private const val KEY_PORT = "port"
        private const val KEY_AUTOSTART = "autostart"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TOKEN = "token"
        private const val KEY_INDEXERS = "indexers_json"
        private const val KEY_LAST_SEARCH_PREFIX = "last_search_"
        private const val MAX_LAST_SEARCH_CHARS = 600_000
        private const val KEY_CAPS_PREFIX = "caps_"
        private const val MAX_CAPS_CHARS = 200_000
    }
}

/**
 * Accept a source addon's full manifest URL
 * (https://example.com/<config>/manifest.json), a stremio:// link, or
 * the bare base, and return the base.
 */
fun normalizeSourceBase(input: String): String {
    var s = input.trim()
    if (s.startsWith("stremio://", ignoreCase = true)) {
        s = "https://" + s.substring("stremio://".length)
    }
    if (s.endsWith("/manifest.json", ignoreCase = true)) {
        s = s.dropLast("/manifest.json".length)
    }
    return s.trimEnd('/')
}

/**
 * Accept "nzbfinder.ws", "https://nzbfinder.ws/api" etc. and return a
 * usable API base. The path is left as entered (presets already end /api).
 */
fun normalizeApiUrl(input: String): String {
    var s = input.trim()
    if (s.isNotEmpty() && !s.startsWith("http://", ignoreCase = true) &&
        !s.startsWith("https://", ignoreCase = true)
    ) {
        s = "https://$s"
    }
    return s.trimEnd('/')
}

/** Slug for a custom indexer's id, e.g. "My Indexer" -> "my-indexer-a1b2". */
fun newIndexerId(name: String, existing: List<Indexer>): String =
    slugId(name, "indexer", existing.map { it.id }.toHashSet())

/** Slug for a custom NNTP provider's id. */
fun newProviderId(name: String, existing: List<NntpProvider>): String =
    slugId(name, "provider", existing.map { it.id }.toHashSet())

private fun slugId(name: String, fallback: String, taken: Set<String>): String {
    val base = name.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifEmpty { fallback }
    if (base !in taken) return base
    val rnd = SecureRandom()
    while (true) {
        val suffix = (1..4).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
        val candidate = "$base-$suffix"
        if (candidate !in taken) return candidate
    }
}
