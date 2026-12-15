package bd.desertfox.lightchat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Model-output helpers: remote image loading with a disk cache, and file downloads. */
/** P1-36: bounded stream copy — copies up to capBytes and reports whether
 *  the cap was hit. The model-supplied download URL used to copy with no
 *  cap at all. Internal so the JVM tests can pin it. */
internal fun cappedCopyTo(ins: java.io.InputStream, out: java.io.OutputStream, capBytes: Long): Boolean {
    val buf = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val n = ins.read(buf)
        if (n < 0) return false
        if (total + n > capBytes) return true
        total += n
        out.write(buf, 0, n)
    }
}

object OutputKit {
    // P1-36: download size cap.
    private const val DOWNLOAD_CAP = 256L * 1024 * 1024

    // P2-32: disk-cache byte budget — imgcache files beyond the budget are
    // deleted oldest-first (the cache used to grow without bound).
    private const val IMG_CACHE_BYTES = 64L * 1024 * 1024

    /** Prunes imgcache to the byte budget, oldest files first. */
    fun pruneCache(ctx: Context) {
        try {
            val files = cacheDir(ctx).listFiles() ?: return
            var total = 0L
            for (f in files) total += f.length()
            if (total <= IMG_CACHE_BYTES) return
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= IMG_CACHE_BYTES) break
                total -= f.length()
                f.delete()
            }
        } catch (e: Exception) {
        }
    }

    // ---- images ----

    fun cacheDir(ctx: Context): File {
        val d = File(ctx.filesDir, "imgcache")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun downloadsDir(ctx: Context): File {
        val d = File(ctx.filesDir, "downloads")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun md5(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        val b = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (x in b) sb.append(String.format("%02x", x))
        return sb.toString()
    }

    fun extOf(url: String): String {
        val clean = url.substringBefore('?').substringAfterLast('/')
        val e = clean.substringAfterLast('.', "")
        return if (e.length <= 5 && e.isNotEmpty() && e.matches(Regex("[a-zA-Z0-9]+"))) "." + e.lowercase() else ".png"
    }

    /** Decode a data: URL to a bitmap, sampled to about maxPx, or null. */
    fun fromDataUrl(u: String, maxPx: Int = 1200): Bitmap? {
        return try {
            if (!u.startsWith("data:")) return null
            val comma = u.indexOf(',')
            if (comma < 0) return null
            val meta = u.substring(5, comma)
            val data = u.substring(comma + 1)
            // P2-32: the Base64 decode is capped — a multi-megabyte data:
            // URL used to decode unbounded.
            if (data.length > 20_000_000) return null
            val bytes = if (meta.contains("base64")) Base64.decode(data, Base64.DEFAULT)
            else data.toByteArray(Charsets.UTF_8)
            decodeSampled(bytes, maxPx)
        } catch (e: Exception) { null }
    }

    /** Sampled decode of raw image bytes (bounds first, then inSampleSize). */
    private fun decodeSampled(bytes: ByteArray, maxPx: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return null
            var s = 1
            while (Math.max(opts.outWidth, opts.outHeight) / (s * 2) >= maxPx) s *= 2
            opts.inSampleSize = s
            opts.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (e: Exception) { null }
    }

    // P0-6: in-memory cache for decoded data: URLs, so a model image is
    // decoded once per session instead of on every repaint.
    // P2-32: byte-budgeted and keyed by URL hash — the old cache kept the
    // megabyte-sized data: URL strings themselves as keys and evicted by
    // count only.
    // P2: the cache held 48 MB of decoded bitmaps on top of the HTTP image
    // cache; 24 MB is plenty for inline data-URL images.
    private val dataUrlCache = object : android.util.LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = Math.max(1, value.byteCount)
    }
    // P2: one worker for data-URL decodes — an unbounded Thread per request
    // let a reply full of images spin up dozens of decoders at once.
    private val dataUrlExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Async sampled decode of a data: URL, cached per URL; cb on the UI thread. */
    fun loadDataUrl(ctx: Context, url: String, maxPx: Int, cb: (Bitmap?) -> Unit) {
        dataUrlExec.execute {
            // The MD5 of a multi-megabyte data: URL used to run on the UI
            // thread — hashing megabytes of base64 janked the frame. It
            // belongs on the worker with the decode.
            val key = try { md5(url) } catch (e: Exception) { "" }
            if (key.isNotEmpty()) {
                val cached = try { dataUrlCache.get(key) } catch (e: Exception) { null }
                if (cached != null) {
                    android.os.Handler(ctx.mainLooper).post { cb(cached) }
                    return@execute
                }
            }
            val b = fromDataUrl(url, maxPx)
            if (b != null && key.isNotEmpty()) try { dataUrlCache.put(key, b) } catch (e: Exception) {}
            android.os.Handler(ctx.mainLooper).post { cb(b) }
        }
    }

    /** P0-6, testable: a model-supplied image/file URL may never be
     *  fetched from a private/LAN address (the reply markdown render fires
     *  GETs on mere viewing). Runs ToolKit's full hop gate: scheme check,
     *  localhost/.local/.internal fast path, resolve-ALL + private
     *  refusal. Returns null when the URL is refused. */
    internal fun gateOutUrl(urlStr: String): String? {
        val g = ToolKit.hopGate(urlStr)
        if (g.error != null) return null
        return urlStr
    }

    /** P0-6: fetch a URL with the SSRF gate run on EVERY hop — the initial
     *  request and each redirect — with DNS pinned to the hop's own
     *  resolved addresses, so a redirect to a private IP is refused exactly
     *  like a direct request. The caller owns the returned Response (close
     *  it). Null: the gate refused, resolution failed, or too many hops. */
    private fun gatedFetch(urlStr: String, connectMs: Long, readMs: Long): okhttp3.Response? {
        var current = urlStr.trim()
        for (hop in 0..ToolKit.MAX_REDIRECTS) {
            val g = ToolKit.hopGate(current)
            if (g.error != null) {
                Store.log("out fetch refused: " + g.error)
                return null
            }
            val pinned = object : okhttp3.Dns {
                override fun lookup(h: String): List<java.net.InetAddress> =
                    if (h.equals(g.host, ignoreCase = true)) g.addrs else okhttp3.Dns.SYSTEM.lookup(h)
            }
            val client = ChatClient.sharedClient().newBuilder()
                .followRedirects(false)
                .dns(pinned)
                .connectTimeout(connectMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(readMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
            try {
                val resp = client.newCall(okhttp3.Request.Builder().url(current).get().build()).execute()
                val next = ToolKit.redirectTarget(current, resp.code, resp.header("Location"))
                if (next == null) return resp
                resp.close()
                current = next
            } catch (e: Exception) {
                Store.log("out fetch failed: " + (e.message ?: e.javaClass.simpleName))
                return null
            }
        }
        Store.log("out fetch refused: too many redirects")
        return null
    }

    // P2: the image cache always stores PNG bytes (jpegFmt writes PNG for
    // quality), so naming the file by the URL's extension put PNG data in
    // "x.jpg" — viewers and share targets that trust the extension failed.
    // The name now matches the stored format.
    fun cacheFile(ctx: Context, url: String): File = File(cacheDir(ctx), md5(url) + ".png")

    /** Load a remote image through the disk cache, decoded to about maxPx. */
    // P1-44: in-memory cache for decoded remote images — a cached URL no
    // longer decodes from disk on every bind while the list scrolls.
    private val httpImgCache = object : android.util.LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = Math.max(1, value.byteCount)
    }

    fun load(ctx: Context, url: String, maxPx: Int, cb: (Bitmap?) -> Unit) {
        val cachedB = try { httpImgCache.get(md5(url)) } catch (e: Exception) { null }
        if (cachedB != null) { cb(cachedB); return }
        val f = cacheFile(ctx, url)
        fun deliver(b: Bitmap?) { cb(b) }
        // P1-44 (Muse residual): the cached-file path used to decode ON THE
        // CALLER thread — a bind thread. Decoding a JPEG costs tens of ms on
        // a slow phone, so a fast scroll through image rows janked every
        // bind. The whole load now runs on a worker thread (cache hit or
        // fetch) and delivers on the caller's looper.
        Thread {
            var ok = false
            try {
                if (f.exists() && f.length() > 0) {
                    val b = decodeFile(f, maxPx)
                    if (b != null) {
                        try { httpImgCache.put(md5(url), b) } catch (e: Exception) {}
                        ok = true
                        android.os.Handler(ctx.mainLooper).post { deliver(b) }
                        return@Thread
                    }
                    f.delete()
                }
                // P0-6: gated fetch — every hop runs the SSRF gate, so a
                // reply containing ![x](http://192.168.1.1/…) or a redirect
                // into the LAN can never fire a GET at a local device on
                // mere viewing.
                gatedFetch(url, 15000, 30000)?.use { r ->
                    if (r.code in 200..299) {
                        val bytes = r.body?.byteStream()?.let { readCap(it, 10_000_000) }
                        if (bytes != null) {
                            val opts = BitmapFactory.Options()
                            opts.inJustDecodeBounds = true
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                            if (opts.outWidth > 0) {
                                var sc = 1
                                while (Math.max(opts.outWidth, opts.outHeight) / (sc * 2) >= maxPx) sc *= 2
                                opts.inSampleSize = sc
                                opts.inJustDecodeBounds = false
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                if (bmp != null) {
                                    // P1-44: the cache file is written to a
                                    // temp name and renamed, so a same-URL
                                    // load racing this one never reads a torn
                                    // file; the prune runs here (once per
                                    // fetch), not on every bind.
                                    try {
                                        // P1-44 (Muse residual): the tmp name is
                                        // UNIQUE per write — two concurrent loads
                                        // of the same URL shared one ".tmp" name
                                        // and collided (one wrote while the other
                                        // renamed). A failed rename now just drops
                                        // the tmp instead of copying over the
                                        // target (the old copyTo could hand a
                                        // reader a torn file); a cache miss only
                                        // costs a refetch.
                                        val tmp = File(cacheDir(ctx),
                                            f.name + "." + System.nanoTime() + ".tmp")
                                        FileOutputStream(tmp).use { bmp.compress(jpegFmt(f), 90, it) }
                                        if (!tmp.renameTo(f)) tmp.delete()
                                        tmp.delete()
                                    } catch (e: Exception) {}
                                    try { pruneCache(ctx) } catch (e: Exception) {}
                                    try { httpImgCache.put(md5(url), bmp) } catch (e: Exception) {}
                                    ok = true
                                    android.os.Handler(ctx.mainLooper).post { deliver(bmp) }
                                    return@Thread
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {}
            if (!ok) android.os.Handler(ctx.mainLooper).post { deliver(null) }
        }.start()
    }

    private fun jpegFmt(f: File) = Bitmap.CompressFormat.PNG

    private fun decodeFile(f: File, maxPx: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeFile(f.absolutePath, opts)
            if (opts.outWidth <= 0) return null
            var s = 1
            while (Math.max(opts.outWidth, opts.outHeight) / (s * 2) >= maxPx) s *= 2
            opts.inSampleSize = s
            opts.inJustDecodeBounds = false
            BitmapFactory.decodeFile(f.absolutePath, opts)
        } catch (e: Exception) { null }
    }

    private fun readCap(ins: InputStream, cap: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > cap) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ---- files ----

    fun fileExt(url: String): String? {
        val clean = url.substringBefore('?').substringAfterLast('/')
        val e = clean.substringAfterLast('.', "")
        if (e.isEmpty() || e.length > 5) return null
        if (!e.matches(Regex("[a-zA-Z0-9]+"))) return null
        return e.lowercase()
    }

    fun isFileUrl(url: String): Boolean {
        val e = fileExt(url) ?: return false
        return e in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "rar",
            "7z", "gz", "tar", "csv", "tsv", "txt", "md", "json", "xml", "apk", "mp3", "mp4",
            "wav", "ogg", "srt", "vtt", "kt", "java", "py", "js", "ts", "html", "epub", "ics")
    }

    fun nameFromUrl(url: String): String {
        var n = url.substringBefore('?').substringAfterLast('/')
        if (n.isBlank()) n = "file"
        return n
    }

    /** P0-4: strip any path from a filename and keep only safe characters,
     *  so a Content-Disposition like ../../config.json cannot escape the
     *  downloads folder. */
    fun sanitizeFileName(name: String): String {
        var n = name.substringAfterLast('/').substringAfterLast('\\').trim()
        n = n.replace("..", "")
        val clean = StringBuilder()
        for (c in n) {
            if (c.isLetterOrDigit() || c == '.' || c == '-' || c == '_' || c == ' ') clean.append(c)
        }
        var out = clean.toString().trim().trim('.')
        if (out.isEmpty()) out = "file"
        if (out.length > 100) out = out.take(100)
        return out
    }

    /** Download to the app's downloads folder; cb gets the file or null. */
    fun download(ctx: Context, url: String, cb: (File?) -> Unit) {
        Thread {
            var done: File? = null
            try {
                // P0-6: gated fetch — the download URL is model-supplied
                // too; every hop runs the SSRF gate before anything is
                // fetched, redirects included.
                gatedFetch(url, 15000, 60000)?.use { r ->
                    if (r.code in 200..299) {
                        val cd = r.header("Content-Disposition")
                        var name = nameFromUrl(url)
                        if (cd != null) {
                            val m = Regex("filename\\*?=\"?([^\";]+)").find(cd)
                            if (m != null) name = m.groupValues[1].trim()
                        }
                        if (!name.contains('.')) name += "." + (fileExt(url) ?: "bin")
                        name = sanitizeFileName(name)
                        val f = File(downloadsDir(ctx), System.currentTimeMillis().toString() + "_" + name)
                        // P1-36: the copy is capped, and a cap-exceed or copy
                        // failure deletes the partial file — no half-download
                        // leftovers. In-cap downloads behave exactly as before.
                        var overCap = false
                        var copyFailed = false
                        try {
                            r.body?.byteStream()?.use { ins ->
                                FileOutputStream(f).use { overCap = cappedCopyTo(ins, it, DOWNLOAD_CAP) }
                            } ?: run { copyFailed = true }
                        } catch (e: Exception) { copyFailed = true }
                        if (overCap || copyFailed) {
                            try { f.delete() } catch (e: Exception) {}
                            val why = if (overCap) "over the 256 MB cap" else "copy failed"
                            Store.log("download $why: " + name)
                        } else {
                            done = f
                            Store.log("download ok: " + name + " " + Attachments.sizeLabel(f.length()))
                        }
                    } else {
                        Store.log("download HTTP " + r.code)
                    }
                }
            } catch (e: Exception) {
                Store.log("download failed: " + e.message)
            }
            val final = done
            android.os.Handler(ctx.mainLooper).post { cb(final) }
        }.start()
    }
}
