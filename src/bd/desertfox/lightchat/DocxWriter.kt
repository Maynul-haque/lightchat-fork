package bd.desertfox.lightchat

import java.io.ByteArrayOutputStream
import java.util.regex.Pattern
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * v1.3.0 wishlist item 9: export a model reply as a real .docx — hand-rolled
 * zip + WordprocessingML, no Apache POI (a library jar would add megabytes
 * against the app's small-size goal). Covers what model replies actually
 * contain: headings, bold/italic/inline-code, links, bullet and numbered
 * lists, blockquotes, tables, code fences, horizontal rules and paragraphs.
 * Images are intentionally left out: an embedded picture needs the media
 * parts + rels plumbing for at best a few percent of replies.
 *
 * Word's minimum openable package is three parts: [Content_Types].xml,
 * _rels/.rels and word/document.xml. All XML is written with plain string
 * building; text is escaped with [esc].
 */
object DocxWriter {
    private val LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)]+)\\)")
    private val CODE = Pattern.compile("`([^`]+)`")
    private val BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*")
    // P2: arithmetic like 2*3*4 used to italicize "3" — italics require a
    // non-word character outside each delimiter.
    private val ITAL = Pattern.compile("(?<![0-9A-Za-z])\\*([^*\\n]+?)\\*(?![0-9A-Za-z])")
    private val WS = Pattern.compile("\\s+")

    fun esc(s0: String): String {
        // P2-6: XML 1.0 has no numeric escapes for control characters — a
        // reply carrying \u0001 etc. produced a file Word refuses to open.
        // The only legal controls are tab, LF and CR; strip everything else
        // below 0x20 plus the noncharacters FFFE/FFFF.
        val sb = StringBuilder(s0.length)
        for (ch in s0) {
            val c = ch.code
            if ((c < 0x20 && c != 0x09 && c != 0x0A && c != 0x0D) ||
                c == 0xFFFE || c == 0xFFFF) continue
            sb.append(ch)
        }
        return sb.toString()
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    /** One styled run inside a paragraph. */
    private class Seg(val text: String, val bold: Boolean, val italic: Boolean,
                      val code: Boolean)

    /** Split [s] into styled segments, recursing link → code → bold → italic
     *  so a bold phrase holding a link keeps both styles. Private: tests
     *  exercise it through build(), which is the contract that matters. */
    private fun inline(s0: String, bold: Boolean, italic: Boolean,
               out: MutableList<Seg>, depth: Int = 0) {
        if (s0.isEmpty()) return
        // P0-5 + 6a: the depth cap counts NESTING only (emphasis inside a link,
        // bold inside italic, …) and is enforced at every recursive entry, so
        // pathological nesting still exports the remainder as plain text with
        // no crash. Sequential segments on one line are no longer recursion —
        // they walk a local loop at the same depth — so a line with hundreds
        // of **a**/`b`/[c](d) segments keeps its formatting end to end instead
        // of going plain past the 24th segment (the 6a regression).
        if (depth > 24) { out.add(Seg(s0, bold, italic, false)); return }
        var s = s0
        while (s.isNotEmpty()) {
            var best: Int = -1
            var kind = 0
            val lm = LINK.matcher(s)
            if (lm.find()) { best = lm.start(); kind = 1 }
            val cm = CODE.matcher(s)
            if (cm.find() && (best < 0 || cm.start() < best)) { best = cm.start(); kind = 2 }
            val bm = BOLD.matcher(s)
            if (bm.find() && (best < 0 || bm.start() < best)) { best = bm.start(); kind = 3 }
            val im = ITAL.matcher(s)
            if (im.find() && (best < 0 || im.start() < best)) { best = im.start(); kind = 4 }
            if (best < 0) {
                out.add(Seg(s, bold, italic, false))
                return
            }
            val m = when (kind) {
                1 -> lm; 2 -> cm; 3 -> bm; else -> im
            }
            // Sibling text before the match: a plain run, emitted directly —
            // it cannot contain a match (the earliest one was just found), so
            // the old recursive hop only burned a depth level.
            if (m.start() > 0) out.add(Seg(s.substring(0, m.start()), bold, italic, false))
            when (kind) {
                1 -> {
                    // Link: keep the label and show the URL after it, so a .docx
                    // stays copy-paste honest without the rels/hyperlink plumbing.
                    inline(m.group(1) + " (" + m.group(2) + ")", bold, italic, out, depth + 1)
                }
                2 -> out.add(Seg(m.group(1), bold, italic, true))
                3 -> inline(m.group(1), true, italic, out, depth + 1)
                else -> inline(m.group(1), bold, true, out, depth + 1)
            }
            s = if (m.end() < s.length) s.substring(m.end()) else ""
        }
    }

    /** A full paragraph builder: runs + optional direct formatting. */
    private fun para(segs: List<Seg>, opts: Map<String, String> = emptyMap(),
                     sz: Int = 0, forceBold: Boolean = false): String {
        val pPr = StringBuilder()
        if (opts.isNotEmpty() || sz > 0) {
            pPr.append("<w:pPr>")
            // opts keys are raw XML elements (indent, spacing), values unused.
            for (e in opts.keys) pPr.append(e)
            if (sz > 0) pPr.append("<w:rPr><w:sz w:val=\"").append(sz)
                .append("\"/><w:szCs w:val=\"").append(sz).append("\"/></w:rPr>")
            pPr.append("</w:pPr>")
        }
        val sb = StringBuilder("<w:p>").append(pPr)
        for (sg in segs) {
            sb.append("<w:r><w:rPr>")
            if (sg.bold || forceBold) sb.append("<w:b/><w:bCs/>")
            if (sg.italic) sb.append("<w:i/><w:iCs/>")
            if (sg.code) sb.append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/>")
            if (sz > 0) sb.append("<w:sz w:val=\"").append(sz)
                .append("\"/><w:szCs w:val=\"").append(sz).append("\"/>")
            sb.append("</w:rPr><w:t xml:space=\"preserve\">")
                .append(esc(sg.text)).append("</w:t></w:r>")
        }
        sb.append("</w:p>")
        return sb.toString()
    }

    private fun plain(text: String, opts: Map<String, String> = emptyMap(),
                      sz: Int = 0, bold: Boolean = false, italic: Boolean = false): String {
        val segs = ArrayList<Seg>()
        inline(text, bold, italic, segs)
        return para(segs, opts, sz, bold)
    }

    /** A fenced code block: one paragraph per line, Consolas, light shade. */
    private fun codePara(line: String): String =
        "<w:p><w:pPr><w:shd w:val=\"clear\" w:fill=\"F2F2F2\"/><w:ind w:left=\"240\" w:right=\"240\"/></w:pPr>" +
        "<w:r><w:rPr><w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/><w:sz w:val=\"20\"/></w:rPr>" +
        "<w:t xml:space=\"preserve\">" + esc(if (line.isEmpty()) " " else line) +
        "</w:t></w:r></w:p>"

    /** A simple table: rows of cells; borders on, first row bold. */
    private fun table(rows: List<List<String>>): String {
        val sb = StringBuilder("<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/>" +
            "<w:tblBorders>" +
            "<w:top w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "<w:left w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "<w:bottom w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "<w:right w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "<w:insideH w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "<w:insideV w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>" +
            "</w:tblBorders></w:tblPr>")
        for ((ri, row) in rows.withIndex()) {
            sb.append("<w:tr>")
            for (cell in row) {
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"0\" w:type=\"auto\"/></w:tcPr>")
                    .append(plain(cell, bold = ri == 0))
                    .append("</w:tc>")
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        return sb.toString()
    }

    /** Split a markdown table row "| a | b |" into cells. */
    private fun cells(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.substring(1)
        if (t.endsWith("|") && !t.endsWith("\\|")) t = t.substring(0, t.length - 1)
        // P2: an escaped \| is a literal pipe inside a cell, not a separator.
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '\\' && i + 1 < t.length && t[i + 1] == '|') {
                cur.append('|'); i += 2; continue
            }
            if (c == '|') {
                out.add(WS.matcher(cur.toString().trim()).replaceAll(" ").trim())
                cur.setLength(0); i++; continue
            }
            cur.append(c); i++
        }
        out.add(WS.matcher(cur.toString().trim()).replaceAll(" ").trim())
        return out
    }

    /** Build the .docx bytes for [markdown]. Public for tests. */
    fun build(markdown: String): ByteArray {
        val body = StringBuilder()
        // P2: two full-document replaces plus the split made three copies of
        // a big export; one regex split makes one.
        val lines = Regex("\r\n|\r|\n").split(markdown)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val t = line.trim()
            when {
                t.startsWith("```") -> {
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) {
                        body.append(codePara(lines[i])); i++
                    }
                    i++ // closing fence (or past EOF)
                }
                t.startsWith("#") -> {
                    val level = t.takeWhile { it == '#' }.length
                    val text = t.dropWhile { it == '#' }.trim()
                    body.append(plain(text, sz = when {
                        level <= 1 -> 32; level == 2 -> 28
                        level == 3 -> 24; else -> 22
                    }, bold = true))
                    i++
                }
                Regex("^\\s*[-*+]\\s+.*").matches(line) -> {
                    val text = line.trimStart().substring(1).trim()
                    body.append(plain("• " + text,
                        opts = mapOf("<w:ind w:left=\"360\"/>" to "")))
                    i++
                }
                Regex("^\\s*\\d+[.)]\\s+.*").matches(line) -> {
                    val text = line.trimStart()
                    body.append(plain(text,
                        opts = mapOf("<w:ind w:left=\"360\"/>" to "")))
                    i++
                }
                t.startsWith(">") -> {
                    val text = t.dropWhile { it == '>' }.trim()
                    body.append(plain(text,
                        opts = mapOf("<w:ind w:left=\"480\"/>" to ""), italic = true))
                    i++
                }
                t == "---" || t == "***" || t == "___" -> {
                    body.append("<w:p><w:pPr><w:pBdr><w:bottom w:val=\"single\" " +
                        "w:sz=\"6\" w:color=\"888888\"/></w:pBdr></w:pPr></w:p>")
                    i++
                }
                t.startsWith("|") && i + 1 < lines.size &&
                    Regex("^\\s*\\|?[\\s:|-]+\\|?\\s*$").matches(lines[i + 1]) &&
                    lines[i + 1].contains("-") -> {
                    // table with the separator row next: header + body rows
                    val rows = ArrayList<List<String>>()
                    rows.add(cells(t))
                    i += 2
                    while (i < lines.size && lines[i].trim().startsWith("|")) {
                        rows.add(cells(lines[i])); i++
                    }
                    body.append(table(rows))
                }
                t.isEmpty() -> { body.append("<w:p/>"); i++ }
                else -> {
                    // merge soft-wrapped plain lines until a blank line or a
                    // block marker, so a paragraph stays one Word paragraph.
                    val sb = StringBuilder(t)
                    i++
                    while (i < lines.size) {
                        val nx = lines[i].trim()
                        if (nx.isEmpty() || nx.startsWith("#") || nx.startsWith("```") ||
                            nx.startsWith(">") || nx.startsWith("|") ||
                            Regex("^\\s*[-*+]\\s+.*").matches(lines[i]) ||
                            Regex("^\\s*\\d+[.)]\\s+.*").matches(lines[i])) break
                        sb.append(' ').append(nx); i++
                    }
                    body.append(plain(sb.toString()))
                }
            }
        }
        val doc = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body>" + body +
            "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>" +
            "<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/>" +
            "</w:sectPr></w:body></w:document>"
        val contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "</Types>"
        val rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>" +
            "</Relationships>"
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("[Content_Types].xml"))
            z.write(contentTypes.toByteArray(Charsets.UTF_8)); z.closeEntry()
            z.putNextEntry(ZipEntry("_rels/.rels"))
            z.write(rels.toByteArray(Charsets.UTF_8)); z.closeEntry()
            z.putNextEntry(ZipEntry("word/document.xml"))
            z.write(doc.toByteArray(Charsets.UTF_8)); z.closeEntry()
        }
        return bos.toByteArray()
    }
}
