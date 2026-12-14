package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** v1.0.0: the usage analytics screen, FreeLLMAPI-style: a summary card
 *  (requests, success rate, tokens, average latency) plus one card per
 *  provider with its attempts, success rate, tokens and today's quota. */
class AnalyticsActivity : Activity() {
    private lateinit var listHost: LinearLayout
    /** v1.3.12 screenshot §10.5: the table's time range — "today" | "7d" | "all". */
    private var range = "all"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 4))
        val back = Button(this)
        back.text = "←"
        back.setBackgroundResource(android.R.color.transparent)
        back.setTextColor(Ui.TEXT)
        back.textSize = 20f
        back.setPadding(0, 0, Ui.dp(this, 12), 0)
        back.setOnClickListener { finish() }
        bar.addView(back)
        val title = Ui.tv(this, "Analytics", 18f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        bar.addView(title)
        // v1.3.12 screenshot §10.5: Clear analytics lives in the title bar.
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val clearBtn = Button(this)
        clearBtn.text = "Clear"
        clearBtn.setBackgroundResource(android.R.color.transparent)
        clearBtn.setTextColor(Ui.ERROR)
        clearBtn.isAllCaps = false
        clearBtn.textSize = 14f
        clearBtn.setOnClickListener {
            Dialogs.confirm(this, "Clear analytics",
                "Delete all usage stats and the per-model event log?", "Clear") {
                // P1-71: both clears inside one lock — a request completing
                // between the two used to leave stats and the event log
                // disagreeing about the same moment.
                synchronized(Store.events) {
                    Store.stats.clear()
                    Store.events.clear()
                }
                Store.save()
                Ui.toast(this, "Analytics cleared")
                rebuild()
            }
        }
        bar.addView(clearBtn)
        root.addView(bar, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val scroll = ScrollView(this)
        listHost = LinearLayout(this)
        listHost.orientation = LinearLayout.VERTICAL
        val pad = Ui.dp(this, 16)
        listHost.setPadding(pad, pad / 2, pad, pad)
        scroll.addView(listHost, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rebuild()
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
        if (::listHost.isInitialized) rebuild()
    }

    private fun rebuild() {
        listHost.removeAllViews()
        // P2-19: the range chips scope EVERY card — the summary and provider
        // cards used to stay all-time while only the table moved.
        val now = System.currentTimeMillis()
        val dayMs = 24L * 60 * 60 * 1000
        val cutoff = when (range) {
            "today" -> { val c = java.util.Calendar.getInstance()
                c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0)
                c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
                c.timeInMillis }
            "7d" -> now - 7 * dayMs
            else -> 0L
        }
        val evs: List<UsageEvent> = synchronized(Store.events) { ArrayList(Store.events) }
            .filter { it.ts >= cutoff }
        var attempts = evs.size
        var successes = evs.count { it.ok }
        // P2-19: a stopped reply used to contribute its −1 token sentinel.
        var tokens = evs.sumOf { maxOf(it.tokens, 0) }
        var latSum = 0L
        var latN = 0
        for (e in evs) if (e.ok && e.latMs > 0) { latSum += e.latMs; latN++ }
        val summary = Ui.card(this)
        val st = Ui.tv(this, "All providers", 14f, Ui.TEXT)
        st.typeface = Typeface.DEFAULT_BOLD
        summary.addView(st)
        summary.addView(Ui.tv(this,
            attempts.toString() + " requests · " + pct(successes, attempts) + " success · " +
                tokens + " tokens" +
                (if (latN > 0) " · avg " + (latSum / latN / 1000.0).let {
                    String.format(Locale.US, "%.1f", it) } + "s" else ""),
            13f, Ui.DIM))
        summary.setPadding(summary.paddingLeft, summary.paddingTop, summary.paddingRight,
            summary.paddingBottom)
        listHost.addView(summary)

        // v1.3.12 screenshot §10.5: Today / 7d / All chips above the table.
        val chips = LinearLayout(this)
        chips.orientation = LinearLayout.HORIZONTAL
        for (r in listOf("today" to "Today", "7d" to "7 days", "all" to "All")) {
            val b = Button(this)
            b.text = r.second
            b.isAllCaps = false
            b.textSize = 13f
            b.minimumWidth = 0
            val sel = range == r.first
            b.setTextColor(if (sel) Ui.BG else Ui.TEXT)
            b.background = Ui.round(if (sel) Ui.ACCENT else Ui.SURFACE, 16f)
            b.setOnClickListener { range = r.first; rebuild() }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 8), 0)
            chips.addView(b, lp)
        }
        listHost.addView(chips)

        // Per-model table from the ranged event log (evs computed once at
        // the top of rebuild — P2-19).
        val price = Store.settings.estPricePerM
        if (evs.isEmpty()) {
            listHost.addView(card("Per-model usage",
                "No per-model events in this range yet — they start recording from this version."))
        } else {
            val c = LinearLayout(this)
            c.orientation = LinearLayout.VERTICAL
            c.background = Ui.round(Ui.SURFACE, 12f)
            c.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = Ui.dp(this, 8)
            c.layoutParams = lp
            val t = Ui.tv(this, "Per-model usage", 14f, Ui.TEXT)
            t.typeface = Typeface.DEFAULT_BOLD
            c.addView(t)
            data class Key(val pid: String, val model: String)
            val agg = LinkedHashMap<Key, IntArray>()  // attempts, successes, tokens
            val latAgg = HashMap<Key, MutableList<Long>>()
            for (e in evs) {
                val k = Key(e.providerId, e.model)
                val arr = agg.getOrPut(k) { IntArray(3) }
                arr[0]++; if (e.ok) arr[1]++
                arr[2] += maxOf(e.tokens, 0)  // P2-19: stopped ≠ −1
                if (e.ok && e.latMs > 0) latAgg.getOrPut(k) { ArrayList() }.add(e.latMs)
            }
            val ordered = agg.entries.sortedByDescending { it.value[0] }
            for ((i, en) in ordered.withIndex()) {
                if (i >= 15) {
                    c.addView(Ui.tv(this, "+ " + (ordered.size - 15) + " more models", 11f, Ui.DIM))
                    break
                }
                val k = en.key; val v = en.value
                val pname = Store.providers.firstOrNull { it.id == k.pid }?.name ?: k.pid
                val row = Ui.tv(this, pname + " / " + k.model, 13f, Ui.TEXT)
                row.maxLines = 1
                row.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                c.addView(row)
                val lats = latAgg[k]
                val lat = if (!lats.isNullOrEmpty()) " · " + String.format(Locale.US,
                    "%.1fs", lats.sum() / lats.size / 1000.0) else ""
                val est = if (price > 0 && v[2] > 0) " · est. $" + cost(v[2], price) else ""
                c.addView(Ui.tv(this,
                    v[0].toString() + " attempts · " + pct(v[1], v[0]) + " ok · " +
                        v[2] + " tokens" + lat + est, 12f, Ui.DIM))
            }
            listHost.addView(c)
        }

        // Failures in range, newest first.
        val fails = evs.filter { !it.ok }.sortedByDescending { it.ts }.take(20)
        if (fails.isNotEmpty()) {
            val body = StringBuilder()
            val fmt = java.text.SimpleDateFormat("MMM d HH:mm", Locale.US)
            for (f in fails) {
                val pname = Store.providers.firstOrNull { it.id == f.providerId }?.name ?: f.providerId
                if (body.isNotEmpty()) body.append("\n")
                body.append(fmt.format(java.util.Date(f.ts))).append(" · ")
                    .append(pname).append(" / ").append(f.model)
                    .append(" — ").append(f.err.ifBlank { "failed" })
            }
            if (evs.count { !it.ok } > 20)
                body.append("\n… and ").append(evs.count { !it.ok } - 20).append(" more")
            listHost.addView(card("Failures (" + evs.count { !it.ok } + ")", body.toString()))
        }

        // P2-19: provider cards come from the ranged event log too.
        val provEv = HashMap<String, MutableList<UsageEvent>>()
        for (e in evs) provEv.getOrPut(e.providerId) { ArrayList() }.add(e)
        val rows = Store.providers
            .filter { (provEv[it.id]?.size ?: 0) > 0 }
            .sortedByDescending { provEv[it.id]?.size ?: 0 }
        // P1-71: no early return — the per-chat usage card below must be
        // added even when no provider has events in this range.
        if (rows.isEmpty()) {
            listHost.addView(card("Nothing yet", "Send a message — usage shows up here."))
        } else for (p in rows) {
            val pe = provEv[p.id]!!
            val okN = pe.count { it.ok }
            val tokN = pe.sumOf { maxOf(it.tokens, 0) }
            val lats = pe.mapNotNull { if (it.ok && it.latMs > 0) it.latMs else null }
            val lat = if (lats.isNotEmpty()) " · " +
                String.format(Locale.US, "%.1fs", lats.sum() / lats.size / 1000.0) else ""
            val c = card(p.name,
                pct(okN, pe.size) + " success · " + pe.size + " attempts · " +
                    tokN + " tokens" + lat + quotaLine(p))
            // v1.3.12 screenshot §10.5: Test and Open actions per provider.
            val btnRow = LinearLayout(this)
            btnRow.orientation = LinearLayout.HORIZONTAL
            fun act(label: String, fn: () -> Unit) {
                val b = Button(this)
                b.text = label
                b.isAllCaps = false
                b.textSize = 12f
                b.minimumWidth = 0
                b.minimumHeight = 0
                b.setTextColor(Ui.TEXT)
                b.background = Ui.round(Ui.SURFACE, 8f)
                // theme Button padding is tall — with a fixed pill height it
                // clipped the label's bottom half on-device; pin it flat.
                b.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0)
                b.setOnClickListener { fn() }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 34))
                lp.setMargins(0, Ui.dp(this, 6), Ui.dp(this, 8), 0)
                btnRow.addView(b, lp)
            }
            act("Test") {
                val m = p.models.firstOrNull()
                if (m == null) Ui.toast(this, "No models to test — open the provider first")
                else Thread {
                    val r = ChatClient.testProvider(p, m)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                        Ui.toast(this, p.name + " / " + m + ": " +
                            (if (r.ok) "Ready" else "Failed — " + r.detail))
                    }
                }.start()
            }
            act("Open") {
                startActivity(android.content.Intent(this, ProvidersActivity::class.java)
                    .putExtra("edit", p.id))
            }
            c.addView(btnRow)
            listHost.addView(c)
        }

        // Wishlist item 4: per-chat token count and estimated cost. The price
        // is one flat number the user sets here; 0 hides the estimate.
        addChatUsage()
    }

    /** Wishlist item 4: the per-chat usage card. */
    private fun addChatUsage() {
        val price = Store.settings.estPricePerM
        data class Row(val title: String, val msgs: Int, val tokens: Int)
        val rows = Store.chats.map { c ->
            Row(c.title.ifBlank { "Untitled" }, c.messages.size,
                c.messages.sumOf { if (it.role == "assistant") it.tokens else 0 })
        }
        val total = rows.sumOf { it.tokens }
        val body = StringBuilder()
        body.append(if (total > 0) total.toString() + " tokens across " +
            rows.count { it.tokens > 0 } + " chats" else "No replies yet")
        if (total > 0 && price > 0)
            body.append(" · est. $" + cost(total, price))
        body.append("\n")
        for (r in rows.filter { it.tokens > 0 }.sortedByDescending { it.tokens }.take(12))
            body.append("\n").append(r.title).append(" — ").append(r.msgs)
                .append(" msgs · ").append(r.tokens).append(" tokens")
        if (price > 0) body.append("\n\nEstimates use a flat $").append(price)
            .append(" per 1M tokens — not a bill.")
        val c = card("Per-chat usage", body.toString())
        // Tap the card to set or clear the estimate price.
        c.setOnClickListener { askPrice() }
        c.isClickable = true
        listHost.addView(c)
        val hint = Ui.tv(this, "Tap this card to set a $ per 1M tokens estimate", 11f, Ui.DIM)
        hint.setPadding(0, Ui.dp(this, 2), 0, 0)
        listHost.addView(hint)
    }

    /** Wishlist item 4: the flat price the estimates use. */
    private fun askPrice() {
        val box = EditText(this)
        box.hint = "e.g. 2.00 — blank = no estimate"
        box.setText(if (Store.settings.estPricePerM > 0.0)
            Store.settings.estPricePerM.toString() else "")
        box.setTextColor(Ui.TEXT)
        box.setHintTextColor(Ui.DIM)
        box.isSingleLine = true
        val pad = Ui.dp(this, 20)
        val host = LinearLayout(this)
        host.orientation = LinearLayout.VERTICAL
        host.setPadding(pad, pad / 2, pad, 0)
        host.addView(box)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Est. price per 1M tokens ($)")
            .setView(host)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        Dialogs.beautify(dlg).show()
        // P2: the auto-dismiss positive button closed the dialog on invalid
        // input and the typed price was lost. Save is handled by hand so an
        // invalid value keeps the dialog open with the text intact.
        // (P2-19 stands: non-finite and negative are refused, never "off".)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val raw = box.text.toString().trim()
            val v = raw.toDoubleOrNull()
            when {
                raw.isEmpty() -> {
                    Store.settings.estPricePerM = 0.0
                    Store.save(); Ui.toast(this, "Estimate off"); dlg.dismiss(); rebuild()
                }
                v == null || !v.isFinite() ->
                    Ui.toast(this, "Enter a number like 2.00 — blank means off")
                v <= 0.0 -> Ui.toast(this, "Price can't be negative")
                else -> {
                    Store.settings.estPricePerM = v
                    Store.save()
                    Ui.toast(this, "Estimate price set")
                    dlg.dismiss(); rebuild()
                }
            }
        }
    }

    /** Wishlist item 4: cost of n tokens at price per 1M, as a short string. */
    private fun cost(n: Int, price: Double): String {
        val d = n / 1_000_000.0 * price
        return if (d > 0.0 && d < 1.0) String.format(Locale.US, "%.4f", d)
        else String.format(Locale.US, "%.2f", d)
    }

    private fun pct(n: Int, d: Int): String =
        if (d <= 0) "—" else (n * 100 / d).toString() + "%"

    private fun quotaLine(p: Provider): String =
        // P2-19: the daily limit is per key — multiply by the key count.
        if (p.dailyLimit > 0) " · today " + p.dailyUsed + "/" +
            (p.dailyLimit * maxOf(p.validKeys().size, 1)) else ""

    private fun card(title: String, body: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = Ui.round(Ui.SURFACE, 12f)
        c.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12))
        val t = Ui.tv(this, title, 14f, Ui.TEXT)
        t.typeface = Typeface.DEFAULT_BOLD
        c.addView(t)
        c.addView(Ui.tv(this, body, 13f, Ui.DIM))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 8)
        c.layoutParams = lp
        return c
    }
}
