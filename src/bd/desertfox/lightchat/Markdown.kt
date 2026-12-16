package bd.desertfox.lightchat

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/** Hand-written markdown -> blocks + Spannable. No library, no WebView. */
object Markdown {

    class Code(val lang: String, val code: CharSequence)
    class Img(val alt: String, val url: String)

    class Block(val text: CharSequence?, val code: Code?,
                val table: List<List<String>>? = null,
                val img: Img? = null,
                val fileUrl: Pair<String, String>? = null)

    /** B43 r7: zero-copy view over the live tail's StringBuilder, pinned
     *  to the length it was derived at. The builder only ever appends
     *  (structural events build a fresh one), so chars below the pinned
     *  length never change and an older snapshot stays stable — the
     *  per-tick whole-tail String copy is gone. toString() materialises
     *  on demand (copy/save/render of a committed block). */
    internal class LiveText(private val sb: StringBuilder,
                            override val length: Int) : CharSequence {
        // P2 part2 #12: the pinned length is the contract — reads past it
        // used to leak post-snapshot chars the builder had since gained,
        // and equals claimed equality with a String that never claimed it
        // back (asymmetric). Bounds now throw like String's, and equals
        // is LiveText-to-LiveText only (hashCode stays String-compatible).
        override fun get(index: Int): Char {
            if (index < 0 || index >= length) throw IndexOutOfBoundsException(
                "index " + index + " length " + length)
            return sb[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            if (startIndex < 0 || endIndex > length || startIndex > endIndex)
                throw IndexOutOfBoundsException(
                    "subSequence " + startIndex + ".." + endIndex + " length " + length)
            return sb.substring(startIndex, endIndex)
        }
        override fun toString(): String = sb.substring(0, length)
        override fun equals(other: Any?): Boolean =
            other is LiveText && other.length == length &&
                (0 until length).all { sb[it] == other.sb[it] }
        override fun hashCode(): Int {
            var h = 0
            for (i in 0 until length) h = 31 * h + sb[i].code
            return h
        }
    }

    // P2 part2 #11/#16: FNV-1a 64-bit, shared by the incremental split's
    // fed-region hash and the adapter's completed-prefix hash.
    internal const val FNV_SEED = -3750763034362895579L // 14695981039346656037
    internal const val FNV_PRIME = 1099511628211L

    private val IMG_LINE = Regex("^!\\[([^\\]]*)\\]\\(([^)]+)\\)\\s*$")
    private val FILE_LINE = Regex("^\\[([^\\]]+)\\]\\((https?://[^)]+)\\)\\s*$")
    private val NUM_LIST = Regex("^(\\d+)\\.\\s+(.*)")

    // Perf (v1.3.17): the separator regex used to be compiled on every call —
    // split() re-runs on every streaming chunk, so that was one Pattern.compile
    // per table line per chunk. Hoisted to a single compiled val.
    private val TABLE_SEP = Regex("^[|:\\- ]+$")

    private fun isTableSep(l: String): Boolean {
        val t = l.trim()
        return t.startsWith("|") && t.contains("-") && TABLE_SEP.matches(t)
    }

    /** P2-34: the separator row with or without a leading pipe. */
    private fun isTableSepLoose(l: String): Boolean {
        val t = l.trim()
        if (!t.contains('-')) return false
        return TABLE_SEP.matches(if (t.startsWith("|")) t else "|$t")
    }

    private fun parseTable(lines: List<String>): List<List<String>>? {
        val sepIdx = lines.indexOfFirst { isTableSep(it) || isTableSepLoose(it) }
        if (sepIdx != 0 && sepIdx != 1) return null
        val rows = ArrayList<List<String>>()
        for (l in lines) {
            if (isTableSep(l) || isTableSepLoose(l)) continue
            val cells = l.trim().trimEnd('|').removePrefix("|").split("|").map { it.trim() }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return if (rows.size >= 2) rows else null
    }

    /** Split a message into text chunks, code fences, tables, images and file links. */
    fun split(src: String): List<Block> = splitStarts(src).map { it.first }

    /** P1-43 r3 (Muse residual): the same split, each block paired with the
     *  source offset where it STARTS. The streaming paint commits finished
     *  blocks once and re-splits only the text after the last committed
     *  block's start, so a long reply's tail is the only thing re-parsed on
     *  each streaming tick. */
    fun splitStarts(src: String): List<Pair<Block, Int>> {
        val out = ArrayList<Pair<Block, Int>>()
        val lines = src.split("\n")
        // line i's start offset in src (lines are joined by single newlines)
        val starts = IntArray(lines.size)
        var off = 0
        for (i in lines.indices) { starts[i] = off; off += lines[i].length + 1 }
        var i = 0
        val buf = StringBuilder()
        var bufStart = 0
        fun flush() {
            if (buf.isNotEmpty()) {
                var t = buf.toString()
                buf.setLength(0)
                while (t.endsWith("\n")) t = t.substring(0, t.length - 1)
                out.add(Pair(Block(t, null), bufStart))
            }
        }
        while (i < lines.size) {
            val t = lines[i].trim()
            if (t.startsWith("```")) {
                flush()
                val lang = t.removePrefix("```").trim()
                val code = StringBuilder()
                val fenceStart = starts[i]
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    code.append(lines[i]).append('\n')
                    i++
                }
                i++ // skip closing fence (or run off the end)
                out.add(Pair(Block(null, Code(lang, code.toString().trimEnd('\n'))), fenceStart))
                continue
            }
            // P2-34: the first row may omit the leading pipe — the
            // separator row below it still identifies the table.
            val unPiped = !t.startsWith("|") && t.contains('|') &&
                i + 1 < lines.size && isTableSepLoose(lines[i + 1])
            if (t.startsWith("|") || unPiped) {
                var j = i
                if (unPiped) while (j < lines.size && lines[j].trim().contains("|")) j++
                else while (j < lines.size && lines[j].trim().startsWith("|")) j++
                val tbl = parseTable(lines.subList(i, j))
                if (tbl != null) {
                    flush()
                    out.add(Pair(Block(null, null, table = tbl), starts[i]))
                    i = j
                    continue
                }
            }
            val img = IMG_LINE.find(t)
            if (img != null) {
                flush()
                out.add(Pair(Block(null, null, img = Img(img.groupValues[1], img.groupValues[2])), starts[i]))
                i++
                continue
            }
            val fl = FILE_LINE.find(t)
            if (fl != null && OutputKit.isFileUrl(fl.groupValues[2])) {
                flush()
                out.add(Pair(Block(null, null, fileUrl = Pair(fl.groupValues[1], fl.groupValues[2])), starts[i]))
                i++
                continue
            }
            if (buf.isEmpty()) bufStart = starts[i]
            buf.append(lines[i]).append('\n')
            i++
        }
        flush()
        return out
    }

    /** P1-43 r3: streaming-incremental split. Finished blocks are committed
     *  once and never re-parsed or changed; each update re-splits only the
     *  text after the last committed block's start (append-only growth). The
     *  result always equals split(content): a non-append edit (a retry tail,
     *  a trim) or any surprise falls back to a full re-split. Pure — the JVM
     *  suite drives it against split() on random streams.
     *
     *  B43 r5 (Muse residual): the grow path no longer re-splits the whole
     *  growing tail per tick. Complete lines are fed ONCE through a small
     *  resumable scanner that mirrors splitStarts' per-line classification
     *  (fence, provisional table with one-line hold, image, file, text);
     *  only the unfinished last line is re-derived per tick, so a tick costs
     *  O(new text) instead of O(whole tail). Committed blocks live behind a
     *  rewrappable snapshot list — an unchanged tick returns the same list
     *  instance in O(1), and a commit appends in place (B43 r6: each
     *  snapshot pins the committed size it was built with), so earlier
     *  snapshots stay stable. */
    class IncrementalSplit {
        private var committed = ArrayList<Block>()
        // B43 r7: append detection without an O(n) startsWith(prev) scan
        // per tick. prevRef/prevLen plus head/tail windows fingerprint the
        // previous content; a full verify runs only on the final paint,
        // on equal length, or when the content has doubled since the last
        // full verify — so full verifies cost O(n) in total over a stream
        // (geometric).
        // P2 part2 #11: the full verify used to compare against prevRef,
        // which rememberPrev overwrites every tick — a middle edit that
        // slipped past the windows became the new "previous", so later
        // verifies passed against the EDITED string while the scanner
        // still reflected the old middle (no self-heal at doubling).
        // The verify now hashes the fed region [0, scanFrom) and compares
        // with fedHash, accumulated from the chars the scanner actually
        // consumed and never overwritten by a later tick; the unfed tail
        // is compared with prevUnfed (capped). A slipped edit therefore
        // fails the next doubling/final verify and cold re-splits. The
        // live mirrors are also dropped at a full verify, so a slipped
        // edit in the still-unfed tail cannot leave stale display text.
        private var prevRef: String? = null
        private var prevLen = -1
        private var prevHead = ""
        private var prevTail = ""
        private var prevUnfed: String? = null
        private var fedHash = FNV_SEED
        private var verifiedLen = 0
        private var snapshot: List<Block> = emptyList()
        // scanner state over the unfed region [scanFrom, length)
        private var scanFrom = 0
        private val buf = StringBuilder()
        private var inFence = false
        private var fenceLang = ""
        private val fenceBuf = StringBuilder()
        private var hold: String? = null
        private var inTable = false
        private var tablePiped = false
        private val tableRows = ArrayList<String>()

        // B43 r6: per-tick display state. live mirrors the composed TEXT
        // tail (buf + any held line + the unfinished line) and fenceLive
        // mirrors the open fence's body; each grows only by the genuinely
        // new characters of a tick, so a single-text-block reply stops
        // recopying the whole accumulated text every repaint. Both are
        // invalidated by any structural event (fence open/close, image,
        // file, table) and rebuilt lazily on the next derive. tableBase
        // caches the committed rows' parse so a streaming table re-derives
        // only the unfinished row per tick.
        private var live: StringBuilder? = null
        private var liveLen = 0
        private var fenceLive: StringBuilder? = null
        private var fenceLiveLen = 0
        private var tableBase: List<List<String>>? = null
        private var tableBaseRows = -1

        fun blocks(content: String, final: Boolean = false): List<Block> {
            if (prevRef != null && content.length >= prevLen && appendLikely(content, final)) {
                if (content.length == prevLen) {
                    prevRef = content
                    // P2 part2 #11: a same-length final paint re-derives
                    // the live tail instead of trusting the snapshot — a
                    // same-length middle edit in a huge unfed tail (past
                    // the prevUnfed cap) is invisible to the verify, and
                    // the final paint must still be exact.
                    if (final) {
                        live = null; fenceLive = null
                        refreshLive(content)
                        snapshot = deriveLast(content, scanFrom)
                    }
                    return snapshot
                }
                feedLines(content, scanFrom)
                rememberPrev(content)
                refreshLive(content)
                snapshot = deriveLast(content, scanFrom)
                return snapshot
            }
            // non-append edit or first call: full re-split
            committed = ArrayList()
            fedHash = FNV_SEED
            buf.setLength(0); fenceBuf.setLength(0); tableRows.clear()
            inFence = false; hold = null; inTable = false
            live = null; fenceLive = null
            tableBase = null; tableBaseRows = -1
            scanFrom = 0
            feedLines(content, 0)
            rememberPrev(content)
            verifiedLen = content.length
            refreshLive(content)
            snapshot = deriveLast(content, scanFrom)
            return snapshot
        }

        private fun rememberPrev(content: String) {
            prevRef = content
            prevLen = content.length
            prevHead = content.substring(0, minOf(64, content.length))
            prevTail = content.substring(maxOf(0, content.length - 256))
            // P2 part2 #11: the unfed tail as of this tick, capped — a
            // huge single line must not be copied per tick; past the cap
            // the final-paint live rebuild covers exactness instead.
            prevUnfed = if (content.length - scanFrom <= 8192)
                content.substring(scanFrom) else null
        }

        private fun appendLikely(content: String, final: Boolean): Boolean {
            if (content === prevRef) return true
            if (final || content.length == prevLen ||
                content.length >= maxOf(4096, verifiedLen * 2)) {
                // P2 part2 #11: verify against what the scanner consumed
                // (fedHash over [0, scanFrom) + the capped unfed tail),
                // never against prevRef — see the field comment.
                var h = FNV_SEED
                for (i in 0 until scanFrom) h = (h xor content[i].code.toLong()) * FNV_PRIME
                val pu = prevUnfed
                val ok = h == fedHash &&
                    (pu == null || content.regionMatches(scanFrom, pu, 0, pu.length))
                if (ok) {
                    verifiedLen = prevLen
                    // A slipped edit in the unfed tail leaves the live
                    // mirrors stale even when the fed region verifies;
                    // rebuild them from the scanner state + content.
                    live = null; fenceLive = null
                }
                return ok
            }
            return content.regionMatches(0, prevHead, 0, prevHead.length) &&
                content.regionMatches(prevLen - prevTail.length, prevTail, 0, prevTail.length)
        }

        /** B43 r6: grow the live mirrors by only the characters that arrived
         *  since the last tick. The composed tail is an append of the previous
         *  composition whenever no structural event intervened — text lines
         *  and a held line re-insert exactly where they stood — so the mirror
         *  keeps tracking content; structural events null it and deriveLast
         *  rebuilds it in one pass. */
        private fun refreshLive(content: String) {
            if (inFence) {
                val fl = fenceLive
                if (fl != null && content.length > fenceLiveLen) {
                    fl.append(content, fenceLiveLen, content.length)
                    fenceLiveLen = content.length
                }
            } else if (!inTable) {
                val lv = live
                if (lv != null && content.length > liveLen) {
                    lv.append(content, liveLen, content.length)
                    liveLen = content.length
                }
            }
        }

        /** Feed every complete line from [from] through the scanner.
         *  B43 r6: content is scanned in place — no whole-tail substring is
         *  taken per tick; each fed line costs one line-sized copy. */
        private fun feedLines(content: String, from: Int) {
            var idx = from
            while (true) {
                val cut = content.indexOf('\n', idx)
                if (cut < 0) break
                // P2 part2 #11: hash exactly the chars being consumed
                // (line + its newline) into fedHash.
                for (i in idx..cut) fedHash =
                    (fedHash xor content[i].code.toLong()) * FNV_PRIME
                feed(content.substring(idx, cut))
                idx = cut + 1
            }
            scanFrom = idx
        }

        private fun feed(line: String) {
            if (inTable) {
                val t = line.trim()
                val ok = if (tablePiped) t.startsWith("|") else t.contains("|")
                if (ok) { tableRows.add(line); return }
                resolveTable()
                // the line then falls through to the normal classification
            }
            if (inFence) {
                if (line.trim().startsWith("```")) { commitFence(); return }
                fenceBuf.append(line).append('\n')
                return
            }
            if (hold != null) {
                val h = hold!!
                hold = null
                val ht = h.trim()
                val candidate = ht.startsWith("|") || (!ht.startsWith("|") && ht.contains("|"))
                if (candidate && isTableSepLoose(line)) {
                    // provisional table: header h, separator this line; data
                    // rows extend it. Committed only when a later line closes
                    // it and parseTable accepts. buf stays put: a table that
                    // never completes rejoins its rows with the text before
                    // it, mirroring split's merged-text fallback.
                    inTable = true
                    tablePiped = ht.startsWith("|")
                    tableRows.clear()
                    tableRows.add(h)
                    tableRows.add(line)
                    live = null
                    tableBase = null
                    tableBaseRows = -1
                    return
                }
                // h was held because it was a pipe candidate; if the
                // separator check above did not open a table, h settles
                // into the text buffer here (display-only deriveLast never
                // mutates state, so this is the only settle point).
                buf.append(h).append('\n')
            }
            classifySingle(line)
        }

        /** One line through the non-table classification, in splitStarts'
         *  order: fence, image, file link, text buffer. */
        private fun classifySingle(line: String) {
            val t = line.trim()
            if (t.startsWith("```")) {
                flushBuf()
                inFence = true
                fenceLang = t.removePrefix("```").trim()
                fenceBuf.setLength(0)
                live = null
                fenceLive = null
                return
            }
            val img = IMG_LINE.find(t)
            if (img != null) {
                flushBuf()
                live = null
                commit(Block(null, null, img = Img(img.groupValues[1], img.groupValues[2])))
                return
            }
            val fl = FILE_LINE.find(t)
            if (fl != null && OutputKit.isFileUrl(fl.groupValues[2])) {
                flushBuf()
                live = null
                commit(Block(null, null, fileUrl = Pair(fl.groupValues[1], fl.groupValues[2])))
                return
            }
            // P1-43 r7: a pipe-candidate line is HELD one line deep — the
            // next line decides table-vs-text (mirrors splitStarts' single
            // line of lookahead). The held line joins the text buffer in the
            // settle paths below.
            if (t.startsWith("|") || t.contains("|")) {
                hold = line
                return
            }
            buf.append(line).append('\n')
        }

        private fun flushBuf() {
            if (buf.isNotEmpty()) {
                var t = buf.toString()
                buf.setLength(0)
                while (t.endsWith("\n")) t = t.substring(0, t.length - 1)
                live = null
                commit(Block(t, null))
            }
        }

        private fun commitFence() {
            commit(Block(null, Code(fenceLang, fenceBuf.toString().trimEnd('\n'))))
            fenceBuf.setLength(0)
            inFence = false
            fenceLive = null
            live = null
        }

        private fun commit(b: Block) {
            // B43 r6: committed only ever grows, so the per-commit copy of
            // the whole committed list is gone. SnapList captures the size
            // at snapshot time and never reads past it, so an older
            // snapshot still sees a stable prefix; a full re-split replaces
            // the list object entirely, which keeps even older snapshots
            // untouched.
            committed.add(b)
        }

        /** The open table closed on a non-row line: commit it when valid,
         *  otherwise its rows fall through the ordinary classification. */
        private fun resolveTable() {
            val tbl = parseTable(tableRows)
            if (tbl != null) {
                flushBuf()
                commit(Block(null, null, table = tbl))
            } else {
                for (r in tableRows) buf.append(r).append('\n')
            }
            inTable = false
            tableRows.clear()
            live = null
            tableBase = null
            tableBaseRows = -1
        }

        /** Rebuild the live tail from the scanner state plus the unfinished
         *  line. Purely display-only: no state mutates here, so a held header
         *  and a provisional table survive into the next feed(), which is
         *  what lets a table streamed one line per tick still open. */
        private fun deriveLast(content: String, from: Int): List<Block> {
            val tail = ArrayList<Block>(3)
            when {
                inFence -> {
                    if (fenceLive == null) rebuildFenceLive(content, from)
                    tail.add(Block(null, Code(fenceLang, liveText(fenceLive!!))))
                }
                inTable -> {
                    val partial = content.substring(from)
                    val pt = partial.trim()
                    val ok = partial.isNotEmpty() &&
                        (if (tablePiped) pt.startsWith("|") else pt.contains("|"))
                    if (tableRows.size != tableBaseRows) {
                        tableBase = parseTable(tableRows)
                        tableBaseRows = tableRows.size
                    }
                    val base = tableBase
                    var rows: ArrayList<String>? = null
                    val tbl: List<List<String>>? = if (base == null) {
                        // B43 r6: early table — the committed rows do not
                        // parse yet (header+separator only), so the full
                        // parse stays on the old path; the unfinished row
                        // can tip it over the 2-row minimum.
                        rows = ArrayList(tableRows)
                        if (ok) rows.add(partial)
                        parseTable(rows)
                    } else when {
                        // parseTable skips separator lines, so a separator-
                        // shaped unfinished line leaves the table unchanged.
                        !ok || isTableSep(partial) || isTableSepLoose(partial) -> base
                        else -> base + listOf(tableCells(partial))
                    }
                    if (tbl != null) {
                        bufText(tail)
                        tail.add(Block(null, null, table = tbl))
                        if (!ok) tail.add(textBlock(partial))
                    } else {
                        var t = buf.toString() +
                            (rows ?: ArrayList(tableRows)).joinToString("\n")
                        if (!ok && partial.isNotEmpty()) t += "\n" + partial
                        tail.add(textBlock(t))
                    }
                }
                hold != null -> {
                    if (live == null) rebuildLive(content, from, hold!! + "\n")
                    tail.add(textBlockFrom(live!!))
                }
                else -> {
                    if (live == null) rebuildLive(content, from, "")
                    tail.add(textBlockFrom(live!!))
                }
            }
            return SnapList(committed, committed.size, tail)
        }

        /** B43 r6: build the text-tail mirror from the current composition
         *  (buf + any mid line + the unfinished region). */
        private fun rebuildLive(content: String, from: Int, mid: String) {
            live = StringBuilder(buf.length + mid.length + content.length - from)
                .append(buf).append(mid).append(content, from, content.length)
            liveLen = content.length
        }

        /** B43 r6: build the open fence's body mirror (fenceBuf + tail). */
        private fun rebuildFenceLive(content: String, from: Int) {
            fenceLive = StringBuilder(fenceBuf.length + content.length - from)
                .append(fenceBuf).append(content, from, content.length)
            fenceLiveLen = content.length
        }

        /** B43 r7: the live tail as a zero-copy LiveText view (trailing
         *  newlines trimmed by pinning the length) — no whole-tail String
         *  copy per tick. */
        private fun liveText(sb: StringBuilder): LiveText {
            var end = sb.length
            while (end > 0 && sb[end - 1] == '\n') end--
            return LiveText(sb, end)
        }

        private fun textBlockFrom(sb: StringBuilder): Block = Block(liveText(sb), null)

        /** B43 r6: parseTable's per-line cell split, for the one unfinished
         *  row derived per tick. */
        private fun tableCells(line: String): List<String> =
            line.trim().trimEnd('|').removePrefix("|").split("|").map { it.trim() }

        private fun bufText(tail: ArrayList<Block>) {
            var t = buf.toString()
            if (t.isNotEmpty()) {
                while (t.endsWith("\n")) t = t.substring(0, t.length - 1)
                tail.add(Block(t, null))
            }
        }

        private fun textBlock(raw: String): Block {
            var t = raw
            while (t.endsWith("\n")) t = t.substring(0, t.length - 1)
            return Block(t, null)
        }

        /** O(1) rewrappable view over the committed list plus the live last
         *  block. B43 r6: committed grows in place, so the snapshot captures
         *  its size at construction and never reads past it — appends do not
         *  move existing elements, so an older snapshot never changes under
         *  a reader (a re-split hands the snapshot a fresh list object). */
        private class SnapList(val committed: List<Block>, val snapSize: Int, val tail: List<Block>) :
            AbstractList<Block>() {
            override val size: Int get() = snapSize + tail.size
            override fun get(index: Int): Block =
                if (index < snapSize) committed[index]
                else tail[index - snapSize]
        }
    }

    // P2-34: internal so the JVM tests can pin it; groups 7/8/9 are the
    // [text](url) link form, group 10 the bare URL.
    internal val INLINE = Regex("(\\*\\*([^*]+)\\*\\*)|(\\*([^*]+)\\*)|(`([^`]+)`)|(\\[([^\\]\\n]*)\\]\\(([^)\\s]+)\\))|(https?://[^\\s)\\]>]+)")
    // P2-34: inline parsing is bounded per line — a megabyte single line
    // used to run the regex over the whole line on every streaming repaint.
    private const val INLINE_MAX = 50_000

    fun render(src: String, ctx: Context, accent: Int, codeBg: Int): CharSequence {
        val b = SpannableStringBuilder()
        for (raw in src.split("\n")) {
            var line = raw
            val t = line.trimStart()
            val indent = raw.takeWhile { it == ' ' }.length
            val pre = if (indent > 0) "    ".repeat(Math.min(indent / 2, 4)) else ""
            var heading = 0
            if (t.startsWith("### ")) { heading = 3; line = t.substring(4) }
            else if (t.startsWith("## ")) { heading = 2; line = t.substring(3) }
            else if (t.startsWith("# ")) { heading = 1; line = t.substring(2) }
            var bold = heading > 0
            if (heading == 0) {
                if (t.startsWith("- ") || t.startsWith("* ")) {
                    line = pre + "• " + t.substring(2)
                    bold = indent > 0
                } else {
                    val nm = NUM_LIST.find(t)
                    if (nm != null) {
                        line = pre + nm.groupValues[1] + ". " + nm.groupValues[2]
                        bold = indent > 0
                    } else if (t.startsWith(">")) {
                        line = "▎" + t.removePrefix(">").trim()
                    }
                }
            }
            val start = b.length
            var idx = 0
            // P2 UI: cap the spans per line — a pathological line restarted
            // the pattern scan at every position; the tail renders plain.
            var spans = 0
            // P2-34: only the first INLINE_MAX chars are inline-scanned; the
            // rest of the line renders as plain text (the tail append below
            // covers it).
            val scan = if (line.length > INLINE_MAX) line.substring(0, INLINE_MAX) else line
            for (m in INLINE.findAll(scan)) {
                if (++spans > 4000) break
                val r = m.range
                if (r.first > idx) b.append(line.substring(idx, r.first))
                val s = b.length
                val inner = m.groups[2]?.value
                val ital = m.groups[4]?.value
                val code = m.groups[6]?.value
                val linkTxt = m.groups[8]?.value
                val linkUrl = m.groups[9]?.value
                val url = m.groups[10]?.value
                when {
                    inner != null -> { b.append(inner); b.setSpan(StyleSpan(Typeface.BOLD), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                    ital != null -> { b.append(ital); b.setSpan(StyleSpan(Typeface.ITALIC), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                    code != null -> {
                        b.append(code)
                        b.setSpan(TypefaceSpan("monospace"), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        b.setSpan(BackgroundColorSpan(codeBg), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    linkUrl != null -> {
                        // P2-34: [text](url) renders as a tappable link.
                        // P2 UI: only http(s) becomes a tappable span — a
                        // javascript:/intent:/custom-scheme href renders as
                        // plain text.
                        if (linkUrl.startsWith("http://") || linkUrl.startsWith("https://")) {
                            b.append(linkTxt ?: "")
                            b.setSpan(URLSpan(linkUrl), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        } else {
                            b.append(linkTxt ?: "")
                            if (linkUrl.isNotBlank()) b.append(" (" + linkUrl + ")")
                        }
                    }
                    url != null -> {
                        b.append(url)
                        b.setSpan(URLSpan(url), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        b.setSpan(StyleSpan(Typeface.BOLD), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                idx = r.last + 1
            }
            if (idx < line.length) b.append(line.substring(idx))
            if (bold) {
                b.setSpan(StyleSpan(Typeface.BOLD), start, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (heading > 0) {
                b.setSpan(RelativeSizeSpan(if (heading == 1) 1.3f else if (heading == 2) 1.18f else 1.08f),
                    start, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            b.append("\n")
        }
        while (b.isNotEmpty() && b[b.length - 1] == '\n') b.delete(b.length - 1, b.length)
        return b
    }

    /** Open a tapped bare URL (URLSpan handles it, this is only a helper for tests). */
    fun open(ctx: Context, url: String) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) {}
    }
}
