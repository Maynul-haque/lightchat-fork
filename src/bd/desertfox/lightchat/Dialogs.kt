package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.util.TypedValue
import android.widget.HorizontalScrollView
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

object Dialogs {

    /** Batch C — beautiful dialogs: the default AlertDialog is a square box
     *  with sharp corners. Rounded corners (18 dp), a soft 1 dp border and
     *  the neutral dark surface matching the ChatGPT-like theme. Call AFTER
     *  show() — the buttons only exist then. The app theme is already dark
     *  (Theme.Material.NoActionBar), so the dialog's default light text
     *  stays readable on the dark surface. */
    fun beautify(dlg: AlertDialog): AlertDialog {
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(Ui.SURFACE)
        bg.cornerRadius = Ui.dp(dlg.context, 18).toFloat()
        bg.setStroke(Ui.dp(dlg.context, 1), Ui.BORDER)
        dlg.window?.setBackgroundDrawable(bg)
        dlg.findViewById<TextView>(android.R.id.title)?.setTextColor(Ui.TEXT)
        dlg.findViewById<TextView>(android.R.id.message)?.setTextColor(Ui.TEXT)
        for (b in arrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE,
            AlertDialog.BUTTON_NEUTRAL)) {
            // P1-41: theme-aware button colour — the hardcoded white vanished
            // on the light theme's white surface.
            dlg.getButton(b)?.setTextColor(Ui.TEXT)
        }
        // P1-41 (Muse follow-up): the framework item list keeps the dark
        // base theme's light text even on the light surface. The one-shot
        // layout listener only painted the rows that were visible at first
        // layout — rows scrolled in LATER came back light-on-white. The
        // painter now stays attached for the dialog's whole life, so every
        // layout pass (scroll included) repaints the visible rows.
        dlg.listView?.let { lv ->
            fun paintItems() {
                for (i in 0 until lv.childCount)
                    (lv.getChildAt(i) as? TextView)?.setTextColor(Ui.TEXT)
            }
            paintItems()
            lv.viewTreeObserver.addOnGlobalLayoutListener(
                object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() { paintItems() }
                })
        }
        return dlg
    }

    // onYes stays LAST so existing trailing-lambda callers keep binding.
    fun confirm(act: Activity, title: String, msg: String, yesLabel: String,
                onNo: () -> Unit = {}, onYes: () -> Unit) {
        beautify(AlertDialog.Builder(act).setTitle(title).setMessage(msg)
            .setPositiveButton(yesLabel) { _, _ -> onYes() }
            .setNegativeButton("Cancel") { _, _ -> onNo() }
            // R1-B P1-5: dismissal (back press / tap outside) is a no too,
            // so a queued sequence of confirmations can move on.
            .setOnCancelListener { onNo() }
            .show())
    }

    fun input(act: Activity, title: String, prefill: String, onOk: (String) -> Unit) {
        val et = EditText(act)
        et.setText(prefill)
        et.setTextColor(Ui.TEXT)
        et.setHintTextColor(Ui.DIM)
        et.setPadding(Ui.dp(act, 20), Ui.dp(act, 12), Ui.dp(act, 20), Ui.dp(act, 12))
        beautify(AlertDialog.Builder(act).setTitle(title).setView(et)
            .setPositiveButton("OK") { _, _ -> onOk(et.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show())
    }

    /** Model picker grouped by provider. Model tap -> onPick. "Fetch models first" opens Providers.
     *  v0.6.0: the current model gets a ✓, and the last-used model is
     *  sorted first within its provider's list. */
    fun modelPicker(act: Activity, currentModel: String = "", onPick: (Provider, String) -> Unit,
                    lastServed: String = "", onAuto: (() -> Unit)? = null,
                    onCombo: (() -> Unit)? = null,
                    currentKey: String = "", lastServedKey: String = "",
                    currentProviderId: String = "") {
        var dlgRef: android.app.Dialog? = null
        // rows: model (1, provider name under it) / fetch-hint (2) / Auto (3) /
        // Favourite combo (4, entry preview under it)
        class Row(val type: Int, val text: String, val provider: Provider?, val model: String?,
                  val sub: String? = null)

        val rows = ArrayList<Row>()
        // v1.2.3: open with the CURRENT model's provider pre-selected — its
        // chip in the strip is highlighted and the list is filtered to it,
        // so the ✓ row lands in view. Auto or an unknown id keeps "All".
        var selProv: Provider? = if (currentModel.isNotBlank() && currentModel != Router.AUTO)
            // P2 UI: the chat's OWN provider preselects first — two
            // providers can carry the same model id, and "first enabled
            // match" lit the wrong chip.
            Store.providers.firstOrNull { it.enabled && it.id == currentProviderId }
                ?: Store.providers.firstOrNull { it.enabled && it.models.contains(currentModel) }
        else null
        var query = ""

        fun buildRows() {
            rows.clear()
            val t = query.trim().lowercase()
            // v1.2.0: "Auto" sits at the very top — the routing strategy picks
            // the provider and model for every message.
            if (onAuto != null && (t.isEmpty() || "auto".contains(t)))
                rows.add(Row(3, "Auto", null, null))
            // v1.4.3 wishlist 65/66: the ACTIVE combo's row sits directly
            // under Auto — only when the chat picker can switch to it
            // (onCombo != null), the active combo has entries, the search
            // matches, and the All chip is selected (a specific provider
            // chip filters the list to that provider, so the combo row
            // hides there).
            if (onCombo != null && selProv == null) {
                val combo = Router.activeCombo()
                if (combo != null && combo.entries.isNotEmpty() &&
                    (t.isEmpty() || "combo".contains(t) || "favourite".contains(t) ||
                        combo.name.lowercase().contains(t))) {
                    val es = combo.entries
                    val head = es.take(2).joinToString(" · ") { it.m }
                    val rest = es.size - 2
                    rows.add(Row(4, combo.name, null, null,
                        head + (if (rest > 0) " · +" + rest else "")))
                }
            }
            val lastUsed = Store.settings.lastUsedModel
            val targets = if (selProv != null) listOf<Provider>(selProv!!)
            else Store.providers.filter { it.enabled }
            for (p in targets) {
                val visible = ArrayList<String>()
                for (m in p.models) {
                    if (p.allowed.isNotEmpty() && !p.allowed.contains(m)) continue
                    if (t.isNotEmpty() && !m.lowercase().contains(t)) continue
                    visible.add(m)
                }
                // Last-used model first (within its provider), so the model
                // the user actually chats with is always at the top.
                if (lastUsed.isNotEmpty() && visible.remove(lastUsed)) visible.add(0, lastUsed)
                if (selProv == null && t.isNotEmpty() && visible.isEmpty()) continue
                if (p.models.isEmpty()) rows.add(Row(2, "Fetch models first", p, null))
                // P2 UI: a search-filtered empty list is NOT an
                // allowed-list miss — say so instead of the wrong label.
                else if (visible.isEmpty() && t.isNotEmpty())
                    rows.add(Row(2, "No models match this search", p, null))
                else if (visible.isEmpty()) rows.add(Row(2, "No allowed models — pick them in Providers", p, null))
                else for (m in visible) rows.add(Row(1, m, p, m))
            }
        }
        buildRows()

        val search = EditText(act)
        search.hint = "Search models…"
        search.setHintTextColor(Ui.DIM)
        search.setTextColor(Ui.TEXT)
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        search.background = Ui.round(Ui.INPUT_BG, 10f)
        search.isSingleLine = true
        search.setPadding(Ui.dp(act, 14), Ui.dp(act, 10), Ui.dp(act, 14), Ui.dp(act, 10))

        val list = ListView(act)
        list.divider = null
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Row = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 1
            override fun getItemViewType(position: Int): Int = 0
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                val r = rows[position]
                // P1-10: reuse the row view instead of allocating a layout per row.
                val box = convertView as? LinearLayout ?: LinearLayout(act).also {
                    it.orientation = LinearLayout.VERTICAL
                    it.setPadding(Ui.dp(act, 20), Ui.dp(act, 9), Ui.dp(act, 20), Ui.dp(act, 9))
                }
                box.removeAllViews()
                if (r.type == 0) {
                    val t = Ui.tv(act, r.text, 12f, Ui.DIM)
                    t.typeface = android.graphics.Typeface.DEFAULT_BOLD
                    box.addView(t)
                    // provider name opens the Providers screen
                    box.setOnClickListener {
                        act.startActivity(Intent(act, ProvidersActivity::class.java))
                        dlgRef?.dismiss()
                    }
                } else {
                    // P2-16: pair match when the caller can supply the
                    // provider; legacy model-only match otherwise (callers
                    // without provider context, e.g. the default-model picker
                    // in Settings).
                    val isCurrent = (r.type == 1 && r.model != null &&
                        if (currentKey.isNotBlank() && r.provider != null)
                            currentKey == r.provider.id + "|" + r.model
                        else r.model == currentModel) ||
                        (r.type == 3 && currentModel == Router.AUTO) ||
                        (r.type == 4 && currentModel == Router.COMBO)
                    val label = if (isCurrent) "✓ " + r.text else r.text
                    val tv = Ui.tv(act, label, 15f, Ui.TEXT)
                    if (isCurrent) tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
                    box.addView(tv)
                    // v1.2.1: the provider name sits UNDER the model — the
                    // separate header row above each group is gone.
                    if (r.type == 1 && r.provider != null) {
                        // v1.4.0: the row that served the chat's last reply
                        // gets a "last reply" marker on its provider line.
                        // P2-16: (provider, model) pair when the caller
                        // supplies the key; legacy display-string match else.
                        val served =
                            if (lastServedKey.isNotBlank() && r.model != null)
                                lastServedKey == r.provider.id + "|" + r.model
                            else lastServed.isNotBlank() &&
                                lastServed == r.provider.name + " / " + r.model
                        val sub = Ui.tv(act, if (served) r.provider.name + " · last reply"
                            else r.provider.name, 12f, Ui.DIM)
                        box.addView(sub)
                    }
                    // v1.4.0: the Auto row shows who served the last reply —
                    // in Auto mode the strategy may pick a different opener
                    // every message, so the picker says where it went.
                    if (r.type == 3 && lastServed.isNotBlank()) {
                        box.addView(Ui.tv(act, "Last reply by " + lastServed, 12f, Ui.DIM))
                    }
                    // v1.4.2: the combo row previews its entries — the
                    // __combo__ sentinel itself never renders.
                    if (r.type == 4 && r.sub != null) {
                        box.addView(Ui.tv(act, r.sub, 12f, Ui.DIM))
                    }
                    box.setOnClickListener {
                        if (r.type == 1 && r.provider != null && r.model != null) {
                            onPick(r.provider, r.model)
                            dlgRef?.dismiss()
                        } else if (r.type == 3) {
                            onAuto?.invoke()
                            dlgRef?.dismiss()
                        } else if (r.type == 4) {
                            onCombo?.invoke()
                            dlgRef?.dismiss()
                        } else if (r.type == 2) {
                            act.startActivity(Intent(act, ProvidersActivity::class.java))
                            dlgRef?.dismiss()
                        }
                    }
                }
                return box
            }
        }
        list.adapter = adapter

        fun refresh() {
            buildRows()
            adapter.notifyDataSetChanged()
            // v1.2.1: reopening the picker lands on the current selection —
            // the ✓ row — instead of the top of the list.
            val idx = rows.indexOfFirst {
                (it.type == 1 && it.model != null && it.model == currentModel) ||
                    (it.type == 3 && currentModel == Router.AUTO) ||
                    (it.type == 4 && currentModel == Router.COMBO)
            }
            list.setSelection(if (idx >= 0) idx else 0)
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                query = s?.toString() ?: ""
                refresh()
                list.setSelection(0)
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        // provider filter chips, horizontally scrollable
        val chipRow = LinearLayout(act)
        chipRow.orientation = LinearLayout.HORIZONTAL
        val hscroll = HorizontalScrollView(act)
        hscroll.isHorizontalScrollBarEnabled = false
        hscroll.addView(chipRow, ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT)
        var selChip: TextView? = null
        fun buildChips() {
            chipRow.removeAllViews()
            fun chip(label: String, sel: Boolean, onClick: () -> Unit) {
                val c = TextView(act)
                c.text = label
                c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                c.setPadding(Ui.dp(act, 14), Ui.dp(act, 7), Ui.dp(act, 14), Ui.dp(act, 7))
                c.background = Ui.round(if (sel) Ui.ACCENT else Ui.SURFACE, 20f)
                c.setTextColor(if (sel) Ui.ACCENT_TEXT else Ui.TEXT)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.marginEnd = Ui.dp(act, 8)
                chipRow.addView(c, lp)
                c.setOnClickListener { onClick() }
                if (sel) selChip = c
            }
            chip("All", selProv == null) { selProv = null; buildChips(); refresh() }
            for (p in Store.providers) {
                if (!p.enabled) continue
                chip(p.name, selProv === p) { selProv = p; buildChips(); refresh() }
            }
        }
        buildChips()

        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        // v1.3.11 item 54: fill the dialog's height so the model list takes
        // the stretch and the search box + provider strip stay pinned to the
        // bottom of the popup at every list size.
        wrap.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        // v1.2.2: the model list on top; the search box and the provider
        // strip sit in the popup's bottom bar.
        // v1.3.12 §10.1: our own title row (plain Dialog, not AlertDialog).
        val titleTv = Ui.tv(act, "Select model", 17f, Ui.TEXT)
        titleTv.typeface = android.graphics.Typeface.DEFAULT_BOLD
        titleTv.setPadding(Ui.dp(act, 20), Ui.dp(act, 16), Ui.dp(act, 20), Ui.dp(act, 8))
        wrap.addView(titleTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wrap.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val slp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        slp.setMargins(Ui.dp(act, 12), Ui.dp(act, 4), Ui.dp(act, 12), Ui.dp(act, 4))
        wrap.addView(search, slp)
        val hlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hlp.setMargins(Ui.dp(act, 12), 0, Ui.dp(act, 12), Ui.dp(act, 6))
        wrap.addView(hscroll, hlp)
        // §10.1: CANCEL pinned at the very bottom, a hairline above it.
        val hair = View(act)
        hair.setBackgroundColor(Ui.BORDER)
        val hairLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(act, 1))
        hairLp.setMargins(Ui.dp(act, 12), Ui.dp(act, 4), Ui.dp(act, 12), 0)
        wrap.addView(hair, hairLp)
        val cancelBtn = Ui.tv(act, "CANCEL", 14f, Ui.TEXT)
        cancelBtn.gravity = Gravity.CENTER
        cancelBtn.typeface = android.graphics.Typeface.DEFAULT_BOLD
        cancelBtn.setPadding(0, Ui.dp(act, 12), 0, Ui.dp(act, 12))
        cancelBtn.setOnClickListener { dlgRef?.dismiss() }
        wrap.addView(cancelBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // §10.1 root cause: AlertDialog's internal container is WRAP_CONTENT,
        // so a MATCH_PARENT wrap with a weight-1f list never stretched — with
        // 1-2 models the search box and chips floated mid-popup. A plain
        // Dialog with an explicit 92%×85% window and a MATCH_PARENT content
        // root stretches the list for real.
        val dlg = android.app.Dialog(act)
        dlgRef = dlg
        dlg.setContentView(wrap)
        dlg.window?.apply {
            setBackgroundDrawable(Ui.round(Ui.SURFACE, 18f))
            setLayout((act.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                (act.resources.displayMetrics.heightPixels * 0.85f).toInt())
        }
        dlg.show()
        // v1.3.11 item 54: the provider whose model is selected centres in
        // the strip once the dialog is laid out.
        hscroll.post {
            val sc = selChip ?: return@post
            val target = sc.left + sc.width / 2 - hscroll.width / 2
            hscroll.smoothScrollTo(target.coerceAtLeast(0), 0)
        }
    }

    fun toastShort(act: Activity, s: String) {
        Toast.makeText(act, s, Toast.LENGTH_SHORT).show()
    }
}
