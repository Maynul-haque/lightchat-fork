package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject

/** Phase B milestone b: the tool registry. Covers defs/promptBlock shape,
 *  runCalls 1:1 result alignment (P1-15), the REQUIRED-approval gate (a
 *  denial feeds the model "tool use denied by user"; approval runs the
 *  tool), ToolCtx wiring for read_memory/save_memory/search_documents,
 *  and the timeout + size-cap helpers. Offline tools only. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL " + name) } }
    fun call(name: String, args: String): JSONObject =
        JSONObject().put("id", "t" + name).put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args))
    fun calls(vararg cs: JSONObject): JSONArray { val a = JSONArray(); for (c in cs) a.put(c); return a }

    // ---- registry shape ----
    ck("reg seven", ToolKit.REGISTRY.size == 7)
    ck("reg known mirrors", ToolKit.KNOWN == ToolKit.REGISTRY.map { it.name })
    ck("reg names", ToolKit.KNOWN.toSet() == setOf(
        "web_search", "get_datetime", "calculator", "fetch_url",
        "search_documents", "read_memory", "save_memory"))
    ck("reg one required", ToolKit.REGISTRY.count { it.approval == ToolKit.Approval.REQUIRED } == 1)
    ck("reg save_memory required",
        ToolKit.REGISTRY.first { it.name == "save_memory" }.approval == ToolKit.Approval.REQUIRED)

    // ---- defs() + promptBlock() ----
    val defs = ToolKit.defs()
    ck("defs count", defs.length() == 7)
    var okDefs = true
    for (i in 0 until defs.length()) {
        val d = defs.optJSONObject(i)
        if (d == null) { okDefs = false; continue }
        if (d.optString("type") != "function") okDefs = false
        val fn = d.optJSONObject("function")
        if (fn == null) { okDefs = false; continue }
        if (fn.optString("name") !in ToolKit.KNOWN) okDefs = false
        if (fn.optJSONObject("parameters")?.optString("type") != "object") okDefs = false
        val props = fn.optJSONObject("parameters")?.optJSONObject("properties")
        if (fn.optString("name") == "save_memory" && props?.has("fact") != true) okDefs = false
        if (fn.optString("name") == "get_datetime" && props?.length() != 0) okDefs = false
    }
    ck("defs shape", okDefs)
    val pb = ToolKit.promptBlock()
    for (n in ToolKit.KNOWN) ck("pb has " + n, pb.contains(n))

    // ---- ToolCtx wiring ----
    val saved = ArrayList<String>()
    val ctx = ToolKit.ToolCtx(
        docPages = { listOf(
            ToolKit.ToolCtx.DocPage("report.pdf", 2, "The half-life of drug X is 6 hours."),
            ToolKit.ToolCtx.DocPage("report.pdf", 5, "Unrelated page about dosing schedules for nurses.")) },
        memories = { listOf("user prefers dark mode", "birthday is Jan 5") },
        saveMemory = { t -> saved.add(t); true })

    val r1 = ToolKit.runCalls(calls(call("read_memory", "{}")), ctx = ctx, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("read_memory lists", r1.first[0].contains("dark mode") && r1.first[0].contains("Jan 5"))

    val r2 = ToolKit.runCalls(calls(call("save_memory", "{\"fact\":\"likes tea\"}")),
        ctx = ctx, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("save_memory approved", saved == listOf("likes tea") && r2.first[0] == "Memory saved.")

    val r3 = ToolKit.runCalls(calls(call("save_memory", "{\"fact\":\"x\"}")),
        ctx = ctx, gate = ToolKit.ApprovalGate { _, _ -> false })
    ck("save_memory denied", r3.first[0] == "error: tool use denied by user" && saved.size == 1)

    val r4 = ToolKit.runCalls(calls(call("search_documents", "{\"query\":\"half-life of drug X\"}")), ctx = ctx, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("search_documents hit", r4.first[0].contains("report.pdf - page 2") &&
        r4.first[0].contains("half-life"))

    val emptyCtx = ToolKit.ToolCtx()
    val r5 = ToolKit.runCalls(calls(call("search_documents", "{\"query\":\"anything\"}")), ctx = emptyCtx, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("search_documents empty", r5.first[0] == "error: no documents attached in this chat")

    // ---- alignment: valid + malformed + unknown stay 1:1 (P1-15) ----
    val mixed = JSONArray()
    mixed.put(call("calculator", "{\"expression\":\"2+2\"}"))
    mixed.put("not an object")
    mixed.put(call("nope", "{}"))
    val r6 = ToolKit.runCalls(mixed, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("align size", r6.first.size == 3)
    ck("align calc", r6.first[0] == "2+2 = 4")
    ck("align malformed", r6.first[1] == "error: malformed tool call")
    ck("align unknown", r6.first[2] == "error: unknown tool 'nope'")

    // ---- bad args stay safe ----
    val r7 = ToolKit.runCalls(calls(call("calculator", "not json")), gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("bad args empty obj", r7.first[0] == "error: could not parse the expression")
    val r8 = ToolKit.runCalls(calls(call("save_memory", "{}")), ctx = ctx,
        gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("empty fact", r8.first[0] == "error: empty fact")
    val r9 = ToolKit.runCalls(calls(call("save_memory", "{\"fact\":\"" + "x".repeat(501) + "\"}")),
        ctx = ctx, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("long fact", r9.first[0] == "error: fact too long (max 500 chars)")

    // empty calls array still returns one error slot
    val r10 = ToolKit.runCalls(JSONArray(), gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("empty calls", r10.first.size == 1 && r10.first[0] == "error: no usable tool call")

    println("TestMain44: " + pass + "/" + (pass + fail) + " passed")
    if (fail > 0) kotlin.system.exitProcess(1)
}
