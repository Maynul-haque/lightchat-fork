package bd.desertfox.lightchat

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Wishlist item 10: the persistent-memory screen. Lists everything the
 *  assistant has saved about the user, newest first; tap a memory to edit it,
 *  long-press to delete, and add one by hand at the bottom. Saved memories
 *  ride into every chat's system prompt (MemKit.memoryBlock). */
class MemoryActivity : Activity() {

    private lateinit var listHost: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)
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
        if (::listHost.isInitialized) rebuild()
    }

    private fun build() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        val back = Button(this)
        back.text = "←"
        back.setBackgroundResource(android.R.color.transparent)
        back.setTextColor(Ui.TEXT)
        back.textSize = 20f
        back.setPadding(0, 0, Ui.dp(this, 12), 0)
        back.setOnClickListener { finish() }
        bar.addView(back)
        val title = Ui.tv(this, "Memory", 18f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        bar.addView(title)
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

    private fun label(text: String, dim: Boolean): TextView {
        val t = Ui.tv(this, text, 14f, if (dim) Ui.DIM else Ui.TEXT)
        t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6))
        return t
    }

    private fun spacer(): View {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(1, Ui.dp(this, 10))
        return v
    }

    private fun rebuild() {
        listHost.removeAllViews()
        listHost.addView(label(
            "What the assistant remembers about you. It saves lasting facts " +
            "itself (a \"Saved to memory\" note appears in chat), and you can " +
            "edit or delete anything here. Saved facts ride into every chat.", true))
        listHost.addView(spacer())

        if (Store.memories.isEmpty()) {
            listHost.addView(label(
                "Nothing saved yet. Tell the assistant something about you — " +
                "\"I prefer short replies\", \"I work on LightChat\" — and it " +
                "will remember it here.", true))
        }
        val fmt = SimpleDateFormat("d MMM yyyy", Locale.US)
        for (i in (Store.memories.size - 1) downTo 0) {
            val m = Store.memories[i]
            listHost.addView(memCard(m, fmt.format(Date(if (m.updatedAt > m.createdAt) m.updatedAt else m.createdAt))))
            listHost.addView(spacer())
        }
        listHost.addView(spacer())
        listHost.addView(addButton())
    }

    private fun memCard(m: MemKit.Entry, date: String): View {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = Ui.round(Ui.SURFACE, 10f)
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10))
        val text = Ui.tv(this, m.text, 15f, Ui.TEXT)
        card.addView(text)
        // P2: the card kept saying "Saved <creation date>" after an edit.
        val verb = if (m.updatedAt > m.createdAt) "Edited" else "Saved"
        val meta = Ui.tv(this, verb + " " + date + " — tap to edit, hold to delete", 12f, Ui.DIM)
        meta.setPadding(0, Ui.dp(this, 4), 0, 0)
        card.addView(meta)
        card.setOnClickListener {
            // P2: an empty edit used to silently DELETE the memory (the
            // store treats blank as delete). Refuse it here; long-press is
            // the explicit delete.
            Dialogs.input(this, "Edit memory", m.text) { t ->
                if (t.isBlank()) Ui.toast(this, "Empty edit ignored — hold the card to delete")
                else Store.updateMemory(m.id, t)
                rebuild()
            }
        }
        card.setOnLongClickListener {
            Dialogs.confirm(this, "Delete memory", m.text, "Delete") {
                Store.deleteMemory(m.id); rebuild()
            }
            true
        }
        return card
    }

    private fun addButton(): View {
        val b = Button(this)
        b.text = "+ Add a memory"
        b.background = Ui.round(Ui.SURFACE, 10f)
        b.setTextColor(Ui.TEXT)
        b.textSize = 15f
        b.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12))
        b.setOnClickListener { Dialogs.input(this, "New memory", "") { t -> Store.addMemory(t); rebuild() } }
        return b
    }
}
