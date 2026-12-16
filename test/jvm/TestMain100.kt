package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain100 — Muse residual A24 r3 (Dec 16): the four remaining
 *  ToolCallAccumulator merge/orphan shapes — index-only slot reuse,
 *  same-tool parallel anon calls with blank args, args-only anon orphan
 *  after a completed call, index-then-id where the id acc exists. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun names(a: ChatClient.ToolCallAccumulator): List<String> =
        a.accs.values.map { it.name + "|" + it.args.toString() }

    // 1. Index-only slot reuse: two sequential calls both announced as
    // index 0 with no id are TWO calls; args must not concatenate.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", true, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", true, 0, "web_search", "{\"q\":\"b\"}")
        ck("a24r3.1 index-only slot reuse splits",
            names(a) == listOf(
                "web_search|{\"q\":\"a\"}", "web_search|{\"q\":\"b\"}"),
            names(a).toString())
        // Later index-only fragments follow the SECOND call.
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", true, 0, "web_search", "{\"q\":\"a\"}")
        b.feed("", true, 0, "web_search", "{\"q\":")
        b.feed("", true, 0, "", "\"b\"}")
        ck("a24r3.2 fragments after reuse land on the new call",
            names(b) == listOf(
                "web_search|{\"q\":\"a\"}", "web_search|{\"q\":\"b\"}"),
            names(b).toString())
        // A same-name final repeat with no args does not split.
        val c = ChatClient.ToolCallAccumulator(setOf("web_search"))
        c.feed("", true, 0, "web_search", "{\"q\":\"a\"}")
        c.feed("", true, 0, "web_search", "")
        ck("a24r3.3 same-name arg-less repeat does not split",
            names(c) == listOf("web_search|{\"q\":\"a\"}"), names(c).toString())
        // Mid-args name repeat still continues the same call.
        val d = ChatClient.ToolCallAccumulator(setOf("web_search"))
        d.feed("", true, 0, "web_search", "{\"q\":")
        d.feed("", true, 0, "web_search", "\"a\"}")
        ck("a24r3.4 mid-args repeat continues",
            names(d) == listOf("web_search|{\"q\":\"a\"}"), names(d).toString())
    }

    // 2. Same-tool parallel anon calls with blank first args: two no-arg
    // calls stay two calls.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_search", "")
        a.feed("", false, 0, "web_search", "")
        ck("a24r3.5 parallel no-arg anon calls stay separate",
            names(a) == listOf("web_search|", "web_search|"), names(a).toString())
        // Name-only announcement then args still attach to that call when
        // no second announcement intervenes.
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_search", "")
        b.feed("", false, 0, "", "{\"q\":\"a\"}")
        ck("a24r3.6 args after name-only announcement attach",
            names(b) == listOf("web_search|{\"q\":\"a\"}"), names(b).toString())
    }

    // 3. Args-only anon fragment after a completed anon call: orphan
    // opens a nameless acc, finished call untouched.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", false, 0, "", "{\"q\":\"orphan\"}")
        ck("a24r3.7 args-only orphan does not stale-attach",
            a.accs.size == 2 &&
                names(a).first() == "web_search|{\"q\":\"a\"}" &&
                a.accs.values.last().name.isEmpty() &&
                a.accs.values.last().args.toString() == "{\"q\":\"orphan\"}",
            names(a).toString())
        // Args-only continuation while args are incomplete still attaches.
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_search", "{\"q\":")
        b.feed("", false, 0, "", "\"a\"}")
        ck("a24r3.8 args-only continuation attaches mid-args",
            names(b) == listOf("web_search|{\"q\":\"a\"}"), names(b).toString())
    }

    // 4. Index-then-id where the id acc already exists: the idx acc
    // merges into the id acc instead of orphaning.
    run {
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", true, 0, "web_search", "{\"q\":")
        a.feed("call_9", false, 0, "web_search", "")
        a.feed("call_9", true, 0, "", "\"a\"}")
        ck("a24r3.9 idx acc merges into existing id acc",
            a.accs.size == 1 &&
                a.accs["id:call_9"]?.name == "web_search" &&
                a.accs["id:call_9"]?.args.toString() == "{\"q\":\"a\"}" &&
                a.accs["id:call_9"]?.id == "call_9",
            names(a).toString())
        // Both sides carrying args: idx args extend, never duplicate.
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", true, 0, "web_search", "{\"q\":\"a\"}")
        b.feed("call_1", false, 0, "web_search", "{\"q\":\"a\"}")
        b.feed("call_1", true, 0, "", "")
        ck("a24r3.10 identical idx/id args merge once",
            b.accs.size == 1 &&
                b.accs["id:call_1"]?.args.toString() == "{\"q\":\"a\"}",
            names(b).toString())
    }

    println("TestMain100 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
