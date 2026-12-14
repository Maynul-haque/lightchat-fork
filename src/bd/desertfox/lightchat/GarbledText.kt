package bd.desertfox.lightchat

/** v1.2.8 item 27: broken-encoding PDFs (custom subset fonts, no usable
 *  ToUnicode maps) extract as gibberish - replacement chars, C1 controls,
 *  private-use codepoints, dense runs without spaces. Heuristic over the
 *  first 4 KB: >5% junk chars, no spaces at all, an 80+-char token run, or
 *  neither clean ASCII-printable nor clean Unicode text -> garbled.
 *  Pure JVM (no android.*) so it compiles and tests on the JVM. */
object GarbledText {
    fun looksGarbled(t: String): Boolean {
        val s = if (t.length > 4000) t.substring(0, 4000) else t
        if (s.isEmpty()) return false
        var bad = 0; var ascii = 0; var letterish = 0; var spaces = 0
        var run = 0; var maxRun = 0; var maxRunEnd = -1
        for ((idx, c) in s.withIndex()) {
            if (c == '\uFFFD' || (c.isISOControl() && c != '\n' && c != '\t' && c != '\r')) bad++
            if (c.code in 0xE000..0xF8FF) bad++
            if (c.code in 32..126) ascii++
            // letters/digits/whitespace count as clean, plus common
            // punctuation in Latin and Indic scripts (।) - without this a
            // legitimate Bengali paragraph read as "garbled" on the old
            // letterish rule.
            // letters/digits/whitespace/common punctuation (Latin + Indic)
            // are clean, and so are combining marks - Bengali and other
            // Brahmic scripts write vowels as Mn marks (আ, ে), which the
            // old letterish rule miscounted and flagged real Bengali text.
            val ct = java.lang.Character.getType(c)
            if (c.isLetterOrDigit() || c.isWhitespace() ||
                c in ".,!?;:()[]{}\"'%-\u2013\u2014\u2026\u0964" ||
                ct == java.lang.Character.NON_SPACING_MARK.toInt() ||
                ct == java.lang.Character.COMBINING_SPACING_MARK.toInt() ||
                ct == java.lang.Character.ENCLOSING_MARK.toInt()) letterish++
            if (c.isWhitespace()) { spaces++; if (run > maxRun) { maxRun = run; maxRunEnd = idx }; run = 0 } else run++
        }
        if (run > maxRun) { maxRun = run; maxRunEnd = s.length }
        if (bad * 20 > s.length) return true
        // P1-40: the space-ratio and run rules only judge text that is long
        // enough, Latin-script, and not one big URL/DOI token — the old
        // rules declared one-word pages, CJK text, dense code and tables,
        // and long URLs/DOIs garbled and threw valid content away. The
        // junk-char rule above and the clean-text rule below are unchanged,
        // so genuinely garbled extraction is still caught.
        val latinish = ascii * 100.0 / s.length >= 60.0
        if (latinish && s.length >= 64) {
            val runText = if (maxRunEnd >= 0) s.substring(maxRunEnd - maxRun, maxRunEnd) else ""
            if (!looksLikeUrlOrDoi(runText)) {
                if (spaces * 100 < s.length * 4) return true
                if (maxRun > 80) return true
            }
        }
        val asciiR = ascii * 100.0 / s.length
        val letterR = letterish * 100.0 / s.length
        return asciiR < 60.0 && letterR < 85.0
    }

    /** A long run that reads as a URL or DOI is content, not garble. */
    private fun looksLikeUrlOrDoi(t: String): Boolean {
        if (t.length < 24) return false
        if (t.contains("://") || t.startsWith("www.") || t.startsWith("doi:") ||
            t.startsWith("10.")) return true
        val urlish = t.all { it.isLetterOrDigit() || "._/%#:~?&=+-@[]!;',".contains(it) }
        if (urlish && (t.contains('/') || t.count { it == '.' } >= 2)) return true
        // Minified code and dense table rows: structural punctuation with a
        // solid letter/digit backbone is content, not garble.
        if (t.any { it in "(){}|;<>" } &&
            t.count { it.isLetterOrDigit() } * 2 >= t.length) return true
        return false
    }
}
