package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject

/** Round 2 P1 (Group A) regressions for the chat-core items 18-27:
 *  the pure seams the JVM suite can pin without a socket — null/array
 *  content must never render "null" (P1-21), the all-cooled chain gets a
 *  real last-resort attempt (P1-27), and a 429 on key 1 rotates to key 2
 *  (P1-26). Stream-side items (bounded SSE reads P1-18, stop-before-send
 *  P1-19, responses ceiling P1-20, refusal surface P1-22, truncation
 *  marker P1-23, tool-call id keying P1-24, combo parking P1-25) run on
 *  the mock-server suites and are pinned in code. */
object T50 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String) {
        if (c) { pass++; println("ok " + name) } else { fail++; println("FAIL " + name) }
    }

    fun run() {
        // P1-21: strOrEmpty
        ok(ChatClient.strOrEmpty(JSONObject("{\"content\": null}"), "content") == "",
            "P1-21 null content -> empty")
        ok(ChatClient.strOrEmpty(JSONObject("{\"content\": \"hi\"}"), "content") == "hi",
            "P1-21 string content passes")
        ok(ChatClient.strOrEmpty(JSONObject("{}"), "content") == "", "P1-21 missing key -> empty")
        ok(ChatClient.strOrEmpty(JSONObject("{\"content\": {\"a\":1}}"), "content") == "",
            "P1-21 object content -> empty")

        // P1-21: contentText joins multimodal arrays
        ok(ChatClient.contentText(null) == "", "P1-21 null object -> empty")
        ok(ChatClient.contentText(JSONObject("{\"content\": \"plain\"}")) == "plain",
            "P1-21 string passthrough")
        val arr = JSONArray().put(JSONObject().put("type", "text").put("text", "a"))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "x")))
            .put(JSONObject().put("type", "text").put("text", "b"))
        ok(ChatClient.contentText(JSONObject().put("content", arr)) == "a\nb",
            "P1-21 array content joins text parts")

        // P1-21: responses delta + thinking null-safe
        ok(ResponsesApi.deltaOf(JSONObject("{\"type\":\"response.output_text.delta\",\"delta\":null}")) == "",
            "P1-21 responses null delta -> empty")
        ok(ResponsesApi.deltaOf(JSONObject("{\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}")) == "hi",
            "P1-21 responses delta passes")
        ok(Thinking.pieceFromDelta(JSONObject("{\"reasoning_content\": null}")) == "",
            "P1-21 null reasoning -> empty")

        // P1-26: a failed key is skipped on the next pickKey
        val p = Provider("p50a", "T50A", "https://api.t50/v1", "key1")
        p.keys.add("key2"); p.keyUsed.add(0); p.keyDay.add(""); p.keyLabels.add(null)
        val cand = Router.Candidate(p, "m1")
        ok(Router.pickKey(p) == 0, "P1-26 fresh cursor starts at key 0")
        ok(Router.pickKey(p, setOf(0)) == 1, "P1-26 tried key 0 is skipped")

        // P1-26: a 429 on key 0 parks it and advances the cursor
        Router.cool(cand, "429 — rate limited", 0)
        ok(Router.pickKey(p) == 1, "P1-26 after 429 the next pickKey is key 1")
        ok(Router.keyAvailable(p), "P1-26 key 1 still available after key 0 429s")

        // P1-27: coolUntil/clearCool
        val p2 = Provider("p50b", "T50B", "https://api.t50/v1", "solo")
        val cand2 = Router.Candidate(p2, "m1")
        Router.cool(cand2, "5xx — busy", -1)
        ok(Router.isCool(cand2), "P1-27 candidate parked after a 5xx")
        ok(Router.coolUntil(cand2) > System.currentTimeMillis(), "P1-27 coolUntil in the future")
        Router.clearCool(cand2)
        ok(!Router.isCool(cand2), "P1-27 clearCool un-parks the candidate")
        ok(Router.coolUntil(cand2) == 0L, "P1-27 coolUntil 0 after clearCool")

        // P1-25: combo classification unchanged; retryable still moves on
        ok(ChatClient.comboOutcome("429 — rate limited", false, false) == "next", "P1-25 retryable -> next")
        ok(ChatClient.comboOutcome("400 — bad request", false, false) == "fail", "P1-25 hard error -> fail")
        ok(ChatClient.comboOutcome("429 — rate limited", false, true) == "fail", "P1-25 user stop -> fail")
        ok(ChatClient.comboOutcome("timeout", true, false) == "next", "P1-25 watchdog timeout -> next")

        println("TestMain50 TOTAL: " + pass + " PASS, " + fail + " FAIL")
        if (fail > 0) throw AssertionError(fail.toString() + " failures")
    }
}

fun main() {
    T50.run()
}
