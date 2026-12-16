package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

/** TestMain119 — P2 part2 group 2 (Dec 16): tool/MCP live UI + logs.
 *  #17 MCP edit reconnect decision, #18 live card onStart/onCall for
 *  running/denied/skipped/unknown, #22 TraceLog clear-generation gate,
 *  #30 logs per-section caps. #19 (round-2 thinking), #20 (expanded
 *  state/adapter reuse), #24 (empty-state cleanup) and #34 (manifest
 *  configChanges) are Android-view-bound — compile + code-read only. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun call(name: String, args: String): JSONObject = JSONObject()
        .put("id", "c_" + name).put("type", "function")
        .put("function", JSONObject().put("name", name).put("arguments", args))
    fun calls(vararg cs: JSONObject): JSONArray {
        val a = JSONArray(); for (c in cs) a.put(c); return a
    }

    // #17: name-only edit keeps the session; URL/header edits reconnect.
    ck("p2.17 name-only no reconnect",
        !McpKit.editNeedsReconnect("https://x/mcp", "Authorization", "Bearer k",
            "https://x/mcp", "Authorization", "Bearer k"))
    ck("p2.17 url change reconnects",
        McpKit.editNeedsReconnect("https://x/mcp", "", "",
            "https://y/mcp", "", ""))
    ck("p2.17 header value change reconnects",
        McpKit.editNeedsReconnect("https://x/mcp", "Authorization", "Bearer a",
            "https://x/mcp", "Authorization", "Bearer b"))
    ck("p2.17 header wipe reconnects",
        McpKit.editNeedsReconnect("https://x/mcp", "Authorization", "Bearer a",
            "https://x/mcp", "", ""))

    // #18: onStart before execution, onCall for every settled outcome.
    run {
        val events = ArrayList<String>()
        val r = ToolKit.runCalls(
            calls(call("calculator", "{\"expression\":\"1+2\"}"),
                  call("no_such_tool", "{}")),
            gate = ToolKit.ApprovalGate { _, _ -> true },
            onStart = { events.add("start:" + it.name + ":" + it.result) },
            onCall = { events.add("done:" + it.name + ":" + it.allowed) })
        ck("p2.18 running shown before result",
            events.firstOrNull()?.startsWith("start:calculator:running") == true,
            events.joinToString())
        ck("p2.18 executed settles via onCall",
            events.contains("done:calculator:true"), events.joinToString())
        ck("p2.18 unknown settles via onCall",
            events.contains("done:no_such_tool:false"), events.joinToString())
        ck("p2.18 results stay 1:1", r.first.size == 2, r.first.joinToString())
    }
    run {
        // Denied (REQUIRED approval): start fires, settle carries denied.
        val events = ArrayList<String>()
        ToolKit.runCalls(
            calls(call("save_memory", "{\"fact\":\"x\"}")),
            gate = ToolKit.ApprovalGate { _, _ -> false },
            onStart = { events.add("start:" + it.name) },
            onCall = { events.add("done:" + it.name + ":" + it.allowed + ":" + it.result) })
        ck("p2.18 denied shown live",
            events.size == 2 && events[0] == "start:save_memory" &&
                events[1].startsWith("done:save_memory:false"),
            events.joinToString())
    }
    run {
        // Skipped past the round cap + malformed: both settle via onCall.
        val many = JSONArray()
        repeat(ToolKit.MAX_CALLS_PER_ROUND + 1) {
            many.put(call("calculator", "{\"expression\":\"1\"}"))
        }
        many.put(JSONObject().put("id", "bad"))
        val dones = ArrayList<ToolKit.CallOutcome>()
        ToolKit.runCalls(many, gate = ToolKit.ApprovalGate { _, _ -> true },
            onCall = { dones.add(it) })
        ck("p2.18 skipped settles via onCall",
            dones.any { it.result.startsWith("skipped") }, dones.joinToString { it.result })
        ck("p2.18 malformed settles via onCall",
            dones.any { it.result.contains("malformed") }, dones.joinToString { it.result })
        ck("p2.18 every call settles exactly once",
            dones.size == ToolKit.MAX_CALLS_PER_ROUND + 2, "dones=" + dones.size)
    }

    // #22: a write stamped before Clear is dropped after it.
    run {
        val g = TraceLog.ClearGate()
        val before = g.stamp()
        ck("p2.22 fresh stamp alive", g.alive(before))
        g.clear()
        ck("p2.22 pre-clear stamp dead", !g.alive(before))
        ck("p2.22 post-clear stamp alive", g.alive(g.stamp()))
    }

    // #30: per-section caps keep crash/trace/newest, drop oldest lines.
    run {
        val crash = "C".repeat(50_000) + "CRASH-END"
        val trace = "T".repeat(90_000) + "TRACE-END"
        val errs = "E".repeat(40_000) + "ERR-END"
        val lines = (1..2000).map { "line-" + it + " " + "x".repeat(40) }
        // lines[0] is newest in this fixture.
        val out = logsDisplayText(crash, trace, errs, lines)
        ck("p2.30 crash newest end kept", out.contains("CRASH-END"))
        ck("p2.30 trace newest end kept", out.contains("TRACE-END"))
        ck("p2.30 errors newest end kept", out.contains("ERR-END"))
        ck("p2.30 newest log line kept", out.contains("line-1 "))
        ck("p2.30 oldest log lines dropped", !out.contains("line-2000 "))
        ck("p2.30 total bounded", out.length <= 210_000, "len=" + out.length)
        ck("p2.30 empty sections",
            logsDisplayText("", "", "", emptyList()) == "(no log entries)")
    }

    println("TestMain119: $pass passed, $fail failed")
    if (fail > 0) exitProcess(1)
}
