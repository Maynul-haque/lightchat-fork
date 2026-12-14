package bd.desertfox.lightchat

/**
 * Wishlist item 34: auto context compression for long chats.
 *
 * Pure logic only (no Android calls, no network) so the JVM suite can test
 * every rule. The caller (MainActivity, on its worker thread) runs the one
 * summary call; CompKit decides whether one is needed, what to fold in, and
 * what the final sent history looks like.
 *
 * The agents' "compress at 80% of the context window" rule is emulated with
 * a character budget: LightChat's free providers never expose the model's
 * real context window and in-app token counts are estimates, so characters
 * (about 4 per token) are the honest proxy.
 */
object CompKit {
    /** Default budget: ~80% of an assumed ~8k-token window. 0 = off. */
    const val DEFAULT_BUDGET = 24_000
    /** The newest messages always ride verbatim. */
    const val TAIL_KEEP = 4
    /** Re-summarize only after this many new uncovered characters pile up —
     *  free providers are slow, so extra summary calls stay rare. */
    const val RESUMMARY_CHARS = 3_000
    /** Cap on the stored summary text itself. */
    const val SUMMARY_CAP = 6_000
    /** Cap per message inside the summary transcript, so one pasted essay
     *  cannot blow the summary request up on its own. */
    const val TRANSCRIPT_MSG_CAP = 8_000
    // P1-39: total budget for the summary request's transcript section —
    // the per-message cap alone let many large turns push the summary
    // request itself into the hundreds of KB.
    const val TRANSCRIPT_TOTAL_CAP = 120_000

    /** Rolling state, persisted per chat (Conversation.compSummary/compThrough). */
    data class State(val summary: String, val through: Int)

    /** Only real conversation turns take part; note/error rows are UI-only. */
    fun chatOnly(history: List<Msg>): List<Msg> =
        history.filter { it.role == "user" || it.role == "assistant" }

    fun totalChars(msgs: List<Msg>): Int = msgs.sumOf { it.content.length }

    fun overBudget(history: List<Msg>, budget: Int): Boolean =
        budget > 0 && totalChars(chatOnly(history)) > budget

    private fun tailStart(msgs: List<Msg>): Int = (msgs.size - TAIL_KEEP).coerceAtLeast(0)

    /** Characters between what the summary already covers and the kept tail. */
    fun pendingChars(history: List<Msg>, state: State?): Int {
        val msgs = chatOnly(history)
        val ts = tailStart(msgs)
        val start = (state?.through ?: 0).coerceIn(0, ts)
        return totalChars(msgs.subList(start, ts))
    }

    /** A summary call is due: over budget AND (no summary yet, or enough
     *  uncovered characters since the last one). */
    fun needsSummary(history: List<Msg>, state: State?, budget: Int): Boolean =
        overBudget(history, budget) && pendingChars(history, state) >= RESUMMARY_CHARS

    /** The turns the next summary call folds in: the uncovered middle. */
    fun middleMsgs(history: List<Msg>, state: State?): List<Msg> {
        val msgs = chatOnly(history)
        val ts = tailStart(msgs)
        val start = (state?.through ?: 0).coerceIn(0, ts)
        return if (start >= ts) emptyList() else msgs.subList(start, ts)
    }

    /** Where the summary now reaches: everything before the kept tail. */
    fun coveredThrough(history: List<Msg>): Int = tailStart(chatOnly(history))

    /** Final sent history under compaction: the first user message and the
     *  kept tail, verbatim. The summary itself rides in the system prompt. */
    fun keptMsgs(history: List<Msg>): List<Msg> {
        val msgs = chatOnly(history)
        if (msgs.isEmpty()) return emptyList()
        val out = ArrayList<Msg>()
        msgs.firstOrNull { it.role == "user" }?.let { out.add(it) }
        val ts = tailStart(msgs)
        for (m in msgs.subList(ts, msgs.size)) if (!out.contains(m)) out.add(m)
        return out
    }

    /** System-prompt block that carries the summary. */
    fun summaryBlock(summary: String): String =
        "\n\n[Earlier conversation, compressed. This summary stands in for the older turns:]\n" + summary

    /** The user turn sent to the summarizer: previous summary + new turns.
     *  P1-39: the transcript section now has a TOTAL budget — turns are
     *  taken from the newest side until it is spent, so the oldest turns
     *  trim first and the newest are always kept. Per-message cap and the
     *  summary format are unchanged. */
    fun summarizePrompt(history: List<Msg>, prev: State?): String =
        summarizePlan(history, prev).first

    /** P1-70: the plan behind a summary call — the prompt plus how far it
     *  ACTUALLY reaches. An over-budget transcript trims turns from the old
     *  side; marking them covered anyway used to erase them from every
     *  later summary. The covered boundary is the oldest turn the request
     *  really includes; anything older stays uncovered for the next call. */
    fun summarizePlan(history: List<Msg>, prev: State?): Pair<String, Int> {
        val msgs = chatOnly(history)
        val ts = tailStart(msgs)
        val start = (prev?.through ?: 0).coerceIn(0, ts)
        val head = StringBuilder()
        if (prev != null && prev.summary.isNotBlank())
            head.append("Summary so far:\n").append(prev.summary).append("\n\n")
        head.append("New conversation turns:\n")
        val tail = StringBuilder()
            .append("\nWrite ONE updated summary of the whole conversation so far, under 500 words.")
            .append(" Keep: what the user is trying to do, decisions made, names, numbers,")
            .append(" file paths and code identifiers, errors and their fixes, and anything unresolved.")
            .append(" Plain text only, no preamble.")
        var budget = TRANSCRIPT_TOTAL_CAP - head.length - tail.length
        val middle = if (start >= ts) emptyList<Msg>() else msgs.subList(start, ts)
        val kept = ArrayList<Msg>()
        var oldestKept = -1
        for (i in middle.indices.reversed()) {
            val cost = minOf(middle[i].content.length, TRANSCRIPT_MSG_CAP) + 2
            if (cost > budget) break
            budget -= cost
            kept.add(middle[i])
            oldestKept = start + i
        }
        for (i in kept.indices.reversed())
            head.append('[').append(kept[i].role).append("] ")
                .append(kept[i].content.take(TRANSCRIPT_MSG_CAP)).append('\n')
        head.append(tail)
        return head.toString() to (if (kept.isEmpty()) start else oldestKept)
    }

    /** P1-70: where a summary call built on [prev] actually reaches. */
    fun summarizeCoveredThrough(history: List<Msg>, prev: State?): Int =
        summarizePlan(history, prev).second
}
