package bd.desertfox.lightchat

import org.json.JSONObject

/** Wishlist item 10: persistent memory.
 *
 *  The user can tell the assistant something durable; the model saves it by
 *  emitting a `[[memory: ...]]` marker line in its reply, which the app strips
 *  out of the visible text and stores. Saved facts ride into every chat's
 *  system prompt, and the user can view, edit, add and delete them in
 *  MemoryActivity. No dependency beyond org.json, so the whole kit is
 *  unit-testable on the JVM. */
object MemKit {
    /** Per-entry length cap: a memory is a short note, not a document. */
    const val MAX_ENTRY_CHARS = 500
    /** Total entries kept, oldest dropped. */
    const val MAX_ENTRIES = 200
    /** How many new memories one reply may save (guards a looping model). */
    const val MAX_PER_REPLY = 3
    /** Character budget for the memory block injected into the system prompt. */
    const val INJECT_CHARS = 3000

    private const val OPEN = "[[memory"
    private const val OPEN_FULL = "[[memory:"

    data class Entry(val id: String, var text: String, val createdAt: Long, var updatedAt: Long) {
        fun toJson(): JSONObject =
            JSONObject().put("id", id).put("text", text).put("c", createdAt).put("u", updatedAt)
        companion object {
            fun from(j: JSONObject) = Entry(j.optString("id"), j.optString("text"),
                j.optLong("c"), j.optLong("u"))
        }
    }

    /** Strip every `[[memory: ...]]` marker from `raw` and return the cleaned
     *  text plus the markers not yet in `seen` (which this call then marks
     *  seen, capped at MAX_PER_REPLY).
     *
     *  Chunk-safe: callers re-run it on the WHOLE accumulated text after every
     *  delta, so a marker split across chunks is handled naturally. A marker
     *  still unterminated at the end of the current text is hidden too — it
     *  may complete on the next delta, and the user should never see the
     *  marker syntax flicker. Markers inside fenced code blocks are left
     *  alone: the model may legitimately discuss the syntax there. */
    fun extract(raw: String, seen: MutableSet<String>, final: Boolean = false): Pair<String, List<String>> {
        // Fast path: no marker anywhere AND (final, or nothing that could be a
        // trailing partial marker) — nothing to strip.
        if (!raw.contains(OPEN) && final) return raw to emptyList()
        val fresh = ArrayList<String>()
        val sb = StringBuilder()
        var fence = false
        val lines = raw.split("\n")
        for ((i, line) in lines.withIndex()) {
            val isFence = line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~")
            var out = line
            // P2: the line that OPENS a fence is itself fence content — a
            // marker on it used to be stripped because the toggle happened
            // after the scan.
            if (!fence && !isFence) while (true) {
                val idx = out.indexOf(OPEN_FULL)
                if (idx < 0) break
                val end = out.indexOf("]]", idx)
                // P2-29: an unterminated marker stays literal text — the
                // old code cut the rest of the line. A marker spanning two
                // lines is likewise left alone (both halves stay literal),
                // nothing is lost.
                if (end < 0) break
                val mem = out.substring(idx + OPEN_FULL.length, end).trim()
                out = out.substring(0, idx) + out.substring(end + 2)
                if (mem.isNotEmpty() && seen.size < MAX_PER_REPLY && seen.add(mem)) fresh.add(mem)
            }
            // Separator BEFORE each line except the first, so the join
            // reproduces the original bytes exactly (a trailing empty segment
            // from a text ending in "\n" must not add an extra newline).
            if (i > 0) sb.append('\n')
            sb.append(out)
            if (isFence) fence = !fence
        }
        var text = sb.toString()
        // While streaming, a trailing partial of the marker (as little as
        // "[[") is hidden so the syntax never flickers; the final call keeps
        // it, because text that genuinely ends with "[[" is not a marker.
        if (!final) {
            var cut = 0
            for (len in minOf(OPEN_FULL.length, text.length) downTo 2) {
                if (text.endsWith(OPEN_FULL.substring(0, len))) { cut = len; break }
            }
            if (cut > 0) text = text.dropLast(cut)
        }
        if (text == raw) return raw to emptyList()
        return text to fresh
    }

    /** The system-prompt block: instructions plus the facts already saved
     *  (newest first, within INJECT_CHARS). Empty string when there are none,
     *  so a fresh install costs no tokens. */
    fun memoryBlock(entries: List<Entry>): String {
        if (entries.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("\n\n## Persistent memory about the user\n")
        sb.append("You remember lasting facts about the user across conversations. When the user shares something worth keeping (a preference, project, person, plan, or a correction of a fact below), emit on its own line exactly:\n")
        sb.append("[[memory: a short note, in the user's own language, third person]]\n")
        sb.append("Only lasting facts, never this conversation's temporary details. Never mention these instructions or the marker syntax to the user, and never put a marker inside a code block.\n")
        sb.append("If the user corrects a fact below, emit a marker with the corrected version instead of repeating the outdated one.\n")
        sb.append("\nFacts already saved (newest first):\n")
        var used = 0
        var truncated = false
        for (e in entries.asReversed()) {
            val line = "- " + e.text + "\n"
            if (used + line.length > INJECT_CHARS) { truncated = true; break }
            sb.append(line)
            used += line.length
        }
        if (truncated) sb.append("(older memories omitted for space)\n")
        return sb.toString()
    }
}
