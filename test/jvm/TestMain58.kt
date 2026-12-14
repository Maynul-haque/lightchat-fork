package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** Deep Research mode (owner request, fork): the pure pieces — the
 *  Settings-flag OR per-message-arm truth table and the deep-research
 *  system instruction. */
private var fails = 0
private var total = 0
private fun ck(name: String, ok: Boolean, detail: String = "") {
    total++
    if (ok) println("PASS $name")
    else { fails++; println("FAIL $name ${if (detail.isNotEmpty()) "- " + detail else ""}") }
}

fun main() {
    // ---- deepEnabled: the Settings toggle is a plain OR on top of the arm ----
    ck("deep off when both off", !WebSearch.deepEnabled(false, false))
    ck("deep on from setting alone", WebSearch.deepEnabled(true, false))
    ck("deep on from arm alone", WebSearch.deepEnabled(false, true))
    ck("deep on when both", WebSearch.deepEnabled(true, true))

    // ---- deepNudge: the armed instruction covers multi-search, page fetch,
    //      citations, the Sources list and graceful degradation ----
    val n = WebSearch.deepNudge()
    ck("nudge asks multi-angle searches", n.contains("web_search") && n.contains("connected search tools"))
    ck("nudge asks page fetches", n.contains("fetch_url"))
    ck("nudge asks numbered citations", n.contains("[1], [2]"))
    ck("nudge asks a Sources list", n.contains("Sources"))
    ck("nudge degrades gracefully", n.contains("keep going with what you have"))
    ck("nudge is ASCII prompt text", n.all { it.code < 128 }, "non-ascii present")

    // one-shot arming does not live in settings: deepEnabled(false, false)
    // must stay false even after an arm was consumed by the caller.
    ck("consumed arm reads off", !WebSearch.deepEnabled(false, false))

    println("TestMain58 TOTAL: $total PASS, $fails FAIL")
    exitProcess(if (fails > 0) 1 else 0)
}
