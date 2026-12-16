package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

class ProvidersActivity : Activity() {

    private lateinit var list: ListView
    private var hintView: TextView? = null
    // P1-60: Test all's running/stop state lives on the activity, not in
    // the popup — a dialog-scoped flag reset on re-entry and let a second
    // concurrent run start behind the first.
    private var testAllRunning = false
    // batch-4 (item 60): the run guard is PROCESS-WIDE — recreating the
    // activity used to reset it and let a second run start on top of the
    // first. testAllStop stays per-activity (each run owns its own flag).
    // Muse residual (item 60): the stop flag is process-wide too — it used
    // to live on the activity instance, so the running worker held the OLD
    // instance's field in its closure and Stop pressed on a RECREATED
    // activity never reached it; the button label could also disagree with
    // the run state. One volatile companion flag each now.
    companion object {
        @Volatile var testAllRunningGlobal = false
        @Volatile var testAllStop = false

        /** Muse residual (item 60) r3: a Stop press must never set the
         *  caller's LOCAL running flag. The owning instance's completion
         *  clears its own field plus the process-wide guard, so a recreated
         *  instance whose Stop press had set its local copy stayed wedged
         *  true after the run ended and its popup could never start a new
         *  Test all. The shared stop flag is the only thing a Stop press
         *  raises. */
        fun onTestAllStopPressed() { testAllStop = true }

        /** item 60 r3: can this instance start a fresh run? Both the local
         *  run-started flag and the process-wide guard must be clear. */
        fun testAllCanStart(localRunning: Boolean): Boolean =
            !(localRunning || testAllRunningGlobal)
    }

    /** A base URL is valid only if it parses as http(s) with a host. */
    private fun isValidBaseUrl(u: String): Boolean {
        return try {
            val url = java.net.URL(u)
            (url.protocol == "http" || url.protocol == "https") && url.host.isNotEmpty()
        } catch (e: Exception) { false }
    }

    /** P0-3: plain http is only allowed for the local loopback (LLM Router on
     *  127.0.0.1, the app's own LAN server). Remote providers must be https —
     *  the manifest's network security config blocks cleartext otherwise. */
    private fun isCleartextBlocked(u: String): Boolean {
        return try {
            val url = java.net.URL(u)
            url.protocol == "http" &&
                url.host !in setOf("127.0.0.1", "localhost", "::1", "[::1]")
        } catch (e: Exception) { false }
    }

    // Muse residual A17 r4 (Dec 15): endpoint identity preserves path
    // case (see KeyImport.providerUrlKey) — the dialog, the disable/skip
    // filters, the import merge match and the duplicate checks all key
    // endpoints the same way.
    private fun normUrl(u: String): String = KeyImport.providerUrlKey(u)

    /** v1.2.3: an extra-key line may carry an account label after the key —
     *  "key | label" (a spaced hyphen or em dash also separates). A line
     *  with no separator is just a key. */
    private fun parseKeyLine(line: String): Pair<String, String?> {
        val t = line.trim()
        if (t.isEmpty()) return "" to null
        // separators are searched on the RAW line so "key | " (label typed
        // then deleted) still strips the pipe off the key
        for (sep in listOf(" | ", " — ", " - ")) {
            val i = line.indexOf(sep)
            if (i > 0) {
                val k = line.substring(0, i).trim()
                if (k.isNotEmpty()) return k to line.substring(i + sep.length).trim().ifEmpty { null }
            }
        }
        return t to null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.statusBar(this)  // P1-45: this screen never painted the status bar
        TraceLog.init(this)
        TraceLog.log("activity", "ProvidersActivity onCreate")
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        buildUi()
        // v1.3.12 screenshot §10.5: Analytics' Open action jumps straight to
        // one provider's editor.
        intent.getStringExtra("edit")?.let { id ->
            Store.providersSnapshot().firstOrNull { it.id == id }?.let { editProvider(it) }
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(Ui.SURFACE)
        val back = Ui.tv(this, "←", 20f, Ui.TEXT)
        back.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0)
        back.setOnClickListener { finish() }
        bar.addView(back)
        bar.addView(Ui.tv(this, "Providers", 18f, Ui.TEXT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // v1.2.5: the three header actions restyled — import and add are two
        // equal 34dp circular icon buttons with a real gap between them, and
        // ★ Free is its own outlined pill sitting apart at the right edge, so
        // the row no longer reads as three mismatched boxes stuck together.
        val imp = ImportIcon(this)
        imp.contentDescription = "Import keys"
        imp.background = Ui.round(Ui.RAISED, 17f)
        imp.setOnClickListener { importKeysDialog() }
        bar.addView(imp, LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34)))

        val add = TextView(this)
        add.text = "+"
        add.textSize = 20f
        add.setTextColor(Ui.TEXT)
        add.gravity = Gravity.CENTER
        add.background = Ui.round(Ui.RAISED, 17f)
        add.contentDescription = "Add provider"
        add.setOnClickListener { editProvider(null) }
        val addLp = LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34))
        addLp.marginStart = Ui.dp(this, 10)
        bar.addView(add, addLp)

        // v0.8.0: one-tap add from the free-provider catalog — now an
        // outlined chip, visually separate from the icon pair.
        val cat = TextView(this)
        cat.text = "★ Free"
        cat.textSize = 13f
        cat.setTextColor(Ui.TEXT)
        cat.gravity = Gravity.CENTER
        val chip = android.graphics.drawable.GradientDrawable()
        chip.setColor(Color.TRANSPARENT)
        chip.setStroke(Ui.dp(this, 1), Ui.BORDER)
        chip.cornerRadius = Ui.dp(this, 17).toFloat()
        cat.background = chip
        cat.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0)
        cat.setOnClickListener { showCatalog() }
        val catLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 34))
        catLp.marginStart = Ui.dp(this, 10)
        bar.addView(cat, catLp)
        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)))

        list = ListView(this)
        list.divider = null
        list.adapter = ProvidersAdapter(this)
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // v1.3.12 screenshot §10.6: Keys is a real tab — the bar must stay
        // visible here exactly like on Chat and Server.
        root.addView(Ui.tabBar(this, "keys"))

        // v0.6.0: the hint is a real view now, hidden once the first
        // provider exists (it used to stay forever after being added once).
        val hint = Ui.tv(this, "No providers yet. Tap + to add a provider.\n\nAn OpenAI-compatible base URL works, e.g. https://api.openai.com/v1", 13f, Ui.DIM)
        hint.gravity = Gravity.CENTER
        hint.setPadding(Ui.dp(this, 24), Ui.dp(this, 40), Ui.dp(this, 24), 0)
        hintView = hint
        root.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refresh()
    }

    /** v0.8.0: free-provider catalog picker. Adding pre-fills name and base
     *  URL with a blank key, then opens the edit form; the signup page is
     *  named in the toast so the user knows where to get the key. */
    private fun showCatalog() {
        // v1.3.20 item 60: a search box above the catalog list — 30+ free
        // gateways in a flat AlertDialog are hard to scan, so the picker is
        // a custom popup with a filter field (matches name and note).
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        val filter = EditText(this)
        filter.hint = "Search providers..."
        filter.setHintTextColor(Ui.DIM)
        filter.setTextColor(Ui.TEXT)
        filter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        filter.background = Ui.round(Ui.INPUT_BG, 10f)
        filter.isSingleLine = true
        filter.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10))
        val fip = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        fip.setMargins(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 4))
        wrap.addView(filter, fip)
        val lv = ListView(this)
        lv.divider = null
        wrap.addView(lv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val shown = ArrayList<FreeCatalog.Entry>()
        // Muse item 68: the filter lowercased every entry's name+note on
        // EVERY keystroke. The catalog is static — precompute the lowercase
        // keys once, when the dialog opens.
        val filterKeys = FreeCatalog.ENTRIES.map { it.name.lowercase() to it.note.lowercase() }
        fun resort() {
            shown.clear()
            val t = filter.text.toString().trim().lowercase()
            for ((i, e) in FreeCatalog.ENTRIES.withIndex()) {
                if (t.isEmpty() || filterKeys[i].first.contains(t) ||
                    filterKeys[i].second.contains(t)) shown.add(e)
            }
            (lv.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
            if (shown.isNotEmpty()) lv.setSelection(0)
        }
        lv.adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(pos: Int): FreeCatalog.Entry = shown[pos]
            override fun getItemId(pos: Int): Long = pos.toLong()
            override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
                val e = shown[pos]
                val row = cv as? LinearLayout ?: LinearLayout(this@ProvidersActivity)
                row.removeAllViews()
                row.orientation = LinearLayout.VERTICAL
                row.setPadding(Ui.dp(this@ProvidersActivity, 20), Ui.dp(this@ProvidersActivity, 8),
                    Ui.dp(this@ProvidersActivity, 20), Ui.dp(this@ProvidersActivity, 8))
                val n = row.getChildAt(0) as? TextView ?: Ui.tv(this@ProvidersActivity, "", 15f, Ui.TEXT)
                n.text = e.name
                n.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                n.setTextColor(Ui.TEXT)
                if (n.parent == null) row.addView(n)
                val d = row.getChildAt(1) as? TextView ?: Ui.tv(this@ProvidersActivity, "", 12f, Ui.DIM)
                d.text = e.note
                d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                d.setTextColor(Ui.DIM)
                if (d.parent == null) row.addView(d)
                return row
            }
        }
        resort()
        filter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { resort() }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        lv.setOnItemClickListener { _, _, pos, _ ->
            val e = shown[pos]
            val dup = Store.providersSnapshot().any { it.name == e.name && normUrl(it.baseUrl) == normUrl(e.baseUrl) }
            if (dup) {
                Ui.toast(this, e.name + " is already added")
                return@setOnItemClickListener
            }
            val p = Provider(UUID.randomUUID().toString(), e.name, e.baseUrl, "")
            // P1-58: the catalog no longer adds the provider here — Cancel in
            // the edit dialog used to leave a half-added provider behind. The
            // dialog opens pre-filled and Save does the add.
            editProvider(null, p)
            Ui.toast(this, "Get a free key at " + e.signup)
        }
        val ad = AlertDialog.Builder(this)
            .setTitle("Free provider catalog (" + FreeCatalog.ENTRIES.size + ")")
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .create()
        ad.show()
        Dialogs.beautify(ad)
        ad.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
            (resources.displayMetrics.heightPixels * 0.80f).toInt())
    }

    fun refresh() {
        (list.adapter as? ProvidersAdapter)?.notifyDataSetChanged()
        hintView?.visibility = if (Store.providersSnapshot().isEmpty()) View.VISIBLE else View.GONE
    }

    fun deleteProvider(p: Provider) {
        Dialogs.confirm(this, "Delete provider",
            "Delete \"" + p.name + "\"? Chats using it fall back to the default provider.", "Delete") {
            synchronized(Store.providers) { Store.providers.remove(p) }
            // P2-11 (recheck part 3): a delete while vault-locked is
            // recorded so the heal re-read cannot resurrect the row.
            Store.noteProviderDeleted(p.id)
            // A27 r4: the deleted provider's key parks die with it.
            Router.forgetProvider(p.id)
            Store.save()
            refresh()
        }
    }

/** P1-58: prefill seeds a NEW provider's name/URL (free-catalog tap); the
 *  row itself is only added when this dialog's Save commits. */
    fun editProvider(existing: Provider?, prefill: Provider? = null) {
        // R2-A P1-3 (Dec 16): snapshot the row as the dialog opens. The
        // editor used to prefill from the live row and rebuild every
        // field from those stale widgets at save, so a key import (or a
        // Routing enabled-toggle) landing while the dialog was open was
        // silently overwritten by an unrelated save. Prefill reads the
        // snapshot; doSave merges against it (fields the user did not
        // touch keep their live value, keys added meanwhile survive).
        val snap = existing?.deepCopy()
        val localModels = ArrayList<String>()
        if (snap != null) localModels.addAll(snap.models)
        val allowedSel = HashSet<String>()
        if (snap != null) allowedSel.addAll(snap.allowed)
        // P1-59: ids the user typed into the manual row — a later fetch
        // merges these instead of wiping them.
        val manualIds = HashSet<String>()
        // Muse regression (group-5): ids carried over from an EARLIER
        // session no longer count as manual — a fresh fetch must PRUNE the
        // models the roster no longer serves. Only ids typed by hand in this
        // dialog survive a fetch that does not list them.
        // v0.6.0: editing an existing provider no longer skips the
        // not-tested warning — fetchedOrTested starts false for everyone.
        var fetchedOrTested = false
        var fetchedModelsOk = false  // P2-12: clearDead deferred to save
        // P2: the url/key the last successful Fetch/Test ran against — Save
        // re-asks when the user has since edited them, so an untested pair
        // can't slip through on an old test's flag.
        var testedUrl: String? = null
        var testedKey: String? = null
        var lastTestFailed = false

        val scroll = ScrollView(this)
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 4))
        scroll.addView(form)

        fun field(hint: String, prefill: String, password: Boolean, into: LinearLayout = form): EditText {
            val et = EditText(this)
            et.hint = hint
            et.setHintTextColor(Ui.DIM)
            et.setText(prefill)
            et.setTextColor(Ui.TEXT)
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            et.background = Ui.round(Ui.INPUT_BG, 10f)
            et.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11))
            if (password) et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (password) et.transformationMethod = PasswordTransformationMethod.getInstance()
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = Ui.dp(this, 8)
            into.addView(et, lp)
            return et
        }

        val nameEt = field("Name", snap?.name ?: prefill?.name ?: "", false)
        val urlEt = field("Base URL (…/v1)", snap?.baseUrl ?: prefill?.baseUrl ?: "", false)
        val keyRow = LinearLayout(this)
        keyRow.orientation = LinearLayout.HORIZONTAL
        keyRow.gravity = Gravity.CENTER_VERTICAL
        val keyEt = field("API key (optional)", snap?.apiKey ?: "", true, keyRow)
        // v1.2.2: an eye icon toggles show/hide; long press copies the key.
        val eye = TextView(this)
        eye.text = "\uD83D\uDC41"
        eye.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        eye.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 4), 0)
        eye.setOnClickListener {
            if (keyEt.transformationMethod == null) {
                keyEt.transformationMethod = PasswordTransformationMethod.getInstance()
            } else {
                keyEt.transformationMethod = null
            }
        }
        keyEt.setOnLongClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("key", keyEt.text.toString()))
            Ui.toast(this, "API key copied")
            true
        }
        keyRow.addView(eye, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        form.addView(keyRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // v1.2.0: extra keys on the same base URL — quota stacks across them
        // and the router rotates to the next key when one is refused.
        val extraEt = EditText(this)
        extraEt.hint = "Extra keys (optional), one per line — same base URL.\nOptional label after a key: key | label\nRequests rotate across all keys."
        extraEt.setHintTextColor(Ui.DIM)
        // v1.2.3: prefill extra keys with their labels ("key | label").
        extraEt.setText(snap?.let { e ->
            e.keys.drop(1).mapIndexed { i, k ->
                val l = e.keyLabels.getOrNull(i + 1)
                if (l.isNullOrBlank()) k else k + " | " + l
            }.joinToString("\n")
        } ?: "")
        extraEt.setTextColor(Ui.TEXT)
        extraEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        extraEt.background = Ui.round(Ui.INPUT_BG, 10f)
        extraEt.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11))
        extraEt.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        extraEt.minLines = 2
        val xlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        xlp.topMargin = Ui.dp(this, 8)
        form.addView(extraEt, xlp)

        // P1-14: Provider.enabled existed in the model but had no UI — the
        // only way to stop using a provider was to delete it.
        val enabledCb = android.widget.CheckBox(this)
        enabledCb.text = "Enabled (disabled providers are hidden from the model picker)"
        enabledCb.textSize = 13f
        enabledCb.setTextColor(Ui.TEXT)
        enabledCb.isChecked = snap?.enabled ?: true
        val ecbLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        ecbLp.topMargin = Ui.dp(this, 8)
        form.addView(enabledCb, ecbLp)

        // Per-provider custom headers, one "Name: value" per line (blank = none).
        // Used for gateways that need extra headers, e.g. OpenRouter's
        // HTTP-Referer / X-Title. Authorization / User-Agent can never be set here.
        val headersEt = EditText(this)
        headersEt.hint = "Custom headers (optional)\nHTTP-Referer: https://example.com\nX-Title: LightChat"
        headersEt.setHintTextColor(Ui.DIM)
        headersEt.setText(snap?.customHeaders?.entries?.joinToString("\n") { it.key + ": " + it.value } ?: "")
        headersEt.setTextColor(Ui.TEXT)
        headersEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        headersEt.background = Ui.round(Ui.INPUT_BG, 10f)
        headersEt.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11))
        headersEt.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        headersEt.minLines = 3
        headersEt.gravity = Gravity.TOP
        val hlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hlp.topMargin = Ui.dp(this, 8)
        form.addView(headersEt, hlp)

        /** Parse "Name: value" lines; blank lines and lines without a colon are ignored. */
        fun parseHeaders(text: String): LinkedHashMap<String, String> {
            val out = LinkedHashMap<String, String>()
            for (line in text.split("\n")) {
                val t = line.trim()
                if (t.isEmpty()) continue
                val i = t.indexOf(':')
                if (i <= 0) continue
                val n = t.substring(0, i).trim()
                val v = t.substring(i + 1).trim()
                if (n.isEmpty() || v.isEmpty()) continue
                out[n] = v
            }
            return out
        }


        // v1.2.6 item 23: which coding-agent client this provider should look
        // like — relays such as AgentRouter / xingchiapi refuse generic API
        // clients ("unauthorized client detected"). Tap a chip to pick it;
        // tap the active chip again for none.
        var agentSel = snap?.agentMode ?: ""
        val agentBtns = LinkedHashMap<String, Button>()
        val agentRow = LinearLayout(this)
        agentRow.orientation = LinearLayout.HORIZONTAL
        fun paintAgentRow() {
            for ((id, b) in agentBtns) {
                val on = agentSel == id
                b.setTextColor(if (on) Ui.ACCENT_TEXT else Ui.TEXT)
                b.background = Ui.round(if (on) Ui.ACCENT else Ui.SURFACE, 20f)
            }
        }
        for (preset in AgentKit.PRESETS) {
            val b = Button(this)
            b.text = preset.label
            b.textSize = 12f
            b.isAllCaps = false
            b.setOnClickListener {
                agentSel = if (agentSel == preset.id) "" else preset.id
                paintAgentRow()
            }
            agentBtns[preset.id] = b
            agentRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                it.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0)
            })
        }
        paintAgentRow()
        // P1-7: the label says plainly that this is a spoofed identity, and the
        // warning names the real risk (a relay can ban the key for it).
        val agentTitle = Ui.tv(this, "Relay compatibility (spoofed client identity)", 12f, Ui.DIM)
        agentTitle.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4))
        form.addView(agentTitle)
        form.addView(agentRow)
        // v1.3.16 item 57: the long spoof warning is gone - the pills and
        // the short title carry the meaning on their own.

        val status = Ui.tv(this, "", 13f, Ui.DIM)
        status.setPadding(0, Ui.dp(this, 10), 0, 0)

        // v1.3.16 item 56: the model list (and the "N models: ..." summary)
        // left the Edit provider dialog - the list lives only inside the
        // Allow models popup now. Test results still accumulate here so a
        // reopened popup shows them.
        val modelStatus = HashMap<String, String>()  // model id -> "ready" | "fail: <msg>"

        val manualRow = LinearLayout(this)
        manualRow.orientation = LinearLayout.HORIZONTAL
        manualRow.gravity = Gravity.CENTER_VERTICAL
        val manualEt = EditText(this)
        manualEt.hint = "Add model id manually"
        manualEt.setHintTextColor(Ui.DIM)
        manualEt.setTextColor(Ui.TEXT)
        manualEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        manualEt.background = Ui.round(Ui.INPUT_BG, 10f)
        manualEt.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11))
        manualEt.inputType = InputType.TYPE_CLASS_TEXT
        manualRow.addView(manualEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val addModel = Button(this)
        addModel.text = "+"
        addModel.textSize = 14f
        addModel.minimumWidth = 0
        addModel.setTextColor(Ui.TEXT)
        addModel.background = Ui.round(Ui.SURFACE, 8f)
        addModel.isAllCaps = false
        addModel.setOnClickListener {
            val id = manualEt.text.toString().trim()
            if (id.isNotEmpty() && localModels.none { it == id }) {
                localModels.add(id)
                manualIds.add(id)
                manualEt.setText("")
            }
        }
        manualRow.addView(addModel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        form.addView(manualRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        btnRow.gravity = Gravity.CENTER_VERTICAL

        fun pill(label: String): Button {
            val b = Button(this)
            // v1.3.15: the default ~88 dp button minimum width squeezed the
            // four-pill row on narrow screens; "Allowed", the widest last
            // pill, clipped off the right edge and looked missing.
            b.minimumWidth = 0
            b.text = label
            b.textSize = 12f
            b.setTextColor(Ui.TEXT)
            b.background = Ui.round(Ui.SURFACE, 10f)
            b.isAllCaps = false
            b.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = Ui.dp(this, 8)
            btnRow.addView(b, lp)
            return b
        }

        val fetchBtn = pill("Fetch models")
        // v1.3.16 item 56: Test / Test all moved inside the Allow models
        // popup; two pills cannot clip off any width.
        val allowBtn = pill("Allow models")

        btnRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        // v1.3.15: even trimmed, four pills can overflow a narrow screen -
        // a scrollable row keeps every pill reachable on any width.
        val btnScroll = android.widget.HorizontalScrollView(this)
        btnScroll.isHorizontalScrollBarEnabled = false
        btnScroll.addView(btnRow)
        form.addView(btnScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        form.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // P2-12 (recheck part 3): the probe carries a DISTINCT id —
        // with the existing id, pickKey() persisted the cursor from
        // the unsaved key list and clearDead() fired before save;
        // cancelling the edit undid neither.
        fun tempProvider(): Provider = Provider(
            (existing?.id?.plus("#tmp")) ?: "tmp", nameEt.text.toString().trim(),
            urlEt.text.toString().trim(), keyEt.text.toString().trim(), ArrayList(localModels),
            enabledCb.isChecked,
            customHeaders = parseHeaders(headersEt.text.toString()),
            agentMode = agentSel).also { tp ->
                // P1-23: the probe carries the EXTRA keys too — Fetch/Test now
                // work when the primary key is dead but an extra key works,
                // exactly like real sends.
                for (line in extraEt.text.toString().split("\n")) {
                    val (k, _) = parseKeyLine(line)
                    if (k.isNotEmpty() && !tp.keys.contains(k)) tp.keys.add(k)
                }
                tp.syncKeyUsage()
            }

        fetchBtn.setOnClickListener {
            val url = urlEt.text.toString().trim()
            if (!isValidBaseUrl(url)) { status.text = "Enter a valid base URL (http:// or https://…)"; status.setTextColor(Ui.ERROR); return@setOnClickListener }
            if (isCleartextBlocked(url)) { status.text = "HTTP is only allowed for 127.0.0.1 / localhost — remote providers need https://"; status.setTextColor(Ui.ERROR); return@setOnClickListener }
            status.text = "Fetching…"; status.setTextColor(Ui.DIM)
            val probe = tempProvider()
            Thread {
                try {
                    val models = ChatClient.fetchModels(probe)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                        // P1-59: a fetch MERGES with the ids added by hand
                        // instead of wiping them, then prunes Allowed to ids
                        // that are actually in the list.
                        val merged = LinkedHashSet<String>(models)
                        merged.addAll(manualIds)
                        localModels.clear()
                        localModels.addAll(merged)
                        allowedSel.retainAll(merged)
                        fetchedOrTested = true
                        testedUrl = urlEt.text.toString().trim()
                        testedKey = keyEt.text.toString().trim()
                        // v0.6.0: a later successful fetch clears the stale
                        // failure — no more spurious "Save anyway?" prompt.
                        lastTestFailed = false
                        // v1.3.7 item 39 + P2-12: a fresh model list
                        // re-enables dead-marked models — at SAVE, not
                        // here: cancelling the edit must undo nothing
                        // because nothing was done yet.
                        fetchedModelsOk = true
                        Store.log("fetch models ok: " + models.size + " (" + probe.name + ")")
                        status.text = models.size.toString() + " models found"
                        status.setTextColor(0xFF7ED4A6.toInt())
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10: toast on a finished Activity
                        Store.log("fetch models failed (" + probe.name + "): " + (e.message ?: "error"))
                        // P2: a failed Fetch never set the flag — Save then
                        // treated a failing provider as merely "not tested".
                        lastTestFailed = true
                        status.text = "Fetch failed: " + (e.message ?: "error")
                        status.setTextColor(Ui.ERROR)
                        Ui.toast(this, "Fetch failed")
                    }
                }
            }.start()
        }

        allowBtn.setOnClickListener {
            // v1.3.16 item 56: the whole test+allow flow lives in one popup -
            // a search box, a Test all button with live progress, Ready
            // models sorted to the top, and one tap to allow every Ready
            // model. Save commits the checked set.
            if (localModels.isEmpty()) {
                status.text = "Fetch models first - the list is built from them"
                status.setTextColor(Ui.ERROR)
                return@setOnClickListener
            }
            val sel = HashSet(allowedSel)
            val shown = ArrayList<String>()
            // P1-22: resort applies the search query too — during a Test all
            // run it can no longer pop the full list back over a filtered
            // view (rows moved under the finger). queryText is updated by the
            // search box below; at popup open it is empty.
            var queryText = ""
            fun resort() {
                // Ready models float to the top after a test run; the rest
                // keep their listed order.
                val t = queryText.trim().lowercase()
                val ready = ArrayList<String>()
                val rest = ArrayList<String>()
                for (m in localModels) {
                    if (t.isNotEmpty() && !m.lowercase().contains(t)) continue
                    if (modelStatus[m] == "ready") ready.add(m) else rest.add(m)
                }
                shown.clear()
                shown.addAll(ready)
                shown.addAll(rest)
            }
            resort()
            val lv = ListView(this)
            lv.divider = null
            lv.adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = shown.size
                override fun getItem(pos: Int): String = shown[pos]
                override fun getItemId(pos: Int): Long = pos.toLong()
                override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
                    // Row = checkbox + model id + its test chip, so the models
                    // that answered Ready are visible right in the picker.
                    val m = shown[pos]
                    val row = cv as? LinearLayout ?: LinearLayout(this@ProvidersActivity)
                    row.removeAllViews()
                    row.orientation = LinearLayout.HORIZONTAL
                    row.gravity = Gravity.CENTER_VERTICAL
                    row.setPadding(Ui.dp(this@ProvidersActivity, 4), Ui.dp(this@ProvidersActivity, 6),
                        Ui.dp(this@ProvidersActivity, 4), Ui.dp(this@ProvidersActivity, 6))
                    val cb = android.widget.CheckBox(this@ProvidersActivity)
                    cb.isChecked = sel.contains(m)
                    cb.setOnCheckedChangeListener { _, c ->
                        if (c) sel.add(m) else sel.remove(m)
                    }
                    row.addView(cb, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    val name = Ui.tv(this@ProvidersActivity, m, 14f, Ui.TEXT)
                    name.maxLines = 1
                    name.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    row.addView(name, LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val st = modelStatus[m]
                    if (st != null) {
                        val ok = st == "ready"
                        val chip = Ui.tv(this@ProvidersActivity, if (ok) "Ready" else "Failed",
                            11f, if (ok) 0xFF7ED4A6.toInt() else Ui.ERROR)
                        chip.background = Ui.round(Ui.SURFACE, 6f)
                        chip.setPadding(Ui.dp(this@ProvidersActivity, 8), Ui.dp(this@ProvidersActivity, 2),
                            Ui.dp(this@ProvidersActivity, 8), Ui.dp(this@ProvidersActivity, 2))
                        if (!ok) chip.maxLines = 1
                        row.addView(chip, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = Ui.dp(this@ProvidersActivity, 8)
                        })
                    }
                    row.setOnClickListener { cb.isChecked = !cb.isChecked }
                    return row
                }
            }
            val search = EditText(this)
            search.hint = "Search models..."
            search.setHintTextColor(Ui.DIM)
            search.setTextColor(Ui.TEXT)
            search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            search.background = Ui.round(Ui.INPUT_BG, 10f)
            search.isSingleLine = true
            search.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10))
            search.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    // P1-22: the watcher only updates the query and calls
                    // resort() — the filter lives in ONE place, so a Test all
                    // run keeps the filtered view.
                    queryText = s?.toString() ?: ""
                    resort()
                    (lv.adapter as android.widget.BaseAdapter).notifyDataSetChanged()
                    if (shown.isNotEmpty()) lv.setSelection(0)
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            val testAllBtn = Button(this)
            // Muse residual (item 60): a popup reopened mid-run labels the
            // button Stop straight away, instead of "Test all" over a live run.
            testAllBtn.text = if (testAllRunning || testAllRunningGlobal) "Stop" else "Test all"
            testAllBtn.textSize = 12f
            testAllBtn.setTextColor(Ui.TEXT)
            testAllBtn.background = Ui.round(Ui.SURFACE, 10f)
            testAllBtn.isAllCaps = false
            testAllBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8))
            val prog = Ui.tv(this, "", 12f, Ui.DIM)
            val testRow = LinearLayout(this)
            testRow.orientation = LinearLayout.HORIZONTAL
            testRow.gravity = Gravity.CENTER_VERTICAL
            testRow.addView(testAllBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = Ui.dp(this@ProvidersActivity, 10)
            })
            testRow.addView(prog, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        /** batch-4 (item 60): the run body extracted so the >30 confirm and the
         *  reopened-Stop path can both start it; the guard is process-wide. */
        fun startTestAll(btn: android.widget.Button, prog: android.widget.TextView, list: List<String>) {
            testAllRunning = true
            testAllRunningGlobal = true
            testAllStop = false
            btn.text = "Stop"
            val probe = tempProvider()
            Thread {
                    var ready = 0; var failed = 0
                    var stopped = false
                    var uiPosted = false
                    try {
                    for ((idx, m) in list.withIndex()) {
                        if (testAllStop) { stopped = true; break }
                        val r = ChatClient.testProvider(probe, m)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                            modelStatus[m] = if (r.ok) "ready" else "fail: " + r.detail
                            if (r.ok) ready++ else failed++
                            fetchedOrTested = true
                            // P2-D#27: bind to the CURRENT url/key on every
                            // result — the old if-null bind kept a stale pair
                            // after the url or key was edited and a fresh
                            // test-all ran, so Save judged the NEW values stale.
                            testedUrl = urlEt.text.toString().trim()
                            testedKey = keyEt.text.toString().trim()
                            resort()
                            (lv.adapter as android.widget.BaseAdapter).notifyDataSetChanged()
                            prog.text = (idx + 1).toString() + "/" + list.size + " - " +
                                ready + " ready" +
                                (if (failed > 0) ", " + failed + " failed" else "")
                        }
                    }
                    uiPosted = true
                    runOnUiThread {
                        // Muse residual (item 60) r2: the guards clear BEFORE the
                        // destroyed-instance early-return, and the process-wide
                        // flag clears here too — a run that ends while the
                        // activity is dying must release the lock for the NEXT
                        // instance. The finally below clears only when the
                        // completion never posted (no double-clear window).
                        testAllRunning = false
                        testAllStop = false
                        testAllRunningGlobal = false
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                        testAllBtn.isEnabled = true
                        testAllBtn.text = "Test all"
                        prog.text = (if (stopped) "Stopped at " + (ready + failed) + "/" + list.size + " - "
                                     else "Test done: ") + ready + " ready" +
                            (if (failed > 0) ", " + failed + " failed" else "")
                        if (!stopped) Store.log("test all (" + probe.name + "): " + ready + " ready, " + failed + " failed")
                        // P2: every model failing the test is a real failure,
                        // not merely "not tested".
                        // P2-D#27: a COMPLETED test-all re-evaluates the flag —
                        // a successful run must clear a stale failure from an
                        // earlier one, or Save keeps warning forever.
                        if (!stopped) lastTestFailed = (ready == 0 && failed > 0)
                    }
                    } finally {
                        // same stuck-forever class as 6e: the guard clears even
                        // when the worker dies exceptionally — but NOT when the
                        // UI completion already posted (it owns the clears now;
                        // clearing here too left a window where the completion
                        // was still pending while a fresh popup could start).
                        if (!uiPosted) {
                            testAllRunning = false
                            testAllRunningGlobal = false
                            testAllStop = false
                        }
                    }
                }.start()
        }

            testAllBtn.setOnClickListener {
                // v1.3.16 item 56: Test all runs every listed model
                // sequentially (battery-friendly), each row's chip painting as
                // its answer lands. A dismissed popup does not stop the run -
                // results accumulate in modelStatus for the next open.
                // P1-60: the guard is hoisted to the activity (re-opening
                // this popup no longer resets it and starts a second run) and
                // the button doubles as Stop while a run is live.
                if (!testAllCanStart(testAllRunning)) {
                    // batch-4 (item 60): a popup reopened mid-run labels the
                    // button Stop again instead of a stale "Test all".
                    // r3: only the shared stop flag rises here — the local
                    // running flag is owned by the instance that started the
                    // run, and setting it from a recreated instance wedged
                    // it true forever once the original cleared its own.
                    onTestAllStopPressed()
                    testAllBtn.text = "Stop"
                    prog.text = "Stopping…"
                    return@setOnClickListener
                }
                // batch-4 (item 60): a run over 30 models costs real quota —
                // confirm before burning it.
                if (localModels.size > 30) {
                    Dialogs.confirm(this, "Test all",
                        "This will probe " + localModels.size +
                        " models, one request each. Continue?", "Test all") {
                            startTestAll(testAllBtn, prog, localModels)
                        }
                    return@setOnClickListener
                }
                startTestAll(testAllBtn, prog, localModels)
            }

            val wrap = LinearLayout(this)
            wrap.orientation = LinearLayout.VERTICAL
            val slp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            slp.setMargins(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8))
            wrap.addView(search, slp)
            val tlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            tlp.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 6))
            wrap.addView(testRow, tlp)
            wrap.addView(lv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            val ad = AlertDialog.Builder(this)
                .setTitle("Allow models (" + localModels.size + ")")
                .setView(wrap)
                .setPositiveButton("Save") { _, _ ->
                    allowedSel.clear(); allowedSel.addAll(sel)
                    status.text = if (allowedSel.isEmpty()) "All models allowed"
                    else allowedSel.size.toString() + " models allowed"
                    status.setTextColor(Ui.DIM)
                }
                .setNeutralButton("Allow all ready", null)
                .setNegativeButton("Cancel", null)
                .create()
            ad.show()
            // Tapping "Allow all ready" must keep the popup open so the user
            // sees every Ready row check itself.
            ad.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                // P1-21: the Ready set is collected FIRST — a hand-picked
                // selection survives a tap with no Ready models yet, instead
                // of being cleared before the check and lost.
                val ready = ArrayList<String>()
                for (m in localModels) if (modelStatus[m] == "ready") ready.add(m)
                if (ready.isEmpty()) {
                    prog.text = "No Ready models yet - run Test all first"
                    return@setOnClickListener
                }
                sel.clear(); sel.addAll(ready)
                (lv.adapter as android.widget.BaseAdapter).notifyDataSetChanged()
            }
            Dialogs.beautify(ad)
            // v1.3.20 item 59: near-full-height popup — more rows fit, the
            // pinned header never leaves the top, and the Edit provider
            // dialog's own Save/Cancel stay hidden behind the popup instead
            // of peeking underneath it.
            ad.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
                (resources.displayMetrics.heightPixels * 0.90f).toInt())
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add provider" else "Edit provider")
            .setView(scroll)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()
        Dialogs.beautify(dlg)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameEt.text.toString().trim()
            val url = urlEt.text.toString().trim()
            if (name.isEmpty() || url.isEmpty()) {
                status.text = "Name and base URL are required"
                status.setTextColor(Ui.ERROR)
                return@setOnClickListener
            }
            if (!isValidBaseUrl(url)) {
                status.text = "Enter a valid base URL (http:// or https://…)"
                status.setTextColor(Ui.ERROR)
                return@setOnClickListener
            }
            if (isCleartextBlocked(url)) { status.text = "HTTP is only allowed for 127.0.0.1 / localhost — remote providers need https://"; status.setTextColor(Ui.ERROR); return@setOnClickListener }
            // v0.6.0: duplicate base URLs are rejected (same provider added
            // twice used to be silently allowed).
            val dupe = Store.providersSnapshot().any { it !== existing && normUrl(it.baseUrl) == normUrl(url) }
            if (dupe) {
                status.text = "A provider with this base URL already exists"
                status.setTextColor(Ui.ERROR)
                return@setOnClickListener
            }
            fun doSave() {
                // R2-A P1-3: the row was deleted while this dialog (or its
                // confirm) was open — saving would write into a detached
                // row and report success for a provider that is gone.
                if (existing != null && synchronized(Store.providers) {
                        Store.providers.none { it === existing } }) {
                    status.text = "This provider was deleted while editing — nothing saved"
                    status.setTextColor(Ui.ERROR)
                    return
                }
                val headers = parseHeaders(headersEt.text.toString())
                if (existing == null) {
                    val np = Provider(UUID.randomUUID().toString(), name, url,
                        keyEt.text.toString().trim(), ArrayList(localModels), enabledCb.isChecked, HashSet(allowedSel),
                        LinkedHashMap(headers), agentSel)
                    val labels = HashMap<String, String?>()
                    for (line in extraEt.text.toString().split("\n")) {
                        val (k, l) = parseKeyLine(line)
                        if (k.isNotEmpty() && !np.keys.contains(k)) np.keys.add(k)
                        if (k.isNotEmpty()) labels[k] = l
                    }
                    np.syncKeyUsage()
                    for (i in np.keys.indices) np.keyLabels[i] = labels[np.keys[i]]
                    synchronized(Store.providers) { Store.providers.add(np) }
                } else {
                    // A33 r2: name/baseUrl land inside existing.edit below,
                    // under the provider monitor deepCopy() reads under —
                    // they used to be written unlocked before it, so a
                    // snapshot could mix new name with old collections.
                    // v1.2.0: rebuild the key list — field 1 + the extra
                    // lines. Per-key usage counters follow their key when a
                    // key is added or removed, so quotas survive an edit.
                    // R2-A P1-3: merge against the dialog-open snapshot.
                    // Keys added to the live row while the dialog was open
                    // (an import merge) are kept after the edited list;
                    // a field the user did not change keeps its live
                    // value (a Routing enabled-toggle survives); a field
                    // the user did change wins. The live read, the merge
                    // and the write all land under the provider monitor,
                    // so an import cannot slip between them.
                    val editedKeys = ArrayList<String>()
                    val editedLabels = ArrayList<String?>()
                    val k1 = keyEt.text.toString().trim()
                    if (k1.isNotEmpty()) { editedKeys.add(k1); editedLabels.add(null) }
                    for (line in extraEt.text.toString().split("\n")) {
                        val (k, l) = parseKeyLine(line)
                        if (k.isNotEmpty() && !editedKeys.contains(k)) {
                            editedKeys.add(k); editedLabels.add(l)
                        }
                    }
                    var oldKeys: List<String> = emptyList()
                    var finalKeys: List<String> = emptyList()
                    var oldUrl = ""
                    var finalUrl = ""
                    existing.edit {
                        oldKeys = ArrayList(keys)
                        oldUrl = baseUrl
                        val oldUsage = HashMap<String, Pair<Int, String>>()
                        val oldLabels = HashMap<String, String?>()
                        for (i in keys.indices) {
                            oldUsage[keys[i]] = Pair(keyUsed.getOrNull(i) ?: 0,
                                keyDay.getOrNull(i) ?: "")
                            oldLabels[keys[i]] = keyLabels.getOrNull(i)
                        }
                        val merged = mergeEditorKeys(
                            snap?.keys ?: emptyList(),
                            editedKeys.zip(editedLabels),
                            keys.indices.map { keys[it] to keyLabels.getOrNull(it) })
                        finalKeys = merged.map { it.first }
                        this.name = mergeEditorField(snap?.name ?: name, name, this.name)
                        baseUrl = mergeEditorField(snap?.baseUrl ?: url, url, baseUrl)
                        keys.clear()
                        keys.addAll(finalKeys)
                        keyLabels.clear()
                        for ((k, l) in merged) keyLabels.add(l ?: oldLabels[k])
                        syncKeyUsage()
                        for (i in keys.indices) {
                            val u = oldUsage[keys[i]]
                            if (u != null) { keyUsed[i] = u.first; keyDay[i] = u.second }
                        }
                        enabled = mergeEditorField(snap?.enabled ?: enabledCb.isChecked,
                            enabledCb.isChecked, enabled)
                        val mergedModels = mergeEditorField(
                            snap?.models?.toList() ?: localModels.toList(),
                            localModels.toList(), models.toList())
                        models.clear()
                        models.addAll(mergedModels)
                        val mergedAllowed = mergeEditorField(
                            snap?.allowed?.toSet() ?: allowedSel.toSet(),
                            allowedSel.toSet(), allowed.toSet())
                        allowed.clear()
                        allowed.addAll(mergedAllowed)
                        val mergedHeaders = mergeEditorField(
                            snap?.customHeaders?.toMap() ?: headers.toMap(),
                            headers.toMap(), customHeaders.toMap())
                        customHeaders.clear()
                        customHeaders.putAll(mergedHeaders)
                        agentMode = mergeEditorField(snap?.agentMode ?: agentSel,
                            agentSel, agentMode)
                        finalUrl = baseUrl
                    }
                    // A27 r4: a replaced key must not inherit the old
                    // slot's auth park; a deleted key must not shift its
                    // park onto the next key.
                    Router.onKeysEdited(existing.id, oldKeys, finalKeys)
                    // P2-2 (recheck part 3): endpoint identity changed
                    // with keys unchanged — onKeysEdited returned
                    // early and the old endpoint's parks/dead registry
                    // carried over. Clear them for the new endpoint.
                    if (finalUrl != oldUrl) Router.onEndpointChanged(existing.id)
                    // P2-12: the deferred dead-model clear lands now
                    // that the fetched list is actually saved.
                    if (fetchedModelsOk) Router.clearDead(existing.id)
                }
                Store.save()
                refresh()
                if (headers.isNotEmpty()) {
                    status.text = headers.size.toString() + " custom header(s) saved"
                    status.setTextColor(Ui.DIM)
                }
                dlg.dismiss()
                Ui.toast(this, if (headers.isNotEmpty()) "Saved (" + headers.size + " custom header(s))" else "Saved")
            }
            val urlNow = urlEt.text.toString().trim()
            val keyNow = keyEt.text.toString().trim()
            val staleTest = fetchedOrTested &&
                (urlNow != testedUrl || keyNow != testedKey)
            if (lastTestFailed) {
                Dialogs.confirm(this, "Test failed",
                    "The last test failed. Save the provider anyway?", "Save anyway") { doSave() }
            } else if (!fetchedOrTested || staleTest) {
                Dialogs.confirm(this, "Not tested",
                    if (staleTest) "The url or key changed since the last test. Save anyway?"
                    else "No Fetch models or Test was run for this provider. Save it anyway?",
                    "Save anyway") { doSave() }
            } else {
                doSave()
            }
        }
    }

    /** v1.0.0: import provider keys from a FreeLLMAPI export — paste the JSON
     *  or pick the exported file. Rows are matched against our built-in
     *  catalog when only a platform id is present. */
    private fun importKeysDialog() {
        val items = arrayOf("Choose an exported file", "Paste JSON")
        AlertDialog.Builder(this)
            .setTitle("Import keys from FreeLLMAPI")
            .setItems(items) { _, which ->
                if (which == 0) {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    i.addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = "*/*"
                    // P2 part2 #31: guard the picker launch like Main's.
                    try { startActivityForResult(i, 51) }
                    catch (e: android.content.ActivityNotFoundException) {
                        Ui.toast(this, "No file app found to pick the export")
                    }
                } else Dialogs.input(this, "Paste the FreeLLMAPI export JSON", "") { t ->
                    importKeys(t)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun importKeys(text: String) {
        // batch-4 (item 10): parse+merge used to run on the UI thread — the
        // export can be large and Store.save() fsyncs. Both now run on a
        // worker; only the toast and refresh post back.
        // Muse residual A17: rows whose endpoint the EXPORT supplied itself
        // (not the built-in catalog, not loopback) used to import silently —
        // the key would be sent to an address nobody confirmed. One explicit
        // confirmation now covers them, with a "skip them" path.
        Thread {
            val unverified = ArrayList<String>()
            val found = KeyImport.parse(text, unverified)
            if (found.isEmpty()) {
                runOnUiThread { if (!isFinishing && !isDestroyed) Ui.toast(this, "No keys found in that export") }
                return@Thread
            }
            // Muse residual A17 r2 (Dec 15): the dialog showed the first
            // THREE bare URLs — enough duplicates could hide every other
            // distinct endpoint behind them, and no provider name said who a
            // URL belongs to. Every distinct endpoint now shows with its
            // row's name (first six, then a count).
            fun proceed(list: List<Provider>) {
                // Muse residual A17 r2: an endpoint nobody confirmed never
                // imports ENABLED — the user flips it on after eyeballing it.
                val bad = unverified.map { normUrl(it) }.toSet()
                // C2 r4: the disable write takes the provider monitor
                // like every other live-row writer.
                for (p in list) if (normUrl(p.baseUrl) in bad)
                    p.edit { enabled = false }
                Thread { doImport(list) }.start()
            }
            if (unverified.isEmpty()) { proceed(found); return@Thread }
            val badUrls = unverified.map { normUrl(it) }.toSet()
            val pairs = LinkedHashMap<String, String>()
            for (p in found) {
                val u = normUrl(p.baseUrl)
                if (u in badUrls && !pairs.containsKey(u))
                    // Muse residual A17 r4 (Dec 15): the name (and URL)
                    // come from the export — a newline in either forged
                    // extra dialog lines. One endpoint, one line.
                    pairs[u] = dialogLineText(p.name.ifBlank { "(unnamed)" }) +
                        " — " + dialogLineText(p.baseUrl)
            }
            // Muse residual A17 r3 (Dec 15): the take(6) cap left the 7th+
            // distinct endpoint unseen under an "Import all" that would send
            // keys there — every distinct endpoint shows now, no cap.
            val shown = pairs.values.joinToString("\n")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Unknown endpoints")
                    .setMessage(pairs.size.toString() + " imported endpoint(s) are not in the built-in catalog:\n" +
                        shown + "\nKeys would be sent there. Import them anyway?")
                    .setPositiveButton("Import all") { _, _ -> proceed(found) }
                    .setNegativeButton("Skip them") { _, _ ->
                        val bad = unverified.map { normUrl(it) }.toSet()
                        proceed(found.filter { p -> normUrl(p.baseUrl) !in bad })
                    }
                    .setNeutralButton("Cancel", null)
                    .show()
            }
        }.start()
    }

    private fun doImport(found: List<Provider>) {
        Thread {
            var added = 0
            var skipped = 0
            // Muse regression (group-5): the scan of Store.providers used to
            // run UNLOCKED between other threads' edits — the whole lookup
            // + merge now runs under ONE synchronized(Store.providers) block.
            synchronized(Store.providers) {
                for (p in found) {
                    // P1-61: the match is on the NORMALIZED base URL (name
                    // only when the row carries no URL), and a hit merges the
                    // imported keys into that provider instead of adding a
                    // duplicate row.
                    val match: Provider? =
                        if (p.baseUrl.isNotBlank())
                            Store.providers.firstOrNull {
                                it.baseUrl.isNotBlank() && normUrl(it.baseUrl) == normUrl(p.baseUrl)
                            }
                        else
                            Store.providers.firstOrNull { it.name == p.name }
                    // Muse residual A17 r3 (Dec 15): keys from a DISABLED
                    // imported provider used to merge into an ENABLED existing
                    // one — an endpoint the user had switched off became
                    // auto-routable. A disabled import keeps its own (disabled)
                    // row instead of merging; the helper is suite-tested.
                    if (match != null && mergeRespectsDisabled(match.enabled, p.enabled)) {
                        var m = 0
                        // A27 r4: imported keys land at slot 0 and shift
                        // every existing key — capture the pre-merge list
                        // so the slot parks can follow their keys.
                        var oldKeys: List<String> = emptyList()
                        // C2 (Muse, Dec 15): the import merge used to add
                        // keys to a LIVE provider unlocked — same race as the
                        // edit save (deepCopy() reads these lists under the
                        // provider monitor).
                        match.edit {
                            oldKeys = ArrayList(keys)
                            for (i in p.keys.indices) {
                                val k = p.keys[i]
                                if (!keys.contains(k)) {
                                    // batch-4 (item 61): a re-imported (rotated)
                                    // key becomes the provider's PRIMARY — the
                                    // dead old key no longer stays first and
                                    // burns rotation tries. Labels stay
                                    // index-aligned.
                                    // Muse regression (group-5): the per-key
                                    // usage counters ride the same shift —
                                    // keyUsed/keyDay gain a fresh 0 at index 0
                                    // too, or the new primary would inherit the
                                    // old key's quota burn.
                                    keys.add(0, k)
                                    keyLabels.add(0, p.keyLabels.getOrNull(i))
                                    keyUsed.add(0, 0)
                                    keyDay.add(0, "")
                                    m++
                                }
                            }
                            if (m > 0) syncKeyUsage()
                        }
                        // A27 r4: re-key the parks after the shift.
                        if (m > 0) Router.onKeysEdited(match.id, oldKeys,
                            synchronized(match) { ArrayList(match.keys) })
                        if (m > 0) added++ else skipped++
                    } else {
                        Store.providers.add(p)
                        added++
                    }
                }
            }
            Store.save()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refresh()
                Ui.toast(this, "Imported " + added + " keys" +
                    (if (skipped > 0) ", " + skipped + " already added" else ""))
            }
        }.start()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 51 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            // P1-24: the import file is read on a background thread with the
            // 20 MB cap enforced DURING the read (the P1-13 shared reader) —
            // an oversized selection can no longer freeze the UI or OOM.
            Thread {
                try {
                    val t = contentResolver.openInputStream(uri)!!.use {
                        Net.cappedStream(it, 20 * 1024 * 1024)
                    } ?: throw RuntimeException("file over the 20 MB cap")
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                        importKeys(t)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Ui.toast(this, "Could not read the file: " + (e.message ?: ""))
                    }
                }
            }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        Ui.statusBar(this)
        // v1.2.6 item 21: the theme may have changed in Settings while we
        // were away — rebuild this screen in the new palette.
        if (Ui.stale(this)) {
            Ui.applyTheme(Store.settings.theme, this)
            recreate()
            return
        }
        TraceLog.log("activity", "ProvidersActivity onResume")
        refresh()
    }
}

/** R2-A P1-3 (Dec 16): one editor field at save. If the user left the
 *  field as the dialog opened it (edited == snapshot), the LIVE value
 *  wins — a concurrent change (import, Routing toggle) is not reverted
 *  by an unrelated save. If the user changed it, their value wins.
 *  Pure, so the JVM tests pin it. */
internal fun <T> mergeEditorField(snapshot: T, edited: T, live: T): T =
    if (edited == snapshot) live else edited

/** R2-A P1-3 (Dec 16): the editor's key list at save. The edited list
 *  stands as typed (deletions/reorders of snapshot keys are honoured),
 *  then keys that appeared on the live row while the dialog was open
 *  (an import merge) are appended with their live labels — the user
 *  never saw them, so saving must not silently delete them. A blank
 *  placeholder row survives only when nothing else remains. Pure. */
internal fun mergeEditorKeys(snapshotKeys: List<String>,
                             edited: List<Pair<String, String?>>,
                             live: List<Pair<String, String?>>): List<Pair<String, String?>> {
    val out = ArrayList<Pair<String, String?>>()
    for (e in edited) if (e.first.isNotBlank() && out.none { it.first == e.first }) out.add(e)
    for (e in live) if (e.first.isNotBlank() && e.first !in snapshotKeys &&
        out.none { it.first == e.first }) out.add(e)
    if (out.isEmpty()) out.add("" to null)
    return out
}

/** Muse residual A17 r3 (Dec 15): keys from a DISABLED imported provider must
 *  not merge into an ENABLED existing provider — an endpoint the user had
 *  switched off would become auto-routable through it. Suite-tested decision
 *  helper for doImport. */
internal fun mergeRespectsDisabled(matchEnabled: Boolean, incomingEnabled: Boolean): Boolean =
    !matchEnabled || incomingEnabled

/** Muse residual A17 r4 (Dec 15): one dialog line per endpoint — line
 *  breaks in an imported name/URL collapse to a space and other control
 *  characters drop, so an export cannot forge extra endpoint lines in the
 *  unknown-endpoints confirmation. */
internal fun dialogLineText(s: String): String =
    s.replace(Regex("[\\r\\n\\u000B\\u000C\\u0085\\u2028\\u2029]+"), " ")
        // Muse residual A17 r5 (Dec 16): bidi embedding/override/isolate
        // controls (U+202A-U+202E, U+2066-U+2069) plus the other invisible
        // format marks (LRM/RLM/ALM, word joiner, BOM) drop too — a crafted
        // provider name carrying U+202E visually reordered the endpoint
        // line in the unknown-endpoints dialog. ZWJ/ZWNJ stay: Bengali and
        // emoji text need them and they cannot reorder a line.
        .replace(Regex("[\\u0000-\\u001F\\u007F\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]"), "")
        .trim()
