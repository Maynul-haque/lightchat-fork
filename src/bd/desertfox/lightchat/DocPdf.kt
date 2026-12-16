package bd.desertfox.lightchat

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * v1.3.9 item 44: PDF text parser — the app's only PDF text path now (the
 * old scan-the-bytes extractor was dropped at the user's call).
 *
 * What it does, modelled on a full reference parser but much smaller:
 *  - Rebuilds the object table by scanning the file for "N 0 obj" bodies
 *    (xref tables and xref streams are never needed), and expands objects
 *    that live inside /ObjStm compressed object streams.
 *  - Finds /Type/Catalog, walks the /Pages tree and extracts ONE text block
 *    per page in true page order — so RagKit's page selection maps pages
 *    exactly instead of approximating from stream order.
 *  - Interprets the content streams (BT/ET, Td/TD/Tm/T*, Tj/TJ, Tf) and
 *    decodes strings through the page's fonts: simple fonts via WinAnsi/
 *    Latin-1 plus /Differences glyph names, composite (Type0) fonts via
 *    Identity-H / UCS-2 encodings and /ToUnicode CMaps (bfchar/bfrange).
 *    This is what the old extractor could not do: modern PDFs whose strings
 *    are glyph codes produced no readable text at all.
 *
 * Limits (honest): encrypted PDFs are still refused; CJK predefined CMaps
 * beyond UCS-2 are not decoded; reading order follows the content stream
 * with baseline heuristics, not full layout analysis. Returns null when
 * nothing readable is found — the caller then says so.
 */
object DocPdf {

    /** B51 r7: random-access byte source for the parser. The array form
     *  wraps caller bytes; the mapped form memory-maps the attachment
     *  file, so a max-size 32 MB PDF is parsed off the page cache
     *  instead of pinning one whole-file heap ByteArray (plus the slices
     *  copied out of it). Slices still copy — stream data is inflated
     *  from its own array either way. Attachment files are app-owned
     *  and never mutated during a parse, so the mapping cannot be
     *  truncated under the parser. */
    internal interface PdfBytes {
        val size: Int
        operator fun get(i: Int): Byte
        fun slice(from: Int, to: Int): ByteArray
        fun string(off: Int, len: Int): String
    }

    private class ArrayPdfBytes(private val b: ByteArray) : PdfBytes {
        override val size: Int get() = b.size
        override fun get(i: Int): Byte = b[i]
        override fun slice(from: Int, to: Int): ByteArray = b.copyOfRange(from, to)
        override fun string(off: Int, len: Int): String =
            String(b, off, len, Charsets.ISO_8859_1)
    }

    private class MappedPdfBytes(private val buf: java.nio.MappedByteBuffer) : PdfBytes {
        override val size: Int get() = buf.capacity()
        override fun get(i: Int): Byte = buf.get(i)
        override fun slice(from: Int, to: Int): ByteArray {
            val out = ByteArray(to - from)
            val dup = buf.duplicate()
            dup.position(from)
            dup.get(out)
            return out
        }
        override fun string(off: Int, len: Int): String =
            String(slice(off, off + len), Charsets.ISO_8859_1)
    }
    private const val MAX_INFLATED = 16 * 1024 * 1024
    // P0-8: the per-DOCUMENT inflate budget — a PDF can hold dozens of
    // individually-legal streams that together decompress to gigabytes.
    private const val MAX_INFLATED_TOTAL = 64L * 1024 * 1024
    // P0-8: operand-stack cap for the content-stream interpreter.
    private const val OPS_CAP = 4096
    // P0-8: one (...) literal is never real content above this size.
    private const val MAX_LITERAL = 1 shl 20
    // P0-8: thread-local remaining inflate budget for the parse running on
    // this thread (pages() resets it; inflate() consumes it).
    internal val inflBudget = ThreadLocal.withInitial { java.util.concurrent.atomic.AtomicLong(MAX_INFLATED_TOTAL) }
    private const val MAX_PAGES = 3000
    private const val MAX_DEPTH = 32
    // P1-33: page-tree node budget (a malformed tree cannot walk forever).
    private const val MAX_TREE_NODES = 20_000
    private const val MAX_CMAP_RANGE = 65536
    // P2-25: the decoded CMap is bounded — a crafted map used to balloon
    // the HashMap without limit.
    private const val MAX_CMAP_ENTRIES = 100_000

    // ---- public entry ----

    /** Per-page text of [bytes], in page-tree order; null when the PDF is
     *  encrypted, has no catalog/page tree, or yields no text at all. */
    fun pages(bytes: ByteArray, cap: Int): List<String>? = pages(ArrayPdfBytes(bytes), cap)

    /** B51 r7: parse a PDF file through a read-only memory mapping —
     *  no whole-file heap array. Null on any open/map failure. */
    fun pagesFile(f: java.io.File, cap: Int): List<String>? {
        val len = try { f.length() } catch (e: Exception) { return null }
        if (len <= 0 || len > Int.MAX_VALUE) return null
        return try {
            java.io.FileInputStream(f).use { ins ->
                val buf = ins.channel.map(
                    java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, len)
                pages(MappedPdfBytes(buf), cap)
            }
        } catch (e: Exception) {
            TraceLog.log("pdf", "map failed: " + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    private fun pages(bytes: PdfBytes, cap: Int): List<String>? {
        return try {
            // P0-8: every parse starts with a fresh inflate budget.
            inflBudget.get().set(MAX_INFLATED_TOTAL)
            val tScan = System.currentTimeMillis()
            val objs = scanObjects(bytes)
            if (objs.isEmpty()) return null
            TraceLog.log("pdf", "scan " + objs.size + " objects in " + (System.currentTimeMillis() - tScan) + " ms")
            expandObjStm(objs, bytes)
            // P2-25: /Encrypt only counts where the spec puts it — the
            // trailer dict, or the catalog when the file has no trailer
            // (xref streams). The old whole-file scan refused an unencrypted
            // PDF whose content merely contained the word.
            if (isEncrypted(objs, bytes)) return null
            var catNum = -1
            for ((num, o) in objs) if (RE_CAT.containsMatchIn(o.dict)) { catNum = num; break }
            if (catNum < 0) return null
            val pagesNum = refNum(objs[catNum]!!.dict, "Pages") ?: return null
            val out = ArrayList<String>()
            val budget = intArrayOf(cap)
            val fontCache = HashMap<Int, Dec?>()
            val tWalk = System.currentTimeMillis()
            walk(objs, bytes, pagesNum, null, out, 0, budget, fontCache, HashSet())
            if (out.isEmpty()) return null
            var total = 0
            for (p in out) total += p.length
            if (total == 0) return null
            TraceLog.log("pdf", "parsed " + out.size + " pages, " + total + " chars in " + (System.currentTimeMillis() - tWalk) + " ms")
            out
        } catch (e: Exception) {
            TraceLog.log("pdf", "parse failed: " + (e.message ?: e.javaClass.simpleName))
            null
        } catch (e: OutOfMemoryError) {
            // P0-8: a decompression bomb that still slipped through the
            // budgets must fail the PARSE, never the app.
            TraceLog.log("pdf", "parse OOM — document refused (P0-8)")
            null
        }
    }

    // ---- object table ----

    /** Object entry: stream data kept as OFFSETS into the file bytes and
     *  loaded on demand. v1.3.9 kept every object's raw stream (plus a
     *  whole-file String) alive for the whole parse, which is what blew the
     *  phone's heap on big PDFs (item 47). sOff < 0 = no stream. */
    private class PObj(val num: Int, val dict: String, val sOff: Int, val sLen: Int,
                       val bodyStart: Int = -1, val dictLen: Int = 0)

    /** Digits [from, to) of [b] as an Int; 0 when empty or over 9 digits
     *  (same result as the old toIntOrNull() ?: 0). */
    private fun parseNum(b: PdfBytes, from: Int, to: Int): Int {
        if (to - from > 9) return 0
        var v = 0
        for (k in from until to) v = v * 10 + (b[k].toInt() and 0xFF) - 48
        return v
    }

    /** The object's stream bytes, sliced on demand; null when none. */
    private fun slice(bytes: PdfBytes, o: PObj): ByteArray? {
        if (o.sOff < 0) return null
        val end = Math.min(bytes.size, o.sOff + o.sLen)
        if (o.sOff >= end) return null
        return bytes.slice(o.sOff, end)
    }

    private val ENCRYPT_KW = "/Encrypt".toByteArray(Charsets.US_ASCII)
    private val TRAILER_KW = "trailer".toByteArray(Charsets.US_ASCII)
    private val STARTXREF_KW = "startxref".toByteArray(Charsets.US_ASCII)
    private val RE_CAT = Regex("/Type\\s*/Catalog([^a-zA-Z]|$)")
    private val RE_PAGE = Regex("/Type\\s*/Page([^a-zA-Z]|$)")
    private val RE_PAGES = Regex("/Type\\s*/Pages([^a-zA-Z]|$)")
    private val KW_ENDOBJ = "endobj".toByteArray(Charsets.US_ASCII)
    private val KW_STREAM = "stream".toByteArray(Charsets.US_ASCII)
    private val KW_ENDSTREAM = "endstream".toByteArray(Charsets.US_ASCII)
    private const val MAX_DICT = 65536
    private val RE_REF = Regex("(\\d+)\\s+\\d+\\s+R")

    /** PDF whitespace: space, tab, LF, CR, VT, FF (what \\s matched before). */
    private fun isWsByte(x: Int): Boolean =
        x == 32 || x == 9 || x == 10 || x == 13 || x == 11 || x == 12

    /** First index of [pat] in [b] within [from, to); -1 when absent. */
    private fun findAscii(b: PdfBytes, pat: ByteArray, from: Int, to: Int): Int {
        val last = to - pat.size
        if (last < from) return -1
        val first = pat[0]
        var i = from
        while (i <= last) {
            if (b[i] == first) {
                var j = 1
                while (j < pat.size && b[i + j] == pat[j]) j++
                if (j == pat.size) return i
            }
            i++
        }
        return -1
    }

    /** One "N G obj" header found by pass 1. */
    private class Head(val num: Int, val start: Int, val body: Int)

    /**
     * Item 47: the old scanObjects ran a regex over a whole-file String and
     * re-searched from every match; on the 12.6 MB / 62k-object Neonatology
     * PDF that was ~95 s of CPU (minutes on a phone) with a ~120 MB heap
     * peak, and the on-device process died inside it. This version makes two
     * LINEAR byte passes: pass 1 collects every "N G obj" header, pass 2
     * slices each dict and records the stream as offsets (no copies). The
     * same 12.6 MB scan is ~1,000x faster and allocation-light.
     */
    private fun scanObjects(b: PdfBytes): HashMap<Int, PObj> {
        val n = b.size
        val heads = ArrayList<Head>()
        var i = 0
        while (i < n - 3) {
            if (b[i] == 111.toByte() && b[i + 1] == 98.toByte() && b[i + 2] == 106.toByte()) {
                // "obj" - walk back over the generation digits, whitespace
                // and the object-number digits to validate "N G obj".
                var p = i - 1
                while (p >= 0 && isWsByte(b[p].toInt() and 0xFF)) p--
                val gEnd = p
                while (p >= 0 && (b[p].toInt() and 0xFF) in 48..57) p--
                val gStart = p + 1
                if (gEnd >= gStart) {
                    var q = gStart - 1
                    while (q >= 0 && isWsByte(b[q].toInt() and 0xFF)) q--
                    val nEnd = q
                    while (q >= 0 && (b[q].toInt() and 0xFF) in 48..57) q--
                    val nStart = q + 1
                    if (nEnd >= nStart) heads.add(Head(parseNum(b, nStart, nEnd + 1), nStart, i + 3))
                }
                i += 3
            } else i++
        }
        val objs = HashMap<Int, PObj>(heads.size * 2)
        for (k in heads.indices) {
            val h = heads[k]
            val bodyStart = h.body
            val limit = if (k + 1 < heads.size) heads[k + 1].start else n
            var endObj = findAscii(b, KW_ENDOBJ, bodyStart, limit)
            if (endObj < 0) endObj = limit
            // "stream" keyword inside the object's own region - skip "endstream".
            var kw = -1
            var p = bodyStart
            while (p < endObj) {
                val f = findAscii(b, KW_STREAM, p, endObj)
                if (f < 0) break
                if (f >= 3 && b[f - 3] == 101.toByte() && b[f - 2] == 110.toByte() && b[f - 1] == 100.toByte()) {
                    p = f + 6
                    continue
                }
                kw = f
                break
            }
            if (kw >= 0) {
                var dataStart = kw + 6
                if (dataStart + 1 < n && b[dataStart] == 13.toByte() && b[dataStart + 1] == 10.toByte()) dataStart += 2
                else if (dataStart < n && (b[dataStart] == 10.toByte() || b[dataStart] == 13.toByte())) dataStart += 1
                var dataEnd = findAscii(b, KW_ENDSTREAM, dataStart, limit)
                if (dataEnd < 0) dataEnd = endObj
                val dictLen = kw - bodyStart
                val dict = if (dictLen > 0) b.string(bodyStart, Math.min(dictLen, MAX_DICT)) else ""
                if (dataEnd > dataStart) objs[h.num] = PObj(h.num, dict, dataStart, dataEnd - dataStart, bodyStart, dictLen)
                else objs[h.num] = PObj(h.num, dict, -1, 0, bodyStart, dictLen)
            } else {
                val dictLen = endObj - bodyStart
                val dict = if (dictLen > 0) b.string(bodyStart, Math.min(dictLen, MAX_DICT)) else ""
                objs[h.num] = PObj(h.num, dict, -1, 0, bodyStart, dictLen)
            }
        }
        return objs
    }

    /** P2-25: encryption is read from the trailer dict (or the catalog
     *  when the file has no trailer dict), never from any occurrence of
     *  the word in the file. */
    private fun isEncrypted(objs: HashMap<Int, PObj>, bytes: PdfBytes): Boolean {
        // The last "trailer" keyword in the file is the real trailer dict
        // (nothing legal follows it but the xref table, startxref and %%EOF),
        // so scanning back to it and then to EOF catches both shapes: the
        // trailer dict before startxref, and a trailer written straight at
        // EOF with no startxref at all. The catalog fallback covers xref
        // streams, which have no trailer dict. The old whole-file scan
        // refused an unencrypted PDF whose content merely contained the
        // word "/Encrypt"; this never looks before the trailer.
        val tail = Math.max(0, bytes.size - 4096)
        var i = bytes.size - TRAILER_KW.size
        while (i >= tail) {
            if (matches(bytes, i, TRAILER_KW))
                return findAscii(bytes, ENCRYPT_KW, i, bytes.size) >= 0
            i--
        }
        for (o in objs.values) if (RE_CAT.containsMatchIn(o.dict))
            return o.dict.contains("/Encrypt")
        return false
    }

    private fun matches(b: PdfBytes, at: Int, kw: ByteArray): Boolean {
        if (at < 0 || at + kw.size > b.size) return false
        for (k in kw.indices) if (b[at + k] != kw[k]) return false
        return true
    }

    /** P2-25: the uncapped dict text of an object whose stored dict hit the
     *  64 KB scan cap — a huge /Kids array used to be silently cut off
     *  (capped at 1 MB here, far beyond any real Kids array). */
    private fun fullDict(bytes: PdfBytes, o: PObj): String {
        if (o.bodyStart < 0 || o.dictLen <= 0) return o.dict
        val len = Math.min(o.dictLen, 1 shl 20)
        if (o.bodyStart + len > bytes.size) return o.dict
        return bytes.string(o.bodyStart, len)
    }

    /** Objects can live compressed inside an /ObjStm; the header gives
     *  (objnum, offset) pairs and /First says where the bodies begin. */
    private fun expandObjStm(objs: HashMap<Int, PObj>, bytes: PdfBytes) {
        val stm = objs.values.filter { it.sOff >= 0 && it.dict.contains("/ObjStm") }
        for (o in stm) {
            val raw = slice(bytes, o) ?: continue
            val content = inflate(raw) ?: continue
            val cs = String(content, Charsets.ISO_8859_1)
            val n = Regex("/N\\s+(\\d+)").find(o.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val first = Regex("/First\\s+(\\d+)").find(o.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (n <= 0 || first <= 0 || first > cs.length) continue
            // P1-32: /N is untrusted — a crafted "/N 500000000" allocated a
            // billion-slot list whose OutOfMemoryError escaped
            // catch(Exception) and crashed the app. The header needs at
            // least 4 bytes per (objnum, offset) pair, so a /N above the
            // hard cap or above cs.length/4 is a broken stream: skip it,
            // never allocate for it. (n <= 200_000 keeps n*4 overflow-free.)
            if (n > 200_000) continue
            if (first < n * 4) continue
            val header = cs.substring(0, first).trim().split(Regex("\\s+"))
            val ints = ArrayList<Int>(n * 2)
            for (h in header) h.toIntOrNull()?.let { ints.add(it) }
            if (ints.size < n * 2) continue
            for (k in 0 until n) {
                val objNum = ints[2 * k]
                val start = first + ints[2 * k + 1]
                val end = if (k + 1 < n) first + ints[2 * k + 3] else cs.length
                if (start < 0 || start >= end || end > cs.length) continue
                objs[objNum] = PObj(objNum, cs.substring(start, end), -1, 0)
            }
        }
    }

    // ---- page tree ----

    private fun walk(objs: HashMap<Int, PObj>, bytes: PdfBytes, num: Int, inheritedRes: String?,
                     out: ArrayList<String>, depth: Int, budget: IntArray,
                     fontCache: HashMap<Int, Dec?>, visited: HashSet<Int>) {
        // Phase B (f): >= — the old > let one page past the cap (3001).
        if (depth > MAX_DEPTH || out.size >= MAX_PAGES) return
        // P1-33: a DAG-shaped /Kids graph revisits shared nodes — with a
        // branching chain that walks exponentially (depth 32 → 2^32). The
        // visited set stops re-entry; a well-formed tree never revisits a
        // node, so normal page order and counts are unchanged. The node
        // budget is the belt over the braces.
        if (!visited.add(num)) return
        if (visited.size > MAX_TREE_NODES) return
        val o = objs[num] ?: return
        val d = o.dict
        // P2-25: /Type is optional in the page tree — a node carrying
        // /Kids+/Count is a Pages node even without it, one carrying
        // /Contents is a Page. The structural fallback only fires when the
        // /Type match does not, so well-formed PDFs are untouched.
        val typedPages = RE_PAGES.containsMatchIn(d)
        val typedPage = !typedPages && RE_PAGE.containsMatchIn(d)
        val untypedPages = !typedPages && !typedPage && d.contains("/Kids") && d.contains("/Count")
        val untypedPage = !typedPages && !typedPage && !untypedPages && d.contains("/Contents")
        when {
            typedPages || untypedPages -> {
                val dFull = if (o.dictLen > MAX_DICT) fullDict(bytes, o) else d
                val res = resText(objs, dFull, inheritedRes)
                for (k in refList(dFull, "Kids")) walk(objs, bytes, k, res, out, depth + 1, budget, fontCache, visited)
            }
            typedPage || untypedPage -> {
                val res = resText(objs, d, inheritedRes)
                out.add(pageText(objs, bytes, d, res, budget, fontCache))
                if (out.size % 128 == 0) TraceLog.log("pdf", "page " + out.size)
            }
        }
    }

    /** The /Resources of a dict: an indirect ref, an inline dict, or the
     *  inherited one from the parent Pages node. */
    private fun resText(objs: HashMap<Int, PObj>, d: String, inherited: String?): String? {
        refNum(d, "Resources")?.let { return objs[it]?.dict }
        inlineDict(d, "Resources")?.let { return it }
        return inherited
    }

    private fun pageText(objs: HashMap<Int, PObj>, bytes: PdfBytes, d: String, res: String?,
                         budget: IntArray, fontCache: HashMap<Int, Dec?>): String {
        val sb = StringBuilder()
        val fonts = HashMap<String, Dec>()
        if (res != null) {
            val fontText = inlineDict(res, "Font")
                ?: refNum(res, "Font")?.let { objs[it]?.dict }
            if (fontText != null) {
                for (m in Regex("/(\\S+)\\s+(\\d+)\\s+\\d+\\s+R").findAll(fontText)) {
                    val dec = fontDec(objs, bytes, m.groupValues[2].toInt(), fontCache)
                    if (dec != null) fonts[m.groupValues[1]] = dec
                }
            }
        }
        for (ref in refList(d, "Contents")) {
            if (budget[0] <= 0) break
            val c = objs[ref] ?: continue
            val raw = slice(bytes, c) ?: continue
            // P2-25: an uncompressed content stream is content whether or
            // not it opens with BT — the old check dropped valid streams.
            // Real image filters still stay out (they are not text).
            val content: ByteArray? = when {
                c.dict.contains("/FlateDecode") -> inflate(raw)
                c.dict.contains("/DCTDecode") || c.dict.contains("/JPXDecode") ||
                    c.dict.contains("/JBIG2Decode") || c.dict.contains("/CCITTFaxDecode") -> null
                else -> raw
            }
            if (content != null) {
                val before = sb.length
                sb.append(interpret(String(content, Charsets.ISO_8859_1), fonts, budget, objs, bytes, res))
                budget[0] -= (sb.length - before)
                if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
            }
        }
        return sb.toString()
    }

    // ---- small dict helpers ----

    /** P1-57: fonts for a Form XObject's own /Resources (a subset-font
     *  name like /ABCDEF+Garamond has a hyphen/plus, so the name class is
     *  \S+, not \w). */
    private fun loadFonts(objs: HashMap<Int, PObj>, bytes: PdfBytes, res: String?):
            HashMap<String, Dec> {
        val fonts = HashMap<String, Dec>()
        if (res == null) return fonts
        val fontText = inlineDict(res, "Font") ?: refNum(res, "Font")?.let { objs[it]?.dict }
            ?: return fonts
        val cache = HashMap<Int, Dec?>()
        for (m in Regex("/(\\S+)\\s+(\\d+)\\s+\\d+\\s+R").findAll(fontText)) {
            val dec = fontDec(objs, bytes, m.groupValues[2].toInt(), cache)
            if (dec != null) fonts[m.groupValues[1]] = dec
        }
        return fonts
    }

    private fun refNum(dict: String, key: String): Int? {
        return Regex("/" + key + "\\s+(\\d+)\\s+\\d+\\s+R").find(dict)
            ?.groupValues?.get(1)?.toIntOrNull()
    }

    /** Refs after /key — a single "R" or an array of them. */
    private fun refList(dict: String, key: String): List<Int> {
        val m = Regex("/" + key + "\\b").find(dict) ?: return emptyList()
        var i = m.range.last + 1
        while (i < dict.length && dict[i].isWhitespace()) i++
        if (i < dict.length && dict[i] == '[') {
            var j = dict.indexOf(']', i)
            if (j < 0) j = dict.length
            return RE_REF.findAll(dict.substring(i, j)).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        }
        return listOfNotNull(RE_REF.find(dict.substring(i, minOf(dict.length, i + 24)))
            ?.groupValues?.get(1)?.toIntOrNull())
    }

    /** The inline "<< ... >>" dict following /key, or null. */
    private fun inlineDict(dict: String, key: String): String? {
        val m = Regex("/" + key + "\\b").find(dict) ?: return null
        var i = m.range.last + 1
        while (i < dict.length && dict[i].isWhitespace()) i++
        if (i + 1 >= dict.length || dict[i] != '<' || dict[i + 1] != '<') return null
        val end = matchDict(dict, i)
        return if (end < 0) null else dict.substring(i, end)
    }

    /** Index just past the ">>" matching the "<<" at [start]. */
    private fun matchDict(s: String, start: Int): Int {
        var i = start
        var depth = 0
        while (i < s.length) {
            when (s[i]) {
                '<' -> if (i + 1 < s.length && s[i + 1] == '<') { depth++; i += 2 }
                     else { val e = s.indexOf('>', i + 1); i = if (e < 0) s.length else e + 1 }
                '>' -> if (i + 1 < s.length && s[i + 1] == '>') {
                        depth--; i += 2
                        if (depth == 0) return i
                     } else i++
                else -> i++
            }
        }
        return -1
    }

    // ---- fonts ----

    private abstract class Dec { abstract fun decode(b: ByteArray): String }

    /** Composite (Type0) font: two-byte codes. */
    private class Dec0(val map: Map<Int, String>?, val ucs2: Boolean) : Dec() {
        override fun decode(b: ByteArray): String {
            if (b.size < 2) return ""
            var data = b
            if (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) data = b.copyOfRange(2, b.size)
            if (ucs2) {
                return if (data.size % 2 == 0) String(data, Charsets.UTF_16BE) else ""
            }
            // P2-D#24: an Identity font with no ToUnicode map returned "" for
            // EVERY string — the whole document went blank. Identity codes
            // are bytes: single-byte codes decode by identity, 0x00xx by
            // Latin-1.
            val map = map
            val sb = StringBuilder()
            if (map == null) {
                for (x in data.indices step 2) {
                    val hi = data[x].toInt() and 0xFF
                    val lo = data[x + 1].toInt() and 0xFF
                    val cid = (hi shl 8) or lo
                    if (cid in 32..126 || (hi == 0 && cid in 160..255)) sb.append(cid.toChar())
                }
                return sb.toString()
            }
            var i = 0
            while (i + 1 < data.size) {
                val cid = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                // P2: a partial ToUnicode map (subset font) used to DROP every
                // code it didn't cover — words lost characters mid-document.
                // Codes the map lacks fall back to their ASCII identity.
                val mapped = map?.get(cid)
                when {
                    mapped != null -> sb.append(mapped)
                    map != null && cid in 32..126 -> sb.append(cid.toChar())
                    // P2-D#24: a partial map still dropped unmapped non-ASCII.
                    // A 2-byte code in 160..255 has a zero high byte — it IS a
                    // Latin-1 char (0x00E9 = é); decode it by identity, the
                    // same way the no-map path above does.
                    map != null && cid in 160..255 -> sb.append(cid.toChar())
                    else -> {}
                }
                i += 2
            }
            return sb.toString()
        }
    }

    /** Simple font: one byte per glyph. */
    private class Dec1(val diffs: Array<String?>, val toUni: Map<Int, String>?) : Dec() {
        override fun decode(b: ByteArray): String {
            val sb = StringBuilder()
            for (x in b) {
                val c = x.toInt() and 0xFF
                if (toUni != null) {
                    // P2-D#24: a code the map lacks fell to "" and was dropped
                    // — fall through to the glyph/identity handling below.
                    toUni[c]?.let { sb.append(it); }
                    if (toUni[c] != null) continue
                }
                val g = diffs.getOrNull(c) ?: null
                if (g != null) { GLYPHS[g]?.let { sb.append(it) }; continue }
                when {
                    c in 32..126 -> sb.append(c.toChar())
                    c in 160..255 -> sb.append(c.toChar())
                    c in 9..13 -> sb.append(' ')
                    else -> CP1252[c]?.let { sb.append(it) }
                }
            }
            return sb.toString()
        }
    }

    /** Font decoders are cached per font object for the whole document. */
    private fun fontDec(objs: HashMap<Int, PObj>, bytes: PdfBytes, num: Int,
                        cache: HashMap<Int, Dec?>): Dec? {
        if (cache.containsKey(num)) return cache[num]
        val dec: Dec? = try { buildDec(objs, bytes, num) } catch (e: Exception) { null }
        cache[num] = dec
        return dec
    }

    private fun buildDec(objs: HashMap<Int, PObj>, bytes: PdfBytes, num: Int): Dec? {
        val o = objs[num] ?: return null
        val d = o.dict
        val toUni = refNum(d, "ToUnicode")?.let { cmapStream(objs, bytes, it) }
        if (d.contains("/Type0")) {
            val encName = Regex("/Encoding\\s*/([A-Za-z0-9+\\-]+)").find(d)?.groupValues?.get(1)
            val encRef = refNum(d, "Encoding")
            return when {
                encName != null && encName.startsWith("Identity") -> Dec0(toUni, false)
                encName != null && encName.contains("UCS2") -> Dec0(null, true)
                encRef != null -> Dec0(merge(cmapStream(objs, bytes, encRef), toUni), false)
                else -> Dec0(toUni, false)
            }
        }
        // Simple font: base encoding Latin-1 with the WinAnsi specials, plus
        // /Differences glyph-name overrides and an optional 1-byte ToUnicode.
        val diffs = parseDifferences(d)
        return Dec1(diffs, toUni)
    }

    private fun merge(a: Map<Int, String>?, b: Map<Int, String>?): Map<Int, String>? {
        if (a == null) return b
        if (b == null) return a
        val m = HashMap<Int, String>(a)
        m.putAll(b)
        return m
    }

    /** Parse a ToUnicode-style CMap stream into a code → text map. */
    private fun cmapStream(objs: HashMap<Int, PObj>, bytes: PdfBytes, num: Int): Map<Int, String>? {
        val o = objs[num] ?: return null
        val raw = slice(bytes, o) ?: return null
        val content = if (o.dict.contains("/FlateDecode")) inflate(raw) ?: return null else raw
        return parseCmap(String(content, Charsets.ISO_8859_1))
    }

    fun parseCmap(text: String): Map<Int, String> {
        val map = HashMap<Int, String>()
        var i = text.indexOf("beginbfchar")
        while (i >= 0) {
            val end = text.indexOf("endbfchar", i)
            val seg = text.substring(i, if (end < 0) text.length else end)
            for (m in Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>").findAll(seg)) {
                if (map.size >= MAX_CMAP_ENTRIES) return map
                val src = hexInt(m.groupValues[1])
                val dst = utf16be(m.groupValues[2])
                if (src != null && dst.isNotEmpty()) map[src] = dst
            }
            i = if (end < 0) -1 else text.indexOf("beginbfchar", end)
        }
        i = text.indexOf("beginbfrange")
        while (i >= 0) {
            val end = text.indexOf("endbfrange", i)
            val seg = text.substring(i, if (end < 0) text.length else end)
            // <lo> <hi> <dstStart>
            for (m in Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>").findAll(seg)) {
                if (map.size >= MAX_CMAP_ENTRIES) return map
                val lo = hexInt(m.groupValues[1]) ?: continue
                val hi = hexInt(m.groupValues[2]) ?: continue
                val dstHex = m.groupValues[3]
                if (hi - lo >= MAX_CMAP_RANGE) continue
                val dstBytes = hexBytes(dstHex) ?: continue
                for (c in lo..hi) {
                    map[c] = utf16beBytes(offsetLast(dstBytes, c - lo))
                }
            }
            // <lo> <hi> [<d1> <d2> ...]
            for (m in Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*\\[([^\\]]*)\\]").findAll(seg)) {
                if (map.size >= MAX_CMAP_ENTRIES) return map
                val lo = hexInt(m.groupValues[1]) ?: continue
                val hi = hexInt(m.groupValues[2]) ?: continue
                if (hi - lo >= MAX_CMAP_RANGE) continue
                val list = Regex("<([0-9A-Fa-f]+)>").findAll(m.groupValues[3]).toList()
                for (k in list.indices) {
                    val dst = utf16be(list[k].groupValues[1])
                    if (dst.isNotEmpty()) map[lo + k] = dst
                }
            }
            i = if (end < 0) -1 else text.indexOf("beginbfrange", end)
        }
        return map
    }

    private fun parseDifferences(d: String): Array<String?> {
        val diffs = arrayOfNulls<String>(256)
        val m = Regex("/Differences\\b").find(d) ?: return diffs
        var i = m.range.last + 1
        while (i < d.length && d[i].isWhitespace()) i++
        if (i >= d.length || d[i] != '[') return diffs
        var j = d.indexOf(']', i)
        if (j < 0) j = d.length
        val seg = d.substring(i + 1, j)
        var code = -1
        for (tok in Regex("(-?\\d+)|/(\\w+)").findAll(seg)) {
            val num = tok.groupValues[1]
            if (num.isNotEmpty()) code = num.toIntOrNull() ?: code
            else {
                val name = tok.groupValues[2]
                if (code in 0..255) diffs[code] = name
                code++
            }
        }
        return diffs
    }

    // ---- content stream interpreter ----

    private class PName(val v: String)

    private fun interpret(s: String, fonts: Map<String, Dec>, budget: IntArray,
                          objs: HashMap<Int, PObj>? = null, bytes: PdfBytes? = null,
                          res: String? = null, depth: Int = 0): String {
        val out = StringBuilder()
        val ops = ArrayList<Any?>()
        val tm = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
        var size = 10f
        var tl = 12f
        var font: Dec? = null
        var lastF = Float.NaN
        var lastE = Float.NaN
        // P0-8: the operand stack is bounded — a crafted content stream
        // pushing a million operands used to grow an unbounded ArrayList
        // until the heap died. Past the cap extra pushes are ignored; real
        // operators never stack anywhere near this deep.
        fun push(x: Any?) { if (ops.size < OPS_CAP) ops.add(x) }

        fun newline() {
            if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
            lastF = tm[5]
            lastE = tm[4]
        }

        fun show(b: ByteArray?) {
            if (b == null || b.isEmpty() || out.length >= budget[0]) return
            val text = (font ?: FALLBACK).decode(b)
            if (text.isEmpty()) return
            val e = tm[4]; val f = tm[5]
            var t = text
            if (out.isNotEmpty() && out[out.length - 1] == '\n') {
                t = t.trimStart(' ')
                if (t.isEmpty()) return
            } else if (out.isNotEmpty()) {
                when {
                    lastF.isNaN() -> {}
                    Math.abs(f - lastF) > 1.5f -> out.append('\n')
                    e - lastE > size * 0.25f -> if (out[out.length - 1] != ' ') out.append(' ')
                    else -> {}
                }
            }
            if (out.length + t.length > budget[0]) {
                val keep = Math.max(0, budget[0] - out.length)
                if (keep > 0) out.append(t, 0, keep)
                return
            }
            out.append(t)
            lastF = f
            lastE = e + t.length * size * 0.5f
        }

        var i = 0
        val n = s.length
        while (i < n) {
            if (out.length >= budget[0]) break
            val c = s[i]
            when {
                c == '%' -> { while (i < n && s[i] != '\n' && s[i] != '\r') i++ }
                c == '(' -> { val r = literalBytes(s, i); push(r.first); i = r.second }
                c == '<' && i + 1 < n && s[i + 1] == '<' -> { push("<"); i += 2 }
                c == '<' -> { val r = hexBytesAt(s, i); push(r.first); i = r.second }
                c == '>' && i + 1 < n && s[i + 1] == '>' -> { popToMarker(ops, "<"); i += 2 }
                c == '[' -> { push("["); i++ }
                c == ']' -> { push(collectArray(ops)); i++ }
                c == '/' -> {
                    var j = i + 1
                    while (j < n && !isDelim(s[j])) j++
                    push(PName(s.substring(i + 1, j)))
                    i = j
                }
                c == '-' || c == '+' || c == '.' || c in '0'..'9' -> {
                    var j = i
                    while (j < n && (s[j] in '0'..'9' || s[j] == '.' || s[j] == '-' || s[j] == '+')) j++
                    s.substring(i, j).toFloatOrNull()?.let { push(it) }
                    i = j
                }
                c == '\'' || c == '"' -> {
                    // P2-25: ' and " are real text operators — the lexer used
                    // to drop the character entirely, so the string after it
                    // was never shown. Both show their top operand and move
                    // to the next line (" also carries spacing operands).
                    i++
                    val b2 = strAt(ops, 0)
                    tm[5] -= tl
                    newline()
                    show(b2)
                    ops.clear()
                }
                c.isLetter() -> {
                    var j = i
                    while (j < n && !isDelim(s[j])) j++
                    val op = s.substring(i, j)
                    i = j
                    when (op) {
                        "BT" -> lastF = Float.NaN
                        "ET" -> newline()
                        "Tf" -> {
                            val sz = numAt(ops, 0); val nm = nameAt(ops, 1)
                            if (sz != null) size = sz
                            if (nm != null) font = fonts[nm]
                        }
                        "Do" -> {
                            // P1-57: Form XObjects carry real text (table
                            // widgets, figure labels, watermarks); the old
                            // code ignored Do entirely. Depth-capped so a
                            // self-referencing form cannot loop.
                            val nm = nameAt(ops, 0)
                            if (nm != null && objs != null && bytes != null &&
                                res != null && depth < 4 && budget[0] > 0) {
                                val xoDict = inlineDict(res, "XObject")
                                    ?: refNum(res, "XObject")?.let { objs[it]?.dict }
                                val ref = xoDict?.let {
                                    Regex("/" + Regex.escape(nm) + "\\s+(\\d+)\\s+\\d+\\s+R")
                                        .find(it)?.groupValues?.get(1)?.toIntOrNull()
                                }
                                val o = ref?.let { objs[it] }
                                if (o != null && o.dict.contains("/Form")) {
                                    val raw2 = slice(bytes, o)
                                    if (raw2 != null) {
                                        val content2: ByteArray? = when {
                                            o.dict.contains("/FlateDecode") -> inflate(raw2)
                                            o.dict.contains("/DCTDecode") ||
                                                o.dict.contains("/JPXDecode") ||
                                                o.dict.contains("/JBIG2Decode") ||
                                                o.dict.contains("/CCITTFaxDecode") -> null
                                            else -> raw2
                                        }
                                        if (content2 != null) {
                                            val own = refNum(o.dict, "Resources")?.let { objs[it]?.dict }
                                                ?: inlineDict(o.dict, "Resources") ?: res
                                            val ffonts: Map<String, Dec> =
                                                if (own == res) fonts
                                                else loadFonts(objs, bytes, own)
                                            val before = out.length
                                            out.append(interpret(
                                                String(content2, Charsets.ISO_8859_1),
                                                ffonts, budget, objs, bytes, own, depth + 1))
                                            budget[0] -= (out.length - before)
                                        }
                                    }
                                }
                            }
                        }
                        "Tm" -> {
                            val f = numAt(ops, 0); val e = numAt(ops, 1); val dd = numAt(ops, 2)
                            val cc = numAt(ops, 3); val b = numAt(ops, 4); val a = numAt(ops, 5)
                            if (a != null && b != null && cc != null && dd != null &&
                                e != null && f != null) {
                                tm[0] = a; tm[1] = b; tm[2] = cc; tm[3] = dd; tm[4] = e; tm[5] = f
                            }
                        }
                        "Td" -> {
                            val ty = numAt(ops, 0); val tx = numAt(ops, 1)
                            if (tx != null && ty != null) {
                                tm[4] += tm[0] * tx + tm[2] * ty
                                tm[5] += tm[1] * tx + tm[3] * ty
                            }
                        }
                        "TD" -> {
                            val ty = numAt(ops, 0); val tx = numAt(ops, 1)
                            if (tx != null && ty != null) {
                                tl = -ty
                                tm[4] += tm[0] * tx + tm[2] * ty
                                tm[5] += tm[1] * tx + tm[3] * ty
                            }
                        }
                        "TL" -> { numAt(ops, 0)?.let { tl = it } }
                        "T*" -> { tm[5] -= tl; newline() }
                        "Tj" -> show(strAt(ops, 0))
                        "TJ" -> {
                            val arr = arrAt(ops, 0)
                            if (arr != null) {
                                for (el in arr) {
                                    if (out.length >= budget[0]) break
                                    when (el) {
                                        is ByteArray -> show(el)
                                        // P2: a NEGATIVE TJ displacement moves
                                        // glyphs apart (usually a word gap);
                                        // a positive one kerns tighter — the
                                        // old abs() check split words on it.
                                        is Float -> if (el <= -150f &&
                                            out.isNotEmpty() && out[out.length - 1] != ' ' &&
                                            out[out.length - 1] != '\n') out.append(' ')
                                    }
                                }
                            }
                        }
                        "BI" -> { // inline image: skip its binary blob to the EI operator
                            val e = Regex("(^|[^A-Za-z])EI([^A-Za-z]|$)").find(s, i)?.range?.first ?: n
                            i = e
                            ops.clear()
                        }
                        else -> {}
                    }
                    // P1-34: every PDF operator consumes its operands — the
                    // stack is cleared after each operator (each handler
                    // above reads its operands before this clear runs). The
                    // old code cleared only on unknown operators, so a
                    // text-heavy page retained every string/float operand
                    // for the whole page.
                    ops.clear()
                }
                else -> i++
            }
        }
        return out.toString()
    }

    // ---- operand-stack helpers ----

    private fun numAt(ops: List<Any?>, fromTop: Int): Float? {
        val idx = ops.size - 1 - fromTop
        if (idx < 0) return null
        return ops[idx] as? Float
    }

    private fun nameAt(ops: List<Any?>, fromTop: Int): String? {
        val idx = ops.size - 1 - fromTop
        if (idx < 0) return null
        return (ops[idx] as? PName)?.v
    }

    private fun strAt(ops: List<Any?>, fromTop: Int): ByteArray? {
        val idx = ops.size - 1 - fromTop
        if (idx < 0) return null
        return ops[idx] as? ByteArray
    }

    private fun arrAt(ops: List<Any?>, fromTop: Int): List<Any?>? {
        val idx = ops.size - 1 - fromTop
        if (idx < 0) return null
        return ops[idx] as? List<Any?>
    }

    private fun popToMarker(ops: ArrayList<Any?>, marker: String) {
        while (ops.isNotEmpty()) {
            if (ops.removeAt(ops.size - 1) == marker) return
        }
    }

    private fun collectArray(ops: ArrayList<Any?>): List<Any?> {
        val out = ArrayList<Any?>()
        while (ops.isNotEmpty()) {
            val v = ops.removeAt(ops.size - 1)
            if (v == "[") return out.reversed()
            out.add(v)
        }
        return out.reversed()
    }

    private fun isDelim(c: Char): Boolean =
        c.isWhitespace() || c == '(' || c == ')' || c == '<' || c == '>' ||
            c == '[' || c == ']' || c == '/' || c == '%'

    /** (...) literal string → raw bytes (font decoding happens later). */
    internal fun literalBytes(s: String, start: Int): Pair<ByteArray, Int> {
        // P0-8: bounded builder — the old ArrayList<Int> boxed one Integer
        // per byte (~5x the real size) and kept growing for whatever the
        // content stream held; a crafted multi-MB literal blew the heap.
        // Real content stays far under the cap; past it bytes are dropped
        // while the scan still advances correctly.
        val bytes = java.io.ByteArrayOutputStream()
        fun put(v: Int) { if (bytes.size() < MAX_LITERAL) bytes.write(v and 0xFF) }
        var i = start + 1
        var depth = 1
        while (i < s.length && depth > 0) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val nx = s[i + 1]
                    when (nx) {
                        'n' -> { put('\n'.code); i += 2 }
                        'r' -> { put('\r'.code); i += 2 }
                        't' -> { put('\t'.code); i += 2 }
                        'b' -> { put(8); i += 2 }
                        'f' -> { put(12); i += 2 }
                        '(' -> { put('('.code); i += 2 }
                        ')' -> { put(')'.code); i += 2 }
                        '\\' -> { put('\\'.code); i += 2 }
                        '\n' -> i += 2
                        '\r' -> i += if (i + 2 < s.length && s[i + 2] == '\n') 3 else 2
                        in '0'..'7' -> {
                            var v = 0; var j = i + 1; var k = 0
                            while (j < s.length && k < 3 && s[j] in '0'..'7') { v = v * 8 + (s[j] - '0'); j++; k++ }
                            put(v and 0xFF); i = j
                        }
                        else -> { put(nx.code and 0xFF); i += 2 }
                    }
                }
                c == '(' -> { depth++; put(c.code); i++ }
                c == ')' -> { depth--; if (depth > 0) put(c.code); i++ }
                else -> { put(c.code and 0xFF); i++ }
            }
        }
        return Pair(bytes.toByteArray(), i)
    }

    /** <hex> string → raw bytes. */
    private fun hexBytesAt(s: String, start: Int): Pair<ByteArray, Int> {
        var i = start + 1
        val digits = StringBuilder()
        while (i < s.length && s[i] != '>') {
            if (!s[i].isWhitespace()) digits.append(s[i])
            i++
        }
        if (i >= s.length) return Pair(ByteArray(0), i)
        var hex = digits.toString()
        if (hex.length % 2 == 1) hex += "0"
        return Pair(hexBytes(hex) ?: ByteArray(0), i + 1)
    }

    private fun hexBytes(hex: String): ByteArray? {
        if (hex.isEmpty()) return ByteArray(0)
        val out = ByteArray(hex.length / 2)
        for (k in out.indices) {
            val v = hex.substring(k * 2, k * 2 + 2).toIntOrNull(16) ?: return null
            out[k] = v.toByte()
        }
        return out
    }

    private fun hexInt(hex: String): Int? = hex.toIntOrNull(16)

    /** Hex string → text as UTF-16BE (ToUnicode destination values). */
    private fun utf16be(hex: String): String {
        val b = hexBytes(hex) ?: return ""
        return utf16beBytes(b)
    }

    private fun utf16beBytes(b: ByteArray): String {
        if (b.size < 2) return ""
        return String(b, Charsets.UTF_16BE)
    }

    /** Add [delta] to the last two bytes (a UTF-16 code unit) of [b]. */
    private fun offsetLast(b: ByteArray, delta: Int): ByteArray {
        val out = b.copyOf()
        if (out.size < 2) return out
        var v = ((out[out.size - 2].toInt() and 0xFF) shl 8) or (out[out.size - 1].toInt() and 0xFF)
        v = (v + delta) and 0xFFFF
        out[out.size - 2] = ((v shr 8) and 0xFF).toByte()
        out[out.size - 1] = (v and 0xFF).toByte()
        return out
    }

    // ---- inflate + byte helpers ----

    internal fun inflate(raw: ByteArray): ByteArray? {
        return inflateWith(raw, false) ?: inflateWith(raw, true)
    }

    private fun inflateWith(raw: ByteArray, nowrap: Boolean): ByteArray? {
        // P0-8: every inflated byte comes out of the per-document budget;
        // once it is gone the stream is dropped (partially) instead of
        // letting a decompression bomb fill the heap.
        val budget = inflBudget.get()
        return try {
            val inf = Inflater(nowrap)
            inf.setInput(raw)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var dropped = false
            while (!inf.finished()) {
                if (budget.get() <= 0) { dropped = true; break }
                val n = inf.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_INFLATED) break
                budget.addAndGet(-n.toLong())
                // exhausted mid-stream -> the whole stream is dropped, not
                // truncated: a truncated partial could still parse as text.
                if (budget.get() <= 0 && !inf.finished()) { dropped = true; break }
            }
            inf.end()
            if (dropped) {
                TraceLog.log("pdf", "inflate budget exhausted — stream dropped (P0-8)")
                null
            } else {
                val res = out.toByteArray()
                if (res.isEmpty()) null else res
            }
        } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** /Differences glyph names seen in real PDFs, to Unicode. */
    private val GLYPHS: Map<String, Char> = mapOf(
        "agrave" to 'à', "aacute" to 'á', "acircumflex" to 'â', "atilde" to 'ã',
        "adieresis" to 'ä', "aring" to 'å', "ae" to 'æ', "ccedilla" to 'ç',
        "egrave" to 'è', "eacute" to 'é', "ecircumflex" to 'ê', "edieresis" to 'ë',
        "igrave" to 'ì', "iacute" to 'í', "icircumflex" to 'î', "idieresis" to 'ï',
        "ntilde" to 'ñ', "ograve" to 'ò', "oacute" to 'ó', "ocircumflex" to 'ô',
        "otilde" to 'õ', "odieresis" to 'ö', "oslash" to 'ø', "ugrave" to 'ù',
        "uacute" to 'ú', "ucircumflex" to 'û', "udieresis" to 'ü', "yacute" to 'ý',
        "ydieresis" to 'ÿ', "germandbls" to 'ß', "fi" to '\ufb01', "fl" to '\ufb02',
        "hyphen" to '-', "endash" to '–', "emdash" to '—',
        "quotesingle" to '\'', "quotedbl" to '"', "quoteleft" to '\u2018',
        "quoteright" to '\u2019', "quotedblleft" to '"', "quotedblright" to '"',
        "bullet" to '•', "ellipsis" to '…', "perthousand" to '‰',
        "registered" to '®', "copyright" to '©', "trademark" to '™',
        "degree" to '°', "plusminus" to '±', "multiply" to '×', "divide" to '÷',
        "mu" to 'μ', "Lslash" to 'Ł', "lslash" to 'ł', "OE" to 'Œ', "oe" to 'œ',
        "Scaron" to 'Š', "scaron" to 'š', "Zcaron" to 'Ž', "zcaron" to 'ž',
        "space" to ' ', "minus" to '-', "fraction" to '/'
    )

    /** The WinAnsi (cp1252) specials that Latin-1 does not cover. */
    private val CP1252: Map<Int, Char> = mapOf(
        0x80 to '€', 0x82 to '‚', 0x83 to 'ƒ', 0x84 to '„', 0x85 to '…',
        0x86 to '†', 0x87 to '‡', 0x88 to 'ˆ', 0x89 to '‰', 0x8A to 'Š',
        0x8B to '‹', 0x8C to 'Œ', 0x8E to 'Ž', 0x91 to '\u2018', 0x92 to '\u2019',
        0x93 to '"', 0x94 to '"', 0x95 to '•', 0x96 to '–', 0x97 to '—',
        0x98 to '˜', 0x99 to '™', 0x9A to 'š', 0x9B to '›', 0x9C to 'œ',
        0x9E to 'ž', 0x9F to 'Ÿ'
    )

    /** No usable font info: printable Latin-1, else dropped. */
    private val FALLBACK: Dec = object : Dec() {
        override fun decode(b: ByteArray): String {
            val sb = StringBuilder()
            for (x in b) {
                val c = x.toInt() and 0xFF
                when {
                    c in 32..126 -> sb.append(c.toChar())
                    c in 160..255 -> sb.append(c.toChar())
                    c in 9..13 -> sb.append(' ')
                }
            }
            return sb.toString()
        }
    }
}
