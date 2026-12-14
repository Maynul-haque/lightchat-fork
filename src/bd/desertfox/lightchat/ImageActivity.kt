package bd.desertfox.lightchat

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** v1.1.0: FreeLLMAPI's /image screen, reimplemented: text-to-image
 *  generation through the same free, keyless provider their app ships
 *  with (Pollinations), with size presets, reseed and save-to-gallery. */
class ImageActivity : Activity() {
    private lateinit var promptBox: EditText
    private lateinit var status: TextView
    private lateinit var image: ImageView
    private lateinit var saveBtn: Button
    private var seed = (Math.random() * 1_000_000).toLong()
    private var width = 1024
    private var height = 1024
    private var busy = AtomicBoolean(false)
    private var lastFile: File? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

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
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 4))
        val back = Button(this)
        back.text = "←"
        back.setBackgroundResource(android.R.color.transparent)
        back.setTextColor(Ui.TEXT)
        back.textSize = 20f
        back.setPadding(0, 0, Ui.dp(this, 12), 0)
        back.setOnClickListener { finish() }
        bar.addView(back)
        val title = Ui.tv(this, "Image", 18f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        bar.addView(title)
        root.addView(bar, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val pad = Ui.dp(this, 16)
        val scroll = ScrollView(this)
        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(pad, pad / 2, pad, pad)
        scroll.addView(body, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        promptBox = EditText(this)
        promptBox.hint = "Describe the image you want"
        promptBox.setTextColor(Ui.TEXT)
        promptBox.setHintTextColor(Ui.DIM)
        promptBox.background = Ui.round(Ui.INPUT_BG, 12f)
        promptBox.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12))
        promptBox.minLines = 3
        promptBox.maxLines = 6
        body.addView(promptBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Size presets, FreeLLMAPI's square / landscape / portrait trio.
        val sizes = LinearLayout(this)
        sizes.orientation = LinearLayout.HORIZONTAL
        val sizeLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        sizeLp.topMargin = Ui.dp(this, 10)
        sizeLp.rightMargin = Ui.dp(this, 8)
        val presets = arrayOf(arrayOf("1:1", 1024, 1024), arrayOf("16:9", 1280, 720),
            arrayOf("9:16", 720, 1280))
        for (p in presets) {
            val b = Button(this)
            b.text = p[0] as String
            b.setTextColor(Ui.TEXT)
            b.isAllCaps = false
            b.background = Ui.round(Ui.SURFACE, 20f)
            b.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8))
            b.setOnClickListener {
                width = p[1] as Int; height = p[2] as Int
                Ui.toast(this, "Size ${p[0]}")
            }
            sizes.addView(b, sizeLp)
        }
        body.addView(sizes)

        val gen = Button(this)
        gen.text = "Generate"
        gen.isAllCaps = false
        gen.setTextColor(Ui.ACCENT_TEXT)
        gen.background = Ui.round(Ui.ACCENT, 14f)
        gen.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12))
        val genLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        genLp.topMargin = Ui.dp(this, 12)
        gen.setOnClickListener { generate() }
        body.addView(gen, genLp)

        status = Ui.tv(this, "Pollinations is free and needs no key, same as FreeLLMAPI's default image provider.", 12f, Ui.DIM)
        status.setPadding(0, Ui.dp(this, 10), 0, 0)
        body.addView(status)

        image = ImageView(this)
        image.adjustViewBounds = true
        image.background = Ui.round(Ui.SURFACE, 12f)
        image.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4))
        val imgLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 340))
        imgLp.topMargin = Ui.dp(this, 14)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        body.addView(image, imgLp)

        val actions = LinearLayout(this)
        actions.orientation = LinearLayout.HORIZONTAL
        saveBtn = Button(this)
        saveBtn.text = "Save to gallery"
        saveBtn.isAllCaps = false
        saveBtn.setTextColor(Ui.TEXT)
        saveBtn.background = Ui.round(Ui.SURFACE, 12f)
        saveBtn.isEnabled = false
        saveBtn.setOnClickListener { save() }
        actions.addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val reseed = Button(this)
        reseed.text = "New seed"
        reseed.isAllCaps = false
        reseed.setTextColor(Ui.TEXT)
        reseed.background = Ui.round(Ui.SURFACE, 12f)
        reseed.setOnClickListener { seed = (Math.random() * 1_000_000).toLong(); generate() }
        val rLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        rLp.leftMargin = Ui.dp(this, 10)
        actions.addView(reseed, rLp)
        val aLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        aLp.topMargin = Ui.dp(this, 12)
        body.addView(actions, aLp)
    }

    private fun generate() {
        val p = promptBox.text.toString().trim()
        if (p.isEmpty()) { Ui.toast(this, "Write a prompt first"); return }
        if (!busy.compareAndSet(false, true)) return
        status.text = "Generating ${width}x$height, seed $seed…"
        saveBtn.isEnabled = false
        // P1-29: the prompt goes into a PATH segment, so form encoding's
        // "+" is wrong — spaces must stay %20.
        val url = "https://image.pollinations.ai/prompt/" +
            URLEncoder.encode(p, "UTF-8").replace("+", "%20") +
            "?width=$width&height=$height&nologo=true&seed=$seed"
        Thread {
            var ok = false
            var err = ""
            try {
                val resp = http.newCall(Request.Builder().url(url).build()).execute()
                resp.use { r ->
                    if (r.isSuccessful) {
                        // P1-29: the image body is read with the shared
                        // capped reader — a huge response aborts at the cap
                        // instead of materialising itself in RAM first.
                        val bytes = r.body?.byteStream()?.let {
                            Net.cappedBytes(it, 20 * 1024 * 1024)
                        }
                        if (bytes == null) {
                            err = if (r.body == null) "empty response"
                                  else "image over the 20 MB cap"
                        } else {
                            // P0-7: bounds-first decode with inSampleSize —
                            // a 16000x16000 PNG is ~1 GB as ARGB and the old
                            // full-res decode died with an uncaught OOM.
                            // Sample to at most ~2048 px on the long side and
                            // catch the OOM (a crop still too big) instead of
                            // crashing the app.
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            var sample = 1
                            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                                while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2048) sample *= 2
                            }
                            val opts = BitmapFactory.Options().apply {
                                inJustDecodeBounds = false
                                inSampleSize = sample
                            }
                            val bmp = try {
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                            } catch (e: OutOfMemoryError) {
                                TraceLog.log("image", "decode OOM — " + bounds.outWidth + "x" + bounds.outHeight + " (P0-7)")
                                null
                            }
                            if (bmp != null) {
                                val f = File(cacheDir, "lightchat-image.png")
                                f.outputStream().use { o -> bmp.compress(Bitmap.CompressFormat.PNG, 100, o) }
                                lastFile = f
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                                    image.setImageBitmap(bmp)
                                    status.text = "Done — ${bmp.width}x${bmp.height}"
                                    saveBtn.isEnabled = true
                                }
                                ok = true
                            } else err = "Server did not return an image"
                        }
                    } else err = "HTTP ${r.code}"
                }
            } catch (e: Exception) { err = e.message ?: "network error" }
            if (!ok) runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10: toast on a finished Activity
                status.text = "Failed: $err"
                Ui.toast(this, "Generation failed: $err")
            }
            busy.set(false)
        }.start()
    }

    private fun save() {
        val f = lastFile ?: return
        // P1-29: the gallery save uses MediaStore (Pictures/LightChat), so
        // gallery apps actually see the image — the old app-specific folder
        // was invisible to them. Same verified pattern as P1-27: the copy
        // runs on a background thread, "Saved" only after provable bytes,
        // and a failed copy deletes the entry. Below Android 10 the
        // app-specific folder remains, now labelled as such.
        if (android.os.Build.VERSION.SDK_INT < 29) {
            try {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "LightChat")
                dir.mkdirs()
                val out = File(dir, "lightchat-${System.currentTimeMillis()}.png")
                f.copyTo(out, overwrite = true)
                Ui.toast(this, "Saved to app folder: ${out.absolutePath}")
                status.text = "Saved to ${out.absolutePath}"
            } catch (e: Exception) {
                Ui.toast(this, "Save failed: ${e.message}")
            }
            return
        }
        try {
            val values = android.content.ContentValues()
            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                "lightchat-${System.currentTimeMillis()}.png")
            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LightChat")
            val u = contentResolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (u == null) { Ui.toast(this, "Save failed"); return }
            Thread {
                var ok = false
                var err = ""
                try {
                    var copied = 0L
                    contentResolver.openOutputStream(u)!!.use { os ->
                        f.inputStream().use { copied = it.copyTo(os) }
                    }
                    if (copied > 0L) ok = true else err = "nothing was copied"
                } catch (e: Exception) { err = e.message ?: "save failed" }
                if (!ok) { try { contentResolver.delete(u, null, null) } catch (e: Exception) {} }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                    if (ok) {
                        Ui.toast(this, "Saved to Pictures/LightChat")
                        status.text = "Saved to Pictures/LightChat"
                    } else Ui.toast(this, "Save failed: " + err)
                }
            }.start()
        } catch (e: Exception) {
            Ui.toast(this, "Save failed: ${e.message}")
        }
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
    }

}
