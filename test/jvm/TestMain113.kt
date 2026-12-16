package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain113 — R1-C (full recheck, Dec 16): anonymous same-name
 *  blank-args tool-call repeats must not execute twice, while genuine
 *  parallel no-arg calls stay separate; stripHtml is linear-time on a
 *  hostile unterminated-tag page with unchanged normal output; Stop
 *  cancels a tool call that is already running (fork). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun names(a: ChatClient.ToolCallAccumulator): List<String> =
        a.accs.values.map { it.name + "|" + it.args.toString() }

    // 1. Name repeated before args arrive = ONE call (the double-execute
    // shape: blank {} dispatch + the real call).
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", false, 0, "web_search", "")
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        ck("r1c.1 name repeat then args is one call",
            names(a) == listOf("web_search|{\"q\":\"a\"}"), names(a).toString())
        // Repeat(s) blank, then args-only fragment: still one call.
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "", "{\"q\":\"a\"}")
        ck("r1c.2 blank repeats then args-only is one call",
            names(b) == listOf("web_search|{\"q\":\"a\"}"), names(b).toString())
    }

    // 2. Genuine parallel no-arg calls to the same tool stay separate.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_search", "")
        a.feed("", false, 0, "web_search", "")
        ck("r1c.3 two no-arg anon calls stay two",
            names(a) == listOf("web_search|", "web_search|"), names(a).toString())
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "web_search", "")
        ck("r1c.4 three no-arg anon calls stay three",
            names(b) == listOf("web_search|", "web_search|", "web_search|"),
            names(b).toString())
        // Pending repeats settle in order before a different call.
        val c = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        c.feed("", false, 0, "web_search", "")
        c.feed("", false, 0, "web_search", "")
        c.feed("", false, 0, "fetch_url", "{\"u\":\"x\"}")
        ck("r1c.5 pending repeats settle before a different call",
            names(c) == listOf("web_search|", "web_search|", "fetch_url|{\"u\":\"x\"}"),
            names(c).toString())
        // ... and before an identified call.
        val d = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        d.feed("", false, 0, "web_search", "")
        d.feed("", false, 0, "web_search", "")
        d.feed("call_1", false, 0, "fetch_url", "{\"u\":\"x\"}")
        ck("r1c.6 pending repeats settle before an id call",
            names(d) == listOf("web_search|", "web_search|", "fetch_url|{\"u\":\"x\"}"),
            names(d).toString())
    }

    // 3. Pre-existing shapes unchanged: complete-args parallel split and
    // mid-args name repeat.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", false, 0, "web_search", "{\"q\":\"b\"}")
        ck("r1c.7 complete-args parallel calls still split",
            names(a) == listOf("web_search|{\"q\":\"a\"}", "web_search|{\"q\":\"b\"}"),
            names(a).toString())
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_search", "{\"q\":")
        b.feed("", false, 0, "web_search", "\"a\"}")
        ck("r1c.8 mid-args repeat still continues",
            names(b) == listOf("web_search|{\"q\":\"a\"}"), names(b).toString())
    }

    // 4. stripHtml: normal output byte-identical to the old regex.
    ck("r1c.9 stripHtml normal tags",
        ToolKit.stripHtml("<p>Hello <b>world</b></p>") == " Hello  world  ",
        "[" + ToolKit.stripHtml("<p>Hello <b>world</b></p>") + "]")
    ck("r1c.10 stripHtml empty angle pair stays literal",
        ToolKit.stripHtml("a <> b") == "a <> b", ToolKit.stripHtml("a <> b"))
    ck("r1c.11 stripHtml unterminated tag stays literal",
        ToolKit.stripHtml("a <b") == "a <b", ToolKit.stripHtml("a <b"))
    ck("r1c.12 stripHtml nested angle brackets",
        ToolKit.stripHtml("<<x>>") == " >", "[" + ToolKit.stripHtml("<<x>>") + "]")
    ck("r1c.13 stripHtml entities still decode after stripping",
        ToolKit.stripHtml("&lt;b&gt; &amp; &quot;q&quot;") == "<b> & \"q\"",
        ToolKit.stripHtml("&lt;b&gt; &amp; &quot;q&quot;"))
    ck("r1c.14 stripHtml many normal tags",
        ToolKit.stripHtml("<p>x</p>".repeat(50_000)) == " x ".repeat(50_000))

    // 5. Hostile page: ~512 KB of "<a" with no ">" (the quadratic shape)
    // returns promptly and unchanged; the same with one closing ">" is
    // one giant tag.
    run {
        val hostile = "<a".repeat(256 * 1024)
        val t0 = System.currentTimeMillis()
        val out = ToolKit.stripHtml(hostile)
        val ms = System.currentTimeMillis() - t0
        ck("r1c.15 stripHtml hostile unterminated page is fast and literal",
            out == hostile && ms < 2_000, "ms=$ms len=" + out.length)
        ck("r1c.16 stripHtml giant single tag collapses to one space",
            ToolKit.stripHtml("<a".repeat(100_000) + ">") == " ")
    }

    // 6. Fork: Stop cancels a RUNNING tool call, not just the next one.
    run {
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        var cancelled = false
        Thread { Thread.sleep(120); stopped.set(true) }.start()
        val t0 = System.currentTimeMillis()
        val out = ToolKit.withTimeout(30_000,
            onCancel = { cancelled = true }, stop = { stopped.get() }) {
            Thread.sleep(5_000); "late"
        }
        val ms = System.currentTimeMillis() - t0
        ck("r1c.17 stop interrupts a running tool promptly",
            out == "error: stopped by user" && cancelled && ms < 2_000,
            "out=$out cancelled=$cancelled ms=$ms")
        // Stop already standing: the block never starts (no side effect).
        var ran = false
        val out2 = ToolKit.withTimeout(30_000, stop = { true }) { ran = true; "ran" }
        ck("r1c.18 standing stop never starts the tool",
            out2 == "error: stopped by user" && !ran, "out=$out2 ran=$ran")
        // Normal completion and plain timeout are unchanged.
        ck("r1c.19 withTimeout normal result unchanged",
            ToolKit.withTimeout(5_000, stop = { false }) { "ok" } == "ok")
        ck("r1c.20 withTimeout timeout unchanged",
            ToolKit.withTimeout(100, stop = { false }) {
                Thread.sleep(600); "late"
            }.contains("timed out"))
        // Stop pressed while the approval gate is up: the approved call
        // must not execute afterwards.
        var saves = 0
        val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = org.json.JSONArray().put(org.json.JSONObject()
            .put("id", "call_1").put("type", "function")
            .put("function", org.json.JSONObject().put("name", "save_memory")
                .put("arguments", "{\"fact\":\"x\"}")))
        val ctx = ToolKit.ToolCtx(saveMemory = { saves++; true })
        val gate = ToolKit.ApprovalGate { _, _ -> stopFlag.set(true); true }
        val (results, _) = ToolKit.runCalls(calls, HashMap(), ctx, gate, null,
            { stopFlag.get() })
        ck("r1c.21 stop during gate prevents execution",
            results == listOf("error: stopped by user") && saves == 0,
            "results=$results saves=$saves")
        // A normal round with stop wired but never pressed still runs.
        val calc = org.json.JSONArray().put(org.json.JSONObject()
            .put("id", "call_1").put("type", "function")
            .put("function", org.json.JSONObject().put("name", "calculator")
                .put("arguments", "{\"expression\":\"2+3\"}")))
        val (r2, _) = ToolKit.runCalls(calc, HashMap(), ToolKit.ToolCtx(),
            ToolKit.ApprovalGate { _, _ -> true }, null, { false })
        ck("r1c.22 normal tool round unaffected by stop wiring",
            r2.size == 1 && r2[0].contains("5"), r2.toString())
    }

    println("TestMain113 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
