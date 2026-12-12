package local.ptbridge.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Settings + status screen. Everything is entered here by the user;
 * the NZBFinder key never leaves this phone except to NZBFinder itself.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusText: TextView
    private lateinit var manifestUrlText: TextView
    private lateinit var debugUrlText: TextView
    private lateinit var startStopButton: Button
    private lateinit var keyField: EditText
    private lateinit var porntubeField: EditText
    private lateinit var nntpField: EditText
    private lateinit var portField: EditText
    private lateinit var autostartSwitch: Switch
    private lateinit var logText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogShown: String = ""

    private val refresher = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        prefs.token() // make sure a token exists for the URL display
        buildUi()
        loadSettings()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresher)
    }

    // ------------------------------------------------------------------
    // UI construction (programmatic, no layout XML)
    // ------------------------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        fun add(view: android.view.View, topMargin: Int = 0) {
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = dp(topMargin)
            root.addView(view, params)
        }

        fun label(text: String, topMargin: Int = 14): TextView {
            val tv = TextView(this).apply {
                this.text = text
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
            }
            add(tv, topMargin)
            return tv
        }

        fun note(text: String): TextView {
            val tv = TextView(this).apply {
                this.text = text
                textSize = 12f
                alpha = 0.75f
            }
            add(tv, 2)
            return tv
        }

        fun field(hint: String, inputType: Int): EditText {
            val et = EditText(this).apply {
                this.hint = hint
                this.inputType = inputType
                isSingleLine = true
            }
            add(et, 2)
            return et
        }

        fun button(text: String, topMargin: Int = 10, onClick: () -> Unit): Button {
            val b = Button(this).apply {
                this.text = text
                setOnClickListener { onClick() }
            }
            add(b, topMargin)
            return b
        }

        val title = TextView(this).apply {
            text = "PT Bridge"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
        }
        add(title)

        note(
            "Hosts the PornTube Usenet addon on this phone for VyseTV on your " +
                "Wi-Fi. NZBFinder is searched from your home IP — no cloud service."
        )

        statusText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
        }
        add(statusText, 16)

        label("Manifest URL — paste into VyseTV: Settings → Addons → Add an addon")
        manifestUrlText = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(manifestUrlText, 4)

        button("Copy manifest URL", 8) { copyManifestUrl() }

        startStopButton = button("Start server", 14) { onStartStop() }

        label("NZBFinder API key")
        keyField = field(
            "Paste your NZBFinder API key",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        note("Stored only on this phone. Sent only to nzbfinder.ws.")

        label("PornTube manifest URL")
        porntubeField = field(
            "https://ptube.ers.pw/…/manifest.json",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        note("The same PornTube addon URL you use in VyseTV/NuVio.")

        label("NNTP server (optional)")
        nntpField = field(
            "nntps://user:pass@news.example.com:563/5",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        note("Leave empty — VyseTV falls back to its own configured provider.")

        label("Port")
        portField = field("8977", InputType.TYPE_CLASS_NUMBER)

        autostartSwitch = Switch(this).apply {
            text = "Start on boot (if left running)"
        }
        add(autostartSwitch, 14)

        button("Save settings", 14) {
            saveSettings()
            toast("Saved")
            if (BridgeService.running && prefs.port != BridgeService.runningPort) {
                toast("Restart the server to apply the new port")
            }
            refreshStatus()
        }

        button("Allow unrestricted battery use", 10) { requestBatteryExemption() }
        note(
            "Important on a spare phone: without this, Android may put the " +
                "server to sleep. Also keep the phone plugged in and on Wi-Fi."
        )

        button("Regenerate token", 10) {
            prefs.regenerateToken()
            toast("New token — paste the new manifest URL into VyseTV again")
            refreshStatus()
        }
        note("The token is the random part of the URL; it keeps other devices on your Wi-Fi out.")

        label("Debug URL (open in a browser to test NZBFinder)")
        debugUrlText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(debugUrlText, 4)

        label("Recent requests", 18)
        logText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }
        add(logText, 4)

        note("PT Bridge ${BridgeLogic.VERSION}")

        val scroll = ScrollView(this)
        scroll.addView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(scroll)
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    private fun loadSettings() {
        keyField.setText(prefs.nzbFinderKey)
        val base = prefs.porntubeBase
        porntubeField.setText(if (base.isEmpty()) "" else "$base/manifest.json")
        nntpField.setText(prefs.nntpServer)
        portField.setText(prefs.port.toString())
        autostartSwitch.isChecked = prefs.autostart
    }

    private fun saveSettings() {
        prefs.nzbFinderKey = keyField.text.toString().trim()
        prefs.porntubeBase = normalizePorntubeBase(porntubeField.text.toString())
        prefs.nntpServer = nntpField.text.toString().trim()
        val port = portField.text.toString().trim().toIntOrNull()
        prefs.port = if (port != null && port in 1024..65535) port else Prefs.DEFAULT_PORT
        portField.setText(prefs.port.toString())
        prefs.autostart = autostartSwitch.isChecked
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private fun onStartStop() {
        if (BridgeService.running) {
            prefs.enabled = false
            BridgeService.stop(this)
            toast("Server stopped")
        } else {
            saveSettings()
            requestNotificationPermission()
            BridgeService.start(this)
            if (prefs.nzbFinderKey.isEmpty() || prefs.porntubeBase.isEmpty()) {
                toast("Started — but set the NZBFinder key and PornTube URL, streams are empty until then")
            } else {
                toast("Server starting")
            }
        }
        handler.postDelayed({ refreshStatus() }, 600)
    }

    private fun manifestUrl(): String? {
        val ip = LanIp.find() ?: return null
        val port = if (BridgeService.running) BridgeService.runningPort else prefs.port
        return "http://$ip:$port/${prefs.token()}/manifest.json"
    }

    private fun copyManifestUrl() {
        val url = manifestUrl()
        if (url == null) {
            toast("Connect this phone to Wi-Fi first")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("PT Bridge manifest URL", url))
        toast("Manifest URL copied")
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    private fun requestBatteryExemption() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            toast("Battery use is already unrestricted")
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (e: Exception) {
            toast("Open Settings → Apps → PT Bridge → Battery and choose Unrestricted")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------
    // Status refresh
    // ------------------------------------------------------------------

    private fun refreshStatus() {
        val ip = LanIp.find()
        val port = if (BridgeService.running) BridgeService.runningPort else prefs.port
        statusText.text = if (BridgeService.running) {
            "● Running" + if (ip != null) " at $ip:$port" else " on port $port (no Wi-Fi IP found)"
        } else {
            "○ Stopped"
        }
        startStopButton.text = if (BridgeService.running) "Stop server" else "Start server"

        val url = manifestUrl()
        manifestUrlText.text = url
            ?: "Connect this phone to Wi-Fi to see the URL (port $port)"
        debugUrlText.text = if (ip != null) {
            "http://$ip:$port/${prefs.token()}/debug/search?q=HouseHumpers"
        } else {
            "—"
        }

        val log = LogBuffer.snapshot().joinToString("\n")
        val shown = if (log.isEmpty()) "(no requests yet)" else log
        if (shown != lastLogShown) {
            lastLogShown = shown
            logText.text = shown
        }
    }
}
