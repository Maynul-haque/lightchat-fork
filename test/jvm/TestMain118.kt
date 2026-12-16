package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONObject

/** TestMain118 — P2 part2 group 1 (Dec 16): streaming core.
 *  #11 IncrementalSplit fed-hash verify (middle edit heals at doubling
 *  and at final, not never), #12 LiveText pinned bounds + symmetric
 *  equals, #13 idx/id merge order, #14 whitespace-only anon fragment,
 *  #15 incremental argsComplete, #21 reasoning_details[] +
 *  response.reasoning_text.delta. The Adapters final-paint hash-warm
 *  (#11/#16) is Android-view-bound (SpannableStringBuilder) and has no
 *  JVM surface — compile + code-read only. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // #11: a middle edit the head/tail windows miss must heal at the
    // next doubling verify (fed-region hash), not only at final.
    run {
        val inc = Markdown.IncrementalSplit()
        val head = "intro line\n"
        val a = head + "x".repeat(5000) + "\n"
        inc.blocks(a)
        // Same head/tail windows, edited middle, slightly longer: the
        // windows pass, the scanner still reflects the x's.
        // Edit beyond both fingerprint windows (head 64 / tail 256).
        val edited = a.substring(0, 2000) + "y".repeat(1000) +
            a.substring(3000) + "more\n"
        val b = inc.blocks(edited)
        ck("p2.11 slipped edit transient", b.toString().isNotEmpty())
        // Grow past doubling of the verified length: verify must fail
        // against the fed hash and cold re-split to the y's.
        val grown = edited + "z".repeat(6000) + "\nend"
        val g = inc.blocks(grown)
        val all = g.joinToString("\n") { it.text?.toString() ?: "" }
        ck("p2.11 doubling verify heals middle edit",
            all.contains("yyyy"), all.take(80))
        // Final paint after a slipped edit is exact too.
        val inc2 = Markdown.IncrementalSplit()
        inc2.blocks(a)
        val f = inc2.blocks(edited, final = true)
        val fall = f.joinToString("\n") { it.text?.toString() ?: "" }
        ck("p2.11 final verify heals middle edit",
            fall.contains("yyyy"), fall.take(80))
        // Plain append-only stream still equals split().
        val inc3 = Markdown.IncrementalSplit()
        var cur = ""
        for (piece in listOf("# Hi\n", "some **bold** text\n", "```kt\nval a = 1\n", "```\n", "tail")) {
            cur += piece
            val got = inc3.blocks(cur).joinToString("|") {
                (it.text?.toString() ?: it.code?.code?.toString() ?: "?")
            }
            val want = Markdown.split(cur).joinToString("|") {
                (it.text?.toString() ?: it.code?.code?.toString() ?: "?")
            }
            ck("p2.11 append stream equals split", got == want, "$got != $want")
        }
    }

    // #12: LiveText reads past the pinned length throw; equals is
    // symmetric (LiveText only), hashCode stays String-compatible.
    run {
        val inc = Markdown.IncrementalSplit()
        val snap = inc.blocks("hello world").last().text!!
        val snapStr = snap.toString()
        inc.blocks("hello world, much more text here")
        ck("p2.12 snapshot pinned", snap.toString() == snapStr && snap.length == snapStr.length)
        var threw = false
        try { snap[snap.length] } catch (e: IndexOutOfBoundsException) { threw = true }
        ck("p2.12 get past pinned length throws", threw)
        threw = false
        try { snap.subSequence(0, snap.length + 1) } catch (e: IndexOutOfBoundsException) { threw = true }
        ck("p2.12 subSequence past pinned length throws", threw)
        ck("p2.12 equals not claimed vs String", snap != snapStr && snapStr != snap)
        ck("p2.12 hashCode String-compatible", snap.hashCode() == snapStr.hashCode())
        val inc2 = Markdown.IncrementalSplit()
        val same = inc2.blocks("hello world").last().text!!
        ck("p2.12 LiveText equals LiveText", snap == same && same == snap)
    }

    // #13: idx prefix fragment + id suffix fragment merge in wire order.
    run {
        val acc = ChatClient.ToolCallAccumulator(setOf("web_search"))
        acc.feed("", true, 0, "web_search", "{\"q\":")
        acc.feed("call_1", true, 0, "", "\"a\"}")
        acc.feed("call_1", true, 0, "", "")
        val all = acc.accs.values.toList()
        ck("p2.13 idx/id merge one call", all.size == 1, "size=" + all.size)
        ck("p2.13 idx/id merge arg order",
            all.firstOrNull()?.args.toString() == "{\"q\":\"a\"}",
            all.firstOrNull()?.args.toString() ?: "none")
        // The reverse arrival (id prefix, idx suffix) still merges.
        val acc2 = ChatClient.ToolCallAccumulator(setOf("web_search"))
        acc2.feed("call_9", false, 0, "web_search", "{\"q\":")
        acc2.feed("", true, 0, "", "\"b\"}")
        acc2.feed("call_9", true, 0, "", "")
        val all2 = acc2.accs.values.toList()
        ck("p2.13 id/idx merge arg order",
            all2.size == 1 && all2[0].args.toString() == "{\"q\":\"b\"}",
            all2.joinToString { it.args.toString() })
    }

    // #14: whitespace-only fragment after a completed anon call is
    // dropped, not a nameless orphan that poisons the round.
    run {
        val acc = ChatClient.ToolCallAccumulator(setOf("web_search", "calculator"))
        acc.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        acc.feed("", false, 0, "", "  \n ")
        val all = acc.accs.values.toList()
        ck("p2.14 whitespace fragment no orphan",
            all.size == 1 && all[0].name == "web_search" &&
                all[0].args.toString() == "{\"q\":\"a\"}",
            all.joinToString { it.name + ":" + it.args })
        // Whitespace inside an incomplete call is kept (string content).
        val acc2 = ChatClient.ToolCallAccumulator(setOf("web_search"))
        acc2.feed("", false, 0, "web_search", "{\"q\":\"a")
        acc2.feed("", false, 0, "", " ")
        acc2.feed("", false, 0, "", "b\"}")
        val all2 = acc2.accs.values.toList()
        ck("p2.14 whitespace inside args kept",
            all2.size == 1 && all2[0].args.toString() == "{\"q\":\"a b\"}",
            all2.joinToString { it.args.toString() })
    }

    // #15: argsComplete behaviour through the accumulator — a same-name
    // re-announcement splits only after complete args; balanced-but-
    // invalid args never read complete; large args in many fragments
    // still complete exactly at the closing brace.
    run {
        val acc = ChatClient.ToolCallAccumulator(setOf("calculator"))
        acc.feed("", false, 0, "calculator", "{\"expression\":\"1+")
        acc.feed("", false, 0, "calculator", "2\"}")
        acc.feed("", false, 0, "calculator", "{\"expression\":\"3+4\"}")
        val all = acc.accs.values.toList()
        ck("p2.15 same-name split after complete args", all.size == 2,
            all.joinToString { it.args.toString() })
        val acc2 = ChatClient.ToolCallAccumulator(setOf("calculator"))
        acc2.feed("", false, 0, "calculator", "{,}")
        acc2.feed("", false, 0, "calculator", "")
        ck("p2.15 balanced-invalid not complete (no split)",
            acc2.accs.values.size == 1, "size=" + acc2.accs.values.size)
        val acc3 = ChatClient.ToolCallAccumulator(setOf("web_search"))
        val big = "{\"q\":\"" + "x".repeat(20000) + "\"}"
        var i = 0
        while (i < big.length) {
            val end = minOf(big.length, i + 997)
            // Name repeats on every fragment — the old quadratic shape.
            acc3.feed("", false, 0, "web_search", big.substring(i, end))
            i = end
        }
        val all3 = acc3.accs.values.toList()
        ck("p2.15 large fragmented args one call",
            all3.size == 1 && all3[0].args.toString() == big,
            "size=" + all3.size + " len=" + (all3.firstOrNull()?.args?.length ?: -1))
    }

    // #21: reasoning_details[] and response.reasoning_text.delta.
    run {
        val d = JSONObject("""{"reasoning_details":[
            {"type":"reasoning.summary","summary":"sum "},
            {"type":"reasoning.encrypted","data":"opaque"},
            {"type":"reasoning.text","text":"raw"}]}""")
        ck("p2.21 reasoning_details delta",
            Thinking.pieceFromDelta(d) == "sum raw", Thinking.pieceFromDelta(d))
        ck("p2.21 reasoning_details message",
            Thinking.fromMessage(d) == "sum raw", Thinking.fromMessage(d))
        val both = JSONObject("""{"reasoning":"plain","reasoning_details":[
            {"type":"reasoning.text","text":"dup"}]}""")
        ck("p2.21 plain reasoning wins, no double",
            Thinking.pieceFromDelta(both) == "plain", Thinking.pieceFromDelta(both))
        ck("p2.21 reasoning_text delta",
            ResponsesApi.reasoningDeltaOf(JSONObject(
                """{"type":"response.reasoning_text.delta","delta":"think"}""")) == "think")
        ck("p2.21 reasoning_text done not doubled",
            ResponsesApi.reasoningDeltaOf(JSONObject(
                """{"type":"response.reasoning_text.done","text":"think"}""")) == "")
        val full = JSONObject("""{"output":[{"type":"reasoning","content":[
            {"type":"reasoning_text","text":"full raw"}]}]}""")
        ck("p2.21 summaryText raw content parts",
            ResponsesApi.summaryText(full) == "full raw", ResponsesApi.summaryText(full))
    }

    println("TestMain118: $pass passed, $fail failed")
    if (fail > 0) exitProcess(1)
}
