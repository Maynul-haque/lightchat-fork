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
        val sb = StringBuilder()
        val crash = Store.crashLog()
        if (crash.isNotBlank()) {
            sb.append("=== LAST CRASH ===").append('\n').append(crash).append("\n\n")
        }
        // v0.5.1: the startup/network trace (debug.log) — this is what
        // pinpoints a launch crash, since it is flushed on every write.
        val trace = TraceLog.readTail()
        if (trace.isNotBlank()) {
            sb.append("=== TRACE (debug.log) ===").append('\n').append(trace).append("\n\n")
        }
        // v1.4.6 item 73: the provider error-body ring — the raw 4xx/5xx text
        // a diagnosis needs, kept even after the moment has passed.
        val errs = TraceLog.readErrors()
        if (errs.isNotBlank()) {
            sb.append("=== PROVIDER ERROR BODIES (errors.log) ===").append('\n').append(errs).append("\n\n")
        }
        synchronized(Store.logLines) {
            // v1.3.9 item 46: newest events on top (logLines appends newest
            // at the end, so the display walks it backwards).
            if (Store.logLines.isEmpty()) sb.append("(no log entries)")
            else for (l in Store.logLines.asReversed()) sb.append(l).append('\n')
        }
        // P2: the single TextView used to hold the whole log — a huge log
        // made layout crawl. Render the tail, like Share does.
        var shown = sb.toString()
        if (shown.length > 200_000)
            shown = "\u2026(last 200,000 of " + shown.length + " chars)\u2026\n" +
                shown.substring(shown.length - 200_000)
        body.text = shown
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
    }
}
