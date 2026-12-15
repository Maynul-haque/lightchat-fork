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

    class Code(val lang: String, val code: String)
    class Img(val alt: String, val url: String)

    class Block(val text: String?, val code: Code?,
                val table: List<List<String>>? = null,
                val img: Img? = null,
                val fileUrl: Pair<String, String>? = null)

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
     *  suite drives it against split() on random streams. */
    class IncrementalSplit {
        private val committed = ArrayList<Block>()
        private var lastBlock: Block? = null
        private var committedEnd = 0
        private var prev: String? = null

        fun blocks(content: String): List<Block> {
            val p = prev
            if (p == null || content.length < p.length || !content.startsWith(p)) {
                val parts = splitStarts(content)
                committed.clear()
                lastBlock = null
                committedEnd = 0
                if (parts.isNotEmpty()) {
                    for (j in 0 until parts.size - 1) committed.add(parts[j].first)
                    committedEnd = parts.last().second
                    lastBlock = parts.last().first
                }
                prev = content
                return committed + listOfNotNull(lastBlock)
            }
            if (content.length > p.length) {
                val tail = content.substring(committedEnd)
                val parts = splitStarts(tail)
                if (parts.size >= 2) {
                    for (j in 0 until parts.size - 1) committed.add(parts[j].first)
                    committedEnd += parts.last().second
                    lastBlock = parts.last().first
                } else if (parts.size == 1) {
                    lastBlock = parts[0].first
                }
                // parts empty: the tail is blank; the previous last block stands
            }
            prev = content
            return committed + listOfNotNull(lastBlock)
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
