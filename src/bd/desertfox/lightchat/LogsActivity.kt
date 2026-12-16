package bd.desertfox.lightchat

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** P2 part2 #30: compose the Logs screen text with a cap PER SECTION.
 *  The old code concatenated crash/trace/errors then newest-first log
 *  lines and tail-capped the whole to 200k — the cap kept the OLDEST
 *  log lines and dropped crash/trace/newest, and Copy/Share inherited
 *  the same wrong end. Each section now keeps its own newest end
 *  (log lines are newest-first, so their head), total stays bounded.
 *  Pure, so the JVM suite pins it. */
internal fun logsDisplayText(crash: String, trace: String, errs: String,
                             logNewestFirst: List<String>): String {
    fun tail(s: String, cap: Int): String =
        if (s.length <= cap) s
        else "\u2026(last " + cap + " of " + s.length + " chars)\u2026\n" +
            s.substring(s.length - cap)
    val sb = StringBuilder()
    if (crash.isNotBlank())
        sb.append("=== LAST CRASH ===\n").append(tail(crash, 40_000)).append("\n\n")
    if (trace.isNotBlank())
        sb.append("=== TRACE (debug.log) ===\n").append(tail(trace, 80_000)).append("\n\n")
    if (errs.isNotBlank())
        sb.append("=== PROVIDER ERROR BODIES (errors.log) ===\n")
            .append(tail(errs, 32_000)).append("\n\n")
    if (logNewestFirst.isEmpty()) sb.append("(no log entries)")
    else {
        var used = 0
        for (l in logNewestFirst) {
            if (used + l.length + 1 > 48_000) {
                sb.append("\u2026(older entries omitted)\n")
                break
            }
            sb.append(l).append('\n')
            used += l.length + 1
        }
    }
    return sb.toString()
}

class LogsActivity : Activity() {

    private lateinit var body: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.statusBar(this)  // P1-45: this screen never painted the status bar
        TraceLog.init(this)
        TraceLog.log("activity", "LogsActivity onCreate")
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        buildUi()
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
        val title = Ui.tv(this, "Logs", 18f, Ui.TEXT)
        // Owner bug (Dec 14): three right-side buttons squeezed the title
        // into "Lo/gs". One line, no wrap.
        title.maxLines = 1
        bar.addView(title,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val copy = Button(this)
        copy.text = "Copy all"
        copy.textSize = 12f
        copy.setTextColor(Ui.TEXT)
        copy.background = Ui.round(Ui.RAISED, 10f)
        copy.isAllCaps = false
        copy.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        copy.setOnClickListener {
            // P2: Copy all put the WHOLE log on the clipboard — a giant log
            // froze on the copy. Same tail cap the share path uses.
            var s = body.text.toString()
            if (s.length > 200_000)
                s = "\u2026(last 200,000 of " + s.length + " chars)\u2026\n" +
                    s.substring(s.length - 200_000)
            Ui.copy(this, s)
        }
        bar.addView(copy)
        // v0.5.1: share the whole log (including the debug trace) so it can
        // be sent to the developer after a crash.
        val share = Button(this)
        share.text = "Share"
        share.textSize = 12f
        share.setTextColor(Ui.TEXT)
        share.background = Ui.round(Ui.RAISED, 10f)
        share.isAllCaps = false
        share.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        val shp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        shp.marginStart = Ui.dp(this, 6)
        share.setOnClickListener {
            val i = android.content.Intent(android.content.Intent.ACTION_SEND)
            i.type = "text/plain"
            // P2-24: a huge log can exceed the Binder transaction limit —
            // share the TAIL (last 200,000 chars) with a note, instead of
            // crashing on the transaction.
            var s = body.text.toString()
            if (s.length > 200_000)
                s = "…(last 200,000 of " + s.length + " chars)…\n" +
                    s.substring(s.length - 200_000)
            i.putExtra(android.content.Intent.EXTRA_TEXT, s)
            try { startActivity(android.content.Intent.createChooser(i, "Share logs")) }
            catch (e: Exception) { Ui.toast(this, "No app to share with") }
        }
        bar.addView(share, shp)
        val clear = Button(this)
        clear.text = "Clear"
        clear.textSize = 12f
        clear.setTextColor(Ui.TEXT)
        clear.background = Ui.round(Ui.RAISED, 10f)
        clear.isAllCaps = false
        clear.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        val clp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        clp.marginStart = Ui.dp(this, 6)
        clp.marginEnd = Ui.dp(this, 10)
        clear.setOnClickListener {
            // P2-24: clear is destructive — ask first.
            android.app.AlertDialog.Builder(this)
                .setTitle("Clear logs?")
                .setMessage("The app log, debug trace, provider errors and crash log are erased.")
                .setPositiveButton("Clear") { _, _ ->
                    // Owner bug (Dec 14): Clear left errors.log (PROVIDER
                    // ERROR BODIES) on screen. Every backing file the screen
                    // shows is wiped together.
                    Store.clearCrashLog()
                    TraceLog.clear()
                    TraceLog.clearErrors()
                    synchronized(Store.logLines) { Store.logLines.clear() }
                    Store.save()
                    refresh()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        bar.addView(clear, clp)
        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)))

        val scroll = ScrollView(this)
        body = TextView(this)
        body.typeface = Typeface.MONOSPACE
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        body.setTextColor(Ui.TEXT)
        body.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12))
        body.setTextIsSelectable(true)
        scroll.addView(body, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        refresh()
    }

    private fun refresh() {
        // P2 part2 #30: per-section caps (logsDisplayText) — the old
        // whole-text tail cap kept the oldest log lines and dropped
        // crash/trace/newest; Copy/Share read body.text, so they now
        // carry the same correct ends.
        val lines = synchronized(Store.logLines) {
            // v1.3.9 item 46: newest events on top.
            Store.logLines.asReversed().toList()
        }
        body.text = logsDisplayText(
            Store.crashLog(), TraceLog.readTail(), TraceLog.readErrors(), lines)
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
        TraceLog.log("activity", "LogsActivity onResume")
        refresh()
        // P2 part2 #30: the onCreate/onResume log lines write async —
        // one delayed re-read so they are not absent until a later
        // manual refresh.
        body.postDelayed({ if (!isFinishing && !isDestroyed) refresh() }, 350)
    }
}
