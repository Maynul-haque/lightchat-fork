package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

/** Phase B: MCP servers screen — add, enable/disable, connect, disconnect
 *  and delete Streamable-HTTP MCP servers. Their tools join the model's
 *  tool list while Tool calling is on (Settings > Advanced). */
class McpActivity : Activity() {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TraceLog.init(this)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)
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
        bar.addView(Ui.tv(this, "MCP servers", 18f, Ui.TEXT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val add = Button(this)
        add.text = "+ Add"
        add.textSize = 12f
        add.setTextColor(Ui.TEXT)
        add.background = Ui.round(0xFF2A2E38.toInt(), 10f)
        add.isAllCaps = false
        add.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        add.setOnClickListener { addDialog() }
        bar.addView(add, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
            it.marginEnd = Ui.dp(this, 10) })
        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)))

        val hint = Ui.tv(this,
            "Tools of connected servers are offered to the model while Tool calling is on.",
            11f, Ui.DIM)
        hint.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 4))
        root.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(this)
        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 16))
        scroll.addView(list, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        refresh()
    }

    private fun button(label: String, action: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 12f
        b.setTextColor(Ui.TEXT)
        b.background = Ui.round(0xFF2A2E38.toInt(), 10f)
        b.isAllCaps = false
        b.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        b.setOnClickListener { action() }
        return b
    }

    private fun refresh() {
        list.removeAllViews()
        val servers = ArrayList(Store.settings.mcpServers)
        if (servers.isEmpty()) {
            list.addView(Ui.tv(this, "No MCP servers yet. Tap + Add to connect one\n(URL of a Streamable-HTTP MCP endpoint).",
                13f, Ui.DIM))
            return
        }
        for (s in servers) {
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.background = Ui.round(Ui.SURFACE, 12f)
            card.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = Ui.dp(this, 8)
            list.addView(card, lp)

            val head = LinearLayout(this)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            val dot = android.view.View(this)
            val dg = android.graphics.drawable.GradientDrawable()
            dg.shape = android.graphics.drawable.GradientDrawable.OVAL
            dg.setColor(when (McpKit.status(s.id)) {
                McpKit.STATE_CONNECTED -> 0xFF3FBF6F.toInt()
                McpKit.STATE_CONNECTING -> 0xFFD9A43A.toInt()
                McpKit.STATE_ERROR -> 0xFFE05B5B.toInt()
                else -> 0xFF7A8088.toInt()
            })
            dot.background = dg
            head.addView(dot, LinearLayout.LayoutParams(Ui.dp(this, 10), Ui.dp(this, 10)))
            val name = Ui.tv(this, s.name.ifBlank { "(unnamed)" } + (if (s.enabled) "" else "  (off)"),
                14f, Ui.TEXT)
            name.typeface = Typeface.DEFAULT_BOLD
            name.setPadding(Ui.dp(this, 8), 0, 0, 0)
            head.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(head, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val url = Ui.tv(this, s.url, 11f, Ui.DIM)
            url.setPadding(Ui.dp(this, 18), Ui.dp(this, 2), 0, 0)
            card.addView(url)
            val st = Ui.tv(this, McpKit.statusText(s.id), 11f, Ui.DIM)
            st.setPadding(Ui.dp(this, 18), Ui.dp(this, 2), 0, Ui.dp(this, 6))
            card.addView(st)

            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val btns = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = Ui.dp(this, 6) }
            if (s.enabled) {
                row.addView(button(if (McpKit.status(s.id) == McpKit.STATE_CONNECTED) "Reconnect" else "Connect") {
                    connectInThread(s.id)
                }, btns)
                if (McpKit.status(s.id) == McpKit.STATE_CONNECTED)
                    row.addView(button("Disconnect") {
                        McpKit.disconnect(s.id); refresh()
                    }, btns)
                row.addView(button("Turn off") {
                    s.enabled = false
                    McpKit.disconnect(s.id)
                    Store.save(); refresh()
                }, btns)
            } else {
                row.addView(button("Turn on") {
                    s.enabled = true
                    Store.save()
                    connectInThread(s.id)
                }, btns)
            }
            row.addView(button("Delete") {
                AlertDialog.Builder(this)
                    .setTitle("Remove " + s.name + "?")
                    .setMessage("The server and its saved auth header are deleted from the app.")
                    .setPositiveButton("Delete") { _, _ ->
                        Store.settings.mcpServers.removeAll { it.id == s.id }
                        McpKit.disconnect(s.id)
                        Store.save(); refresh()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }, btns)
            card.addView(row)
        }
    }

    private fun connectInThread(id: String) {
        McpKit.session(id)?.state = McpKit.STATE_CONNECTING
        refresh()
        Thread {
            McpKit.connect(id)
            runOnUiThread { refresh() }
        }.start()
    }

    private fun addDialog() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0)
        fun field(hint: String): EditText {
            val e = EditText(this)
            e.hint = hint
            e.setTextColor(Ui.TEXT)
            e.setHintTextColor(Ui.DIM)
            box.addView(e, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return e
        }
        val fName = field("Name (e.g. My tools)")
        val fUrl = field("Endpoint URL (https://…/mcp)")
        val fHName = field("Auth header name (optional, e.g. Authorization)")
        val fHVal = field("Auth header value (optional, e.g. Bearer …)")
        AlertDialog.Builder(this)
            .setTitle("Add MCP server")
            .setView(box)
            .setPositiveButton("Add and connect") { _, _ ->
                val url = fUrl.text.toString().trim()
                if (!url.startsWith("http")) { Ui.toast(this, "URL must start with http"); return@setPositiveButton }
                val s = McpServer(UUID.randomUUID().toString(),
                    fName.text.toString().trim().ifBlank { "MCP server" }, url, true,
                    fHName.text.toString().trim(), fHVal.text.toString())
                Store.settings.mcpServers.add(s)
                Store.save()
                connectInThread(s.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (Ui.stale(this)) {
            Ui.applyTheme(Store.settings.theme, this)
            recreate()
            return
        }
        refresh()
    }
}
