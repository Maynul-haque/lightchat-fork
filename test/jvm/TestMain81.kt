package bd.desertfox.lightchat

import java.io.File

/** Muse residual Part D + Part E round 2 (Dec 15): D33 RagKit rankPages
 *  df word-boundary counting (+ main-side distinct), D50 ToolKit cut60/
 *  capped surrogate-safe cuts (main port), P2-E Deep Research arm rides the
 *  queued message (persisted deepArm + flush consume-only-on-start). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // ---- D33: rankPages df counts word-boundary hits, not substrings ----
    // "echo" is substring-only in segment 2 ("echoes echoy"); the old
    // substring df inflated its document frequency (3 of 5) and
    // underweighted it, ranking segment 3 (three plain "delta" hits) first.
    // Boundary-aware df (2 of 5) ranks segment 0 first.
    val segs = listOf("echo delta here", "echo filler", "echoes echoy",
        "delta delta delta more", "delta elsewhere")
    val r = RagKit.rankPages("echo delta", segs)
    ck("rankPages: boundary-aware df ranks the mixed segment first",
        r.firstOrNull() == 0, r.toString())
    ck("rankPages: substring-only segment gets no score",
        2 !in r, r.toString())
    val rDup = RagKit.rankPages("echo echo delta", segs)
    ck("rankPages: duplicate question terms dedupe to the same ranking",
        rDup == r, rDup.toString() + " vs " + r.toString())
    // substring-only term never pollutes: no segment matched -> empty
    ck("rankPages: substring-only matches yield no ranking",
        RagKit.rankPages("art", listOf("part one", "party time", "nothing")).isEmpty())

    // ---- D50: surrogate-safe label cuts ----
    val emo = "x".repeat(59) + "😀😀"   // 63 chars: take(60) would end on a lone high surrogate
    val c = ToolKit.cut60(emo)
    ck("cut60: surrogate pair never split",
        c.length == 59 && !c.last().isHighSurrogate() && !c.last().isLowSurrogate(),
        "len=" + c.length)
    ck("cut60: plain boundary cut keeps 60",
        ToolKit.cut60("a".repeat(60) + "😀").length == 60)
    ck("cut60: short string untouched", ToolKit.cut60("hello") == "hello")
    val big = "y".repeat(3999) + "😀" + "z".repeat(20)
    val capped = ToolKit.capped(big, 4000)
    ck("capped: 4000 boundary does not split a surrogate",
        !capped.startsWith("y".repeat(3999) + "\uD83D"), "head=" + capped.take(4002))
    ck("capped: short input passes through unchanged",
        ToolKit.capped("short", 4000) == "short")

    // ---- P2-E: deepArm rides the queued message (persisted) ----
    val m = Msg("user", "hi", 1L)
    m.queued = true
    m.deepArm = true
    val j = m.toJson()
    ck("deepArm: persisted with the queued row", j.optBoolean("deepArm", false))
    val back = Msg.from(j)
    ck("deepArm: round-trips through from()", back.deepArm && back.queued)
    val old = Msg.from(org.json.JSONObject("{\"role\":\"user\",\"content\":\"x\",\"ts\":1,\"queued\":true}"))
    ck("deepArm: old JSON without the field loads false", !old.deepArm)
    // deepEnabled semantics the flush relies on
    ck("deepEnabled: settings or arm turns deep on",
        WebSearch.deepEnabled(true, false) && WebSearch.deepEnabled(false, true) &&
        !WebSearch.deepEnabled(false, false))

    // ---- E: the arm must survive the REAL save path (snapshot -> JSON) ----
    val conv = Conversation("c1", "t", "p1", "m1", 1L, 2L,
        mutableListOf(m), "", false)
    val snap = Store.snapshotConversation(conv)
    ck("deepArm: snapshotConversation copies the arm",
        snap.messages[0].deepArm && snap.messages[0].queued)
    val snapJson = snap.toJson()
    val snapBack = Conversation.from(snapJson)
    ck("deepArm: survives snapshot -> toJson -> from (process-death path)",
        snapBack.messages[0].deepArm && snapBack.messages[0].queued)

    println("TestMain81 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    if (fails > 0) kotlin.system.exitProcess(1)
}
