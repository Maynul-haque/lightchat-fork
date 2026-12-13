package bd.desertfox.lightchat

/** P0-2: the save snapshot mirrors every persisted field. A fully-populated
 *  Msg + Conversation goes snapshot -> toJson -> from; every field that
 *  toJson()/from() persist must survive. Memory-only fields stay out. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }

    val att = Att("a1", "pic.jpg", "image/jpeg", "x", 10, "image")
    val user = Msg("user", "hello", 1L, 0, mutableListOf(att))
    user.queued = true
    user.srcs.add("Title One\u0001https://a.example/1")
    val asst = Msg("assistant", "the reply", 2L, 42)
    asst.partial = true
    asst.thinking = "reasoning text"
    // Phase B (d): the tool-call card is persisted and must mirror.
    asst.toolCalls = "[{\"n\":\"calculator\",\"a\":\"(2+2)\",\"ok\":true,\"r\":\"4\"}]"
    asst.srcs.add("Title Two\u0001https://b.example/2")
    val c = Conversation("cid", "title", "pid", "mid", 3L, 4L,
        mutableListOf(user, asst), "fid", true)
    c.compSummary = "rolling summary"
    c.compThrough = 5
    c.compRetryAt = 999L
    c.lastServedModel = "prov/model"

    val snap = Store.snapshotConversation(c)
    val round = Conversation.from(snap.toJson())

    ck("id", round.id == "cid")
    ck("title", round.title == "title")
    ck("providerId", round.providerId == "pid")
    ck("modelId", round.modelId == "mid")
    ck("createdAt", round.createdAt == 3L)
    ck("updatedAt", round.updatedAt == 4L)
    ck("folderId", round.folderId == "fid")
    ck("pinned", round.pinned)
    ck("compSummary", round.compSummary == "rolling summary")
    ck("compThrough", round.compThrough == 5)
    ck("compRetryAt (was dropped in v1.4.6)", round.compRetryAt == 999L)
    ck("lastServedModel (was dropped in v1.4.6)", round.lastServedModel == "prov/model")
    ck("two messages", round.messages.size == 2)

    val ru = round.messages[0]
    ck("user role/content", ru.role == "user" && ru.content == "hello")
    ck("user queued", ru.queued)
    ck("user srcs", ru.srcs.size == 1 && ru.srcs[0] == user.srcs[0])
    ck("user atts", ru.atts.size == 1 && ru.atts[0].id == "a1")

    val ra = round.messages[1]
    ck("assistant role/content", ra.role == "assistant" && ra.content == "the reply")
    ck("assistant tokens", ra.tokens == 42)
    ck("assistant partial (was dropped in v1.4.6)", ra.partial)
    ck("assistant thinking (was dropped in v1.4.6)", ra.thinking == "reasoning text")
    ck("assistant toolCalls (Phase B d)", ra.toolCalls == asst.toolCalls)
    ck("assistant srcs", ra.srcs.size == 1 && ra.srcs[0] == asst.srcs[0])

    // memory-only UI state must NOT ride the snapshot round trip
    asst.thinkOpen = true
    asst.thinkSecs = 7
    val snap2 = Store.snapshotConversation(c)
    val round2 = Conversation.from(snap2.toJson())
    ck("thinkOpen stays memory-only", round2.messages[1].thinkOpen == null)
    ck("thinkSecs stays memory-only", round2.messages[1].thinkSecs == 0)

    // P0-5: model-controlled recursion caps — no StackOverflowError.
    ck("calc: nested-paren flood rejected", ToolKit.Calc.eval("(".repeat(200) + "1" + ")".repeat(200)) == null)
    ck("calc: unary sign flood rejected", ToolKit.Calc.eval("-".repeat(500)) == null)
    ck("calc: over-long input rejected", ToolKit.Calc.eval("1+".repeat(400) + "1") == null)
    ck("calc: normal expression unchanged", ToolKit.Calc.eval("2+3*4") == "14")
    ck("calc: normal parens unchanged", ToolKit.Calc.eval("(1+2)*4") == "12")
    val big = (1..5000).joinToString(" ") { "**a**" }
    ck("docx: 5000 bold segments export, no crash", DocxWriter.build("t\n$big").isNotEmpty())
    ck("docx: normal doc unchanged", DocxWriter.build("# T\nhello **b** world").isNotEmpty())

    println("TestMain34 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
