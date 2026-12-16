package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** TestMain115 — R2-B (full recheck, Dec 16) P1-4: thinking must not leak
 *  into the answer. Reasoning-type content parts are skipped by
 *  contentText and surfaced separately by contentReasoning; inline
 *  <think>...</think> in string content splits to the thinking channel,
 *  including tags split across streaming deltas. Fork also pins P1-7
 *  (MCP SSE bounded line / EOF flush / answer-depth cap) and P1-10
 *  (deep arm spends only on a non-blank query). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // 1. contentText skips reasoning-type parts, keeps text/untyped.
    run {
        val arr = JSONArray()
            .put(JSONObject().put("type", "reasoning").put("text", "secret1"))
            .put(JSONObject().put("type", "text").put("text", "hello"))
            .put(JSONObject().put("type", "thinking").put("thinking", "secret2"))
            .put(JSONObject().put("type", "redacted_thinking").put("data", "x"))
            .put(JSONObject().put("text", "world"))
            .put(JSONObject().put("type", "summary_text").put("text", "secret3"))
            .put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "x")))
        val j = JSONObject().put("content", arr)
        ck("r2b.1 contentText skips reasoning parts",
            ChatClient.contentText(j) == "hello\nworld", ChatClient.contentText(j))
        ck("r2b.2 contentReasoning collects reasoning parts",
            ChatClient.contentReasoning(j) == "secret1\nsecret2\nsecret3",
            ChatClient.contentReasoning(j))
        val j2 = JSONObject().put("content", JSONArray()
            .put(JSONObject().put("type", "reasoning").put("reasoning", "r-field"))
            .put(JSONObject().put("type", "text").put("text", "a")))
        ck("r2b.3 contentReasoning reasoning field",
            ChatClient.contentReasoning(j2) == "r-field")
        ck("r2b.4 contentReasoning string content is empty",
            ChatClient.contentReasoning(JSONObject().put("content", "plain")) == "")
        ck("r2b.5 contentText string passthrough unchanged",
            ChatClient.contentText(JSONObject().put("content", "plain")) == "plain")
        ck("r2b.6 contentText reasoning-only array is empty",
            ChatClient.contentText(JSONObject().put("content", JSONArray()
                .put(JSONObject().put("type", "reasoning").put("text", "only")))) == "")
    }

    // 2. splitInline one-shot shapes.
    run {
        fun sp(s: String) = Thinking.splitInline(s)
        ck("r2b.7 paired think splits",
            sp("<think>plan</think>Answer") == ("Answer" to "plan"), sp("<think>plan</think>Answer").toString())
        ck("r2b.8 think mid-answer splits",
            sp("A<think>x</think>B") == ("AB" to "x"))
        ck("r2b.9 two blocks split",
            sp("<think>a</think>1<think>b</think>2") == ("12" to "ab"))
        ck("r2b.10 unterminated think is all thinking",
            sp("<think>never closed") == ("" to "never closed"))
        ck("r2b.11 stray close tag dropped, text stays answer",
            sp("hello</think>world") == ("helloworld" to ""))
        ck("r2b.12 no tags unchanged",
            sp("plain <b>bold</b> a<b") == ("plain <b>bold</b> a<b" to ""))
        ck("r2b.13 thinking tag is literal",
            sp("<thinking>not a block</thinking>") ==
                ("<thinking>not a block</thinking>" to ""))
        ck("r2b.14 case-insensitive tags",
            sp("<Think>plan</THINK>Answer") == ("Answer" to "plan"))
        ck("r2b.15 partial tag at end is literal answer",
            sp("answer <thi") == ("answer <thi" to ""))
        ck("r2b.16 empty think block",
            sp("<think></think>Answer") == ("Answer" to ""))
        ck("r2b.17 think with comparisons inside",
            sp("<think>a<b and c>d</think>ok") == ("ok" to "a<b and c>d"))
    }

    // 3. Streaming splitter: tags split across deltas never leak.
    run {
        fun stream(pieces: List<String>): Pair<String, String> {
            val sp = Thinking.InlineSplitter()
            var ans = ""
            var thk = ""
            for (p in pieces) {
                val r = sp.feed(p)
                ans += r.first; thk += r.second
            }
            val tail = sp.finish()
            return (ans + tail.first) to (thk + tail.second)
        }
        ck("r2b.18 open tag split across deltas",
            stream(listOf("<thi", "nk>secret</think>Answer")) == ("Answer" to "secret"))
        ck("r2b.19 close tag split across deltas",
            stream(listOf("<think>secret</thi", "nk>Answer")) == ("Answer" to "secret"))
        ck("r2b.20 char-by-char stream",
            stream("<think>plan</think>Answer".map { it.toString() }) ==
                ("Answer" to "plan"))
        ck("r2b.21 partial tag held back, not emitted",
            Thinking.InlineSplitter().feed("abc<thi").first == "abc")
        ck("r2b.22 held fragment resolves as literal",
            stream(listOf("a<thi", "ngs> b")) == ("a<things> b" to ""))
        ck("r2b.23 literal angle bracket across deltas",
            stream(listOf("x <", "div> y")) == ("x <div> y" to ""))
        ck("r2b.24 stream ends inside think",
            stream(listOf("<think>partial plan")) == ("" to "partial plan"))
        ck("r2b.25 stream ends on partial close tag",
            stream(listOf("<think>plan</thi")) == ("" to "plan</thi"))
        ck("r2b.26 answer before and after streamed think",
            stream(listOf("Hi ", "<think>hm</think>", "there")) ==
                ("Hi there" to "hm"))
        // Production delta shape: contentText(delta) pieces through the
        // splitter, reasoning array part routed separately.
        val deltas = listOf(
            JSONObject().put("content", "<think>step"),
            JSONObject().put("content", " one</think>The"),
            JSONObject().put("content", JSONArray()
                .put(JSONObject().put("type", "reasoning").put("text", "side"))
                .put(JSONObject().put("type", "text").put("text", " answer"))))
        val sp = Thinking.InlineSplitter()
        var ans = ""
        var thk = ""
        for (d in deltas) {
            val r = sp.feed(ChatClient.contentText(d))
            ans += r.first; thk += r.second
            thk += ChatClient.contentReasoning(d)
        }
        val tail = sp.finish()
        ans += tail.first; thk += tail.second
        ck("r2b.27 production delta shape",
            ans == "The answer" && thk == "step oneside", "ans=$ans thk=$thk")
    }


    // 4. Fork P1-7: bounded SSE line reader.
    run {
        fun reader(s: String) = java.io.PushbackReader(java.io.StringReader(s))
        val r1 = reader("one\r\ntwo\nthree\rfour")
        ck("r2b.28 sse lines crlf/lf/cr/unterminated",
            McpKit.readSseLine(r1, 100) == "one" &&
                McpKit.readSseLine(r1, 100) == "two" &&
                McpKit.readSseLine(r1, 100) == "three" &&
                McpKit.readSseLine(r1, 100) == "four" &&
                McpKit.readSseLine(r1, 100) == null)
        val r2 = reader("\n\n")
        ck("r2b.29 sse empty lines then eof",
            McpKit.readSseLine(r2, 100) == "" &&
                McpKit.readSseLine(r2, 100) == "" &&
                McpKit.readSseLine(r2, 100) == null)
        ck("r2b.30 sse line exactly at cap ok",
            McpKit.readSseLine(reader("12345\n"), 5) == "12345")
        var threw = false
        try { McpKit.readSseLine(reader("x".repeat(1000)), 10) }
        catch (e: IllegalStateException) { threw = true }
        ck("r2b.31 sse newline-less line over cap throws during read", threw)
        var threw2 = false
        try { McpKit.readSseLine(reader("123456\n"), 5) }
        catch (e: IllegalStateException) { threw2 = true }
        ck("r2b.32 sse line one over cap throws", threw2)
    }

    // 5. Fork P1-7: SSE stream loop — EOF flush, answers, cap.
    run {
        fun stream(body: String, reqId: Long = 7, cap: Int = 2_000_000) =
            McpKit.readSseStream(
                java.io.ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)),
                reqId, cap)
        val m1 = stream("data: {\"id\":7,\"result\":{\"ok\":true}}\n\n")
        ck("r2b.33 sse normal blank-line event matches",
            m1.match?.optJSONObject("result")?.optBoolean("ok") == true)
        val m2 = stream("data: {\"id\":7,\"result\":{\"ok\":true}}")
        ck("r2b.34 sse final unterminated event at eof matches",
            m2.match?.optJSONObject("result")?.optBoolean("ok") == true)
        val m3 = stream("data: {\"id\":7,\"result\":{\"ok\":true}}\n")
        ck("r2b.35 sse final event newline but no blank line matches",
            m3.match != null)
        val m4 = stream("data: {\"id\":9,\"result\":{}}\n\n" +
            "data: {\"id\":7,\"result\":{\"ok\":true}}\n\n")
        ck("r2b.36 sse wrong id ignored, ours matches",
            m4.match?.optLong("id") == 7L)
        val m5 = stream("data: {\"id\":3,\"method\":\"ping\"}\n\n" +
            "data: {\"id\":7,\"result\":{}}\n\n")
        ck("r2b.37 sse ping collected as answer",
            m5.answers.size == 1 && m5.answers[0].optLong("id") == 3L &&
                m5.answers[0].has("result") && m5.match != null)
        val m6 = stream("data: {\"id\":4,\"method\":\"sampling/createMessage\"}\n\n" +
            "data: {\"id\":7,\"result\":{}}\n\n")
        ck("r2b.38 sse unsupported method answered -32601",
            m6.answers.size == 1 &&
                m6.answers[0].optJSONObject("error")?.optInt("code") == -32601)
        val many = StringBuilder()
        for (i in 1..7) many.append("data: {\"id\":").append(i)
            .append(",\"method\":\"ping\"}\n\n")
        many.append("data: {\"id\":7,\"result\":{}}\n\n")
        ck("r2b.39 sse answers capped at 5",
            stream(many.toString()).answers.size == 5)
        val m7 = stream("data: " + "x".repeat(5000), cap = 100)
        ck("r2b.40 sse over-cap line bounded, no match", m7.match == null)
        val m8 = stream("event: message\ndata: {\"id\":7,\"result\":{}}\n\n")
        ck("r2b.41 sse event line ignored, data matches", m8.match != null)
        ck("r2b.42 answer depth cap",
            McpKit.answerDepthAllowed(0) && McpKit.answerDepthAllowed(2) &&
                !McpKit.answerDepthAllowed(3) && !McpKit.answerDepthAllowed(10) &&
                McpKit.MCP_ANSWER_DEPTH_CAP == 3)
    }

    // 6. Fork P1-10: arm spends only on a non-blank query.
    run {
        ck("r2b.43 deep arm spends on text",
            WebSearch.deepArmSpends(true, "query"))
        ck("r2b.44 deep arm kept on blank",
            !WebSearch.deepArmSpends(true, "") &&
                !WebSearch.deepArmSpends(true, "   "))
        ck("r2b.45 no arm, no spend",
            !WebSearch.deepArmSpends(false, "query") &&
                !WebSearch.deepArmSpends(false, ""))
    }

    println("TestMain115 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
