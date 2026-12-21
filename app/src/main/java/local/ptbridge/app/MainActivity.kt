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
 * Two addons are hosted: PT Bridge (source item -> NZB streams) and
 * Usenet Search (search bar -> one catalog per source).
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusText: TextView
    private lateinit var bridgeUrlText: TextView
    private lateinit var searchUrlText: TextView
    private lateinit var bridgeLoopbackUrlText: TextView
    private lateinit var searchLoopbackUrlText: TextView
    private lateinit var debugUrlText: TextView
    private lateinit var lastDebugUrlText: TextView
    private lateinit var lastStreamText: TextView
    private lateinit var startStopButton: Button
    private lateinit var indexerListLayout: LinearLayout
    private lateinit var providerListLayout: LinearLayout
    // Inline per-indexer editors + status lines, keyed by indexer id.
    // Rebuilt by refreshIndexerRows(); read back by saveSettings().
    private val indexerKeyFields = HashMap<String, EditText>()
    private val indexerSearchCategoryFields = HashMap<String, EditText>()
    private val indexerBridgeCategoryFields = HashMap<String, EditText>()
    private val indexerSearchStatusTexts = HashMap<String, TextView>()
    private val indexerBridgeStatusTexts = HashMap<String, TextView>()
    private val indexerBrowseStatusTexts = HashMap<String, TextView>()
    private lateinit var mainScroll: ScrollView
    private lateinit var sourceField: EditText
    private lateinit var secondSourceField: EditText
    private lateinit var secondSourceStatus: TextView
    private lateinit var easynewsUserField: EditText
    private lateinit var easynewsPassField: EditText
    private lateinit var easynewsSwitch: Switch
    private lateinit var easynewsStatusText: TextView
    private lateinit var portField: EditText
    private lateinit var autostartSwitch: Switch
    private lateinit var exportPassphraseField: EditText
    private lateinit var transferStatusText: TextView
    // Settings file contents awaiting a document picker result.
    // In memory only; cleared on completion/cancel. Never logged.
    private var pendingExportText: String? = null
    private var pendingExportEncrypted: Boolean = false
    private var pendingExportSummary: String = ""
    private var pendingImportText: String? = null
    private var loadingSettings: Boolean = false
    private lateinit var logText: TextView
    private var defaultTextColor: Int = 0

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogShown: String = ""
    private var lastStreamShown: String = ""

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
        prefs.nntpProviders() // migrate the <= v1.1.1 single NNTP string
        buildUi()
        loadSettings()
        refreshIndexerRows()
        refreshProviderRows()
        refreshStatus()
        // Persist Easynews credentials/toggle as soon as the switch
        // is flipped, so "switched on" can never mean "not saved".
        easynewsSwitch.setOnCheckedChangeListener { _, _ ->
            if (!loadingSettings) {
                saveSettings()
                updateSourceStatusTexts()
            }
        }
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
        // Fixed header outside the scrollable area: running status and
        // Start/Stop are always reachable, whatever the scroll state.
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = TextView(this).apply {
            text = "PT Bridge"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
        }
        headerText.addView(title)
        statusText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
        }
        headerText.addView(statusText)
        defaultTextColor = statusText.currentTextColor
        header.addView(
            headerText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        startStopButton = Button(this).apply {
            text = "Start server"
            setOnClickListener { onStartStop() }
        }
        header.addView(startStopButton)
        outer.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
            // Periodic status/log updates must never pull focus (and
            // therefore scroll position) away from a field being edited.
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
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

        note(
            "Hosts two addons on this phone for NuVio/VyseTV on your Wi-Fi: " +
                "the Bridge (Usenet streams for items from your source " +
                "addons), and Usenet Search (search any title, " +
                "one result per indexer, plus Easynews if you enable it). " +
                "Indexers are searched from your home IP — no cloud service. " +
                "Results are relevance-filtered: wrong-title matches are " +
                "dropped rather than shown."
        )

        label("Bridge addon — paste into NuVio/VyseTV Addons")
        bridgeUrlText = urlText()
        button("Copy PT Bridge manifest URL", 8) { copyUrl(bridgeManifestUrl(), "PT Bridge") }
        note("Same device (client app on this phone):")
        bridgeLoopbackUrlText = urlText()
        button("Copy PT Bridge manifest URL (same device)", 8) {
            copyUrl(loopbackBridgeManifestUrl(), "PT Bridge (same device)")
        }

        label("Usenet Search addon — paste into NuVio/VyseTV Addons")
        searchUrlText = urlText()
        button("Copy Usenet Search manifest URL", 8) {
            copyUrl(searchManifestUrl(), "Usenet Search")
        }
        note("Same device (client app on this phone):")
        searchLoopbackUrlText = urlText()
        button("Copy Usenet Search manifest URL (same device)", 8) {
            copyUrl(loopbackSearchManifestUrl(), "Usenet Search (same device)")
        }
        note(
            "Install both. Search any title in NuVio/VyseTV and each " +
                "source answers as its own row (one per indexer, plus " +
                "Easynews if enabled); every release is its own item " +
                "with a preview screenshot when the source provides " +
                "one — tap a release to play it. For the poster grid " +
                "on mobile: search first, then clear the query and " +
                "open the catalog in Discover (catalog dropdown), or " +
                "use its Home row's View All — the grid shows that " +
                "source's last search results. To browse an indexer's " +
                "categories instead, open its Browse catalog in " +
                "Discover (or its Home row) and pick a category from " +
                "the genre dropdown — the grid scrolls that " +
                "category's latest releases. The catalogs also " +
                "appear as Home rows; hide or reorder them in the " +
                "client's settings if unwanted. After updating the " +
                "app, restart the client or remove and re-add the " +
                "Usenet Search addon once so it refreshes the " +
                "manifest (catalogs and item IDs)."
        )

        label("Indexers", 18)
        note(
            "Each indexer is configured per addon: Search addon " +
                "(default category blank = all categories), PT Bridge " +
                "(default category 6000), and a Browse catalog switch " +
                "(on by default once a key is set — the indexer's " +
                "category tree appears in Discover/Home under " +
                "\"<indexer> Browse\", categories picked from the " +
                "genre dropdown). Paste the API key, set each " +
                "switch/category, Save settings. Changing the Browse " +
                "switch changes the manifest — restart the client or " +
                "remove and re-add the Usenet Search addon once. " +
                "The Grab NZBs switch controls whether streams may " +
                "grab from that indexer; off means browse/search " +
                "only and its releases resolve via other " +
                "grab-enabled indexers when tapped (DrunkenSlug " +
                "starts that way for its free tier). " +
                "Status lines show each addon's last outcome " +
                "separately. Category 6000 is not available on " +
                "Althub, so its PT Bridge searches return zero — " +
                "leave Althub's PT Bridge switch off."
        )
        indexerListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        add(indexerListLayout, 6)
        button("Add custom indexer", 8) { showIndexerDialog(null) }

        label("Source addon manifest URL", 18)
        sourceField = field(
            "https://example.com/…/manifest.json",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        note(
            "The same source addon URL you use in NuVio/VyseTV. " +
                "Only the Bridge addon needs it."
        )

        label("Second source addon manifest URL", 18)
        secondSourceField = field(
            "https://example.com/…/manifest.json",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        ).apply {
            isSingleLine = false
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        note(
            "Optional. Paste a second source addon's manifest URL " +
                "and the Bridge will also provide Usenet streams for " +
                "its items, searched by each item's title. If that " +
                "addon is split into numbered parts (…/p/1/, …/p/2/, " +
                "…), paste just one part's URL — the Bridge finds " +
                "the rest itself and reads what each declares so " +
                "every item family routes here. After adding or " +
                "changing this, restart the client or remove and " +
                "re-add the Bridge addon once so it refreshes the " +
                "manifest. The URL stays on this phone."
        )
        secondSourceStatus = note("")

        label("NNTP providers (fallback order)", 18)
        note(
            "Streams carry every enabled provider, in list order — the " +
                "first is primary, the rest are fallbacks if it can't " +
                "serve the release. Use ↑ ↓ to reorder. Needed if you " +
                "play in NuVio (it doesn't fall back to its own provider); " +
                "leave the list empty for VyseTV. Format per provider: " +
                "nntps://user:pass@news.example.com:563/5 — nntps is SSL " +
                "(port 563), nntp is plain (port 119); the /5 is how many " +
                "connections the player may open, don't exceed your plan. " +
                "Tap Edit on a provider to test its login."
        )
        providerListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        add(providerListLayout, 6)
        button("Add NNTP provider", 8) { onAddProvider() }

        label("Easynews search", 18)
        note(
            "Also search Easynews itself: its releases get their own " +
                "Easynews catalog, with direct downloads (no NZB). " +
                "This is separate from the provider list above — the " +
                "same account can be in both. Credentials stay on " +
                "this phone."
        )
        easynewsUserField = field(
            "Easynews username",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        easynewsPassField = field(
            "Easynews password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        easynewsSwitch = Switch(this).apply {
            text = "Search Easynews too"
        }
        add(easynewsSwitch, 10)
        easynewsStatusText = TextView(this).apply {
            textSize = 12f
            alpha = 0.8f
        }
        add(easynewsStatusText, 2)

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
            refreshIndexerRows()
            refreshProviderRows()
            refreshStatus()
        }

        label("Export / import settings", 18)
        note(
            "Move the complete setup to another phone. The export " +
                "file contains all keys and passwords, so keep it " +
                "private. Set a passphrase to encrypt it, or leave " +
                "the passphrase blank for a plain file."
        )
        exportPassphraseField = field(
            "Export passphrase (optional)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        button("Export settings", 10) { onExportSettings() }
        button("Import settings", 8) { onImportSettings() }
        transferStatusText = note("")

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

        label("Debug search URL (test indexers in a browser)")
        debugUrlText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(debugUrlText, 4)
        note(
            "Open it in a browser to see per-source counts (including " +
                "how many results carried a preview screenshot). " +
                "Change q=example to any title. This is the Usenet " +
                "Search diagnostic."
        )
        button("Copy debug search URL", 8) {
            copyText(
                "PT Bridge debug search URL",
                debugSearchUrl(),
                "Debug search URL copied"
            )
        }
        label("Last stream debug URL (most recent item request)", 10)
        lastDebugUrlText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(lastDebugUrlText, 4)

        label("Recent requests", 18)
        logText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(logText, 4)
        button("Copy log", 8) {
            val log = LogBuffer.snapshot().joinToString("\n")
            if (log.isEmpty()) {
                toast("Log is empty")
            } else {
                copyText("PT Bridge log", log, "Log copied")
            }
        }

        label("Last stream debug", 18)
        note(
            "Covers the PT Bridge addon only (most recent item " +
                "request). For Usenet Search, use the debug search " +
                "URL above and the Recent requests log."
        )
        lastStreamText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        add(lastStreamText, 4)
        button("Copy last stream debug", 8) {
            val diag = BridgeLogic.lastStreamDiag
            if (diag == null) {
                toast("No stream request yet")
            } else {
                copyText(
                    "PT Bridge last stream debug",
                    diag.toJson().toString(2),
                    "Last stream debug copied"
                )
            }
        }

        note("PT Bridge ${BridgeLogic.VERSION}")

        mainScroll = ScrollView(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        mainScroll.addView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        outer.addView(
            mainScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        setContentView(outer)
    }

    // ------------------------------------------------------------------
    // Indexer list UI
    // ------------------------------------------------------------------

    /**
     * Every indexer is a visible row on the main screen — presets
     * (NZBFinder, Usenet-Crawler, Althub, DrunkenSlug) always,
     * customs as added.
     * Each row: name + Edit/Delete, inline API key, then one sub-row
     * per addon (Search / PT Bridge) with its own toggle, category
     * field and status line. Inline fields are read back by
     * saveSettings(); toggles persist immediately.
     */
    /**
     * Rebuilding rows changes content height; without this the
     * ScrollView snaps to a new position (the reported scroll bug).
     * Restore the exact scroll offset after layout.
     */
    private fun preserveScroll(block: () -> Unit) {
        if (!::mainScroll.isInitialized) {
            block()
            return
        }
        val y = mainScroll.scrollY
        block()
        mainScroll.post { mainScroll.scrollTo(0, y) }
    }

    private fun refreshIndexerRows() = preserveScroll {
        indexerListLayout.removeAllViews()
        indexerKeyFields.clear()
        indexerSearchCategoryFields.clear()
        indexerBridgeCategoryFields.clear()
        indexerSearchStatusTexts.clear()
        indexerBridgeStatusTexts.clear()
        indexerBrowseStatusTexts.clear()
        for (indexer in prefs.indexers()) {
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }

            // Line 1: name/host, edit, delete (custom only).
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val host = indexer.apiUrl
                .removePrefix("https://").removePrefix("http://")
            val nameText = TextView(this).apply {
                text = "${indexer.name}\n$host"
                textSize = 14f
            }
            topRow.addView(
                nameText,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            fun smallButton(text: String, onClick: () -> Unit) {
                val b = Button(this).apply {
                    this.text = text
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener { onClick() }
                }
                topRow.addView(b)
            }
            smallButton("Edit") { showIndexerDialog(indexer.id) }
            if (!indexer.isPreset) {
                smallButton("Delete") { confirmDeleteIndexer(indexer) }
            }
            block.addView(topRow)

            // Line 2: inline API key (shared by both addons).
            val keyField = EditText(this).apply {
                hint = "${indexer.name} API key"
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
                setText(indexer.apiKey)
                textSize = 13f
            }
            indexerKeyFields[indexer.id] = keyField
            block.addView(
                keyField,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            // Lines 3-4: one sub-row per addon.
            fun addonRow(
                label: String,
                enabled: Boolean,
                category: String,
                categoryHint: String,
                onToggle: (Indexer, Boolean) -> Unit,
                categoryFields: HashMap<String, EditText>,
                statusTexts: HashMap<String, TextView>
            ) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val labelText = TextView(this).apply {
                    text = label
                    textSize = 13f
                }
                row.addView(
                    labelText,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                val catLabel = TextView(this).apply {
                    text = "cat "
                    textSize = 12f
                    alpha = 0.75f
                }
                row.addView(catLabel)
                val categoryField = EditText(this).apply {
                    hint = categoryHint
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    isSingleLine = true
                    setText(category)
                    textSize = 13f
                }
                categoryFields[indexer.id] = categoryField
                row.addView(
                    categoryField,
                    LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT)
                )
                val toggle = Switch(this)
                toggle.isChecked = enabled
                toggle.setOnCheckedChangeListener { _, isChecked ->
                    // Persist inline edits too, so toggling never
                    // loses a key/category typed but not yet saved.
                    saveInlineIndexerFields()
                    val list = prefs.indexers().toMutableList()
                    list.firstOrNull { it.id == indexer.id }?.let {
                        onToggle(it, isChecked)
                    }
                    prefs.saveIndexers(list)
                    updateSourceStatusTexts()
                    if (isChecked && indexer.apiKey.trim().isEmpty() &&
                        indexerKeyFields[indexer.id]?.text?.toString()?.trim()
                            .isNullOrEmpty()
                    ) {
                        toast("${indexer.name} has no API key yet — paste it in its row")
                    }
                }
                row.addView(toggle)
                block.addView(row)

                val statusText = TextView(this).apply {
                    textSize = 12f
                    alpha = 0.8f
                }
                statusTexts[indexer.id] = statusText
                block.addView(statusText)
            }

            addonRow(
                label = "Search addon",
                enabled = indexer.searchEnabled,
                category = indexer.searchCategory,
                categoryHint = "all",
                onToggle = { it, checked -> it.searchEnabled = checked },
                categoryFields = indexerSearchCategoryFields,
                statusTexts = indexerSearchStatusTexts
            )
            addonRow(
                label = "PT Bridge",
                enabled = indexer.bridgeEnabled,
                category = indexer.bridgeCategory,
                categoryHint = "6000",
                onToggle = { it, checked -> it.bridgeEnabled = checked },
                categoryFields = indexerBridgeCategoryFields,
                statusTexts = indexerBridgeStatusTexts
            )

            // Line 5: browse catalog toggle (category tree in
            // Discover/Home; no category field — the genre
            // dropdown in the client picks the category).
            val browseRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val browseLabel = TextView(this).apply {
                text = "Browse catalog"
                textSize = 13f
            }
            browseRow.addView(
                browseLabel,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            )
            val browseToggle = Switch(this)
            browseToggle.isChecked = indexer.browseEnabled
            browseToggle.setOnCheckedChangeListener { _, isChecked ->
                saveInlineIndexerFields()
                val list = prefs.indexers().toMutableList()
                list.firstOrNull { it.id == indexer.id }?.let {
                    it.browseEnabled = isChecked
                }
                prefs.saveIndexers(list)
                if (isChecked) {
                    BridgeLogic.refreshCapsAsync(prefs)
                    if (indexer.apiKey.trim().isEmpty() &&
                        indexerKeyFields[indexer.id]?.text?.toString()?.trim()
                            .isNullOrEmpty()
                    ) {
                        toast(
                            "${indexer.name} has no API key yet — " +
                                "paste it in its row"
                        )
                    } else {
                        toast(
                            "Browse catalog on — restart the client or " +
                                "remove and re-add the Usenet Search " +
                                "addon once so it refreshes the manifest"
                        )
                    }
                }
                updateSourceStatusTexts()
            }
            browseRow.addView(browseToggle)
            block.addView(browseRow)
            val browseStatusText = TextView(this).apply {
                textSize = 12f
                alpha = 0.8f
            }
            indexerBrowseStatusTexts[indexer.id] = browseStatusText
            block.addView(browseStatusText)

            // Line 6: grab toggle. Off = browse/search only;
            // streams resolve via other grab-enabled indexers.
            val grabRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val grabLabel = TextView(this).apply {
                text = "Grab NZBs"
                textSize = 13f
            }
            grabRow.addView(
                grabLabel,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            )
            val grabToggle = Switch(this)
            grabToggle.isChecked = indexer.grabEnabled
            grabToggle.setOnCheckedChangeListener { _, isChecked ->
                saveInlineIndexerFields()
                val list = prefs.indexers().toMutableList()
                list.firstOrNull { it.id == indexer.id }?.let {
                    it.grabEnabled = isChecked
                }
                prefs.saveIndexers(list)
                if (!isChecked) {
                    toast(
                        "${indexer.name} is browse/search only — " +
                            "streams resolve via other indexers"
                    )
                }
            }
            grabRow.addView(grabToggle)
            block.addView(grabRow)

            if (indexer.id == "drunkenslug") {
                val dsNote = TextView(this).apply {
                    text = "Browse/search only on the free tier — " +
                        "streams resolve via other indexers. Paste " +
                        "your API key, keep Browse on, and its " +
                        "categories appear in Discover/Home."
                    textSize = 12f
                    alpha = 0.8f
                }
                block.addView(dsNote)
            }

            if (indexer.id == "althub") {
                val althubNote = TextView(this).apply {
                    text = "Category 6000 is not available on this " +
                        "indexer — its PT Bridge searches return zero; " +
                        "leave that switch off. Search with blank " +
                        "category covers other titles."
                    textSize = 12f
                    alpha = 0.8f
                }
                block.addView(althubNote)
            }

            indexerListLayout.addView(
                block,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        updateSourceStatusTexts()
    }

    /** Persist inline key/category edits without rebuilding the rows. */
    private fun saveInlineIndexerFields() {
        if (indexerKeyFields.isEmpty()) return
        val list = prefs.indexers().toMutableList()
        var changed = false
        for (indexer in list) {
            val key = indexerKeyFields[indexer.id]?.text?.toString()?.trim()
            val searchCategory =
                indexerSearchCategoryFields[indexer.id]?.text?.toString()?.trim()
            val bridgeCategory =
                indexerBridgeCategoryFields[indexer.id]?.text?.toString()?.trim()
            if (key != null && key != indexer.apiKey) {
                indexer.apiKey = key
                changed = true
            }
            if (searchCategory != null && searchCategory != indexer.searchCategory) {
                indexer.searchCategory = searchCategory
                changed = true
            }
            if (bridgeCategory != null && bridgeCategory != indexer.bridgeCategory) {
                indexer.bridgeCategory = bridgeCategory
                changed = true
            }
        }
        if (changed) {
            prefs.saveIndexers(list)
            list.firstOrNull { it.id == "nzbfinder" }?.let {
                prefs.nzbFinderKey = it.apiKey
            }
        }
    }

    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    /**
     * Refresh the per-source, per-addon status lines from
     * BridgeLogic's last outcomes. Called by the 1s refresher; it
     * only writes text that actually changed and never rebuilds
     * rows, so scrolling and inline editing are never disturbed.
     */
    private fun updateSourceStatusTexts() {
        val byId = prefs.indexers().associateBy { it.id }
        fun update(
            texts: HashMap<String, TextView>,
            addon: String,
            enabledOf: (Indexer) -> Boolean
        ) {
            for ((id, textView) in texts) {
                val indexer = byId[id]
                val typedKey = indexerKeyFields[id]?.text?.toString()?.trim()
                setTextIfChanged(
                    textView,
                    when {
                        indexer == null -> ""
                        typedKey.isNullOrEmpty() &&
                            indexer.apiKey.trim().isEmpty() ->
                            "Status: not configured — no key"
                        !enabledOf(indexer) -> "Status: switched off"
                        else -> "Status: " + statusLine(id, addon)
                    }
                )
            }
        }
        update(indexerSearchStatusTexts, "search") { it.searchEnabled }
        update(indexerBridgeStatusTexts, "bridge") { it.bridgeEnabled }
        // Browse status: toggle state + loaded category count.
        for ((id, textView) in indexerBrowseStatusTexts) {
            val indexer = byId[id]
            val typedKey = indexerKeyFields[id]?.text?.toString()?.trim()
            setTextIfChanged(
                textView,
                when {
                    indexer == null -> ""
                    typedKey.isNullOrEmpty() &&
                        indexer.apiKey.trim().isEmpty() ->
                        "Status: not configured — no key"
                    !indexer.browseEnabled -> "Status: switched off"
                    else -> {
                        val count = BridgeLogic
                            .cachedCapsCategoryCount(prefs, id)
                        if (count != null) {
                            "Status: $count categories loaded — " +
                                "pick one in Discover/Home"
                        } else {
                            "Status: categories load on Save/start"
                        }
                    }
                }
            )
        }
        if (::easynewsStatusText.isInitialized) {
            setTextIfChanged(
                easynewsStatusText,
                when {
                    !prefs.easynewsEnabled -> "Status: switched off"
                    prefs.easynewsUsername.trim().isEmpty() ||
                        prefs.easynewsPassword.isEmpty() ->
                        "Status: not configured — enter username and password, then Save"
                    else -> "Status: " + statusLine(Easynews.SOURCE_ID, "search")
                }
            )
        }
    }

    private fun statusLine(sourceId: String, addon: String): String {
        val status = BridgeLogic.statusOf(sourceId, addon)
            ?: return "not searched yet"
        val ageMs = System.currentTimeMillis() - status.first
        val age = when {
            ageMs < 60_000 -> "just now"
            ageMs < 60 * 60_000 -> "${ageMs / 60_000}m ago"
            else -> "${ageMs / (60 * 60_000)}h ago"
        }
        return "${status.second} · $age"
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
        dialogLabel("Search addon category (empty = all categories)")
        val searchCategoryField = dialogField(
            "all",
            existing?.searchCategory ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        val searchSwitch = Switch(this).apply {
            text = "Enabled for Search addon"
            isChecked = existing?.searchEnabled ?: true
            setPadding(0, dp(8), 0, 0)
        }
        layout.addView(searchSwitch)
        dialogLabel(
            if (existing?.id == "althub") {
                "PT Bridge category (6000 not available on this indexer)"
            } else {
                "PT Bridge category"
            }
        )
        val bridgeCategoryField = dialogField(
            "6000",
            existing?.bridgeCategory ?: "6000",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        val bridgeSwitch = Switch(this).apply {
            text = "Enabled for PT Bridge"
            isChecked = existing?.bridgeEnabled ?: true
            setPadding(0, dp(8), 0, 0)
        }
        layout.addView(bridgeSwitch)
        val browseSwitch = Switch(this).apply {
            text = "Browse catalog (categories in Discover/Home)"
            isChecked = existing?.browseEnabled ?: true
            setPadding(0, dp(8), 0, 0)
        }
        layout.addView(browseSwitch)
        val grabSwitch = Switch(this).apply {
            text = "Grab NZBs from this indexer"
            isChecked = existing?.grabEnabled ?: true
            setPadding(0, dp(8), 0, 0)
        }
        layout.addView(grabSwitch)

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
                        this.searchCategory = searchCategoryField.text.toString().trim()
                        this.searchEnabled = searchSwitch.isChecked
                        this.bridgeCategory = bridgeCategoryField.text.toString().trim()
                        this.bridgeEnabled = bridgeSwitch.isChecked
                        this.browseEnabled = browseSwitch.isChecked
                        this.grabEnabled = grabSwitch.isChecked
                    }
                } else {
                    list.add(
                        Indexer(
                            id = newIndexerId(name, list),
                            name = name,
                            apiUrl = apiUrl,
                            apiKey = apiKeyField.text.toString().trim(),
                            searchEnabled = searchSwitch.isChecked,
                            searchCategory = searchCategoryField.text.toString().trim(),
                            bridgeEnabled = bridgeSwitch.isChecked,
                            bridgeCategory = bridgeCategoryField.text.toString().trim(),
                            browseEnabled = browseSwitch.isChecked,
                            grabEnabled = grabSwitch.isChecked
                        )
                    )
                }
                prefs.saveIndexers(list)
                // URL/key may have changed: reload the category tree.
                BridgeLogic.refreshCapsAsync(prefs, force = true)
                if (existing?.id == "nzbfinder") {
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
                refreshIndexerRows()
                toast("Deleted ${indexer.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------
    // NNTP provider list UI (fallback order: first = primary)
    // ------------------------------------------------------------------

    private fun refreshProviderRows() = preserveScroll {
        providerListLayout.removeAllViews()
        val providers = prefs.nntpProviders()
        if (providers.isEmpty()) {
            providerListLayout.addView(TextView(this).apply {
                text = "No providers yet. Add one if you play in NuVio."
                textSize = 13f
                alpha = 0.75f
                setPadding(0, dp(4), 0, dp(4))
            })
            return@preserveScroll
        }
        providers.forEachIndexed { index, provider ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val parsed = NntpConfig.parse(provider.serverString).server
            val detail = when {
                parsed == null -> "not usable yet — tap Edit"
                parsed.username == "user" && parsed.password == "pass" ->
                    "${parsed.host}:${parsed.port} · replace user:pass with your login"
                else -> "${parsed.host}:${parsed.port} · ${parsed.connections} conn"
            }
            val orderLabel = if (index == 0) "primary" else "fallback ${index}"
            val nameText = TextView(this).apply {
                text = "${index + 1}. ${provider.name} ($orderLabel)\n$detail"
                textSize = 14f
            }
            row.addView(
                nameText,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            fun smallButton(text: String, enabled: Boolean, onClick: () -> Unit) {
                val b = Button(this).apply {
                    this.text = text
                    isEnabled = enabled
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener { onClick() }
                }
                row.addView(b)
            }
            smallButton("↑", index > 0) { moveProvider(provider.id, -1) }
            smallButton("↓", index < providers.lastIndex) { moveProvider(provider.id, 1) }
            val toggle = Switch(this)
            toggle.isChecked = provider.enabled
            toggle.setOnCheckedChangeListener { _, isChecked ->
                val list = prefs.nntpProviders().toMutableList()
                list.firstOrNull { it.id == provider.id }?.enabled = isChecked
                prefs.saveNntpProviders(list)
            }
            row.addView(toggle)
            smallButton("Edit", true) { showProviderDialog(provider.id, null) }
            smallButton("Delete", true) { confirmDeleteProvider(provider) }
            providerListLayout.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun moveProvider(id: String, delta: Int) {
        val list = prefs.nntpProviders().toMutableList()
        val from = list.indexOfFirst { it.id == id }
        val to = from + delta
        if (from < 0 || to !in list.indices) return
        val item = list.removeAt(from)
        list.add(to, item)
        prefs.saveNntpProviders(list)
        refreshProviderRows()
    }

    private fun onAddProvider() {
        val presets = NntpProvider.presets()
        val choices = presets.map { it.name } + "Custom provider…"
        AlertDialog.Builder(this)
            .setTitle("Add NNTP provider")
            .setItems(choices.toTypedArray()) { _, which ->
                if (which < presets.size) {
                    showProviderDialog(null, presets[which])
                } else {
                    showProviderDialog(null, null)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Edit a provider by id, or create one (from a preset template when
     * given). The dialog carries its own Test button: it proves the
     * entered string + account against the real server from this phone.
     * The password is never shown in results or logs.
     */
    private fun showProviderDialog(providerId: String?, preset: NntpProvider?) {
        val existing = providerId?.let { id ->
            prefs.nntpProviders().firstOrNull { it.id == id }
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
            "e.g. Tweaknews", existing?.name ?: preset?.name ?: "",
            InputType.TYPE_CLASS_TEXT
        )
        dialogLabel("Server (replace user:pass with your login)")
        val serverField = dialogField(
            "nntps://user:pass@news.example.com:563/10",
            existing?.serverString ?: preset?.serverString ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        val statusText = TextView(this).apply {
            textSize = 13f
            visibility = android.view.View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val testButton = Button(this).apply { text = "Test this provider" }
        layout.addView(testButton)
        layout.addView(statusText)
        val enabledSwitch = Switch(this).apply {
            text = "Enabled"
            isChecked = existing?.enabled ?: true
            setPadding(0, dp(12), 0, 0)
        }
        layout.addView(enabledSwitch)

        fun showStatus(text: String, isError: Boolean) {
            statusText.text = text
            statusText.setTextColor(if (isError) 0xFFB00020.toInt() else defaultTextColor)
            statusText.visibility =
                if (text.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }

        testButton.setOnClickListener {
            val parse = NntpConfig.parse(serverField.text.toString())
            val server = parse.server
            when {
                server == null -> showStatus(
                    parse.error?.let { "Not usable yet: $it" }
                        ?: "Enter a server first, e.g. ${NntpConfig.EXAMPLE}",
                    isError = true
                )
                server.username == "user" && server.password == "pass" -> showStatus(
                    "Replace user:pass in the server string with your real " +
                        "provider login first.",
                    isError = true
                )
                else -> {
                    serverField.setText(server.toUrl())
                    testButton.isEnabled = false
                    showStatus(
                        "Testing connection to ${server.host}:${server.port}…",
                        isError = false
                    )
                    Thread {
                        val result = NntpConfig.test(server)
                        handler.post {
                            if (isFinishing) return@post
                            testButton.isEnabled = true
                            val prefix = if (parse.notes.isEmpty()) {
                                ""
                            } else {
                                parse.notes.joinToString("\n") + "\n"
                            }
                            showStatus(prefix + result.message, isError = !result.ok)
                            LogBuffer.add(
                                "NNTP test ${server.scheme}://${server.host}:" +
                                    "${server.port} -> " +
                                    if (result.ok) "OK" else "failed"
                            )
                        }
                    }.start()
                }
            }
        }

        val scroll = ScrollView(this)
        scroll.addView(layout)

        AlertDialog.Builder(this)
            .setTitle(
                when {
                    existing != null -> "Edit ${existing.name}"
                    preset != null -> "Add ${preset.name}"
                    else -> "Custom NNTP provider"
                }
            )
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val name = nameField.text.toString().trim()
                val rawServer = serverField.text.toString()
                if (name.isEmpty()) {
                    toast("Name is required")
                    return@setPositiveButton
                }
                // Store canonical when valid; keep as entered when not,
                // so it can be fixed — streams skip unusable entries.
                val parse = NntpConfig.parse(rawServer)
                val stored = parse.server?.toUrl() ?: rawServer.trim()
                val list = prefs.nntpProviders().toMutableList()
                if (existing != null) {
                    list.firstOrNull { it.id == existing.id }?.apply {
                        this.name = name
                        this.serverString = stored
                        this.enabled = enabledSwitch.isChecked
                    }
                } else {
                    // Reuse the preset id when free, so rows stay stable.
                    val id = if (preset != null && list.none { it.id == preset.id }) {
                        preset.id
                    } else {
                        newProviderId(name, list)
                    }
                    list.add(NntpProvider(id, name, stored, enabledSwitch.isChecked))
                }
                prefs.saveNntpProviders(list)
                refreshProviderRows()
                val server = parse.server
                toast(
                    when {
                        server == null ->
                            "Saved $name — but the server string is not usable yet"
                        server.username == "user" && server.password == "pass" ->
                            "Saved $name — replace user:pass with your login"
                        parse.notes.isNotEmpty() ->
                            "Saved $name (${parse.notes.joinToString("; ")})"
                        else -> "Saved $name"
                    }
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteProvider(provider: NntpProvider) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${provider.name}?")
            .setMessage("Its login is removed from this phone. You can add it again later.")
            .setPositiveButton("Delete") { _, _ ->
                val list = prefs.nntpProviders().filter { it.id != provider.id }
                prefs.saveNntpProviders(list)
                refreshProviderRows()
                toast("Deleted ${provider.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    private fun loadSettings() {
        loadingSettings = true
        try {
        val base = prefs.sourceBase
        sourceField.setText(if (base.isEmpty()) "" else "$base/manifest.json")
        secondSourceField.setText(
            prefs.secondSourceBases()
                .joinToString("\n") { "$it/manifest.json" }
        )
        BridgeLogic.cachedPartCount()?.let { count ->
            if (count > 0) secondSourceStatus.text = "$count part(s) found."
        }
        easynewsUserField.setText(prefs.easynewsUsername)
        easynewsPassField.setText(prefs.easynewsPassword)
        easynewsSwitch.isChecked = prefs.easynewsEnabled
        portField.setText(prefs.port.toString())
        autostartSwitch.isChecked = prefs.autostart
        } finally {
            loadingSettings = false
        }
    }

    private fun saveSettings() {
        // Inline indexer key/category fields are the editors now.
        saveInlineIndexerFields()
        // Load browse category trees now, so the next search
        // manifest declares each indexer's real categories.
        BridgeLogic.refreshCapsAsync(prefs)

        prefs.sourceBase = normalizeSourceBase(sourceField.text.toString())
        prefs.saveSecondSourceBases(
            secondSourceField.text.toString()
                .split('\n')
                .map { normalizeSourceBase(it) }
                .filter { it.isNotEmpty() }
        )
        // Learn the declared item families now, so the next Bridge
        // manifest the client fetches already includes them all.
        BridgeLogic.refreshDeclaredAsync(prefs) { count ->
            handler.post {
                secondSourceStatus.text = if (count > 0) {
                    "$count part(s) found. Restart the client or " +
                        "remove and re-add the Bridge addon once so " +
                        "it refreshes the manifest."
                } else {
                    ""
                }
            }
        }

        prefs.easynewsUsername = easynewsUserField.text.toString().trim()
        prefs.easynewsPassword = easynewsPassField.text.toString().trim()
        prefs.easynewsEnabled = easynewsSwitch.isChecked

        val port = portField.text.toString().trim().toIntOrNull()
        prefs.port = if (port != null && port in 1024..65535) port else Prefs.DEFAULT_PORT
        portField.setText(prefs.port.toString())
        prefs.autostart = autostartSwitch.isChecked
    }

    // ------------------------------------------------------------------
    // Settings export / import (Storage Access Framework)
    // ------------------------------------------------------------------

    private fun onExportSettings() {
        // Export what is on screen, not only what was last saved.
        saveSettings()
        refreshIndexerRows()
        refreshProviderRows()
        val snapshot = prefs.snapshotForExport()
        val passphrase = exportPassphraseField.text.toString()
        if (passphrase.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Export without a passphrase?")
                .setMessage(
                    "The file will contain all keys and passwords in " +
                        "plain text. Keep it private. Set a passphrase " +
                        "first if you want it encrypted."
                )
                .setPositiveButton("Export plain file") { _, _ ->
                    prepareExport(snapshot, null)
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            val chars = passphrase.toCharArray()
            exportPassphraseField.setText("")
            prepareExport(snapshot, chars)
        }
    }

    private fun prepareExport(
        snapshot: SettingsSnapshot,
        passphrase: CharArray?
    ) {
        transferStatusText.text = "Preparing settings file…"
        Thread {
            try {
                val text = SettingsTransfer.exportJson(snapshot, passphrase)
                handler.post {
                    pendingExportText = text
                    pendingExportEncrypted = passphrase != null
                    pendingExportSummary = snapshot.summary()
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "pt-bridge-settings.json")
                    }
                    try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(intent, REQUEST_EXPORT_SETTINGS)
                        transferStatusText.text =
                            "Choose where to save the settings file."
                    } catch (e: Exception) {
                        pendingExportText = null
                        transferStatusText.text =
                            "No file app is available for saving."
                        toast("No file app is available for saving")
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    transferStatusText.text =
                        "Export failed: ${e.message ?: "unknown error"}"
                    LogBuffer.add("Settings export failed")
                }
            } finally {
                passphrase?.fill('\u0000')
            }
        }.start()
    }

    private fun onImportSettings() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/json",
                    "text/plain",
                    "application/octet-stream"
                )
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_IMPORT_SETTINGS)
            transferStatusText.text = "Choose a settings file to import."
        } catch (e: Exception) {
            transferStatusText.text = "No file app is available for opening."
            toast("No file app is available for opening")
        }
    }

    @Deprecated("Storage Access Framework result; no AndroidX in this app")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        when (requestCode) {
            REQUEST_EXPORT_SETTINGS -> {
                val text = pendingExportText
                val encrypted = pendingExportEncrypted
                val summary = pendingExportSummary
                pendingExportText = null
                pendingExportSummary = ""
                if (resultCode != RESULT_OK || uri == null || text == null) {
                    transferStatusText.text = "Export cancelled."
                    return
                }
                Thread {
                    try {
                        val out = contentResolver.openOutputStream(uri, "wt")
                            ?: throw IllegalStateException("could not open file")
                        out.use {
                            it.write(text.toByteArray(Charsets.UTF_8))
                            it.flush()
                        }
                        handler.post {
                            transferStatusText.text =
                                "Settings exported (${if (encrypted) "encrypted" else "plain"}): $summary."
                            LogBuffer.add(
                                "Settings exported " +
                                    "(${if (encrypted) "encrypted" else "plain"}; $summary)"
                            )
                            toast("Settings exported")
                        }
                    } catch (e: Exception) {
                        handler.post {
                            transferStatusText.text =
                                "Export failed: ${e.message ?: "could not write file"}"
                            LogBuffer.add("Settings export failed")
                        }
                    }
                }.start()
            }
            REQUEST_IMPORT_SETTINGS -> {
                if (resultCode != RESULT_OK || uri == null) {
                    transferStatusText.text = "Import cancelled."
                    return
                }
                transferStatusText.text = "Reading settings file…"
                Thread {
                    try {
                        val input = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("could not open file")
                        val bytes = input.use { stream ->
                            val buffer = java.io.ByteArrayOutputStream()
                            val chunk = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val read = stream.read(chunk)
                                if (read < 0) break
                                total += read
                                if (total > MAX_IMPORT_BYTES) {
                                    throw SettingsTransferException(
                                        "That settings file is too large."
                                    )
                                }
                                buffer.write(chunk, 0, read)
                            }
                            buffer.toByteArray()
                        }
                        handler.post {
                            pendingImportText =
                                String(bytes, Charsets.UTF_8)
                            parsePendingImport(null)
                        }
                    } catch (e: Exception) {
                        handler.post {
                            transferStatusText.text =
                                "Import failed: ${e.message ?: "could not read file"}"
                            LogBuffer.add("Settings import failed")
                        }
                    }
                }.start()
            }
        }
    }

    private fun parsePendingImport(passphrase: CharArray?) {
        val text = pendingImportText ?: return
        transferStatusText.text = "Checking settings file…"
        Thread {
            try {
                val parsed = SettingsTransfer.parseImport(text, passphrase)
                handler.post { confirmImport(parsed) }
            } catch (e: SettingsPassphraseRequiredException) {
                handler.post {
                    promptImportPassphrase(
                        "This settings file is encrypted. Enter its passphrase."
                    )
                }
            } catch (e: SettingsTransferException) {
                handler.post {
                    if (passphrase != null &&
                        e.message?.startsWith("Wrong passphrase") == true
                    ) {
                        promptImportPassphrase(e.message!!)
                    } else {
                        pendingImportText = null
                        transferStatusText.text = "Import failed: ${e.message}"
                        LogBuffer.add("Settings import failed")
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    pendingImportText = null
                    transferStatusText.text =
                        "Import failed: ${e.message ?: "unknown error"}"
                    LogBuffer.add("Settings import failed")
                }
            } finally {
                passphrase?.fill('\u0000')
            }
        }.start()
    }

    private fun promptImportPassphrase(message: String) {
        val field = EditText(this).apply {
            hint = "Passphrase"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val padding = dp(20)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(8), padding, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Encrypted settings file")
            .setMessage(message)
            .setView(container)
            .setPositiveButton("Continue") { _, _ ->
                parsePendingImport(field.text.toString().toCharArray())
            }
            .setNegativeButton("Cancel") { _, _ ->
                pendingImportText = null
                transferStatusText.text = "Import cancelled."
            }
            .show()
    }

    private fun confirmImport(parsed: ParsedSettingsImport) {
        val summary = parsed.snapshot.summary()
        AlertDialog.Builder(this)
            .setTitle("Import these settings?")
            .setMessage(
                "File exported ${parsed.exportedAt} " +
                    "(${if (parsed.encrypted) "encrypted" else "plain"}).\n\n" +
                    "$summary.\n\n" +
                    "This replaces the current settings, including " +
                    "keys, passwords, source URLs and token."
            )
            .setPositiveButton("Import and replace") { _, _ ->
                applyImportedSettings(parsed)
            }
            .setNegativeButton("Cancel") { _, _ ->
                pendingImportText = null
                transferStatusText.text = "Import cancelled."
            }
            .show()
    }

    private fun applyImportedSettings(parsed: ParsedSettingsImport) {
        val wasRunning = BridgeService.running
        val summary = parsed.snapshot.summary()
        pendingImportText = null
        if (!prefs.applyImportedSettings(parsed.snapshot)) {
            transferStatusText.text = "Import failed: settings could not be saved."
            LogBuffer.add("Settings import failed")
            return
        }
        BridgeLogic.clearSettingsCaches()
        loadSettings()
        refreshIndexerRows()
        refreshProviderRows()
        refreshStatus()
        // Imported indexers may point elsewhere: reload category
        // trees rather than trusting the previous setup's cache.
        BridgeLogic.refreshCapsAsync(prefs, force = true)
        BridgeLogic.refreshDeclaredAsync(prefs) { count ->
            handler.post {
                if (count > 0) {
                    secondSourceStatus.text = "$count part(s) found."
                }
            }
        }
        if (wasRunning) {
            BridgeService.restart(this)
            handler.postDelayed({ refreshStatus() }, 800)
        }
        transferStatusText.text =
            "Settings imported: $summary." +
                (if (wasRunning) " Server restarted." else "")
        LogBuffer.add(
            "Settings imported " +
                "(${if (parsed.encrypted) "encrypted" else "plain"}; " +
                "$summary; server " +
                "${if (wasRunning) "restarted" else "not running"})"
        )
        toast("Settings imported")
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

    // Loopback variants for running the client on this same phone.
    // The server binds all interfaces, so 127.0.0.1 reaches it with
    // no Wi-Fi involved; other devices still use the LAN address.
    private fun loopbackBaseUrl(): String {
        val port = if (BridgeService.running) BridgeService.runningPort else prefs.port
        return "http://127.0.0.1:$port/${prefs.token()}"
    }

    private fun loopbackBridgeManifestUrl(): String =
        "${loopbackBaseUrl()}/manifest.json"

    private fun loopbackSearchManifestUrl(): String =
        "${loopbackBaseUrl()}/search/manifest.json"

    // Debug URLs use the LAN address when there is one, else
    // loopback — so they are always shown and copyable, including
    // same-device use with Wi-Fi off.
    private fun debugBaseUrl(): String = baseUrl() ?: loopbackBaseUrl()

    private fun debugSearchUrl(): String =
        "${debugBaseUrl()}/debug/search?q=example"

    private fun lastDebugUrl(): String =
        "${debugBaseUrl()}/debug/last.json"

    private fun copyText(clipLabel: String, text: String, toastText: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(clipLabel, text))
        toast(toastText)
    }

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
        // Write only on change: this runs every second, and needless
        // text writes relayout the page and can snap the scroll
        // position / disturb a field being edited.
        setTextIfChanged(
            statusText,
            if (BridgeService.running) {
                "● Running" + if (ip != null) " at $ip:$port" else " on port $port (no Wi-Fi IP found)"
            } else {
                "○ Stopped"
            }
        )
        setTextIfChanged(
            startStopButton,
            if (BridgeService.running) "Stop server" else "Start server"
        )

        val noWifi = "Connect this phone to Wi-Fi to see the URL (port $port)"
        setTextIfChanged(bridgeUrlText, bridgeManifestUrl() ?: noWifi)
        setTextIfChanged(searchUrlText, searchManifestUrl() ?: noWifi)
        setTextIfChanged(bridgeLoopbackUrlText, loopbackBridgeManifestUrl())
        setTextIfChanged(searchLoopbackUrlText, loopbackSearchManifestUrl())
        setTextIfChanged(debugUrlText, debugSearchUrl())
        setTextIfChanged(lastDebugUrlText, lastDebugUrl())

        val log = LogBuffer.snapshot().joinToString("\n")
        val shown = if (log.isEmpty()) "(no requests yet)" else log
        val lastShown = BridgeLogic.lastStreamSummary()
            ?: "(no stream request yet)"
        if (shown != lastLogShown || lastShown != lastStreamShown) {
            lastLogShown = shown
            lastStreamShown = lastShown
            // Preserve scroll: log growth at the bottom must not
            // yank the page while he is reading settings above it.
            val y = if (::mainScroll.isInitialized) mainScroll.scrollY else 0
            logText.text = shown
            lastStreamText.text = lastShown
            if (::mainScroll.isInitialized) {
                mainScroll.post { mainScroll.scrollTo(0, y) }
            }
        }

        updateSourceStatusTexts()
    }
    private companion object {
        const val REQUEST_EXPORT_SETTINGS = 2001
        const val REQUEST_IMPORT_SETTINGS = 2002
        const val MAX_IMPORT_BYTES = 2_000_000
    }

}
