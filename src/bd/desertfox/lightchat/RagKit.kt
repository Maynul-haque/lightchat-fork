package bd.desertfox.lightchat

/** Item 14: retrieval for long documents. A 100+ page PDF's extracted text
 *  blows the context window when it is sent whole, so a long text is split
 *  into chunks and only the chunks that score against the user's question
 *  are sent. Everything stays local: no embeddings, no cloud, no new
 *  library — just word-overlap scoring. When retrieval comes back empty or
 *  the text is short, the caller falls back to the old whole-text path. */
object RagKit {
    /** Texts at or under this size are sent whole, like before. */
    const val WHOLE_TEXT_MAX = 12_000
    const val CHUNK_CHARS = 1_600
    const val MAX_CHUNKS = 4

    /** Split [text] on paragraph-ish boundaries, packing to ~[size] chars. */
    fun chunk(text: String, size: Int = CHUNK_CHARS): List<String> {
        val out = ArrayList<String>()
        var sb = StringBuilder()
        for (para in text.split(Regex("\\n{2,}"))) {
            val p = para.trim()
            if (p.isEmpty()) continue
            // A single paragraph longer than a whole chunk is hard-split.
            if (p.length > size) {
                if (sb.isNotEmpty()) { out.add(sb.toString()); sb = StringBuilder() }
                var i = 0
                while (i < p.length) {
                    out.add(p.substring(i, minOf(p.length, i + size)))
                    i += size
                }
                continue
            }
            if (sb.isNotEmpty() && sb.length + p.length + 2 > size) {
                out.add(sb.toString()); sb = StringBuilder()
            }
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append(p)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    private val STOP = HashSet(listOf(
        "the", "and", "for", "are", "but", "not", "you", "all", "any", "can",
        "her", "was", "one", "our", "out", "day", "get", "has", "him", "his",
        "how", "man", "new", "now", "old", "see", "two", "way", "who", "did",
        "its", "let", "she", "too", "use", "that", "with", "this", "from",
        "what", "when", "will", "your", "which", "they", "have", "about",
        "would", "there", "their", "does", "ki", "keno", "kibhabe", "kothay",
        "ebong", "jonno", "er", "o"))

    /** Question terms: lowercase, letters/digits only, length >= 3, no stopwords. */
    fun terms(q: String): List<String> =
        // P2-27: Bengali combining marks (Mn/Mc) and ZWJ/ZWNJ stay inside a
        // word — the old strip broke every Bengali word into fragments.
        q.lowercase().replace(Regex("[^\\p{L}\\p{Nd}\\p{Mn}\\p{Mc}\u200C\u200D]+"), " ").split(' ')
            .filter { it.length >= 3 && it !in STOP }

    /** Score every chunk by word overlap with [question]; return the top
     *  [max] chunks in document order. Empty when nothing overlaps. */
    fun retrieve(question: String, chunks: List<String>, max: Int = MAX_CHUNKS): List<String> {
        // P2: a repeated term ("call the doctor, call now") used to score
        // twice — dedupe so every term counts once per chunk.
        val terms = terms(question).distinct()
        if (terms.isEmpty()) return emptyList()
        val lower = ArrayList<String>(chunks.size)
        for (c in chunks) lower.add(c.lowercase())
        val scores = HashMap<Int, Int>()
        for ((i, c) in lower.withIndex()) {
            var s = 0
            for (t in terms) {
                // P2-27: word-boundary aware — "art" no longer matches
                // inside "part". A term hit counts when neither neighbour
                // is a word character (letter, digit, mark, ZWJ/ZWNJ).
                var n = 0; var at = c.indexOf(t)
                while (at >= 0) {
                    val before = if (at == 0) ' ' else c[at - 1]
                    val after = if (at + t.length >= c.length) ' ' else c[at + t.length]
                    fun w(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '\u200C' || ch == '\u200D' ||
                        Character.getType(ch).toByte() == java.lang.Character.NON_SPACING_MARK ||
                        Character.getType(ch).toByte() == java.lang.Character.COMBINING_SPACING_MARK
                    if (!w(before) && !w(after)) n++
                    at = c.indexOf(t, at + t.length)
                }
                if (n > 0) s += n
            }
            if (s > 0) scores[i] = s
        }
        // P2-27: deterministic tie-break — equal scores go by chunk index,
        // not HashMap order.
        val top = scores.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
            .take(max).map { it.key }.sorted()
        return top.map { chunks[it] }
    }

    // ---- v1.3.8 item 43: question-guided page selection for big PDFs ----

    /** Page images rendered per send: the first [INTRO_PAGES] pages for
     *  orientation plus the top [MAX_RANKED_PAGES] pages whose text best
     *  matches the question. */
    const val INTRO_PAGES = 2
    const val MAX_RANKED_PAGES = 8

    /** Rank segments by word overlap with [question], lightly IDF-weighted:
     *  a term that shows up on almost every page says little about which
     *  page matters. Returns segment indices with a positive score, best
     *  first, document order on ties. */
    fun rankPages(question: String, segments: List<String>): List<Int> {
        // P2-D#33: duplicate question terms double-counted; and a raw
        // substring match inflated scores ("cat" in "category"). Terms are
        // deduped and matches are word-boundary aware.
        val terms = terms(question).distinct()
        if (terms.isEmpty() || segments.isEmpty()) return emptyList()
        val lower = ArrayList<String>(segments.size)
        for (s in segments) lower.add(s.lowercase())
        val df = HashMap<String, Int>()
        for (t in terms) {
            // P2-D#33 r2: df counted raw substring hits ("cat" inside
            // "category"), inflating the IDF of fragment-only terms so a
            // genuinely discriminative term underweighted. Count
            // word-boundary hits — the same rule the score loop below
            // applies.
            var n = 0
            for (c in lower) {
                var hit = false; var at = c.indexOf(t)
                while (!hit && at >= 0) {
                    val beforeOk = at == 0 || !Character.isLetterOrDigit(c[at - 1])
                    val end = at + t.length
                    val afterOk = end >= c.length || !Character.isLetterOrDigit(c[end])
                    if (beforeOk && afterOk) hit = true
                    at = c.indexOf(t, at + t.length)
                }
                if (hit) n++
            }
            if (n in 1 until lower.size) df[t] = n
        }
        // A question whose every term appears on every page cannot
        // discriminate; fall back to unweighted counting so the first
        // matching pages are still picked instead of attaching none.
        if (df.isEmpty()) for (t in terms) df[t] = lower.size
        val scores = HashMap<Int, Int>()
        for ((i, c) in lower.withIndex()) {
            var s = 0
            for ((t, n) in df) {
                var k = 0; var at = c.indexOf(t)
                while (at >= 0) {
                    val beforeOk = at == 0 || !Character.isLetterOrDigit(c[at - 1])
                    val end = at + t.length
                    val afterOk = end >= c.length || !Character.isLetterOrDigit(c[end])
                    if (beforeOk && afterOk) k++
                    at = c.indexOf(t, at + t.length)
                }
                if (k > 0) s += k * (lower.size / n)
            }
            if (s > 0) scores[i] = s
        }
        return scores.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }
            .thenBy { it.key }).map { it.key }
    }

    /** Segment index to 1-based page number. Segments come from content
     *  streams in file order, which for most PDFs is page order; when the
     *  counts differ the mapping is proportional. */
    fun mapToPage(segIdx: Int, segCount: Int, totalPages: Int): Int {
        if (segCount <= 0 || totalPages <= 0) return 0
        if (segCount == totalPages) return segIdx + 1
        return Math.max(1, Math.min(totalPages,
            ((segIdx + 0.5) * totalPages / segCount).toInt() + 1))
    }

    /** The pages to render for [question] against a long PDF, or null when
     *  page images should not be attached: no usable question terms, nothing
     *  matched, or the text came mainly from compressed object streams
     *  (whose file order does not track page order). Otherwise sorted,
     *  distinct 1-based page numbers: the first [INTRO_PAGES] pages plus the
     *  top [MAX_RANKED_PAGES] best-matching pages. */
    fun selectPages(question: String, segments: List<String>, totalPages: Int,
                    objStmHeavy: Boolean): List<Int>? {
        if (objStmHeavy || totalPages <= 0 || segments.isEmpty()) return null
        val ranked = rankPages(question, segments)
        if (ranked.isEmpty()) return null
        val out = LinkedHashSet<Int>()
        for (i in 1..Math.min(INTRO_PAGES, totalPages)) out.add(i)
        for (idx in ranked.take(MAX_RANKED_PAGES)) {
            val p = mapToPage(idx, segments.size, totalPages)
            if (p in 1..totalPages) out.add(p)
        }
        return if (out.isEmpty()) null else out.sorted()
    }

    /** The block to send for [text] against [question], or null when the
     *  caller should keep the old whole-text behaviour (short text, blank
     *  question, or no chunk matched the question). [imagesAttached] adds a
     *  note that page images of the matching pages ride along (item 43). */
    fun contextFor(question: String, text: String, name: String,
                   imagesAttached: Boolean = false): String? {
        if (text.length <= WHOLE_TEXT_MAX || question.isBlank()) return null
        val chunks = chunk(text)
        val hits = retrieve(question, chunks)
        if (hits.isEmpty()) return null
        val sb = StringBuilder()
        sb.append("[Attached file: ").append(name).append(" — the document is about ")
            .append(text.length / 1024).append(" KB of text, too long to send whole. The ")
            .append(hits.size).append(" excerpt(s) below are the parts that match the question. ")
        if (imagesAttached) sb.append("Page images of the pages that match the question best ")
            .append("(plus the first pages for orientation) are attached after the text. ")
        sb.append("If they miss the point, say so and ask to see other parts.]\n")
        for (h in hits) { sb.append("\n---\n").append(h) }
        return sb.toString()
    }
}
