package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Locale

/** v1.0.0: the Models tab — the decoded /models route: the synced FreeLLMAPI
 *  catalog plus every model your keys already serve, with search, keyless
 *  badges, and one tap to start chatting. */
class ModelsActivity : Activity() {

    class Row(val model: String, val providerName: String, val providerId: String,
              val keyless: Boolean, val live: Boolean, val ctxLabel: String)

    companion object {
        /** Muse residual B69 (round 3): the provider-rows build, extracted
         *  pure so the JVM tests exercise the EXACT rows the screen shows.
         *  Liveness is per-model now — the old row used p.enabled alone, so
         *  a model the Allowed set hides still read as live even though the
         *  chain builder filters every request through p.allowed. */
        fun providerRows(provs: List<Pair<Provider, String>>, q: String): List<Row> {
            val out = ArrayList<Row>()
            for ((p, pNameL) in provs) {
                if (p.models.isEmpty() && p.apiKey.isBlank()) continue
                for (m in p.models) {
                    if (q.isNotEmpty() && !(m.lowercase().contains(q) || pNameL.contains(q))) continue
                    out.add(Row(m, p.name, p.id, p.apiKey.isBlank(),
                        Router.modelInChain(p.enabled, m, p.allowed), ""))
                }
            }
            return out
        }
    }

    private lateinit var list: ListView
    private lateinit var search: EditText
    private lateinit var countLine: TextView
    private var rows = ArrayList<Row>()
    // P1-68: the synced catalog is parsed once per entry into this screen and
    // reused for every keystroke; re-read only on resume.
    private var cat: CatalogCore.Catalog? = null
    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        build()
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
        if (::list.isInitialized) {
            // P1-68: the catalog is re-read when we come back (a sync may have
            // run in Settings) but keystrokes reuse the cached parse.
            cat = CatalogSync.load(this)
            reload()
        }
    }

    private fun build() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)

        val head = LinearLayout(this)
        head.orientation = LinearLayout.VERTICAL
        head.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 4))
        val title = Ui.tv(this, "Models", 24f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        head.addView(title)
        countLine = Ui.tv(this, "", 12f, Ui.DIM)
        countLine.setPadding(0, Ui.dp(this, 2), 0, 0)
        head.addView(countLine)
        root.addView(head)

        search = EditText(this)
        search.hint = "Search models"
        search.setHintTextColor(Ui.DIM)
        search.setTextColor(Ui.TEXT)
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        search.background = Ui.round(Ui.INPUT_BG, 22f)
        search.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10))
        search.isSingleLine = true
        root.addView(search, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
            it.setMargins(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 4))
        })
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            // P1-68: keystrokes no longer rebuild the whole list per character —
            // reloads are debounced 250 ms so a fast typist parses once.
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                searchRunnable?.let { searchHandler.removeCallbacks(it) }
                if (!::list.isInitialized) return
                val r = Runnable { reload() }
                searchRunnable = r
                searchHandler.postDelayed(r, 250)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        list = ListView(this)
        list.divider = null
        list.dividerHeight = 0
        list.setBackgroundColor(Ui.BG)
        list.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 8))
        list.clipToPadding = false
        list.adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(p: Int): Any = rows[p]
            override fun getItemId(p: Int): Long = p.toLong()
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                val r = rows[p]
                val v = cv as? LinearLayout ?: rowView()
                bind(v, r)
                return v
            }
        }
        list.setOnItemClickListener { _, _, pos, _ -> open(rows[pos]) }
        // Wishlist item 3: long-press a model to set its generation parameters.
        list.setOnItemLongClickListener { _, _, pos, _ -> showParams(rows[pos]); true }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // v1.3.12 §10.6: "models" is not a tab destination — the dead bar
        // with no highlighted tab is removed; this screen is reached from Keys.
        reload()
    }

    private fun rowView(): LinearLayout {
        val v = LinearLayout(this)
        v.orientation = LinearLayout.VERTICAL
        v.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        v.background = Ui.round(Ui.SURFACE, 12f)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
        v.layoutParams = lp
        val name = TextView(this)
        name.textSize = 15f
        name.setTextColor(Ui.TEXT)
        name.id = android.R.id.text1
        v.addView(name)
        val sub = TextView(this)
        sub.textSize = 12f
        sub.setTextColor(Ui.DIM)
        sub.id = android.R.id.text2
        v.addView(sub)
        return v
    }

    private fun bind(v: LinearLayout, r: Row) {
        val name = v.getChildAt(0) as TextView
        val sub = v.getChildAt(1) as TextView
        name.text = r.model
        val badge = when {
            r.live && r.keyless -> " · no key needed"
            !r.live -> " · add a key to use"
            else -> ""
        }
        val tuned = if (r.providerId.isNotBlank() && Store.params(r.providerId, r.model) != null)
            " · ⚙ params" else ""
        sub.text = r.providerName +
            (if (r.ctxLabel.isNotBlank()) "  · " + r.ctxLabel else "") + badge + tuned
    }

    private fun namesMatch(a: String, b: String): Boolean {
        // P2-20: same rule as the key-import platform match (P1-37) — exact
        // equality after case/space/punctuation normalisation. The substring
        // match pointed "ai" at Airforce and "a" at Cerebras, and could show
        // a similarly-named provider as live for a catalog row.
        val x = a.trim().lowercase().filter { it.isLetterOrDigit() }
        val y = b.trim().lowercase().filter { it.isLetterOrDigit() }
        return x.isNotEmpty() && x == y
    }

    /** P1-68 (Muse residual): the row build — provider sort, catalog scan
     *  and row sort over hundreds of entries — used to run ON the UI thread
     *  on every keystroke debounce and resume. It now runs on a worker; the
     *  newest generation paints, stale builds are dropped. */
    private var reloadGen = 0
    private fun reload() {
        val q = search.text.toString().trim().lowercase()
        val gen = ++reloadGen
        Thread {
            val built = ArrayList<Row>()
            // Muse residual (item 68): the lowercase provider name is
            // precomputed once per reload instead of once per row per query.
            val provs = Store.providers.sortedBy { it.name.lowercase() }
                .map { Pair(it, it.name.lowercase()) }
            // Muse residual B69 (round 3): the per-model row build moved to
            // the pure companion providerRows — the models screen and the
            // JVM tests now share one row build, so a regression here is a
            // regression the tests see.
            built.addAll(providerRows(provs, q))
            cat?.let { c ->
                for (e in c.entries) {
                    // P1-69: skip only the ids the provider actually lists — the
                    // old "any models at all" skip made a whole platform's catalog
                    // vanish once one fetch populated its list. A provider that is
                    // disabled, or that does not allow this model, now shows the
                    // row as not live instead of hiding it.
                    val match = provs.firstOrNull { namesMatch(it.first.name, e.platformName) }?.first
                    if (match != null && match.models.any { it.equals(e.modelId, ignoreCase = true) }) continue
                    if (q.isNotEmpty() && !(e.modelId.lowercase().contains(q) ||
                            e.platformName.lowercase().contains(q))) continue
                    val live = match != null && match.enabled &&
                        (match.models.isEmpty() || match.models.any { it.equals(e.modelId, ignoreCase = true) }) &&
                        // batch-4 (item 69): the Allowed set binds the live flag too
                        (match.allowed.isEmpty() ||
                            match.allowed.any { it.equals(e.modelId, ignoreCase = true) })
                    built.add(Row(e.modelId, e.platformName, match?.id ?: "", true, live,
                        if (e.contextWindow > 0) fmtCtx(e.contextWindow) + " ctx" else ""))
                }
            }
            built.sortWith(compareBy({ !it.live }, { it.model.lowercase() }))
            // P1-68: snapshot the field once — a mutable property cannot smart-cast.
            val cat2 = cat
            val countText = when {
                cat2 != null -> cat2.modelCount.toString() + " models · " + cat2.platformCount +
                    " providers · catalog v" + cat2.version
                else -> Store.providers.sumOf { it.models.size }.toString() +
                    " models from your keys · sync the catalog in Settings"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                // A newer generation is pending — this build is stale.
                if (gen != reloadGen) return@runOnUiThread
                rows.clear()
                rows.addAll(built)
                countLine.text = countText
                (list.adapter as BaseAdapter).notifyDataSetChanged()
            }
        }.start()
    }

    private fun fmtCtx(n: Long): String {
        return when {
            n >= 1048576 && n % 1048576 == 0L -> (n / 1048576).toString() + "M"
            n >= 1048576 -> String.format(Locale.US, "%.1fM", n / 1048576.0)
            else -> (n / 1024).toString() + "K"
        }
    }

    /** Wishlist item 3: the per-model parameters dialog. Blank fields send
     *  nothing (safest for reasoning models); saving both blank clears. */
    private fun showParams(r: Row) {
        if (r.providerId.isBlank()) {
            Ui.toast(this, "Add " + r.providerName + " from the Keys tab first")
            return
        }
        val cur = Store.params(r.providerId, r.model)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0)
        fun field(hint: String, value: String): EditText {
            val e = EditText(this)
            e.hint = hint
            e.setText(value)
            e.setTextColor(Ui.TEXT)
            e.setHintTextColor(Ui.DIM)
            e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            e.background = Ui.round(Ui.INPUT_BG, 12f)
            e.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
            e.isSingleLine = true
            box.addView(e, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.setMargins(0, Ui.dp(this, 8), 0, 0)
            })
            return e
        }
        val tempE = field("Temperature (e.g. 0.7 — blank = default)",
            if (cur?.temperature != null) cur.temperature.toString() else "")
        val tokE = field("Max tokens (e.g. 2048 — blank = default)",
            if (cur?.maxTokens != null) cur.maxTokens.toString() else "")
        val info = Ui.tv(this, "Long-press a model for these. Empty fields send nothing, which reasoning models prefer.", 12f, Ui.DIM)
        info.setPadding(0, Ui.dp(this, 10), 0, 0)
        box.addView(info)
        val dlg = AlertDialog.Builder(this)
            .setTitle(r.model)
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        val shown = Dialogs.beautify(dlg)
        shown.show()
        // P2-20: invalid input keeps the dialog open with the error — the
        // old return@setPositiveButton skipped the save but the dialog still
        // closed, losing the typed values. Temperature: finite, 0..2.
        shown.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val t = tempE.text.toString().trim()
            val m = tokE.text.toString().trim()
            val td = t.toDoubleOrNull()
            when {
                t.isNotEmpty() && td == null -> {
                    Ui.toast(this, "Temperature must be a number like 0.7"); return@setOnClickListener }
                t.isNotEmpty() && (td!!.isNaN() || td.isInfinite()) -> {
                    Ui.toast(this, "Temperature must be a finite number"); return@setOnClickListener }
                t.isNotEmpty() && (td!! < 0.0 || td > 2.0) -> {
                    Ui.toast(this, "Temperature must be between 0 and 2"); return@setOnClickListener }
            }
            val tok = m.toIntOrNull()
            if (m.isNotEmpty() && (tok == null || tok <= 0)) {
                Ui.toast(this, "Max tokens must be a positive number"); return@setOnClickListener
            }
            // P2-4 (recheck part 3): same 1M cap as the LAN path.
            if (tok != null && tok > ModelParams.MAX_TOKENS_CAP) {
                Ui.toast(this, "Max tokens must be at most " + ModelParams.MAX_TOKENS_CAP)
                return@setOnClickListener
            }
            Store.setParams(r.providerId, r.model,
                if (t.isEmpty()) null else td, tok)
            Ui.toast(this, if (t.isEmpty() && m.isEmpty()) "Parameters cleared" else "Parameters saved")
            reload()
            shown.dismiss()
        }
    }

    private fun open(r: Row) {
        if (r.live && r.providerId.isNotBlank()) {
            val i = Intent(this, MainActivity::class.java)
            i.putExtra("bc_provider", r.providerId)
            i.putExtra("bc_model", r.model)
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(i)
            finish()
        } else {
            Ui.toast(this, "Add " + r.providerName + " from the Keys tab first")
            startActivity(Intent(this, ProvidersActivity::class.java))
        }
    }
}
