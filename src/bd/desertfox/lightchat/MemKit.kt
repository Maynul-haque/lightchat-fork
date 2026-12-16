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

    /** Muse follow-up item 34: incremental streaming extractor. The paint
     *  throttle used to re-run extract() on the WHOLE buffer every 150 ms —
     *  copy + line split + rebuild, O(n) per tick. A marker never spans
     *  lines, so every COMPLETE line is final: StreamState parses each new
     *  complete line exactly once (fence parity tracked as it goes) and
     *  re-processes only the trailing partial line per tick. snapshot()
     *  must return exactly what a fresh extract(fullRaw, false) would
     *  return for the same accumulated text. */
    class StreamState(private val seen: MutableSet<String>) {
        private val out = StringBuilder()   // processed complete lines (+ newline each)
        private val tail = StringBuilder()  // raw bytes after the last newline
        private var fence = false
        private val fresh = ArrayList<String>()

        fun append(delta: String) {
            var i = 0
            while (i < delta.length) {
                val nl = delta.indexOf('\n', i)
                if (nl < 0) { tail.append(delta, i, delta.length); break }
                tail.append(delta, i, nl)
                flushLine(tail.toString())
                tail.setLength(0)
                i = nl + 1
            }
        }

        private fun flushLine(line: String) {
            val isFence = line.trimStart().startsWith("```") ||
                line.trimStart().startsWith("~~~")
            var t = line
            if (!fence && !isFence) t = stripMarkers(t)
            out.append(t).append('\n')
            if (isFence) fence = !fence
        }

        /** Same contract as extract(raw, false) for the accumulated text:
         *  cleaned text plus the markers new to `seen` since the last call. */
        fun snapshot(): Pair<String, List<String>> {
            var t = tail.toString()
            if (!fence) t = stripMarkers(t)
            // Muse residual (item 43): the visible string is built ONCE — the
            // old out.toString() + t followed by dropLast(cut) copied the
            // whole accumulated text twice per tick.
            val sb = StringBuilder(out.length + t.length)
            sb.append(out).append(t)
            // While streaming a trailing partial marker stays hidden (the
            // same rule extract applies) — only the end can carry one, so
            // the scan never touches the processed prefix.
            var cut = 0
            val maxLen = minOf(OPEN_FULL.length, sb.length)
            for (len in maxLen downTo 2) {
                var match = true
                for (i in 0 until len) {
                    if (sb[sb.length - len + i] != OPEN_FULL[i]) { match = false; break }
                }
                if (match) { cut = len; break }
            }
            if (cut > 0) sb.setLength(sb.length - cut)
            val drained = ArrayList(fresh)
            fresh.clear()
            return sb.toString() to drained
        }

        private fun stripMarkers(line: String): String {
            var s = line
            while (true) {
                val idx = s.indexOf(OPEN_FULL)
                if (idx < 0) break
                val end = s.indexOf("]]", idx)
                // Same rule as extract: an unterminated marker stays literal.
                if (end < 0) break
                val mem = s.substring(idx + OPEN_FULL.length, end).trim()
                s = s.substring(0, idx) + s.substring(end + 2)
                if (mem.isNotEmpty() && seen.size < MAX_PER_REPLY && seen.add(mem)) fresh.add(mem)
            }
            return s
        }

        /** Retry / provider-switch reset: the next attempt starts clean. */
        fun reset() { out.setLength(0); tail.setLength(0); fence = false; fresh.clear() }
    }

    /** R1-B P1-5: model-emitted [[memory:]] markers are only PROPOSALS.
     *  Each one is asked about in turn (ask answers true = save, false =
     *  skip) and save runs only on a yes - a marker induced by untrusted
     *  fetched/search/tool content can no longer persist silently, the
     *  same gate the save_memory tool already had. A no (or a dismissed
     *  dialog, which the caller reports as no) skips that fact and the
     *  next proposal is still asked about. */
    internal fun promptSequentially(items: List<String>,
                                    ask: (String, (Boolean) -> Unit) -> Unit,
                                    save: (String) -> Unit, index: Int = 0) {
        if (index >= items.size) return
        ask(items[index]) { yes ->
            if (yes) save(items[index])
            promptSequentially(items, ask, save, index + 1)
        }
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
