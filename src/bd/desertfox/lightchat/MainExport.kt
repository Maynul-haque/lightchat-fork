package bd.desertfox.lightchat

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import org.json.JSONArray
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toolbar
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
/* Item 8: MainActivity split — export. Pure structure move, no behaviour
 * change: these are the same method bodies as extension functions on
 * MainActivity so every private member stays reachable via `internal`. */

internal fun MainActivity.exportMenu(c: Conversation) {
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle("Export \"" + c.title.ifBlank { "(untitled)" } + "\" as…")
        .setItems(arrayOf("Markdown (.md)", "PDF")) { _, w ->
            if (w == 0) exportChatMarkdown(c) else exportChatPdf(c)
        }
        .setNegativeButton("Cancel", null).show())
}

/** v1.2.10 item 2: the whole chat as a .md file in Downloads. */
internal fun MainActivity.exportChatMarkdown(c: Conversation) {
    // P1-45: the export runs on a worker thread — a 500-message chat built
    // and written on the UI thread froze the app (ANR).
    Thread {
    var f: java.io.File? = null
    try {
        val name = System.currentTimeMillis().toString() + "_" +
            ChatExport.slug(c.title) + ".md"
        val file = java.io.File(OutputKit.downloadsDir(this), name)
        f = file
        file.writeText(ChatExport.markdown(c, java.util.Date()))
            runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Saved " + file.name) }
        Store.log("chat exported: " + file.name + " " + Attachments.sizeLabel(file.length()))
    } catch (e: Exception) {
        // P1-45 r2 (Muse residual): a failed export must not leave a partial
        // file behind — a half-written .md in Downloads looks like a good one.
        try { f?.delete() } catch (e2: Exception) {}
        runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Export failed: " + e.message) }
    }
    }.start()
}

/** v1.2.10 item 2: the whole chat as a paginated PDF (built-in
 *  PdfDocument, no library — the app stays lightweight). Long messages
 *  continue line-by-line across pages instead of being clipped. */
internal fun MainActivity.exportChatPdf(c: Conversation) {
    // P1-45: the PDF build runs on a worker thread.
    Thread {
    var doc: android.graphics.pdf.PdfDocument? = null
    var f: java.io.File? = null
    try {
        val W = 595; val H = 842; val M = 40f
        doc = android.graphics.pdf.PdfDocument()
        var pageNo = 0
        var page: android.graphics.pdf.PdfDocument.Page? = null
        var canvas: android.graphics.Canvas? = null
        var y = 0f
        fun newPage() {
            page?.let { doc.finishPage(it) }
            pageNo++
            page = doc.startPage(
                android.graphics.pdf.PdfDocument.PageInfo.Builder(W, H, pageNo).create())
            canvas = page!!.canvas
            y = M
        }
        val tp = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        fun place(text: String, bold: Boolean, size: Float, color: Int, gap: Float) {
            if (text.isEmpty()) return
            tp.typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD
                else android.graphics.Typeface.DEFAULT
            tp.textSize = size
            tp.color = color
            val sl = android.text.StaticLayout.Builder
                .obtain(text, 0, text.length, tp, (W - 2 * M).toInt())
                .setAlignment(android.text.Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.0f).build()
            var line = 0
            while (line < sl.lineCount) {
                if (page == null || y > H - M - 12f) newPage()
                var fit = 1
                while (line + fit < sl.lineCount &&
                    y + (sl.getLineBottom(line + fit) - sl.getLineTop(line)) <= H - M) fit++
                val top = sl.getLineTop(line)
                val bottom = sl.getLineBottom(line + fit - 1)
                canvas!!.save()
                canvas!!.translate(M, y - top)
                canvas!!.clipRect(0f, top.toFloat(), (W - 2 * M).toFloat(), bottom.toFloat())
                sl.draw(canvas)
                canvas!!.restore()
                y += (bottom - top) + 4f
                line += fit
            }
            y += gap
        }
        place(c.title.ifBlank { "Chat" }, true, 14f, 0xFF111111.toInt(), 10f)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date())
        place("Exported " + stamp +
            (if (c.modelId.isNotBlank()) " · model " + Router.displayModel(c.modelId) else ""),
            false, 9f, 0xFF666666.toInt(), 12f)
        for (m in c.messages) {
            if (m.content.isBlank()) continue
            when (m.role) {
                "user" -> { place("You", true, 10f, 0xFF111111.toInt(), 2f)
                    place(m.content, false, 10f, 0xFF222222.toInt(), 8f) }
                "assistant" -> { place("Assistant", true, 10f, 0xFF111111.toInt(), 2f)
                    place(m.content, false, 10f, 0xFF222222.toInt(), 8f) }
                else -> place(m.content, false, 9f, 0xFF888888.toInt(), 6f)
            }
        }
        doc.finishPage(page!!)
        val name = System.currentTimeMillis().toString() + "_" +
            ChatExport.slug(c.title) + ".pdf"
        val file = java.io.File(OutputKit.downloadsDir(this), name)
        f = file
        file.outputStream().use { doc!!.writeTo(it) }
            runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Saved " + file.name) }
        Store.log("chat exported: " + file.name + " " + Attachments.sizeLabel(file.length()))
    } catch (e: Exception) {
        // P1-45 r2 (Muse residual): a failed PDF export must not leave a
        // partial (unopenable) .pdf behind.
        try { f?.delete() } catch (e2: Exception) {}
        runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Export failed: " + e.message) }
    } finally {
        // P1-45 (Muse residual): the PdfDocument's native backing is freed
        // on EVERY exit — an exception mid-build used to leak it, and even
        // the success path closed it only after the write.
        try { doc?.close() } catch (e2: Exception) {}
    }
    }.start()
}

/** Move a chat into a folder (or back to unfiled). No reordering: the
 *  chat keeps its place in the list. */
