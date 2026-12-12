package local.ptbridge.app

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * App-private settings. The NZBFinder key and PornTube base live only here,
 * entered by the user in the app. Nothing secret is ever in code or logs.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("ptbridge", Context.MODE_PRIVATE)

    var nzbFinderKey: String
        get() = sp.getString(KEY_NZBFINDER, "") ?: ""
        set(value) = sp.edit().putString(KEY_NZBFINDER, value).apply()

    /** PornTube base: everything before "/manifest.json". */
    var porntubeBase: String
        get() = sp.getString(KEY_PORNTUBE_BASE, "") ?: ""
        set(value) = sp.edit().putString(KEY_PORNTUBE_BASE, value).apply()

    /** Optional NNTP server in Stremio form, e.g. nntps://user:pass@host:563/5 */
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
