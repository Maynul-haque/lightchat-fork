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
/* Item 8: MainActivity split — attachments. Pure structure move, no behaviour
 * change: these are the same method bodies as extension functions on
 * MainActivity so every private member stays reachable via `internal`. */

internal fun MainActivity.urisFrom(data: android.content.Intent?): List<android.net.Uri> {
    val out = ArrayList<android.net.Uri>()
    val clip = data?.clipData
    if (clip != null) for (i in 0 until clip.itemCount) out.add(clip.getItemAt(i).uri)
    else data?.data?.let { out.add(it) }
    return out
}

/** P1-25: the parking key for imports captured before any chat was open. */
internal const val PENDING_NEW_KEY = "__new__"

/** P1-26: the next free target for stem.ext — a save never overwrites an
 *  existing file; duplicates get -2, -3, … Pure, so the JVM tests pin it. */
internal fun uniquifySaveTarget(dir: java.io.File, stem: String, ext: String): java.io.File {
    var f = java.io.File(dir, stem + "." + ext)
    if (!f.exists()) return f
    var n = 2
    while (java.io.File(dir, stem + "-" + n + "." + ext).exists()) n++
    return java.io.File(dir, stem + "-" + n + "." + ext)
}

internal fun MainActivity.importMany(uris: List<android.net.Uri>) {
    if (uris.isEmpty()) return
    // P1-25: the target conversation is captured NOW — an import that
    // finishes after the user switched chats must land in the chat it was
    // started from, not in whatever chat is open when it finishes.
    val target = conv
    val targetKey = target?.id ?: PENDING_NEW_KEY
    Thread {
        val got = ArrayList<Att>()
        var failed = 0
        for (u in uris) {
            val a = Attachments.importUri(this, u)
            if (a != null) got.add(a) else failed++
        }
        runOnUiThread {
            // P0-10 + P2 UI: a recreated instance must not lose finished
            // imports — park them for the target conversation instead of
            // dropping them with the dying instance.
            if (isFinishing || isDestroyed) {
                if (got.isNotEmpty()) pendingAttsByConv
                    .getOrPut(targetKey) { ArrayList() }.addAll(got)
                return@runOnUiThread
            }
            Store.log("attach imported: " + got.size + " file(s)")
            if (failed > 0)
                Ui.toast(this, failed.toString() + " of " + uris.size +
                    " file(s) could not be imported")
            if (conv === target) {
                pendingAtts.addAll(got)
                refreshChips()
            } else {
                // A different chat is open now: park the attachments against
                // the captured conversation so opening it restores them.
                pendingAttsByConv.getOrPut(targetKey) { ArrayList() }.addAll(got)
                Store.log("attach parked for " + (target?.title ?: "new chat") +
                    ": " + got.size)
            }
        }
    }.start()
}

internal fun MainActivity.refreshChips() {
    chipsRow.removeAllViews()
    if (pendingAtts.isEmpty()) { chipsScroll.visibility = View.GONE; return }
    chipsScroll.visibility = View.VISIBLE
    for (a in pendingAtts) chipsRow.addView(chipView(a))
    chipsScroll.post { chipsScroll.fullScroll(android.view.View.FOCUS_RIGHT) }
}

internal fun MainActivity.chipView(a: Att): View {
    val row = LinearLayout(this)
    row.orientation = LinearLayout.HORIZONTAL
    row.gravity = Gravity.CENTER_VERTICAL
    row.background = Ui.round(Ui.SURFACE, 12f)
    row.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4))
    if (a.kind == "image") {
        val iv = android.widget.ImageView(this)
        // P2: the thumbnail decode used to run on the UI thread — a chip
        // with a big photo janked the list. Decode on a worker; the tag
        // guard keeps a recycled chip from showing another file's image.
        iv.tag = a.path
        Attachments.thumbAsync(a.path, 72) { b ->
            if (b != null && iv.tag == a.path) iv.setImageBitmap(b)
        }
        iv.setOnClickListener { viewImageDialog(a) }
        row.addView(iv, LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)))
    } else {
        row.addView(Ui.tv(this, "\uD83D\uDCC4", 15f, Ui.TEXT))
    }
    val name = Ui.tv(this, a.name, 12f, Ui.TEXT)
    name.maxWidth = Ui.dp(this, 110)
    name.setSingleLine(true)
    name.ellipsize = android.text.TextUtils.TruncateAt.END
    val nlp = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    nlp.marginStart = Ui.dp(this, 5)
    row.addView(name, nlp)
    val x = Ui.tv(this, "✕", 14f, Ui.DIM)
    x.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 2), 0)
    x.setOnClickListener { pendingAtts.remove(a); Attachments.deleteAtt(a); refreshChips() }
    row.addView(x)
    val lp = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    lp.marginEnd = Ui.dp(this, 6)
    return row
}

internal fun MainActivity.viewImageDialog(a: Att) {
    val f = java.io.File(Attachments.dir(this), a.path)
    if (!f.exists()) { Ui.toast(this, "File missing"); return }
    viewFileImageDialog(a.name, f.absolutePath)
}

internal fun MainActivity.decodeSample(path: String, maxPx: Int): android.graphics.Bitmap? {
    val opts = android.graphics.BitmapFactory.Options()
    opts.inJustDecodeBounds = true
    android.graphics.BitmapFactory.decodeFile(path, opts)
    if (opts.outWidth <= 0) return null
    var smp = 1
    while (Math.max(opts.outWidth, opts.outHeight) / (smp * 2) >= maxPx) smp *= 2
    opts.inSampleSize = smp
    opts.inJustDecodeBounds = false
    return android.graphics.BitmapFactory.decodeFile(path, opts)
}

internal fun MainActivity.viewFileImageDialog(name: String, absPath: String) {
    // v0.6.0: decode off the UI thread (was a blocking decode in the
    // dialog call). The dialog opens once the bitmap is ready.
    Thread {
        val bmp = decodeSample(absPath, 1600)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10: a dialog on a finished Activity throws BadTokenException
            if (bmp == null) { Ui.toast(this, "Could not decode image"); return@runOnUiThread }
            val iv = android.widget.ImageView(this)
            iv.setImageBitmap(bmp)
            iv.adjustViewBounds = true
            val mime = Attachments.mimeFromName(name).ifEmpty { "image/png" }
            val b = android.app.AlertDialog.Builder(this)
            b.setTitle(name).setView(iv)
            b.setPositiveButton("Close", null)
            b.setNeutralButton("Share") { _, _ -> shareFile(name, mime, absPath) }
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                b.setNegativeButton("Save") { _, _ -> saveImageFileToGallery(name, absPath) }
            }
            Dialogs.beautify(b.show())
        }
    }.start()
}

internal fun MainActivity.viewBitmapDialog(name: String, bmp: android.graphics.Bitmap) {
    // P2 UI: the full-size PNG encode ran on the UI thread — write on a
    // worker and open the viewer when the file is ready.
    val act = this
    Thread {
        try {
            val f = java.io.File(OutputKit.cacheDir(act), "share_" + System.currentTimeMillis() + ".png")
            java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 95, it) }
            act.runOnUiThread { act.viewFileImageDialog(name, f.absolutePath) }
        } catch (e: Exception) {
            act.runOnUiThread { Ui.toast(act, "Could not show image") }
        }
    }.start()
}

/** Full-size view of an image the model produced. */
internal fun MainActivity.viewOutputImage(alt: String, url: String) {
    val nm = alt.ifBlank { "image" }
    if (url.startsWith("data:")) {
        // P0-6: decode off the UI thread (was a blocking full-res decode).
        OutputKit.loadDataUrl(this, url, 1600) { b ->
            if (b == null) Ui.toast(this, "Could not decode image")
            else viewBitmapDialog(nm, b)
        }
        return
    }
    val cached = OutputKit.cacheFile(this, url)
    if (cached.exists() && cached.length() > 0) {
        viewFileImageDialog(nm, cached.absolutePath)
        return
    }
    Ui.toast(this, "Loading image…")
    OutputKit.download(this, url) { f ->
        if (f == null) Ui.toast(this, "Image load failed")
        else viewFileImageDialog(nm, f.absolutePath)
    }
}

internal fun MainActivity.saveImageFileToGallery(name: String, absPath: String) {
    if (android.os.Build.VERSION.SDK_INT < 29) { Ui.toast(this, "Needs Android 10+"); return }
    // P1-27: the copy runs on a background thread now; "Saved" is toasted
    // only after the copy provably wrote bytes, and a failed copy deletes
    // the MediaStore entry instead of leaving an empty gallery image.
    Thread {
        var uri: android.net.Uri? = null
        var ok = false
        var err = ""
        try {
            val values = android.content.ContentValues()
            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE,
                Attachments.mimeFromName(name).ifEmpty { "image/png" })
            values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LightChat")
            uri = contentResolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                err = "gallery entry could not be created"
            } else {
                var copied = 0L
                contentResolver.openOutputStream(uri)!!.use { os ->
                    java.io.FileInputStream(absPath).use { copied = it.copyTo(os) }
                }
                if (copied > 0L) ok = true else err = "nothing was copied"
            }
        } catch (e: Exception) { err = e.message ?: "save failed" }
        if (!ok && uri != null) {
            try { contentResolver.delete(uri, null, null) } catch (e: Exception) {}
        }
        val done = ok
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
            if (done) Ui.toast(this, "Saved to Pictures/LightChat")
            else Ui.toast(this, "Save failed: " + err)
        }
    }.start()
}

internal fun MainActivity.saveImageToGallery(a: Att) {
    saveImageFileToGallery(a.name, java.io.File(Attachments.dir(this), a.path).absolutePath)
}

internal fun MainActivity.downloadAndOpen(url: String) {
    Ui.toast(this, "Downloading…")
    OutputKit.download(this, url) { f ->
        if (f == null) { Ui.toast(this, "Download failed (see Logs)"); return@download }
        val rel = f.absolutePath.removePrefix(filesDir.absolutePath + "/")
        val uri = android.net.Uri.parse("content://bd.desertfox.lightchat.files/" + rel)
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW)
        i.setDataAndType(uri, Attachments.mimeFromName(f.name).ifEmpty { "application/octet-stream" })
        i.clipData = android.content.ClipData.newRawUri(f.name, uri)
        i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) }
        catch (e: Exception) { Ui.toast(this, "Saved " + f.name + " — no app to open it") }
    }
}

internal fun MainActivity.saveCodeAsFile(code: String, lang: String) {
    // v0.6.0: the extension comes from the model's lang string — sanitise
    // it to [a-z0-9] (max 6) so "../" can never escape the downloads dir.
    val ext = when (lang.trim().lowercase()) {
        "kotlin", "kt" -> "kt"; "java" -> "java"; "python", "py" -> "py"
        "javascript", "js" -> "js"; "typescript", "ts" -> "ts"; "json" -> "json"
        "html" -> "html"; "css" -> "css"; "xml" -> "xml"
        "bash", "sh", "shell" -> "sh"; "c" -> "c"; "cpp", "c++" -> "cpp"
        "sql" -> "sql"; "markdown", "md" -> "md"; "yaml", "yml" -> "yml"
        "" -> "txt"
        else -> lang.trim().lowercase()
            .filter { it in 'a'..'z' || it in '0'..'9' }.take(6).ifEmpty { "txt" }
    }
    // Muse follow-up item 45: the write ran on the UI thread (a slow
    // download dir froze the app), used no finally-close, and a failed
    // write left the partial file behind. Now: worker thread, explicit
    // stream closed in finally, temp-then-rename so the target only ever
    // exists complete, and the partial/pair deleted on any failure.
    Thread {
        try {
            val dir = OutputKit.downloadsDir(this)
            val target = java.io.File(dir,
                System.currentTimeMillis().toString() + "_snippet." + ext)
            val tmp = java.io.File(dir, target.name + ".tmp")
            try {
                java.io.FileOutputStream(tmp).use {
                    it.write(code.toByteArray(Charsets.UTF_8)); it.fd.sync() }
                if (!tmp.renameTo(target))
                    java.io.FileOutputStream(target).use {
                        it.write(code.toByteArray(Charsets.UTF_8)) }
            } catch (e: Exception) { tmp.delete(); target.delete(); throw e }
            runOnUiThread {
                if (!(isFinishing || isDestroyed)) Ui.toast(this, "Saved " + target.name)
            }
            Store.log("code saved: " + target.name + " " + Attachments.sizeLabel(target.length()))
        } catch (e: Exception) {
            runOnUiThread {
                if (!(isFinishing || isDestroyed)) Ui.toast(this, "Save failed: " + e.message)
            }
        }
    }.start()
}

/** Wishlist item 9: write a reply to the downloads dir as .md (the
 *  markdown source, unchanged) or .docx (DocxWriter conversion). The
 *  filename comes from the reply's first line via the chat-export
 *  slugger, capped, so it is readable and filesystem-safe. */
internal fun MainActivity.saveReplyFile(m: Msg, format: String) {
    // P1-45: the docx/markdown build runs on a worker thread.
    Thread {
    var f: java.io.File? = null
    try {
        val first = m.content.split('\n').firstOrNull { it.isNotBlank() } ?: "reply"
        val stem = ChatExport.slug(first.trim().take(40)).ifEmpty { "reply" }
        // P1-26: two replies with the same first line must not silently
        // overwrite each other — the second save gets -2, -3, …
        val file = uniquifySaveTarget(OutputKit.downloadsDir(this), stem, format)
        f = file
        if (format == "docx") file.writeBytes(DocxWriter.build(m.content))
        else file.writeText(m.content)
        runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Saved " + file.name) }
        Store.log("reply saved: " + file.name + " " + Attachments.sizeLabel(file.length()))
    } catch (e: Exception) {
        // P1-45 r2 (Muse residual): a failed save must not leave a partial
        // .md/.docx in Downloads.
        try { f?.delete() } catch (e2: Exception) {}
        runOnUiThread { if (!(isFinishing || isDestroyed)) Ui.toast(this, "Save failed: " + e.message) }
    }
    }.start()
}

internal fun MainActivity.shareAtt(a: Att) {
    shareFile(a.name, a.mime, java.io.File(Attachments.dir(this), a.path).absolutePath)
}

internal fun MainActivity.shareFile(name: String, mime: String, absPath: String) {
    val rel = absPath.removePrefix(filesDir.absolutePath + "/")
    val uri = android.net.Uri.parse("content://bd.desertfox.lightchat.files/" + rel)
    val i = android.content.Intent(android.content.Intent.ACTION_SEND)
    i.type = mime
    i.putExtra(android.content.Intent.EXTRA_STREAM, uri)
    i.clipData = android.content.ClipData.newRawUri(name, uri)
    i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try { startActivity(android.content.Intent.createChooser(i, "Share " + name)) }
    catch (e: Exception) { Ui.toast(this, "No app to share with") }
}

