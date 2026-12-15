package bd.desertfox.lightchat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream

/** v1.2.4 wishlist item 17: scanned PDFs. When a PDF carries no extractable
 *  text (a scan), its pages are rendered to JPEGs with the platform PdfRenderer
 *  and sent to a vision model as images, the way ChatGPT reads a PDF. */
object PdfPages {
    const val MAX_PAGES = 16
    const val MAX_DIM = 1568

    /** Page count of [pdfFile]; 0 on any failure. Used by the item 43 page
     *  selection to map text segments onto real page numbers. */
    fun pageCount(pdfFile: File): Int {
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (e: Exception) { 0 }
    }

    /** Renders pages into [outDir] as <attId>_p<n>.jpg — the first MAX_PAGES
     *  pages when [pages] is null, exactly the listed 1-based pages otherwise
     *  (v1.3.8 item 43: the pages the question selected). Returns (total page
     *  count, rendered file names); an empty list on any failure (encrypted
     *  or corrupt PDF). */
    fun render(pdfFile: File, attId: String, outDir: File,
               pages: List<Int>? = null): Pair<Int, List<String>> {
        val out = ArrayList<String>()
        // P2-33: pages that failed to render are reported, not hidden.
        val failed = ArrayList<Int>()
        var total = 0
        try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { r ->
                    total = r.pageCount
                    val list: List<Int> = if (pages != null)
                        pages.filter { it in 1..r.pageCount }.distinct().sorted()
                    else (1..Math.min(r.pageCount, MAX_PAGES)).toList()
                    // v1.2.8 item 27: big PDFs render at 1216px to keep the
                    // multi-page payload inside normal request limits.
                    val dim = if (list.size > 8) 1216f else MAX_DIM.toFloat()
                    for (p in list) {
                        // P2-33: one failed page no longer deletes the pages
                        // that rendered fine — it is skipped and reported,
                        // and a compress failure counts as a page failure.
                        try {
                            r.openPage(p - 1).use { pg ->
                                val w = pg.width
                                val h = pg.height
                                val m = Math.max(w, h)
                                val scale = if (m <= dim / 2) 2f else dim / m
                                val bw = Math.max(1, (w * scale).toInt())
                                val bh = Math.max(1, (h * scale).toInt())
                                // P2-6: the bitmap is recycled in a finally so a
                                // render/compress failure mid-list cannot leak one
                                // ARGB_8888 page per failed attempt.
                                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                                val f = File(outDir, attId + "_p" + p + ".jpg")
                                // Follow-up: the page is written to a temp file
                                // and renamed on success — a partial/crashed
                                // write used to leave a corrupt JPEG over an
                                // earlier good page's file.
                                val tmp = File(outDir, f.name + ".tmp")
                                var ok = false
                                try {
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    FileOutputStream(tmp).use { ok = bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                                } finally {
                                    bmp.recycle()
                                }
                                if (ok && tmp.renameTo(f)) out.add(f.name)
                                else { tmp.delete(); failed.add(p) }
                            }
                        } catch (pe: Exception) {
                            failed.add(p)
                            Store.log("pdf page " + p + " failed: " + (pe.message ?: pe.javaClass.simpleName))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Store.log("pdf pages render failed: " + (e.message ?: e.javaClass.simpleName))
            // P1-50 (Muse residual): a failure AFTER pages rendered (say, a
            // close error on the renderer) must NOT delete the good renders
            // — they are handed back; only a render that produced nothing
            // still reports failure.
            if (out.isEmpty()) return Pair(0, emptyList())
        }
        // v1.2.6 item 20: the log now shows whether page images were made —
        // "attach extract failed" alone said nothing about the page fallback.
        Store.log("pdf pages: rendered " + out.size + "/" + total + " pages for " + pdfFile.name +
            (if (pages != null) " (question-selected)" else "") +
            (if (failed.isNotEmpty()) " - failed pages: " + failed else ""))
        return Pair(total, out)
    }
}
