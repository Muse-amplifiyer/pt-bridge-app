package local.ptbridge.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.view.Gravity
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
 * indexer keys never leave this phone except to the indexers themselves.
 *
 * Two addons are hosted: PT Bridge (PornTube item -> NZB streams) and
 * Usenet Search (search bar -> one item per indexer -> releases).
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusText: TextView
    private lateinit var bridgeUrlText: TextView
    private lateinit var searchUrlText: TextView
    private lateinit var debugUrlText: TextView
    private lateinit var startStopButton: Button
    private lateinit var indexerListLayout: LinearLayout
    private lateinit var keyField: EditText
    private lateinit var porntubeField: EditText
    private lateinit var nntpField: EditText
    private lateinit var nntpStatusText: TextView
    private lateinit var testNntpButton: Button
    private lateinit var portField: EditText
    private lateinit var autostartSwitch: Switch
    private lateinit var logText: TextView
    private var defaultTextColor: Int = 0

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
        prefs.indexers() // seed presets / migrate the v1.0.0 NZBFinder key
        buildUi()
        loadSettings()
        refreshIndexerRows()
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

        fun urlText(): TextView {
            val tv = TextView(this).apply {
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            add(tv, 4)
            return tv
        }

        val title = TextView(this).apply {
            text = "PT Bridge"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
        }
        add(title)

        note(
            "Hosts two addons on this phone for NuVio/VyseTV on your Wi-Fi: " +
                "PornTube Usenet streams, and Usenet Search (search any title, " +
                "one result per indexer). Indexers are searched from your home " +
                "IP — no cloud service."
        )

        statusText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
        }
        add(statusText, 16)
        defaultTextColor = statusText.currentTextColor

        label("PT Bridge addon (PornTube streams) — paste into NuVio/VyseTV Addons")
        bridgeUrlText = urlText()
        button("Copy PT Bridge manifest URL", 8) { copyUrl(bridgeManifestUrl(), "PT Bridge") }

        label("Usenet Search addon — paste into NuVio/VyseTV Addons")
        searchUrlText = urlText()
        button("Copy Usenet Search manifest URL", 8) {
            copyUrl(searchManifestUrl(), "Usenet Search")
        }
        note(
            "Install both. Search any title in NuVio/VyseTV and you get one " +
                "item per indexer; open it to see that indexer's releases, " +
                "tap a release to play it."
        )

        startStopButton = button("Start server", 14) { onStartStop() }

        label("Indexers", 18)
        note(
            "Both addons search every enabled indexer. Add your API key to " +
                "each one you use and switch it on. Althub works from your " +
                "home IP but counts against its 2-IP limit."
        )
        indexerListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        add(indexerListLayout, 6)
        button("Add indexer", 8) { onAddIndexer() }

        label("NZBFinder API key", 18)
        keyField = field(
            "Paste your NZBFinder API key",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        note("Same key as the NZBFinder entry above. Stored only on this phone.")

        label("PornTube manifest URL")
        porntubeField = field(
            "https://ptube.ers.pw/…/manifest.json",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        note("The same PornTube addon URL you use in NuVio/VyseTV. Only the PT Bridge addon needs it.")

        label("NNTP server")
        nntpField = field(
            "nntps://user:pass@news.example.com:563/5",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        note(
            "Format: nntps://user:pass@news.example.com:563/5 — nntps is SSL " +
                "(port 563), nntp is plain (port 119). The /5 is how many " +
                "connections the player may open; don't exceed your plan. " +
                "Special characters in the password are handled automatically. " +
                "Needed if you play in NuVio (it doesn't fall back to its own " +
                "provider); leave empty for VyseTV."
        )
        testNntpButton = button("Test NNTP", 8) { onTestNntp() }
        nntpStatusText = TextView(this).apply {
            textSize = 13f
            visibility = android.view.View.GONE
        }
        add(nntpStatusText, 4)

        label("Port")
        portField = field("8977", InputType.TYPE_CLASS_NUMBER)

        autostartSwitch = Switch(this).apply {
            text = "Start on boot (if left running)"
        }
        add(autostartSwitch, 14)

        button("Save settings", 14) {
            val nntpOk = saveSettings()
            toast(
                if (nntpOk) "Saved"
                else "Saved — but fix the NNTP server (see the message under the field)"
            )
            if (BridgeService.running && prefs.port != BridgeService.runningPort) {
                toast("Restart the server to apply the new port")
            }
            refreshIndexerRows()
            refreshStatus()
        }

        button("Allow unrestricted battery use", 10) { requestBatteryExemption() }
        note(
            "Important on a spare phone: without this, Android may put the " +
                "server to sleep. Also keep the phone plugged in and on Wi-Fi."
        )

        button("Regenerate token", 10) {
            prefs.regenerateToken()
            toast("New token — paste both new manifest URLs into NuVio/VyseTV again")
            refreshStatus()
        }
        note("The token is the random part of the URLs; it keeps other devices on your Wi-Fi out.")

        label("Debug URL (test indexers in a browser)")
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
    // Indexer list UI
    // ------------------------------------------------------------------

    private fun refreshIndexerRows() {
        indexerListLayout.removeAllViews()
        for (indexer in prefs.indexers()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val host = indexer.apiUrl
                .removePrefix("https://").removePrefix("http://")
            val keyState = if (indexer.apiKey.trim().isEmpty()) "no key" else "key set"
            val nameText = TextView(this).apply {
                text = "${indexer.name}\n$host · cat ${indexer.category} · $keyState"
                textSize = 14f
            }
            row.addView(
                nameText,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            val toggle = Switch(this)
            toggle.isChecked = indexer.enabled
            toggle.setOnCheckedChangeListener { _, isChecked ->
                val list = prefs.indexers().toMutableList()
                list.firstOrNull { it.id == indexer.id }?.enabled = isChecked
                prefs.saveIndexers(list)
                if (isChecked && indexer.apiKey.trim().isEmpty()) {
                    toast("${indexer.name} has no API key yet — tap Edit to add it")
                }
            }
            row.addView(toggle)
            val editButton = Button(this).apply {
                text = "Edit"
                setOnClickListener { showIndexerDialog(indexer.id) }
            }
            row.addView(editButton)
            val deleteButton = Button(this).apply {
                text = "Delete"
                setOnClickListener { confirmDeleteIndexer(indexer) }
            }
            row.addView(deleteButton)
            indexerListLayout.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun onAddIndexer() {
        val existing = prefs.indexers()
        val missingPresets = Indexer.presets().filter { preset ->
            existing.none { it.id == preset.id }
        }
        val choices = missingPresets.map { it.name } + "Custom indexer…"
        AlertDialog.Builder(this)
            .setTitle("Add indexer")
            .setItems(choices.toTypedArray()) { _, which ->
                if (which < missingPresets.size) {
                    val preset = missingPresets[which]
                    val list = prefs.indexers().toMutableList()
                    list.add(preset)
                    prefs.saveIndexers(list)
                    refreshIndexerRows()
                    showIndexerDialog(preset.id)
                } else {
                    showIndexerDialog(null)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Edit an existing indexer by id, or create a custom one when null. */
    private fun showIndexerDialog(indexerId: String?) {
        val existing = indexerId?.let { id ->
            prefs.indexers().firstOrNull { it.id == id }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun dialogLabel(text: String) {
            layout.addView(TextView(this).apply {
                this.text = text
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(10), 0, 0)
            })
        }
        fun dialogField(hint: String, value: String, inputType: Int): EditText {
            val et = EditText(this).apply {
                this.hint = hint
                this.inputType = inputType
                isSingleLine = true
                setText(value)
            }
            layout.addView(et)
            return et
        }

        dialogLabel("Name")
        val nameField = dialogField(
            "e.g. NZBFinder", existing?.name ?: "",
            InputType.TYPE_CLASS_TEXT
        )
        dialogLabel("API URL (usually ends /api)")
        val urlField = dialogField(
            "https://nzbfinder.ws/api", existing?.apiUrl ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        dialogLabel("API key")
        val apiKeyField = dialogField(
            "Paste the indexer's API key", existing?.apiKey ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        dialogLabel("Category (6000 = XXX, empty = all)")
        val categoryField = dialogField(
            "6000", existing?.category ?: "6000",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        val enabledSwitch = Switch(this).apply {
            text = "Enabled"
            isChecked = existing?.enabled ?: true
            setPadding(0, dp(12), 0, 0)
        }
        layout.addView(enabledSwitch)

        val scroll = ScrollView(this)
        scroll.addView(layout)

        AlertDialog.Builder(this)
            .setTitle(if (existing != null) "Edit ${existing.name}" else "Custom indexer")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val name = nameField.text.toString().trim()
                val apiUrl = normalizeApiUrl(urlField.text.toString())
                if (name.isEmpty() || apiUrl.isEmpty()) {
                    toast("Name and API URL are required")
                    return@setPositiveButton
                }
                val list = prefs.indexers().toMutableList()
                if (existing != null) {
                    list.firstOrNull { it.id == existing.id }?.apply {
                        this.name = name
                        this.apiUrl = apiUrl
                        this.apiKey = apiKeyField.text.toString().trim()
                        this.category = categoryField.text.toString().trim()
                        this.enabled = enabledSwitch.isChecked
                    }
                } else {
                    list.add(
                        Indexer(
                            id = newIndexerId(name, list),
                            name = name,
                            apiUrl = apiUrl,
                            apiKey = apiKeyField.text.toString().trim(),
                            category = categoryField.text.toString().trim(),
                            enabled = enabledSwitch.isChecked
                        )
                    )
                }
                prefs.saveIndexers(list)
                if (existing?.id == "nzbfinder") {
                    keyField.setText(apiKeyField.text.toString().trim())
                    prefs.nzbFinderKey = apiKeyField.text.toString().trim()
                }
                refreshIndexerRows()
                toast("Saved $name")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteIndexer(indexer: Indexer) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${indexer.name}?")
            .setMessage("Its API key is removed from this phone. You can add it again later.")
            .setPositiveButton("Delete") { _, _ ->
                val list = prefs.indexers().filter { it.id != indexer.id }
                prefs.saveIndexers(list)
                if (indexer.id == "nzbfinder") {
                    keyField.setText("")
                    prefs.nzbFinderKey = ""
                }
                refreshIndexerRows()
                toast("Deleted ${indexer.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    private fun loadSettings() {
        val nzbfinder = prefs.indexers().firstOrNull { it.id == "nzbfinder" }
        keyField.setText(nzbfinder?.apiKey ?: prefs.nzbFinderKey)
        val base = prefs.porntubeBase
        porntubeField.setText(if (base.isEmpty()) "" else "$base/manifest.json")
        nntpField.setText(prefs.nntpServer)
        if (prefs.nntpServer.trim().isNotEmpty()) {
            val parse = NntpConfig.parse(prefs.nntpServer)
            val server = parse.server
            when {
                server != null -> showNntpStatus(
                    "Saved: ${server.masked()} — tap Test NNTP to verify the login.",
                    isError = false
                )
                parse.error != null -> showNntpStatus(
                    "Saved NNTP server is not usable: ${parse.error}",
                    isError = true
                )
            }
        }
        portField.setText(prefs.port.toString())
        autostartSwitch.isChecked = prefs.autostart
    }

    /** Returns false when an NNTP server is entered but not usable. */
    private fun saveSettings(): Boolean {
        // The NZBFinder key field is a shortcut editor for the NZBFinder
        // indexer entry; the indexer list stays the source of truth.
        val key = keyField.text.toString().trim()
        prefs.nzbFinderKey = key
        val list = prefs.indexers().toMutableList()
        val nzbfinder = list.firstOrNull { it.id == "nzbfinder" }
        if (nzbfinder != null) {
            nzbfinder.apiKey = key
        } else if (key.isNotEmpty()) {
            list.add(
                0,
                Indexer("nzbfinder", "NZBFinder", "https://nzbfinder.ws/api", key, "6000", true)
            )
        }
        prefs.saveIndexers(list)

        prefs.porntubeBase = normalizePorntubeBase(porntubeField.text.toString())

        // Validate/normalize the NNTP string. Valid: store the canonical
        // form (what streams will carry) and say what was repaired.
        // Invalid: keep it as entered so it can be fixed, show why, and
        // streams go out without servers meanwhile.
        val nntpRaw = nntpField.text.toString()
        val nntpParse = NntpConfig.parse(nntpRaw)
        val nntpServer = nntpParse.server
        val nntpOk: Boolean
        when {
            nntpServer != null -> {
                prefs.nntpServer = nntpServer.toUrl()
                nntpField.setText(nntpServer.toUrl())
                showNntpStatus(
                    (listOf("Saved as ${nntpServer.masked()}") + nntpParse.notes)
                        .joinToString("\n"),
                    isError = false
                )
                nntpOk = true
            }
            nntpParse.error != null -> {
                prefs.nntpServer = nntpRaw.trim()
                showNntpStatus(
                    "NNTP server not usable yet: ${nntpParse.error}",
                    isError = true
                )
                nntpOk = false
            }
            else -> {
                prefs.nntpServer = ""
                showNntpStatus("", isError = false)
                nntpOk = true
            }
        }

        val port = portField.text.toString().trim().toIntOrNull()
        prefs.port = if (port != null && port in 1024..65535) port else Prefs.DEFAULT_PORT
        portField.setText(prefs.port.toString())
        prefs.autostart = autostartSwitch.isChecked
        return nntpOk
    }

    private fun showNntpStatus(text: String, isError: Boolean) {
        nntpStatusText.text = text
        nntpStatusText.setTextColor(
            if (isError) 0xFFB00020.toInt() else defaultTextColor
        )
        nntpStatusText.visibility =
            if (text.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    /**
     * Prove the entered NNTP string + account against the real server
     * from this phone, before NuVio ever sees it. The exact string being
     * tested is saved (canonical form) so a pass means the saved value
     * is the good one. The password is never shown or logged.
     */
    private fun onTestNntp() {
        val parse = NntpConfig.parse(nntpField.text.toString())
        val server = parse.server
        if (server == null) {
            showNntpStatus(
                parse.error?.let { "NNTP server not usable yet: $it" }
                    ?: "Enter an NNTP server first, e.g. ${NntpConfig.EXAMPLE}",
                isError = true
            )
            return
        }
        prefs.nntpServer = server.toUrl()
        nntpField.setText(server.toUrl())
        testNntpButton.isEnabled = false
        showNntpStatus(
            "Testing connection to ${server.host}:${server.port}…",
            isError = false
        )
        Thread {
            val result = NntpConfig.test(server)
            handler.post {
                if (isFinishing) return@post
                testNntpButton.isEnabled = true
                val prefix =
                    if (parse.notes.isEmpty()) "" else parse.notes.joinToString("\n") + "\n"
                showNntpStatus(prefix + result.message, isError = !result.ok)
                LogBuffer.add(
                    "NNTP test ${server.scheme}://${server.host}:${server.port} -> " +
                        if (result.ok) "OK" else "failed"
                )
            }
        }.start()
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
            refreshIndexerRows()
            requestNotificationPermission()
            BridgeService.start(this)
            if (prefs.enabledIndexers().isEmpty()) {
                toast("Started — but enable an indexer with an API key, results are empty until then")
            } else {
                toast("Server starting")
            }
        }
        handler.postDelayed({ refreshStatus() }, 600)
    }

    private fun baseUrl(): String? {
        val ip = LanIp.find() ?: return null
        val port = if (BridgeService.running) BridgeService.runningPort else prefs.port
        return "http://$ip:$port/${prefs.token()}"
    }

    private fun bridgeManifestUrl(): String? = baseUrl()?.let { "$it/manifest.json" }

    private fun searchManifestUrl(): String? = baseUrl()?.let { "$it/search/manifest.json" }

    private fun copyUrl(url: String?, label: String) {
        if (url == null) {
            toast("Connect this phone to Wi-Fi first")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("$label manifest URL", url))
        toast("$label manifest URL copied")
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

        val noWifi = "Connect this phone to Wi-Fi to see the URL (port $port)"
        bridgeUrlText.text = bridgeManifestUrl() ?: noWifi
        searchUrlText.text = searchManifestUrl() ?: noWifi
        debugUrlText.text = if (ip != null) {
            "http://$ip:$port/${prefs.token()}/search/debug/search?q=HouseHumpers"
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
