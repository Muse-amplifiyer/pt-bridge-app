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
    var category: String = "6000",
    var enabled: Boolean = false
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("name", name)
        o.put("apiUrl", apiUrl)
        o.put("apiKey", apiKey)
        o.put("category", category)
        o.put("enabled", enabled)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Indexer? {
            val id = o.optString("id").trim()
            if (id.isEmpty()) return null
            return Indexer(
                id = id,
                name = o.optString("name", id),
                apiUrl = o.optString("apiUrl"),
                apiKey = o.optString("apiKey"),
                category = o.optString("category", "6000"),
                enabled = o.optBoolean("enabled", false)
            )
        }

        /** Built-in presets; the user just adds a key and enables. */
        fun presets(): List<Indexer> = listOf(
            Indexer("nzbfinder", "NZBFinder", "https://nzbfinder.ws/api", ""),
            Indexer("crawler", "Usenet-Crawler", "https://www.usenet-crawler.com/api", ""),
            Indexer("althub", "Althub", "https://api.althub.co.za/api", "")
        )
    }
}

/**
 * App-private settings. Indexer keys and the PornTube base live only here,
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

    /** PornTube base: everything before "/manifest.json". */
    var porntubeBase: String
        get() = sp.getString(KEY_PORNTUBE_BASE, "") ?: ""
        set(value) = sp.edit().putString(KEY_PORNTUBE_BASE, value).apply()

    /**
     * Optional NNTP server in Stremio form, e.g. nntps://user:pass@host:563/5.
     * Stored in canonical form when valid (see NntpConfig); kept as entered
     * when invalid so the user can fix it — streams then omit `servers`.
     */
    var nntpServer: String
        get() = sp.getString(KEY_NNTP, "") ?: ""
        set(value) = sp.edit().putString(KEY_NNTP, value).apply()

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
     * The indexer list. First run after updating from v1.0.0 seeds the
     * presets and migrates the old NZBFinder key into its preset entry.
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
        }
        saveIndexers(seeded)
        return seeded
    }

    fun saveIndexers(list: List<Indexer>) {
        val arr = JSONArray()
        for (indexer in list) arr.put(indexer.toJson())
        sp.edit().putString(KEY_INDEXERS, arr.toString()).apply()
    }

    /** Indexers that are switched on and actually usable (key + URL set). */
    fun enabledIndexers(): List<Indexer> = indexers().filter {
        it.enabled && it.apiKey.trim().isNotEmpty() && it.apiUrl.trim().isNotEmpty()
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
        private const val KEY_PORNTUBE_BASE = "porntube_base"
        private const val KEY_NNTP = "nntp_server"
        private const val KEY_PORT = "port"
        private const val KEY_AUTOSTART = "autostart"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TOKEN = "token"
        private const val KEY_INDEXERS = "indexers_json"
    }
}

/**
 * Accept the full manifest URL (https://ptube.ers.pw/<config>/manifest.json),
 * a stremio:// link, or the bare base, and return the base.
 */
fun normalizePorntubeBase(input: String): String {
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
fun newIndexerId(name: String, existing: List<Indexer>): String {
    val base = name.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifEmpty { "indexer" }
    val taken = existing.map { it.id }.toHashSet()
    if (base !in taken) return base
    val rnd = SecureRandom()
    while (true) {
        val suffix = (1..4).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
        val candidate = "$base-$suffix"
        if (candidate !in taken) return candidate
    }
}
