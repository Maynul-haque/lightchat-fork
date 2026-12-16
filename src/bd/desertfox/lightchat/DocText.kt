package bd.desertfox.lightchat

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Text extraction for PDF and DOCX, no library.
 *
 * PDF (v1.3.9 item 44): DocPdf does the real parsing — object table rebuilt
 * from a full scan, /ObjStm expanded, page tree walked so text comes back
 * one block per page in true page order, and strings decoded through the
 * page's fonts (WinAnsi/Differences for simple fonts, Identity-H/UCS-2 +
 * ToUnicode CMaps for composite fonts). The old scan-the-bytes extractor is
 * gone. Returns null when nothing readable is found — the caller then says
 * so instead of sending junk (and renders page images).
 *
 * DOCX is unzipped and word/document.xml read, as before.
 */
object DocText {
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    // P1-31: decompressed cap for word/document.xml (a zip bomb's XML can
    // expand gigabytes past the compressed cap).
    private const val DOCX_XML_CAP = 32 * 1024 * 1024

    // Muse residual (item 55): the per-entry drain cap bounded a single
    // skipped entry; a docx with many large entries still drained without a
    // cumulative bound. The total is budgeted now. Vars (not consts) so the
    // JVM tests can shrink them.
    internal var DRAIN_CAP_BYTES = 64L * 1024 * 1024
    internal var DRAIN_TOTAL_CAP_BYTES = 128L * 1024 * 1024
    /** Muse residual (item 55) r2: the captured header/footer parts have a
     *  cumulative budget too — hundreds of individually-capped parts must
     *  not reassemble an unbounded map. */
    internal const val EXTRA_TOTAL_CAP = 2_000_000

    /** B51 r7: the ONE finish every extraction path shares — trim,
     *  empty-is-null, hard cap. extractDocxStream used to bypass it, so a
     *  streamed docx could return untrimmed text past the cap (one huge
     *  paragraph, or the header/footer tail plus its joining newline). */
    internal fun finish(txt: String?, cap: Int): String? {
        val t = txt?.trim() ?: return null
        if (t.isEmpty()) return null
        return if (t.length > cap) t.substring(0, cap) else t
    }

    /** Extract text from a PDF or DOCX by file name extension. Null = failure. */
    fun extract(name: String, bytes: ByteArray, cap: Int = Attachments.TEXT_CAP): String? {
        if (bytes.size > MAX_FILE_BYTES) return null
        val ext = name.substringAfterLast('.', "").lowercase()
        val txt = when (ext) {
            "pdf" -> extractPdf(bytes, cap)
            "docx" -> extractDocx(bytes, cap)
            else -> null
        } ?: return null
        return finish(txt, cap)
    }

    /** Per-page text of a PDF, page-tree order (page i → index i). Null when
     *  the parser cannot read the document. */
    fun extractPdfPages(bytes: ByteArray, cap: Int = Attachments.TEXT_CAP): List<String>? {
        if (bytes.size > MAX_FILE_BYTES) return null
        return DocPdf.pages(bytes, cap)
    }

    /** B51 r7: per-page PDF text straight off disk — the file is
     *  memory-mapped by DocPdf, so a max-size 32 MB PDF no longer
     *  materialises as one heap ByteArray for the parse. */
    fun extractPdfPagesFile(f: java.io.File, cap: Int = Attachments.TEXT_CAP): List<String>? {
        if (!f.isFile || f.length() > MAX_FILE_BYTES) return null
        return DocPdf.pagesFile(f, cap)
    }

    /** B51 r7: whole-text PDF extraction off disk (mmap twin of the
     *  "pdf" branch of extract), same finish() wrapper. */
    fun extractPdfFile(f: java.io.File, cap: Int = Attachments.TEXT_CAP): String? {
        val pages = extractPdfPagesFile(f, cap) ?: return null
        return finish(pages.filter { it.isNotBlank() }.joinToString("\n"), cap)
    }

    private fun extractPdf(bytes: ByteArray, cap: Int): String? {
        val pages = extractPdfPages(bytes, cap) ?: return null
        val res = pages.filter { it.isNotBlank() }.joinToString("\n").trim()
        return if (res.isEmpty()) null else res
    }

    // ---- DOCX ----

    private fun extractDocx(bytes: ByteArray, cap: Int): String? =
        extractDocxStream(ByteArrayInputStream(bytes), cap)

    /** P1-51 r6b (Muse residual B51): streaming twin of extractDocx — the
     *  caller supplies the zip source directly, so a DOCX on disk is parsed
     *  without ever materializing the file's own bytes. Every per-entry and
     *  cumulative cap is identical to the array path. */
    fun extractDocxStream(ins: java.io.InputStream, cap: Int = Attachments.TEXT_CAP): String? {
        return try {
            var xml: String? = null
            // Follow-up: DOCX carries its headers, footers, footnotes and
            // endnotes in sibling parts — they used to be dropped from the
            // extraction entirely. Capture them here (each capped) and
            // append their text after the body.
            val extra = HashMap<String, String>()
            ZipInputStream(ins).use { zin ->
                var entry = zin.nextEntry
                var drainTotal = 0L  // item 55: cumulative across every entry
                var extraChars = 0L  // item 55 r2: cumulative across the captured header/footer parts
                while (entry != null) {
                    // P2-D#25: xml==null guard lets us keep scanning — usual
                    // Word zip order puts the header/footer/footnote parts
                    // AFTER document.xml, so the old break left them unread.
                    if (entry.name == "word/document.xml" && xml == null) {
                        // P1-31: the entry is read as a capped stream — the 32 MB
                        // compressed cap cannot bound a zip bomb whose
                        // document.xml decompresses far past it. Over the cap the
                        // extraction fails cleanly (null) instead of OOM-ing.
                        val raw = java.io.ByteArrayOutputStream(8192)
                        val buf = ByteArray(16 * 1024)
                        var capped = false
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            if (raw.size() + n > DOCX_XML_CAP) { capped = true; break }
                            raw.write(buf, 0, n)
                        }
                        if (capped) return null
                        xml = String(raw.toByteArray(), Charsets.UTF_8)
                        // P2-D#25: keep scanning — the same per-entry and
                        // total drain caps still bound every remaining entry.
                    } else {
                        if (entry.name.matches(Regex("word/(header|footer)\\d*\\.xml|word/footnotes\\.xml|word/endnotes\\.xml"))) {
                            val raw = java.io.ByteArrayOutputStream(2048)
                            val buf = ByteArray(8 * 1024)
                            var capped2 = false
                            // P1-55 r3 (Muse residual B55): every byte this
                            // capture loop decompresses counts into
                            // drainTotal — the first 512 KB of each captured
                            // part used to sit OUTSIDE the accounting, so a
                            // docx with hundreds of header/footer parts
                            // burned unbounded decompression CPU before the
                            // drain loop ever saw them. Past the total cap
                            // the extraction fails cleanly, same as the
                            // drain loop.
                            while (true) {
                                val n = zin.read(buf)
                                if (n < 0) break
                                if (raw.size() + n > 512 * 1024) { capped2 = true; break }
                                raw.write(buf, 0, n)
                                drainTotal += n
                                if (drainTotal > DRAIN_TOTAL_CAP_BYTES) return null
                            }
                            // Muse residual (item 55) r2: each captured part
                            // fits its own cap, but a docx with hundreds of
                            // header/footer parts accumulated them with no
                            // total bound. The extra map has its own
                            // cumulative budget; past it the entry is still
                            // drained, just not kept.
                            if (!capped2 && extra.size < 16 &&
                                extraChars + raw.size() <= EXTRA_TOTAL_CAP) {
                                extraChars += raw.size()
                                extra[entry.name] = String(raw.toByteArray(), Charsets.UTF_8)
                            }
                        }
                        // P1-55: ZipInputStream must drain every entry before
                        // the next appears — a crafted docx with a multi-GB
                        // entry ahead of document.xml burned minutes of CPU.
                        // The drain is capped; past it extraction fails
                        // cleanly instead of hanging.
                        val dbuf = ByteArray(64 * 1024)
                        var drained = 0L
                        while (true) {
                            val n = zin.read(dbuf)
                            if (n < 0) break
                            drained += n
                            drainTotal += n
                            // item 55: one entry AND the whole zip are both
                            // bounded now — extraction fails cleanly past
                            // either, never hangs.
                            if (drained > DRAIN_CAP_BYTES ||
                                drainTotal > DRAIN_TOTAL_CAP_BYTES) return null
                        }
                    }
                    entry = zin.nextEntry
                }
            }
            val doc = xml ?: return null
            var res = parasText(doc, cap) ?: ""
            // Follow-up: append the captured header/footer/footnote parts,
            // newest-name order, still bounded by the caller's cap.
            if (extra.isNotEmpty()) {
                val tail = StringBuilder()
                for (k in extra.keys.sorted()) {
                    val room = cap - res.length
                    if (room <= 0) break
                    val t = parasText(extra[k]!!, room) ?: ""
                    if (t.isNotEmpty()) tail.append(t).append('\n')
                }
                if (tail.isNotEmpty()) res = res + "\n" + tail.toString().trim()
            }
            // B51 r7: same finish() as the array wrapper — trim,
            // empty-is-null, hard cap (the tail join could exceed cap
            // by its newline, one paragraph could exceed it by a lot).
            finish(res, cap)
        } catch (e: Exception) {
            null
        }
    }

    /** Paragraph text extractor for the OOXML wordprocessing parts
     *  (document body plus headers/footers/footnotes). Pure, so the JVM
     *  tests can pin it. */
    private fun parasText(doc: String, cap: Int): String? {
        if (doc.isBlank()) return null
        val out = StringBuilder()
        // Split into paragraphs so line breaks survive.
        val paras = doc.split("</w:p>")
        val textRe = Regex("<w:t[^>]*>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
        for (para in paras) {
            val line = StringBuilder()
            for (hit in textRe.findAll(para)) line.append(unescapeXml(hit.groupValues[1]))
            val t = line.toString().trim()
            if (t.isNotEmpty()) out.append(t).append('\n')
            // P1-31: the extracted-text total is bounded too — once the
            // caller's cap is reached, accumulation stops.
            if (out.length >= cap) break
        }
        val r = out.toString().trim()
        return if (r.isEmpty()) null else r
    }

    private fun unescapeXml(s: String): String {
        var t = s
        t = Regex("&#(\\d+);").replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            if (code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        t = Regex("&#x([0-9a-fA-F]+);").replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull(16) ?: return@replace m.value
            if (code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        return t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }

    /** v1.2.8 item 27: gibberish detector; logic lives in the pure-JVM
     *  GarbledText object so the JVM test suite can exercise it. */
    fun looksGarbled(t: String): Boolean = GarbledText.looksGarbled(t)
}
