package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** v1.0.0: the Settings tab. v1.3.12 icon task (§6): rebuilt — five sections
 *  (Appearance, Chat & Model, Search, Data & Backup, About) with Advanced at
 *  the bottom collapsed by default, one consistent row pattern (vector icon +
 *  title + dim subtitle + control), real Switches instead of ON/OFF text,
 *  single-choice dialogs instead of cycling buttons, a search box that
 *  filters rows, persisted collapse state, and a red-bordered danger card.
 *  No setting was removed or renamed. */
class SettingsActivity : Activity() {

    private lateinit var sysEt: EditText
    private lateinit var defaultSub: TextView
    private lateinit var catalogSub: TextView

    private val reqExport = 41
    private val reqImport = 42

    /** v1.3.12 §6.1: collapse state survives rotation and restart. */
    private val prefs by lazy { getSharedPreferences("lc_settings_ui", MODE_PRIVATE) }
    private val collapsed = LinkedHashSet<String>()
    /** v1.3.12 §6.7: every filterable row registers (view, searchable text). */
    private val allRows = ArrayList<Pair<View, String>>()
    private val sections = LinkedHashMap<String, Pair<LinearLayout, LinearLayout>>()
    private var cur: LinearLayout? = null
    private lateinit var qualityRow: LinearLayout
    private lateinit var compRow: LinearLayout
    private lateinit var provRow: LinearLayout
    private lateinit var dateRow: LinearLayout
    // P2 part2 #25: rows whose subtitle describes the switch state.
    private lateinit var speedRow: LinearLayout
    private lateinit var deepRow: LinearLayout
    private var promptOpen = false
    private lateinit var promptCard: LinearLayout

    /** v1.3.12 §6.6: system-prompt auto-save on text change, debounced. */
    private val saveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val saveRun = Runnable {
        val t = sysEt.text.toString()
        if (t != Store.settings.systemPrompt) {
            Store.settings.systemPrompt = t
            Store.saveNowAsync()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TraceLog.init(this)
        TraceLog.log("activity", "SettingsActivity onCreate")
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        loadCollapsed()
        buildUi()
    }

    private fun loadCollapsed() {
        collapsed.clear()
        for ((name, pair) in sectionNames) if (isCollapsed(name)) collapsed.add(name)
        promptOpen = prefs.getBoolean("promptOpen", false)
    }

    /** §6.1: Advanced starts collapsed; every other section starts open. */
    private fun isCollapsed(name: String): Boolean =
        prefs.getBoolean("c_" + name, name == "Advanced")

    /** The five sections + Advanced, in display order. */
    private val sectionNames = linkedMapOf(
        "Appearance" to 1, "Chat & Model" to 2, "Search" to 3,
        "Data & Backup" to 4, "About" to 5, "Advanced" to 6)

    private fun section(text: String) {
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.background = Ui.round(Ui.SURFACE, 10f)
        head.minimumHeight = Ui.dp(this, 48)
        head.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        val chevron = ChevronIcon(this)
        chevron.tint = Ui.DIM
        chevron.up = text !in collapsed
        head.addView(chevron, LinearLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16)))
        val t = Ui.tv(this, text, 13f, Ui.TEXT)
        t.typeface = Typeface.DEFAULT_BOLD
        t.isAllCaps = true
        val tlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tlp.marginStart = Ui.dp(this, 10)
        head.addView(t, tlp)
        val hlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hlp.topMargin = Ui.dp(this, 14)
        host!!.addView(head, hlp)
        val cont = LinearLayout(this)
        cont.orientation = LinearLayout.VERTICAL
        cont.setPadding(0, Ui.dp(this, 6), 0, 0)
        cont.visibility = if (text in collapsed) View.GONE else View.VISIBLE
        host!!.addView(cont, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        head.setOnClickListener {
            if (cont.visibility == View.GONE) {
                cont.visibility = View.VISIBLE; chevron.up = true; collapsed.remove(text)
                prefs.edit().putBoolean("c_" + text, false).apply()
            } else {
                cont.visibility = View.GONE; chevron.up = false; collapsed.add(text)
                prefs.edit().putBoolean("c_" + text, true).apply()
            }
        }
        sections[text] = head to cont
        cur = cont
    }

    /** §6.7: hide rows that do not match; sections with nothing left hide too. */
    private fun applyFilter(raw: String) {
        val q = raw.trim().lowercase()
        for ((_, pair) in sections) pair.second.visibility = View.VISIBLE
        for ((v, text) in allRows)
            v.visibility = if (q.isEmpty() || text.lowercase().contains(q)) View.VISIBLE else View.GONE
        // P2-18: the prompt card's collapsed state is not filter state —
        // reassert it after the row loop instead of letting the filter or
        // the clear force it open.
        promptCard.visibility = if (promptOpen) View.VISIBLE else View.GONE
        for ((_, pair) in sections) {
            var visible = 0
            for (i in 0 until pair.second.childCount)
                if (pair.second.getChildAt(i).visibility == View.VISIBLE) visible++
            pair.first.visibility = if (visible == 0) View.GONE else View.VISIBLE
            pair.second.visibility = if (visible == 0) View.GONE else View.VISIBLE
        }
        if (q.isEmpty()) {
            for ((name, pair) in sections)
                pair.second.visibility = if (name in collapsed) View.GONE else View.VISIBLE
        }
    }

    /** §6.2: the one row pattern — vector icon, title, dim subtitle, control. */
    private fun row(icon: View, title: String, subtitle: String,
                    control: View? = null, onClick: (() -> Unit)? = null): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.background = Ui.round(Ui.SURFACE, 10f)
        r.minimumHeight = Ui.dp(this, 52)
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9))
        r.addView(icon, LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(Ui.dp(this, 12), 0, 0, 0)
        val t = Ui.tv(this, title, 14f, Ui.TEXT)
        col.addView(t)
        val s = Ui.tv(this, subtitle, 11f, Ui.DIM)
        col.addView(s)
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (control != null) r.addView(control)
        if (onClick != null) r.setOnClickListener { onClick() }
        r.tag = s   // the subtitle TextView, for dynamic updates after a change
        return r
    }

    /** Build + place + register a row in one step. */
    private fun addRow(icon: View, title: String, subtitle: String,
                       control: View? = null, onClick: (() -> Unit)? = null): LinearLayout {
        val r = row(icon, title, subtitle, control, onClick)
        add(r)
        allRows.add(r to (title + " " + subtitle))
        return r
    }

    private fun add(v: View, lp: ViewGroup.LayoutParams? = null) {
        val c = cur ?: host ?: return
        if (lp != null) c.addView(v, lp) else c.addView(v)
    }

    /** §6.3: a real Switch for every on/off setting. */
    private fun switch(initial: Boolean, onChange: (Boolean) -> Unit): Switch {
        val sw = Switch(this)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, c -> onChange(c) }
        return sw
    }

    /** §6.4: single-choice dialog listing ALL options, current one checked. */
    private fun choice(title: String, options: Array<String>, labels: Array<String>,
                       current: String, onPick: (String) -> Unit) {
        val checked = options.indexOf(current).coerceAtLeast(0)
        Dialogs.beautify(AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { d, w ->
                onPick(options[w]); d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show())
    }

    /** One free-text entry dialog for a key or URL; empty input clears it. */
    private fun keyDialog(title: String, current: String, onSave: (String) -> Unit) {
        val et = EditText(this)
        et.hint = "paste here — leave empty to clear"
        et.setText(current)
        Dialogs.beautify(AlertDialog.Builder(this)
            .setTitle(title)
            .setView(et)
            .setPositiveButton("Save") { _, _ -> onSave(et.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show())
    }

    private fun buildUi() {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Ui.BG)
        setContentView(scroll)
        EdgeToEdge.fit(scroll)
        Ui.statusBar(this)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 24))
        scroll.addView(root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        host = root

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        val back = ArrowBackIcon(this)
        back.tint = Ui.TEXT
        back.contentDescription = "Back"
        back.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12))
        back.setOnClickListener { finish() }
        bar.addView(back, LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)))
        val title = Ui.tv(this, "Settings", 18f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        bar.addView(title)
        host!!.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // §6.7: settings search — filters rows by title / subtitle as you type.
        val searchRow = LinearLayout(this)
        searchRow.orientation = LinearLayout.HORIZONTAL
        searchRow.gravity = Gravity.CENTER_VERTICAL
        searchRow.background = Ui.round(Ui.INPUT_BG, 10f)
        searchRow.setPadding(Ui.dp(this, 12), Ui.dp(this, 2), Ui.dp(this, 2), Ui.dp(this, 2))
        val sIcon = SearchIcon(this)
        sIcon.tint = Ui.DIM
        searchRow.addView(sIcon, LinearLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16)))
        val searchEt = EditText(this)
        searchEt.hint = "Search settings…"
        searchEt.setHintTextColor(Ui.DIM)
        searchEt.setTextColor(Ui.TEXT)
        searchEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        searchEt.background = null
        searchEt.isSingleLine = true
        searchEt.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8))
        searchEt.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                applyFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        searchRow.addView(searchEt, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val slp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        slp.topMargin = Ui.dp(this, 8)
        root.addView(searchRow, slp)

        cur = root

        // ---- Appearance ----
        section("Appearance")
        fun themeLabel(v: String) = when (v) {
            "light" -> "Light — white surfaces for daylight"
            "system" -> "System — follows the phone's day/night setting"
            else -> "Dark — dark surfaces, easiest on the eyes"
        }
        addRow(MoonIcon(this).apply { tint = Ui.TEXT }, "Theme",
            themeLabel(Store.settings.theme)) {
            choice("Theme", arrayOf("dark", "light", "system"),
                arrayOf("Dark — dark surfaces, easiest on the eyes",
                    "Light — white surfaces for daylight",
                    "System — follows the phone's day/night setting"),
                Store.settings.theme) { v ->
                if (Store.settings.theme != v) {
                    Store.settings.theme = v
                    Store.save()
                    Ui.applyTheme(v, this)
                    recreate()
                }
            }
        }
        addRow(PaletteIcon(this).apply { tint = Ui.TEXT }, "Visual style",
            if (Store.settings.themeStyle == "material")
                "Material — Material You tonal surfaces, rounder bubbles"
            else
                "Classic — the compact original look") {
            choice("Visual style", arrayOf("classic", "material"),
                arrayOf("Classic — the compact original look",
                    "Material — Material You tonal surfaces, rounder bubbles"),
                Store.settings.themeStyle) { v ->
                if (Store.settings.themeStyle != v) {
                    Store.settings.themeStyle = v
                    Store.save()
                    Ui.applyTheme(Store.settings.theme, this)
                    recreate()
                }
            }
        }
        // §8.1: wallpaper-derived accent is now opt-in, default OFF; the
        // brand emerald stays the default accent in both dark and light.
        addRow(ImageIcon(this).apply { tint = Ui.TEXT }, "Match wallpaper colours",
            "Android 12+ only — off keeps the emerald accent",
            switch(Store.settings.dynamicColor) { c ->
                Store.settings.dynamicColor = c
                Store.save()
                // P2-18: applied immediately — the palette recompute already
                // includes dynamic colour in its key, so recreate() re-renders
                // this screen in it instead of waiting for a restart.
                Ui.applyTheme(Store.settings.theme, this)
                recreate()
            })

        // ---- Chat & Model ----
        section("Chat & Model")
        // §6.6: one collapsible card, auto-save debounced on text change and
        // on pause. The Save button is gone.
        val promptRow = row(ChatIcon(this).apply { tint = Ui.TEXT }, "System prompt",
            "Instructions every chat starts with")
        val chev = ChevronIcon(this)
        chev.tint = Ui.DIM
        chev.up = promptOpen
        promptRow.addView(chev, LinearLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16)))
        promptRow.setOnClickListener {
            promptOpen = !promptOpen
            prefs.edit().putBoolean("promptOpen", promptOpen).apply()
            chev.up = promptOpen
            promptCard.visibility = if (promptOpen) View.VISIBLE else View.GONE
        }
        add(promptRow)
        allRows.add(promptRow to "System prompt Instructions every chat starts with")
        promptCard = LinearLayout(this)
        promptCard.orientation = LinearLayout.VERTICAL
        promptCard.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), 0)
        promptCard.visibility = if (promptOpen) View.VISIBLE else View.GONE
        sysEt = EditText(this)
        sysEt.setText(Store.settings.systemPrompt)
        sysEt.setTextColor(Ui.TEXT)
        sysEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        sysEt.background = Ui.round(Ui.INPUT_BG, 10f)
        sysEt.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11))
        sysEt.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        sysEt.minLines = 3
        sysEt.gravity = Gravity.TOP
        sysEt.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                saveHandler.removeCallbacks(saveRun)
                saveHandler.postDelayed(saveRun, 600)
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        promptCard.addView(sysEt, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        add(promptCard)
        allRows.add(promptCard to "System prompt")

        defaultSub = Ui.tv(this, "", 11f, Ui.DIM)
        val dRow = row(ChatIcon(this).apply { tint = Ui.TEXT }, "Default provider / model", "")
        // the subtitle is dynamic — swap the row's built-in one out
        (dRow.getChildAt(1) as LinearLayout).let { col ->
            (col.getChildAt(1) as TextView).visibility = View.GONE
            col.addView(defaultSub)
        }
        dRow.setOnClickListener {
            Dialogs.modelPicker(this, Store.settings.defaultModel, { p, m ->
                Store.settings.defaultProviderId = p.id
                Store.settings.defaultModel = m
                Store.settings.lastUsedModel = m
                Store.save()
                refreshDefault()
            }, onCombo = {
                // P1-62: a combo picked as the default stores the COMBO
                // sentinel so routing actually uses the favourite combo —
                // the old AUTO value made the pick a no-op.
                Store.settings.defaultModel = Router.COMBO
                Store.settings.lastUsedModel = Router.COMBO
                Store.save()
                refreshDefault()
            })
        }
        add(dRow)
        allRows.add(dRow to "Default provider / model Auto routing")

        val qualities = arrayOf("original", "high", "balanced", "small")
        fun qualityLabel(v: String) = when (v) {
            "original" -> "Original (no re-encode)"
            "high" -> "High (2048px, 90%)"
            "balanced" -> "Balanced (1568px, 85%)"
            else -> "Small (1024px, 70%)"
        }
        qualityRow = addRow(ImageIcon(this).apply { tint = Ui.TEXT },
            "Attachment image quality", qualityLabel(Store.settings.imageQuality)) {
            choice("Attachment image quality", qualities,
                arrayOf("Original — no re-encode", "High — 2048px, 90%",
                    "Balanced — 1568px, 85%", "Small — 1024px, 70%"),
                Store.settings.imageQuality) { v ->
                Store.settings.imageQuality = v
                Store.save()
                (qualityRow.tag as TextView).text = qualityLabel(v)
            }
        }
        // Wishlist item 34: the auto-compression budget, in characters.
        compRow = addRow(GearIcon(this).apply { tint = Ui.TEXT }, "Compression budget",
            if (Store.settings.compBudgetChars == 0) "Off (0 chars)"
            else Store.settings.compBudgetChars.toString() + " chars (0 = off)") {
            keyDialog("Compression budget in characters (0 = off)",
                Store.settings.compBudgetChars.toString()) { v ->
                // P2: "abc" used to become 0 = Off silently. A non-number or
                // out-of-range value is refused; the old budget stays.
                val n = v.toIntOrNull()
                if (n == null || n < 0 || n > 200_000) {
                    Ui.toast(this, "Enter a number 0 to 200000 (0 = off)")
                } else {
                    Store.settings.compBudgetChars = n
                    Store.save()
                    (compRow.tag as TextView).text = if (n == 0) "Off (0 chars)"
                        else n.toString() + " chars (0 = off)"
                }
            }
        }

        // DeepThink: show the model's thinking in a collapsible card. The
        // composer button and this row share the one setting.
        addRow(BrainIcon(this).apply { tint = Ui.TEXT }, "Show Thinking — show the model's thinking",
            "Only when the model sends it",
            switch(Store.settings.deepThinkOn) { c ->
                Store.settings.deepThinkOn = c
                Store.save()
            })

        // ---- Search ----
        section("Search")
        val providers = arrayOf("auto", "ddg", "brave", "tavily", "serper", "exa")
        fun provLabel(v: String) = when (v) {
            "auto" -> "Auto (keys first, then DuckDuckGo)"
            "ddg" -> "DuckDuckGo"
            "brave" -> "Brave (fallback DuckDuckGo)"
            "serper" -> "Serper.dev (fallback DuckDuckGo)"
            "exa" -> "Exa (fallback DuckDuckGo)"
            else -> "Tavily (fallback DuckDuckGo)"
        }
        provRow = addRow(SearchIcon(this).apply { tint = Ui.TEXT }, "Search provider",
            provLabel(Store.settings.searchProvider)) {
            choice("Search provider", providers,
                arrayOf("Auto — keys first, then DuckDuckGo", "DuckDuckGo",
                    "Brave — fallback DuckDuckGo", "Tavily — fallback DuckDuckGo",
                    "Serper.dev — fallback DuckDuckGo", "Exa — fallback DuckDuckGo"),
                Store.settings.searchProvider) { v ->
                Store.settings.searchProvider = v
                Store.save()
                (provRow.tag as TextView).text = provLabel(v)
            }
        }
        val dateFilters = arrayOf("", "day", "week", "month", "year")
        fun dateLabel(v: String) = when (v) {
            "" -> "Any time"
            "day" -> "Last 24 hours"
            "week" -> "Last week"
            "month" -> "Last month"
            else -> "Last year"
        }
        dateRow = addRow(LogsIcon(this).apply { tint = Ui.TEXT }, "Results from",
            dateLabel(Store.settings.searchDateFilter)) {
            choice("Results from", dateFilters,
                arrayOf("Any time", "Last 24 hours", "Last week", "Last month", "Last year"),
                Store.settings.searchDateFilter) { v ->
                Store.settings.searchDateFilter = v
                Store.save()
                (dateRow.tag as TextView).text = dateLabel(v)
            }
        }
        // v1.3.4 quota-saver: sequential-with-rotation is the default; the
        // parallel race costs one quota per enabled API.
        speedRow = addRow(BoltIcon(this).apply { tint = Ui.TEXT }, "Search speed",
            if (Store.settings.searchParallelRace)
                "Fast — parallel race, uses every API's quota"
            else
                "Credit saver — one API at a time",
            switch(Store.settings.searchParallelRace) { c ->
                Store.settings.searchParallelRace = c
                Store.save()
                // P2 part2 #25: subtitle follows the switch.
                (speedRow.tag as TextView).text = if (c)
                    "Fast — parallel race, uses every API's quota"
                else "Credit saver — one API at a time"
            })
        // Item 13: deep research — explicit opt-in, it uses more quota.
        deepRow = addRow(LogsIcon(this).apply { tint = Ui.TEXT }, "Deep research",
            if (Store.settings.searchDeep)
                "On — every provider + source citations (more quota)"
            else
                "Off — turn on for every provider + citations (more quota)",
            switch(Store.settings.searchDeep) { c ->
                Store.settings.searchDeep = c
                Store.save()
                (deepRow.tag as TextView).text = if (c)
                    "On — every provider + source citations (more quota)"
                else "Off — turn on for every provider + citations (more quota)"
                if (c) Ui.toast(this, "Deep research runs every enabled API — more quota used")
            })
        // §6.5: each key row shows Saved / Not set, opens the editor on tap,
        // and the enable/disable is a separate Switch — no cramped CheckBox.
        val keys = arrayOf(
            Triple("Brave API key", Store.settings::searchBraveKey, Store.settings::searchBraveOn),
            Triple("Tavily API key", Store.settings::searchTavilyKey, Store.settings::searchTavilyOn),
            Triple("Serper.dev API key", Store.settings::searchSerperKey, Store.settings::searchSerperOn),
            Triple("Exa API key", Store.settings::searchExaKey, Store.settings::searchExaOn))
        for ((name, keyRef, onRef) in keys) {
            val kRow = row(KeyIcon(this).apply { tint = Ui.TEXT }, name,
                if (keyRef.get().isNotBlank()) "Saved • tap to change" else "Not set • tap to add",
                switch(onRef.get()) { c ->
                    when (name) {
                        "Brave API key" -> Store.settings.searchBraveOn = c
                        "Tavily API key" -> Store.settings.searchTavilyOn = c
                        "Serper.dev API key" -> Store.settings.searchSerperOn = c
                        else -> Store.settings.searchExaOn = c
                    }
                    Store.save()
                })
            kRow.setOnClickListener {
                keyDialog(name, keyRef.get()) { v ->
                    when (name) {
                        "Brave API key" -> Store.settings.searchBraveKey = v
                        "Tavily API key" -> Store.settings.searchTavilyKey = v
                        "Serper.dev API key" -> Store.settings.searchSerperKey = v
                        else -> Store.settings.searchExaKey = v
                    }
                    Store.save()
                    (kRow.tag as TextView).text =
                        if (v.isNotBlank()) "Saved • tap to change" else "Not set • tap to add"
                }
            }
            add(kRow)
            allRows.add(kRow to (name + " API key saved not set"))
        }

        // ---- Data & Backup ----
        section("Data & Backup")
        catalogSub = Ui.tv(this, "", 11f, Ui.DIM)
        val cRow = row(RegenIcon(this).apply { tint = Ui.TEXT }, "Sync catalog from FreeLLMAPI", "")
        (cRow.getChildAt(1) as LinearLayout).let { col ->
            (col.getChildAt(1) as TextView).visibility = View.GONE
            col.addView(catalogSub)
        }
        cRow.setOnClickListener {
            Ui.toast(this, "Syncing…")
            Thread {
                val msg = CatalogSync.sync(this@SettingsActivity)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10: toast on a finished Activity
                    Ui.toast(this, msg)
                    if (!msg.startsWith("Sync failed")) {
                        Store.settings.catalogSyncedAt = System.currentTimeMillis()
                        Store.save()
                        refreshCatalog()
                    }
                }
            }.start()
        }
        add(cRow)
        allRows.add(cRow to "Sync catalog from FreeLLMAPI catalog")
        addRow(ImportIcon(this).apply { tint = Ui.TEXT }, "Export everything to a file",
            "Chats, providers and keys as one JSON file") {
            val name = "lightchat-backup-" +
                SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = "application/json"
            i.putExtra(Intent.EXTRA_TITLE, name)
            // P2 part2 #31: no document provider installed must toast,
            // not crash (the Main attachment pickers already guard).
            try { startActivityForResult(i, reqExport) }
            catch (e: android.content.ActivityNotFoundException) {
                Ui.toast(this, "No file app found to save the backup")
            }
        }
        addRow(ImportIcon(this).apply { tint = Ui.TEXT }, "Import a backup file",
            "Restore from a previous export") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = "*/*"
            try { startActivityForResult(i, reqImport) }
            catch (e: android.content.ActivityNotFoundException) {
                Ui.toast(this, "No file app found to pick a backup")
            }
        }

        // ---- About ----
        section("About")
        addRow(InfoIcon(this).apply { tint = Ui.TEXT },
            "LightChat " + BuildInfo.VERSION_NAME, "bd.desertfox.lightchat")

        // ---- Advanced (collapsed by default) ----
        section("Advanced")
        addRow(GearIcon(this).apply { tint = Ui.TEXT }, "Tool calling",
            "Let the model call tools (uses more tokens)",
            switch(Store.settings.toolsOn) { c ->
                Store.settings.toolsOn = c
                Store.save()
            })
        // v1.3.11 items 52+53 leftovers: Routing and Memory open from here.
        addRow(SwapIcon(this).apply { tint = Ui.TEXT }, "Routing",
            "Failover order and routing strategy") {
            startActivity(Intent(this, RoutingActivity::class.java))
        }
        addRow(BookIcon(this).apply { tint = Ui.TEXT }, "Memory (MemKit)",
            "What the model remembers across chats") {
            startActivity(Intent(this, MemoryActivity::class.java))
        }
        // Phase B: MCP servers (Streamable HTTP tool servers).
        addRow(GearIcon(this).apply { tint = Ui.TEXT }, "MCP servers",
            "Connect external tool servers (MCP)") {
            startActivity(Intent(this, McpActivity::class.java))
        }

        // ---- Danger zone: a separate red-bordered card (§6.8) ----
        val dzCard = LinearLayout(this)
        val dzBg = android.graphics.drawable.GradientDrawable()
        dzBg.setColor(Ui.SURFACE)
        dzBg.cornerRadius = Ui.dp(this, 12).toFloat()
        dzBg.setStroke(Ui.dp(this, 1), Ui.ERROR)
        dzCard.background = dzBg
        dzCard.orientation = LinearLayout.VERTICAL
        dzCard.setPadding(Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10))
        val dzTitle = Ui.tv(this, "DANGER ZONE", 12f, Ui.ERROR)
        dzTitle.typeface = Typeface.DEFAULT_BOLD
        dzTitle.setPadding(Ui.dp(this, 14), 0, 0, Ui.dp(this, 6))
        dzCard.addView(dzTitle)
        val dzRow = LinearLayout(this)
        dzRow.orientation = LinearLayout.HORIZONTAL
        dzRow.gravity = Gravity.CENTER_VERTICAL
        dzRow.minimumHeight = Ui.dp(this, 52)
        dzRow.setPadding(Ui.dp(this, 10), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9))
        dzRow.addView(WarnIcon(this), LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)))
        val dzCol = LinearLayout(this)
        dzCol.orientation = LinearLayout.VERTICAL
        dzCol.setPadding(Ui.dp(this, 12), 0, 0, 0)
        dzCol.addView(Ui.tv(this, "Delete everything", 14f, Ui.ERROR))
        dzCol.addView(Ui.tv(this, "Removes every key, chat and setting on this device",
            11f, Ui.DIM))
        dzRow.addView(dzCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dzRow.setOnClickListener {
            Dialogs.confirm(this, "Delete everything",
                "Deletes every provider key, chat and setting on this device. " +
                    "Export a backup first if you might want them back. " +
                    "Files you exported out of the app survive: your Pictures/LightChat exports stay put.", "Delete") {
                // P0-8: the old wipe deleted three filenames and left
                // attachments, downloads, imgcache, the LAN TLS key, trace
                // and error logs and .tmp files behind, while the dialog
                // promised everything. Stop the LAN server first (it may
                // hold the TLS key open), then walk the whole app-private
                // tree inside the store quiesce, so no pending flush can
                // resurrect deleted files after the wipe.
                LanServer.stop()
                // P1-16: the cached cert material holds the private key that
                // the wipe is about to delete — without this a same-process
                // server restart served the OLD key the files no longer hold.
                TlsKit.clearCache()
                // R1 (Muse regression, Dec 15): resave = false — the old
                // unconditional post-release scheduleSave() let the 0-delay
                // flush write the PRE-wipe in-memory state back to disk
                // before the reload below read the wiped files, so the wipe
                // resurrected itself.
                Store.withRestoreQuiesced(resave = false) {
                    filesDir.listFiles()?.forEach { it.deleteRecursively() }
                    // P0-8: the Settings UI prefs (section-collapse, promptOpen)
                    // and the whole cache dir (lightchat-image.png included)
                    // die inside the same quiesced block, so a wipe lands the
                    // app in fresh-install state. The user's own exports in
                    // external Pictures/LightChat are deliberately left alone.
                    prefs.edit().clear().apply()
                    collapsed.clear()
                    cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                    // R1 (Muse, Dec 15): reload INSIDE the quiesce — the old
                    // release-then-reload order left a window where a fresh
                    // save() scheduled a flush of the still-loaded pre-wipe
                    // state before the reload read the wiped disk.
                    Store.settings = Settings("You are a helpful assistant.", "", "")
                    Store.reload(this)
                }
                sysEt.setText(Store.settings.systemPrompt)
                refreshDefault()
                refreshCatalog()
                Ui.toast(this, "Deleted. Fresh start.")
                // P1-63: the wipe leaves rows and listeners pointing at
                // deleted data — recreate() rebuilds the screen from the
                // fresh store instead of patching a few views.
                recreate()
            }
        }
        dzCard.addView(dzRow)
        val dzlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dzlp.topMargin = Ui.dp(this, 20)
        host!!.addView(dzCard, dzlp)
        allRows.add(dzCard to "danger zone delete everything")

        refreshDefault()
        refreshCatalog()
    }

    private fun refreshCatalog() {
        if (!::catalogSub.isInitialized) return
        val c = CatalogSync.load(this)
        catalogSub.text = if (c == null) "No catalog synced yet"
        else "Catalog v" + c.version + " · " + c.modelCount + " models · " +
            c.platformCount + " providers · tap to sync"
    }

    private fun refreshDefault() {
        if (!::defaultSub.isInitialized) return
        val p = Store.defaultProvider()
        val model = Store.settings.defaultModel
        if (model == Router.AUTO) {
            defaultSub.text = "Auto"
            return
        }
        // v1.4.2: the combo sentinel never renders raw.
        if (model == Router.COMBO) {
            defaultSub.text = Router.activeCombo()?.name ?: "Favourite combo"
            return
        }
        defaultSub.text = (p?.name ?: "No default") +
            (if (model.isNotBlank()) " / " + model else " / (no model)")
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        if (requestCode == reqExport) {
            // P0-2: the backup file carries every provider API key in plain form.
            // Never write it without an explicit confirmation tap.
            Dialogs.beautify(AlertDialog.Builder(this)
                .setTitle("Export backup")
                .setMessage("The backup file contains your provider API keys in plain text. " +
                    "Anyone who gets the file can use your keys. Export anyway?")
                .setPositiveButton("Export") { _, _ ->
                    // P1-4: the export used to run on the UI thread — the
                    // pre-export flush, the store-file parse and the file
                    // write could hold it long enough to ANR. It runs on a
                    // worker thread now; toasts land back on the main thread
                    // with the finish guard.
                    Thread {
                        try {
                            val data = Backup.build(this)
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                                if (data.isEmpty()) {
                                    // P2-13: corrupt config — the export was refused,
                                    // the warning carries the reason.
                                    Ui.toast(this, Backup.lastExportWarning ?: "Export failed")
                                } else {
                                    try {
                                        contentResolver.openOutputStream(uri)!!.use {
                                            it.write(data.toByteArray(Charsets.UTF_8))
                                        }
                                        // 6b: an export-side decrypt failure warns instead of
                                        // failing silently (the backup file itself is unchanged).
                                        val warn = Backup.lastExportWarning
                                        Ui.toast(this, if (warn == null) "Backup saved" else "Backup saved — " + warn)
                                    } catch (e: Exception) {
                                        Ui.toast(this, "Export failed: " + (e.message ?: e.javaClass.simpleName))
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Ui.toast(this, "Export failed: " + (e.message ?: e.javaClass.simpleName))
                            }
                        }
                    }.start()
                }
                .setNegativeButton("Cancel", null)
                .show())
        } else if (requestCode == reqImport) {
            // P1-24: the backup file is read on a background thread with the
            // cap enforced DURING the read (the P1-13 shared reader), and the
            // restore runs there too — every UI step lands back on the main
            // thread with the P0-10 finish guard.
            Thread {
                try {
                    val text = contentResolver.openInputStream(uri)!!.use {
                        Net.cappedStream(it, 20 * 1024 * 1024)
                    } ?: throw RuntimeException("file over the 20 MB cap")
                    val msg = Backup.restore(this, text)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                        if (msg == null) Ui.toast(this, "Not a LightChat backup file")
                        else {
                            Ui.toast(this, msg)
                            // P1-16: a structural refusal restored nothing — the
                            // post-restore refresh must not run for it.
                            if (msg.startsWith("Invalid backup")) return@runOnUiThread
                            // P2 part2 #25: rebuild the whole screen from
                            // the imported settings — the old partial
                            // refresh left switches/subtitles (search
                            // keys, Deep Research, tools, compression,
                            // image quality) showing pre-import values,
                            // and toggling acted on the false display.
                            // sysEt first so onPause's prompt save cannot
                            // overwrite the imported prompt with the old.
                            sysEt.setText(Store.settings.systemPrompt)
                            Ui.applyTheme(Store.settings.theme, this)
                            recreate()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Ui.toast(this, "Import failed: " + (e.message ?: e.javaClass.simpleName))
                    }
                }
            }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        // v1.2.6 item 21: the theme may have changed in Settings while we
        // were away — rebuild this screen in the new palette.
        if (Ui.stale(this)) {
            Ui.applyTheme(Store.settings.theme, this)
            recreate()
            return
        }
    }

    override fun onPause() {
        super.onPause()
        // v0.6.0: system-prompt edits are saved on pause — leaving the
        // screen without tapping Save no longer loses them. (§6.6: the
        // Save button is gone; the debounced text-change save plus this
        // pause save cover both paths.)
        saveHandler.removeCallbacks(saveRun)
        if (::sysEt.isInitialized) {
            val t = sysEt.text.toString()
            if (t != Store.settings.systemPrompt) Store.settings.systemPrompt = t
        }
        Store.saveNowAsync()
    }

    private var host: LinearLayout? = null
}
