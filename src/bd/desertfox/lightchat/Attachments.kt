package bd.desertfox.lightchat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

/** P1-35: a char-budgeted access-order LRU — putting an entry charges its
 *  cost and evicts oldest-first until the running cost is back under budget.
 *  Used for the attachment caches the old code left unbounded (segCache) or
 *  count-bounded only (b64Cache: 16 original-quality images could retain
 *  >1 GB of base64). Budgets: 6 M chars for base64 (~12 MB heap) and 4 M
 *  chars for PDF segments (~8 MB heap) on a 4 GB-RAM phone. */
internal class CharBudgetLru<V>(private val budgetChars: Long, private val costOf: (V) -> Long) :
    LinkedHashMap<String, V>(16, 0.75f, true) {
    var costChars = 0L
        private set
    // Muse residual (item 79): every access is synchronized — the access-
    // ordered get mutates the linked list while put/remove run on the tool
    // thread, so a concurrent get could CME or corrupt the LRU order.
    private val lock = Any()
    override fun get(key: String): V? = synchronized(lock) { super.get(key) }
    override fun put(key: String, value: V): V? = synchronized(lock) {
        val old = super.put(key, value)
        if (old != null) costChars -= costOf(old)
        costChars += costOf(value)
        while (costChars > budgetChars && isNotEmpty()) {
            val eldest = entries.iterator().next()
            remove(eldest.key)
        }
        old
    }
    override fun remove(key: String): V? = synchronized(lock) {
        val old = super.remove(key) ?: return@synchronized null
        costChars -= costOf(old)
        old
    }
}

object Attachments {
    const val MAX_DIM = 1568
    const val JPEG_Q = 85
    const val TEXT_CAP = 100_000
    /** Muse residual (item 78): document text extracted for SEARCH (and the
     *  per-attachment parse cache) may run past the 100k chat-context cap —
     *  matches beyond it were invisible to search_documents. The chat path
     *  still slices to its own budget downstream. */
    const val SEARCH_DOC_TEXT_CAP = 600_000
    /** P0-5: refuse imports over 50 MB instead of reading them into RAM. */
    const val MAX_IMPORT_BYTES = 50L * 1024 * 1024
    /** Muse follow-up item 44: attachments over this size are not held in
     *  the base64 cache (they still send; they just re-encode per send). */
    const val B64_CACHE_CAP = 8L * 1024 * 1024
    /** P1-51 (Muse residual): a text-extraction file over this raw size is
     *  never slurped whole — DocText's budgets would refuse it anyway, and
     *  a multi-hundred-MB "document" must not pin the heap before it is
     *  even looked at. */
    // var, not const, so the JVM tests can shrink it for the skip-reason check
    internal var MAX_DOC_BYTES = 32L * 1024 * 1024

    /** P1-51 r6b (Muse residual B51): the base64 length the chunked encoder
     *  produces for a file of this size (4 chars per 3 bytes, padding only
     *  on the tail) — the exact figure, so the gate below never refuses a
     *  file the old path would have sent. */
    internal fun b64LenFor(len: Long): Long = (len + 2L) / 3L * 4L

    /** P1-51 r6b (Muse residual B51): pre-encode gate — a file whose base64
     *  would overflow the remaining 8 MB wire budget is refused BEFORE its
     *  bytes are read or encoded, so an oversized image no longer peaks at
     *  its full encoding plus the JSON copy only to be dropped right after.
     *  len == 0 (missing/unstatable file) is never gated: the encode path
     *  reports it as before. */
    internal fun b64OverBudget(len: Long, usedChars: Long): Boolean =
        len > 0 && usedChars + b64LenFor(len) > 8_000_000L

    // P1-3: cache extracted text and base64 per Att.id so a PDF/image is
    // not re-read, re-extracted or re-encoded on every send.
    // P1-4: bounded LRU instead of two maps that grow for the whole process.
    private val textCache = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>): Boolean = size > 16
    }
    // P1-35: byte-budgeted (chars) instead of count-bounded — 16
    // original-quality images could retain >1 GB of base64.
    private val b64Cache = CharBudgetLru<String>(6_000_000) { it.length.toLong() }
    // P0-9: ONE lock around every cache access. The two maps are
    // access-order LinkedHashMaps mutated from the UI thread, stream
    // threads and the LAN server's threads; unlocked, a get() reorders
    // entries while another thread walks the map and throws
    // ConcurrentModificationException (or hangs an iteration).
    private val cacheLock = Any()

    /** P1-51 r6 (Muse residual B51): read a file into an exactly-sized
     *  array. Kotlin's readBytes() grows a buffer and copies, so a max-size
     *  32 MB doc peaked at twice its own size; this allocates once. Null on
     *  any read failure or a truncated file. */
    internal fun readFileExact(f: File): ByteArray? = try {
        val arr = ByteArray(f.length().toInt())
        java.io.FileInputStream(f).use { ins ->
            var off = 0
            while (off < arr.size) {
                val r = ins.read(arr, off, arr.size - off)
                if (r < 0) return null
                off += r
            }
        }
        arr
    } catch (e: Exception) { null }

    private fun readCapped(ins: java.io.InputStream, cap: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > cap) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private var appCtx: Context? = null

    fun init(c: Context) {
        appCtx = c.applicationContext
        dir(appCtx!!)
    }

    fun dir(ctx: Context): File {
        val d = File(ctx.filesDir, "attachments")
        if (!d.exists()) d.mkdirs()
        return d
    }

    /** B51 r7: test seam — the JVM suite points buildContent at a temp
     *  home to pin the pre-encode gate in production shape. Null in
     *  production, where the app context decides. */
    internal var homeOverride: File? = null

    fun homeDir(): File = homeOverride ?: dir(appCtx ?: throw IllegalStateException("no ctx"))

    fun extOf(name: String): String {
        val e = name.substringAfterLast('.', "")
        return if (e.isEmpty()) "" else "." + e
    }

    fun stripExt(name: String): String {
        val e = name.substringAfterLast('.', "")
        return if (e.isEmpty()) name else name.substring(0, name.length - e.length - 1)
    }

    fun mimeFromName(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase()
        return when (e) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "txt", "log" -> "text/plain"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "csv", "tsv" -> "text/csv"
            "html", "htm" -> "text/html"
            "xml" -> "text/xml"
            "pdf" -> "application/pdf"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "zip" -> "application/zip"
            else -> ""
        }
    }

    fun isTextLike(mime: String, name: String): Boolean {
        if (mime.startsWith("text/") || mime == "application/json") return true
        val e = name.substringAfterLast('.', "").lowercase()
        return e in setOf("txt", "md", "log", "json", "csv", "tsv", "xml", "html", "htm",
            "kt", "java", "py", "js", "ts", "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb",
            "php", "sh", "bat", "ps1", "yml", "yaml", "toml", "ini", "conf", "properties",
            "gradle", "sql", "r", "swift", "dart", "lua", "srt", "vtt")
    }

    fun sizeLabel(bytes: Long): String {
        if (bytes < 1024) return bytes.toString() + " B"
        if (bytes < 1024 * 1024) return String.format("%.0f KB", bytes / 1024.0)
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    /** Import a picked content Uri into the attachments folder. */
    fun importUri(ctx: Context, uri: Uri): Att? {
        try {
            val cr = ctx.contentResolver
            var name = "file"
            var size = -1L
            var mime = cr.getType(uri) ?: ""
            try {
                cr.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0) c.getString(ni)?.let { if (it.isNotBlank()) name = it }
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
            } catch (e: Exception) {}
            if (mime.isBlank()) mime = mimeFromName(name)
            // P0-5: refuse oversized files before reading them into RAM.
            if (size > MAX_IMPORT_BYTES) {
                Store.log("attach too large: " + name + " " + sizeLabel(size) + " (limit 50 MB)")
                return null
            }
            val id = UUID.randomUUID().toString()
            // Muse follow-up item 44: non-image attachments stream STRAIGHT
            // to their store file — the old path held the whole file (up to
            // the 50 MB cap) in RAM as bytes and then wrote the same bytes
            // out again. Images keep the byte read: their decode/downscale
            // needs it.
            if (!mime.startsWith("image/")) {
                val f = File(dir(ctx), id + extOf(name))
                val wrote = streamUriToFile(cr, uri, f, MAX_IMPORT_BYTES)
                if (wrote < 0) {
                    f.delete()
                    Store.log("attach too large while streaming: " + name + " (limit 50 MB)")
                    return null
                }
                if (size < 0) size = f.length()
                val ext = name.substringAfterLast('.', "").lowercase()
                val kind = when {
                    isTextLike(mime, name) -> "text"
                    ext == "pdf" -> "pdf"
                    ext == "docx" -> "docx"
                    else -> "binary"
                }
                val m2 = if (mime.isNotBlank()) mime else "application/octet-stream"
                Store.log("attach ok: " + name + " " + sizeLabel(f.length()) + " [" + kind + "]")
                return Att(id, name, m2, f.name, f.length(), kind)
            }
            // P1-51 r6 (Muse residual B51): the picker's image path streams
            // straight to the store file like every other kind, and the
            // downscale decodes from the file (downscaleFileToJpeg) — a
            // 50 MB original never exists as a byte array and the old
            // slurp+writeBytes double copy is gone. The 50 MB cap is
            // enforced by the same stream (and the pre-check above), and a
            // refusal surfaces through the importer's existing toast.
            val f = File(dir(ctx), id + extOf(name))
            val wrote = streamUriToFile(cr, uri, f, MAX_IMPORT_BYTES)
            if (wrote < 0) {
                f.delete()
                Store.log("attach too large while streaming: " + name + " (limit 50 MB)")
                return null
            }
            if (size < 0) size = wrote
            val q = Settings.imageQualityParams(Store.settings.imageQuality)
            val isJpeg = mime == "image/jpeg" || mime == "image/jpg"
            if (q != null && (isJpeg || wrote > 3_000_000)) {
                val jpg = File(dir(ctx), id + ".jpg")
                if (!downscaleFileToJpeg(f, jpg, q.first, q.second)) {
                    f.delete()
                    Store.log("attach decode failed: " + name)
                    return null
                }
                f.delete()
                return Att(id, stripExt(name) + ".jpg", "image/jpeg", jpg.name, jpg.length(), "image")
            }
            val m = if (mime.isNotBlank()) mime else "image/*"
            Store.log("attach ok: " + name + " " + sizeLabel(wrote) + " [image/original]")
            return Att(id, name, m, f.name, wrote, "image")
        } catch (e: Exception) {
            Store.log("attach import failed: " + e.message)
            return null
        }
    }

    /** Muse follow-up item 44: stream a content URI straight into a file,
     *  capping the copy at capBytes. Returns the bytes written, or -1 when
     *  the stream ran past the cap (the caller deletes the partial file).
     *  Both streams close in finally. */
    internal fun streamUriToFile(cr: android.content.ContentResolver, uri: Uri,
                                 f: File, capBytes: Long): Long {
        val input = cr.openInputStream(uri) ?: return -1
        var written = 0L
        try {
            FileOutputStream(f).use { fo ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    written += n
                    if (written > capBytes) return -1
                    fo.write(buf, 0, n)
                }
                fo.fd.sync()
            }
        } finally {
            try { input.close() } catch (e: Exception) {}
        }
        return written
    }

    fun newCameraFile(ctx: Context): Pair<String, File> {
        val id = UUID.randomUUID().toString()
        return Pair(id, File(dir(ctx), id + ".jpg"))
    }

    fun registerCamera(ctx: Context, id: String, f: File): Att {
        try {
            val q = Settings.imageQualityParams(Store.settings.imageQuality)
            if (q != null) {
                // Muse follow-up item 51: the downscale decodes straight from
                // the file — the camera photo is no longer read whole into
                // RAM just to be scaled down.
                // P2-26: downscale to a temp file and replace the original
                // only on verified success — a failed or partial write used
                // to destroy the camera photo in place. The original is never
                // touched before the rename, so a failure keeps the photo.
                val tmp = File(dir(ctx), id + ".jpg.tmp")
                try {
                    if (downscaleFileToJpeg(f, tmp, q.first, q.second)) {
                        if (!tmp.renameTo(f)) tmp.delete()  // keep the original
                    }
                } finally {
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            Store.log("camera normalize failed: " + e.message)
        }
        return Att(id, "photo_" + System.currentTimeMillis() + ".jpg", "image/jpeg",
            f.name, f.length(), "image")
    }

    private fun sampleFor(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        val m = Math.max(w, h)
        while (m / (s * 2) >= maxDim) s *= 2
        return s
    }

    private fun fit(bmp: Bitmap, maxDim: Int): Bitmap {
        val m = Math.max(bmp.width, bmp.height)
        if (m <= maxDim) return bmp
        val scale = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
            (bmp.height * scale).toInt().coerceAtLeast(1), true)
    }

    private fun exifRotate(bytes: ByteArray, bmp: Bitmap): Bitmap {
        return try {
            val ex = ExifInterface(ByteArrayInputStream(bytes))
            exifRotateBy(ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL), bmp)
        } catch (e: Exception) { bmp }
    }

    /** EXIF rotation read straight from the file — the file-based camera
     *  downscale never holds the source bytes. */
    private fun exifRotateFile(src: File, bmp: Bitmap): Bitmap {
        return try {
            val ex = ExifInterface(src.absolutePath)
            exifRotateBy(ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL), bmp)
        } catch (e: Exception) { bmp }
    }

    private fun exifRotateBy(o: Int, bmp: Bitmap): Bitmap {
        return try {
            // P2: mirrored/transposed orientations (2/4/5/7) were ignored —
            // photos carrying a flip flag came out un-mirrored.
            val m = Matrix()
            var act = false
            when (o) {
                ExifInterface.ORIENTATION_ROTATE_90 -> { m.postRotate(90f); act = true }
                ExifInterface.ORIENTATION_ROTATE_180 -> { m.postRotate(180f); act = true }
                ExifInterface.ORIENTATION_ROTATE_270 -> { m.postRotate(270f); act = true }
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> { m.postScale(-1f, 1f); act = true }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> { m.postScale(1f, -1f); act = true }
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.postScale(-1f, 1f); m.postRotate(90f); act = true }
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.postScale(1f, -1f); m.postRotate(90f); act = true }
                else -> {}
            }
            if (act) Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            else bmp
        } catch (e: Exception) { bmp }
    }

    /** Muse follow-up item 51 (camera): the same downscale as
     *  downscaleBytesToJpeg, decoded straight from the file, so a camera
     *  photo is never read whole into RAM first. */
    fun downscaleFileToJpeg(src: File, out: File, maxDim: Int = MAX_DIM,
                            q: Int = JPEG_Q): Boolean {
        return try {
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeFile(src.absolutePath, opts)
            if (opts.outWidth <= 0) return false
            opts.inSampleSize = sampleFor(opts.outWidth, opts.outHeight, maxDim)
            opts.inJustDecodeBounds = false
            val bmp = BitmapFactory.decodeFile(src.absolutePath, opts) ?: return false
            val rotated = exifRotateFile(src, bmp)
            val target = fit(rotated, maxDim)
            // P2: JPEG has no alpha — a transparent PNG encoded straight to
            // JPEG turned its transparent pixels black. Flatten on white.
            val flat = if (target.hasAlpha()) {
                val f2 = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(f2).apply {
                    drawColor(0xFFFFFFFF.toInt())
                    drawBitmap(target, 0f, 0f, null)
                }
                if (target != bmp) target.recycle()
                f2
            } else target
            // P1-52: a failed encode (disk full) used to be reported as
            // success and the original file replaced by a partial image.
            val ok = FileOutputStream(out).use {
                flat.compress(Bitmap.CompressFormat.JPEG, q, it) }
            if (flat != bmp) flat.recycle()
            if (bmp != flat && !bmp.isRecycled) bmp.recycle()
            ok && out.exists() && out.length() > 0
        } catch (e: Exception) {
            Store.log("jpeg encode failed: " + e.message)
            false
        }
    }

    fun downscaleBytesToJpeg(bytes: ByteArray, out: File, maxDim: Int = MAX_DIM,
                             q: Int = JPEG_Q): Boolean {
        return try {
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return false
            opts.inSampleSize = sampleFor(opts.outWidth, opts.outHeight, maxDim)
            opts.inJustDecodeBounds = false
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return false
            val rotated = exifRotate(bytes, bmp)
            val target = fit(rotated, maxDim)
            // P2: JPEG has no alpha — a transparent PNG encoded straight to
            // JPEG turned its transparent pixels black. Flatten on white.
            val flat = if (target.hasAlpha()) {
                val f2 = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(f2).apply {
                    drawColor(0xFFFFFFFF.toInt())
                    drawBitmap(target, 0f, 0f, null)
                }
                if (target != bmp) target.recycle()
                f2
            } else target
            // P1-52: a failed encode (disk full) used to be reported as
            // success and the original file replaced by a partial image.
            val ok = FileOutputStream(out).use {
                flat.compress(Bitmap.CompressFormat.JPEG, q, it) }
            if (flat != bmp) flat.recycle()
            if (bmp != flat && !bmp.isRecycled) bmp.recycle()
            ok && out.exists() && out.length() > 0
        } catch (e: Exception) {
            Store.log("jpeg encode failed: " + e.message)
            false
        }
    }

    fun readTextCap(f: File, cap: Int = TEXT_CAP): String {
        return try {
            if (!f.exists()) return ""
            val n = minOf(f.length(), cap.toLong()).toInt()
            if (n <= 0) return ""
            val bytes = ByteArray(n)
            // P2: a single read() may return short — the old code silently
            // gave back a truncated prefix. Read to the cap.
            var off = 0
            FileInputStream(f).use {
                while (off < n) {
                    val rd = it.read(bytes, off, n - off)
                    if (rd < 0) break
                    off += rd
                }
            }
            // The cap is in bytes: back off to the last complete UTF-8
            // boundary so a split multi-byte char never becomes U+FFFD.
            var end = off
            while (end > 0 && (bytes[end - 1].toInt() and 0xC0) == 0x80) end--
            if (end > 0) {
                val lead = bytes[end - 1].toInt() and 0xFF
                val len = when {
                    lead and 0xE0 == 0xC0 -> 2
                    lead and 0xF0 == 0xE0 -> 3
                    lead and 0xF8 == 0xF0 -> 4
                    else -> 1
                }
                if (len > 1 && end - 1 + len > off) end--
            }
            String(bytes, 0, end, Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }

    /** Append a PDF/DOCX attachment's extracted text, or a failure note.
     *  v1.2.4 item 17: a PDF with no extractable text (a scan) renders its
     *  pages to images for a vision model, the way ChatGPT reads a PDF. */
    private fun appendExtracted(sb: StringBuilder, a: Att, pagesAllowed: Boolean = false,
                                question: String = "") {
        val txt = extractCached(a)
        // v1.2.8 item 27: broken-encoding PDFs extract GIBBERISH (subset fonts
        // with no usable ToUnicode maps); the model then reads scrambled text
        // and gives up ("the text is scrambled"). Unreadable text now takes the
        // page-image path — the garbage is never sent.
        val garbled = txt != null && DocText.looksGarbled(txt)
        if (sb.isNotEmpty()) sb.append("\n\n")
        if (txt.isNullOrBlank() || garbled) {
            if (a.kind == "pdf" && pagesAllowed) {
                val r = pagesFor(a)
                if (r.second.isNotEmpty()) {
                    a.sentPages = true
                    sb.append("[Attached file: ").append(a.name).append(", ")
                        .append(sizeLabel(a.size)).append(" — ")
                    if (garbled) sb.append("the document's embedded text is unreadable (broken font encoding)")
                    else sb.append("scanned PDF with no extractable text")
                    sb.append(". ")
                    if (r.first > r.second.size)
                        sb.append("First ").append(r.second.size).append(" of ").append(r.first).append(" ")
                    else
                        sb.append(r.second.size).append(" ")
                    sb.append("page(s) attached below as image(s); read the text from them.]")
                    return
                }
            }
            if (garbled) {
                sb.append("[Attached file: ").append(a.name).append(", ")
                    .append(sizeLabel(a.size))
                    .append(" — the document's embedded text is unreadable (broken font encoding)")
                if (a.kind == "pdf") sb.append("; page images could not be rendered")
                sb.append("]")
                Store.log("attach extract garbled: " + a.name)
                return
            }
            sb.append("[Attached file: ").append(a.name).append(", ")
                .append(sizeLabel(a.size)).append(" — ")
            // Muse residual (item 78) r2: a doc over the size cap is not a
            // scanned-PDF mystery — say the actual reason.
            if (docSkipReason(a)?.startsWith("file over") == true)
                sb.append("the file is over the ").append(MAX_DOC_BYTES / (1024 * 1024))
                    .append(" MB document limit, so its text was not read]")
            else {
                sb.append("text could not be extracted")
                if (a.kind == "pdf") sb.append(" (a scanned PDF? it needs a vision-capable model)")
                sb.append("]")
            }
            Store.log("attach extract failed: " + a.name)
        } else {
            // Item 14: a long document is chunked and only the excerpts that
            // match the question are sent; short texts and blank questions
            // keep the old whole-text behaviour (RagKit returns null).
            // v1.3.8 item 43: for a long PDF the pages whose text best
            // matches the question are also rendered as page images, so
            // tables and figures from anywhere in the document are seen,
            // not just the first pages a scanned PDF gets.
            var imagesAttached = false
            if (a.kind == "pdf" && pagesAllowed && question.isNotBlank() &&
                txt.length > RagKit.WHOLE_TEXT_MAX) {
                val segs = segmentsFor(a)
                if (segs != null) {
                    // v1.3.9: segments are real per-page text now, so the
                    // count is exact — no renderer probe needed.
                    val total = segs.first.size
                    if (total > 0) {
                        if (a.totalPages <= 0) a.totalPages = total
                        val sel = RagKit.selectPages(question, segs.first, total, false)
                        if (sel != null) {
                            val r = pagesFor(a, sel)
                            if (r.second.isNotEmpty()) { a.sentPages = true; imagesAttached = true }
                        }
                    }
                }
            }
            val rag = RagKit.contextFor(question, txt, a.name, imagesAttached)
            if (rag != null) {
                sb.append(rag)
            } else {
                sb.append("[Attached file: ").append(a.name).append("]\n").append(txt)
                if (txt.length >= TEXT_CAP)
                    sb.append("\n[... file truncated at ").append(TEXT_CAP / 1000).append(" KB]")
            }
        }
    }

    /** B50 (Muse, Dec 15): how many pages a render must produce to count
     *  as complete. Out-of-range requests are filtered first — the old
     *  distinct().size count made any request carrying an invalid page
     *  number permanently "partial", so a fresh set could never swap in.
     *  Pure so the JVM suite can pin it. */
    internal fun askedPageCount(pages: List<Int>?, total: Int): Int =
        if (pages != null) pages.filter { it in 1..total }.distinct().size
        else Math.min(total, PdfPages.MAX_PAGES)

    /** Page images for a scanned PDF, rendered once and cached on the Att.
     *  v1.3.8 item 43: with [pages] set, the cached render is reused only
     *  when it covers exactly those pages; a new question re-selects, and
     *  stale page files from the earlier selection are removed. */
    private fun pagesFor(a: Att, pages: List<Int>? = null): Pair<Int, List<String>> {
        val f = File(homeDir(), a.path)
        if (!f.exists()) return Pair(0, emptyList())
        if (pages == null) {
            if (a.pagePaths.isNotEmpty() && a.pagePaths.all { File(homeDir(), it).exists() })
                return Pair(if (a.totalPages > 0) a.totalPages else a.pagePaths.size, a.pagePaths)
        } else {
            val have = a.pagePaths.mapNotNull {
                it.substringAfterLast("_p", "").substringBefore('.').toIntOrNull() }
            if (have.sorted() == pages && a.pagePaths.all { File(homeDir(), it).exists() })
                return Pair(if (a.totalPages > 0) a.totalPages else pages.size, a.pagePaths)
            // P1-50: nothing is deleted BEFORE the replacement render — a
            // failure used to leave the attachment with no pages at all.
        }
        val r = PdfPages.render(f, a.id, homeDir(), pages)
        // P1-50: a failed render keeps the previous renders; a successful one
        // swaps atomically, deleting only files the new set does not reuse
        // (a subset render re-renders pages whose names the old set holds).
        if (r.second.isEmpty()) {
            Store.log("pdf page render failed — keeping the previous renders")
            return if (a.pagePaths.isNotEmpty())
                Pair(if (a.totalPages > 0) a.totalPages else a.pagePaths.size, a.pagePaths)
            else r
        }
        // P1-50 (Muse residual): a PARTIAL render — fewer pages than the
        // request asked for — must not REPLACE the previous set either: the
        // swap below deletes every old file the new set does not reuse, so
        // a partial swap would shrink the attachment's pages. Only a render
        // covering every requested page swaps; a partial one keeps the
        // previous renders (a first-ever render still returns what made it).
        val asked = askedPageCount(pages, r.first)
        if (r.second.size < asked) {
            Store.log("pdf page render partial (" + r.second.size + "/" + asked +
                ") — keeping the previous renders")
            return if (a.pagePaths.isNotEmpty())
                Pair(if (a.totalPages > 0) a.totalPages else a.pagePaths.size, a.pagePaths)
            else r
        }
        val keep = r.second.toHashSet()
        for (p in a.pagePaths) if (p !in keep) try { File(homeDir(), p).delete() } catch (e: Exception) {}
        a.pagePaths.clear()
        a.pagePaths.addAll(r.second)
        a.totalPages = r.first
        return r
    }

    /** v1.3.9: per-page text of a PDF (DocPdf page-tree walk), cached per
     *  Att.id. The cap is much larger than the send cap: ranking pages
     *  anywhere in the document needs the whole document's text. The Int is
     *  a legacy objStm counter kept for the cache shape; it is always 0. */
    // P1-35: the old unbounded HashMap kept up to 1.5 M chars PER PDF for
    // the whole process; the budgeted LRU keeps the working set bounded.
    private val segCache = CharBudgetLru<Pair<List<String>, Int>>(4_000_000) { p ->
        p.first.sumOf { it.length }.toLong()
    }
    private fun segmentsFor(a: Att): Pair<List<String>, Int>? {
        segCache[a.id]?.let { return it }
        // B51 r7: the PDF is memory-mapped by DocPdf — segmentsFor no
        // longer materialises the whole file (up to 32 MB) as one heap
        // ByteArray just to hand it to the page-tree parser.
        val f = File(homeDir(), a.path)
        if (!f.exists() || f.length() > MAX_DOC_BYTES) {
            Store.log("attach text read skipped (too large): " + a.name)
            return null
        }
        val pages = DocText.extractPdfPagesFile(f, 1_500_000) ?: return null
        val p = Pair(pages, 0)
        segCache[a.id] = p
        return p
    }

    /** Phase B (f): per-page text for the search_documents context, served
     *  from the same budgeted LRU as segmentsFor — a multi-hundred-page PDF
     *  parses once, not once per tool call. A DOCX keeps one page (its
     *  whole capped text). */
    internal fun docPages(a: Att): List<String>? {
        if (a.kind == "docx") {
            val t = extractCached(a) ?: return null
            return listOf(t)
        }
        return segmentsFor(a)?.first
    }

    /** Extracted text for a PDF/DOCX attachment, cached per Att.id (P1-3). */
    private fun extractCached(a: Att): String? {
        synchronized(cacheLock) { if (textCache.containsKey(a.id)) return textCache[a.id] }
        val f = File(homeDir(), a.path)
        // P1-51 (Muse residual): the whole file is not slurped into memory —
        // a file over the doc-text budget is refused before it is read.
        // P1-51 r6b (Muse residual B51): a DOCX no longer materializes even
        // its exact-size bytes — the zip is streamed straight off disk with
        // every per-entry and cumulative cap identical, so a max-size 32 MB
        // docx never holds its own bytes on the heap. PDF keeps the
        // exact-size read (the page-tree parser needs the whole bytes).
        val ext = a.name.substringAfterLast('.', "").lowercase()
        val cap = if (ext == "pdf" || ext == "docx") SEARCH_DOC_TEXT_CAP else TEXT_CAP
        val txt: String? = if (ext == "docx") {
            try {
                if (f.exists() && f.length() <= MAX_DOC_BYTES)
                    java.io.FileInputStream(f).use { DocText.extractDocxStream(it, cap) }
                else null
            } catch (e: Exception) { null }
        } else if (ext == "pdf") {
            // B51 r7: memory-mapped parse — no whole-file heap ByteArray.
            try {
                if (f.exists() && f.length() <= MAX_DOC_BYTES)
                    DocText.extractPdfFile(f, cap)
                else null
            } catch (e: Exception) { null }
        } else {
            val bytes = try {
                if (f.exists() && f.length() <= MAX_DOC_BYTES) readFileExact(f) else null
            } catch (e: Exception) { null }
            if (bytes != null) DocText.extract(a.name, bytes, cap) else null
        }
        synchronized(cacheLock) { textCache[a.id] = txt }
        return txt
    }

    /** Muse residual (item 78) r2: why a doc would be refused before any
     *  read — missing file or over the size cap. The supply layer and the
     *  attach note use this to SAY why instead of skipping silently.
     *  Null = the doc would parse. */
    internal fun docSkipReason(a: Att): String? = docSkipReason(a.path)

    /** Path-based overload: an absolute path is checked as-is (the JVM
     *  suite pins the size rule without an app context); attached docs
     *  always carry homeDir-relative paths. */
    internal fun docSkipReason(path: String): String? {
        val f = try {
            if (File(path).isAbsolute) File(path) else File(homeDir(), path)
        } catch (e: Exception) { return "file path unreadable" }
        if (!f.exists()) return "file missing"
        if (f.length() > MAX_DOC_BYTES)
            return "file over the " + (MAX_DOC_BYTES / (1024 * 1024)) + " MB doc limit"
        return null
    }

    /** Base64 of an image attachment file, cached per Att.id (P1-3).
     *  Muse follow-up item 44: the encoded copy is held ONLY for files up
     *  to B64_CACHE_CAP — an original-quality multi-MB image used to pin a
     *  ~4/3-sized string in the process for its whole lifetime. Bigger
     *  files still send, they just re-encode per send. */
    /** B51 r7: encode counter so the JVM suite can prove an oversized
     *  image is refused BEFORE any encode runs (buildContent gate). */
    internal var b64EncodeCount = 0

    private fun b64Cached(a: Att): String? {
        synchronized(cacheLock) { b64Cache[a.id]?.let { return it } }
        b64EncodeCount++
        return try {
            val f = File(homeDir(), a.path)
            // P1-51 (Muse residual): the raw bytes are no longer slurped
            // whole BEFORE encoding — the encoder streams the file through
            // in 8 KiB chunks, so the peak is the b64 string plus one
            // buffer, not the whole file AND its base64 at once. Sends are
            // unchanged: every image still encodes, only the peak drops
            // ~43%; files within the cache cap still land in the cache.
            // The chunked encode produces the same NO_WRAP output
            // (3-byte groups, padding only on the final chunk).
            // P1-51 r6 (Muse residual B51): the encoded copy lands in ONE
            // exactly-sized array — the old ByteArrayOutputStream doubled its
            // buffer while growing, and out.toString() copied the whole thing
            // again, so a large original peaked at ~3x its base64 size. The
            // final String is built once from the exact buffer; the chunked
            // encode is unchanged.
            // R2 (Muse, Dec 15): java.util.Base64 needs API 26+ and the app
            // min-sdk is 24 with no desugaring — the same hand-rolled B64
            // Backup uses encodes the stream in 9216-byte chunks
            // (a multiple of 3, so padding lands only on the final chunk).
            val out = ByteArray(((f.length() + 2L) / 3L * 4L).toInt() + 16)
            var w = 0
            val buf = ByteArray(9216)
            java.io.FileInputStream(f).use { ins ->
                while (true) {
                    var n = 0
                    while (n < buf.size) {
                        val r = ins.read(buf, n, buf.size - n)
                        if (r <= 0) break
                        n += r
                    }
                    if (n == 0) break
                    val chunk = if (n == buf.size) buf else buf.copyOf(n)
                    val enc = B64.encode(chunk).toByteArray(Charsets.US_ASCII)
                    System.arraycopy(enc, 0, out, w, enc.size)
                    w += enc.size
                    if (n < buf.size) break
                }
            }
            val b64 = String(out, 0, w, Charsets.US_ASCII)
            if (f.length() <= B64_CACHE_CAP) synchronized(cacheLock) { b64Cache[a.id] = b64 }
            b64
        } catch (e: Exception) {
            Store.log("attach read failed: " + a.name)
            null
        }
    }

    /** OpenAI-compatible content for a user message that carries attachments.
     *  v1.2.4 item 17: [vision] gates the scanned-PDF page-image path and
     *  [allowPages] lets a send retry without the rendered pages. */
    private fun appendParts(sb: StringBuilder, m: Msg, vision: Boolean, allowPages: Boolean) {
        if (m.content.isNotBlank()) sb.append(m.content)
        for (a in m.atts) when (a.kind) {
            "text" -> {
                val f = File(homeDir(), a.path)
                val txt = readTextCap(f)
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("[Attached file: ").append(a.name).append("]\n").append(txt)
                if (f.length() > TEXT_CAP)
                    sb.append("\n[... file truncated at ").append(TEXT_CAP / 1000).append(" KB]")
            }
            "binary" -> {
                // Attachments saved by v0.3.3 as "binary" may still be a PDF/DOCX:
                // try extraction for those, otherwise say the content was not sent.
                val ext = a.name.substringAfterLast('.', "").lowercase()
                if (ext == "pdf" || ext == "docx") appendExtracted(sb, a, vision && allowPages, m.content)
                else {
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    sb.append("[Attached file: ").append(a.name).append(", ")
                        .append(sizeLabel(a.size)).append(" — binary content not sent]")
                }
            }
            // P1-41: the vision gate applies to the pdf/docx branch exactly
            // as it does to the image branch — a non-vision model used to
            // receive page images (provider 400s, wasted cost).
            "pdf", "docx" -> appendExtracted(sb, a, vision && allowPages, m.content)
        }
    }

    /** v1.4.6 item 69: plain-text rendering of a message that carries
     *  attachments, for providers that reject array content ("messages[N]
     *  .content must be a string"). Images are dropped — a note says so. */
    fun contentString(m: Msg, allowPages: Boolean = true): String {
        val sb = StringBuilder()
        // P1-49: vision=false here — the old hard-coded true rendered every
        // page of a scanned PDF just to count it, overwriting the pages the
        // user hand-picked in the question sheet and deleting their files.
        appendParts(sb, m, false, allowPages)
        var imgs = m.atts.count { it.kind == "image" }
        if (allowPages) for (a in m.atts) if (a.kind == "pdf") imgs += a.pagePaths.size
        if (imgs > 0) sb.append("\n[").append(imgs)
            .append(" image(s) in this message were not sent — this provider accepts plain text only]")
        return sb.toString()
    }

    fun buildContent(m: Msg, vision: Boolean = true, allowPages: Boolean = true): JSONArray {
        val sb = StringBuilder()
        appendParts(sb, m, vision, allowPages)
        val arr = JSONArray()
        arr.put(JSONObject().put("type", "text").put("text", sb.toString()))
        // A31 r2: the 8 MB wire bound is enforced HERE too, on the actual
        // base64 lengths — PDF pages rendered inside appendParts above (a
        // scanned PDF with no cached pagePaths at budget time) were never
        // counted by historyJson. Head-first: once the budget is full the
        // remaining images/pages are left out and named in a note.
        var imgChars = 0L
        var overImgs = 0
        // P1-48: vision=false (the text-only retry) must not resend the
        // photos — the same 400 would hit again. The images are named in a
        // note instead of silently vanishing.
        var droppedImgs = 0
        // A31 r4 (owner residue, Dec 16): ONE walk in ATTACHMENT order,
        // head-first PREFIX — the old two loops sent every image before
        // every PDF page whatever the attachment order, and skip-and-
        // continue sent a small later image/page ahead of a dropped
        // larger earlier one. Once an image/page would overflow the
        // budget, it and every later image/page are left out (counted
        // for the note), exactly like historyJson's prefix rule. A part
        // whose file cannot be read at all is not an over-budget drop:
        // it is skipped as before and does not close the prefix.
        var prefixClosed = false
        fun addImagePart(path: String, mime: String, att: Att) {
            if (prefixClosed) { overImgs++; return }
            // P1-51 r6b (Muse residual B51): pre-encode gate — refuse by
            // file size before reading or encoding; the old path built the
            // full base64 of a multi-MB image first and dropped it right
            // after. Outcome for every send is unchanged (the expected
            // length equals the encoded length exactly).
            if (b64OverBudget(try { File(homeDir(), path).length() } catch (e: Exception) { 0L }, imgChars)) {
                overImgs++; prefixClosed = true; return
            }
            val b64 = b64Cached(att) ?: return
            if (imgChars + b64.length > 8_000_000L) {
                overImgs++; prefixClosed = true; return
            }
            imgChars += b64.length
            arr.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:" + mime + ";base64," + b64)))
        }
        for (a in m.atts) when (a.kind) {
            "image" -> if (!vision) droppedImgs++ else addImagePart(a.path, a.mime, a)
            // v1.2.4 item 17: the rendered pages of a scanned PDF ride
            // along as images, at the PDF's own position in the order.
            // v1.3.8 item 43: allowPages=false (the retry after a provider
            // rejected the images) must not re-attach the pages either.
            // P1-41: non-vision models get text-only content — no pages.
            "pdf" -> if (vision && allowPages) for (pg in a.pagePaths)
                addImagePart(pg, "image/jpeg", Att(pg, pg, "image/jpeg", pg, 0, "image"))
        }
        if (droppedImgs > 0) arr.put(JSONObject().put("type", "text").put("text",
            "[" + droppedImgs + " image(s) not sent — this provider accepts text only]"))
        if (overImgs > 0) {
            arr.put(JSONObject().put("type", "text").put("text",
                "[" + overImgs + " image(s)/page(s) were left out of THIS request " +
                    "to fit the 8 MB attachment budget]"))
            Store.log("attach: " + overImgs + " image(s)/page(s) left out over the 8 MB wire bound")
            // A31 r4: the drop reaches the USER through the same notice
            // path as historyJson's bound — a scanned PDF whose pages
            // rendered inside appendParts used to lose pages with only
            // the model-facing note above and a log line.
            ChatClient.noteAttDrop(overImgs)
        }
        return arr
    }

    // P1-1: thumbnail cache — thumbs were decoded from disk on the UI thread
    // on every repaint.
    // v1.4.6: lazy so the JVM test suite can touch Attachments.contentString
    // without the android.util stubs blowing up the object's class init.
    private val thumbCache: android.util.LruCache<String, android.graphics.Bitmap> by lazy {
        android.util.LruCache<String, android.graphics.Bitmap>(16)
    }

    /** Small bitmap for bubble/chip thumbnails; null when the file is missing. */
    fun thumb(path: String, px: Int): android.graphics.Bitmap? {
        val key = path + "@" + px
        try { thumbCache.get(key)?.let { return it } } catch (e: Exception) {}
        return try {
            val f = File(homeDir(), path)
            if (!f.exists()) return null
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeFile(f.absolutePath, opts)
            if (opts.outWidth <= 0) return null
            var s = 1
            while (Math.max(opts.outWidth, opts.outHeight) / (s * 2) >= px) s *= 2
            opts.inSampleSize = s
            opts.inJustDecodeBounds = false
            val bmp = BitmapFactory.decodeFile(f.absolutePath, opts)
            if (bmp != null) try { thumbCache.put(key, bmp) } catch (e: Exception) {}
            bmp
        } catch (e: Exception) { null }
    }

    /** P2: decode thumbnails OFF the UI thread — the cache is checked on the
     *  caller's thread (fast path), the decode runs on one background
     *  executor, the callback lands back on the main thread. */
    private val thumbExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    fun thumbAsync(path: String, px: Int, cb: (Bitmap?) -> Unit) {
        val cached = try { thumbCache.get(path + "@" + px) } catch (e: Exception) { null }
        if (cached != null) { cb(cached); return }
        thumbExec.execute {
            val b = thumb(path, px)
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb(b) }
        }
    }

    fun deleteAtt(a: Att) {
        synchronized(cacheLock) {
            textCache.remove(a.id)
            b64Cache.remove(a.id)
        }
        // P1-35: the deleted attachment's PDF segments leave the cache too —
        // the old code let them sit for the whole process lifetime.
        segCache.remove(a.id)
        try { File(homeDir(), a.path).delete() } catch (e: Exception) {}
        // P2-26: a PDF attachment's rendered page images and the base64
        // cache entries keyed on them used to stay behind forever.
        for (pg in a.pagePaths) {
            synchronized(cacheLock) { b64Cache.remove(pg) }
            try { (if (File(pg).isAbsolute) File(pg) else File(homeDir(), pg)).delete() } catch (e: Exception) {}
        }
    }

    fun deleteAtts(list: List<Att>) {
        for (a in list) deleteAtt(a)
    }
}
