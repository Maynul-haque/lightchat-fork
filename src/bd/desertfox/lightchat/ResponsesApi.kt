package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.2.7 item 24: the OpenAI Responses API (/v1/responses). A provider whose
 * agentMode is "codex" speaks this dialect — xingchiapi disabled
 * /v1/chat/completions (400: "本站已停用 /v1/chat/completions 接口，请改用
 * /v1/responses（Responses API），例如 Codex CLI") and only accepts the
 * Responses API that Codex CLI uses. Everything else (opencode,
 * claude-code, no agent mode) stays on /chat/completions.
 *
 * Shape: the chat-completions system message becomes the separate
 * `instructions` field; user/assistant messages become input items whose
 * content is typed blocks (input_text / output_text / input_image); the
 * stream is typed events (response.output_text.delta, response.completed,
 * response.failed) instead of choices deltas.
 */
object ResponsesApi {

    /** True when this provider's chat requests go to /responses. */
    fun uses(p: Provider): Boolean = p.agentMode == "codex"

    private fun inputText(s: String): JSONObject =
        JSONObject().put("type", "input_text").put("text", s)

    private fun outputText(s: String): JSONObject =
        JSONObject().put("type", "output_text").put("text", s)

    /** Chat-completions content (plain string, or the parts array
     *  Attachments.buildContent builds) → Responses content blocks. */
    private fun contentBlocks(c: Any?, assistant: Boolean): JSONArray {
        val out = JSONArray()
        if (c is String) {
            if (c.isNotBlank()) out.put(if (assistant) outputText(c) else inputText(c))
        } else if (c is JSONArray) {
            for (i in 0 until c.length()) {
                val part = c.optJSONObject(i) ?: continue
                when (part.optString("type")) {
                    "text" -> {
                        // P2-C#31: a JSON null text reached optString as the
                        // literal "null" and was sent as an input_text part.
                        val s = part.opt("text") as? String ?: ""
                        // P2-9: an assistant message's parts-array text was
                        // emitted as input_text (latent — no current caller,
                        // but wrong the day someone sends assistant parts).
                        if (s.isNotBlank())
                            out.put(if (assistant) outputText(s) else inputText(s))
                    }
                    "image_url" -> {
                        val url = (part.optJSONObject("image_url")?.opt("url") as? String)
                            ?.takeIf { it.isNotEmpty() } ?: (part.opt("image_url") as? String ?: "")
                        if (url.isNotEmpty())
                            // P2-C: an assistant image is output_image — the
                            // old code sent every image as input_image, which
                            // the API rejects inside an assistant item.
                            out.put(JSONObject().put("type",
                                if (assistant) "output_image" else "input_image")
                                .put("image_url", url))
                    }
                }
            }
        }
        return out
    }

    /** P2-B: a system message's content — the text of a parts array when it
     *  is one, the string itself otherwise. */
    private fun systemText(m: JSONObject): String {
        val c = m.opt("content") ?: return ""
        if (c is String) return c
        if (c is JSONArray) {
            val out = StringBuilder()
            for (i in 0 until c.length()) {
                val o = c.optJSONObject(i) ?: continue
                val t = o.opt("text") as? String ?: ""
                if (t.isNotBlank()) { if (out.isNotEmpty()) out.append('\n'); out.append(t) }
            }
            return out.toString()
        }
        return ""
    }

    /** Chat-completions messages (as historyJson builds them, tail included)
     *  → a Responses API request body. */
    /** Muse residual C31 r2 (Dec 15): org.json's optString turns an explicit
     *  JSON null into the literal string "null" — role/tool content/call ids/
     *  names built from a null field then shipped "null" upstream. Read
     *  request-side fields through this instead. */
    private fun jstr(j: JSONObject, k: String): String =
        if (j.isNull(k)) "" else j.optString(k, "")

    fun buildBody(model: String, messages: JSONArray): JSONObject {
        val ins = StringBuilder()
        val input = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            // P2-C: a blank role fell into the else branch and emitted an
            // input item with role "" — the API rejects that. Default to
            // user, which is what an unlabelled history entry means.
            val role = jstr(m, "role").ifBlank { "user" }
            when {
                // P2-B: a system message carrying a parts array (the vision
                // content shape) was stringified whole into instructions —
                // pull its text parts instead.
                role == "system" -> ins.append(systemText(m))
                // chat-completions tool results (the tool loop's tail) become
                // plain user input items; a tool_calls assistant shell with no
                // text carries nothing the Responses API can express, so skip.
                role == "tool" -> {
                    val s = jstr(m, "content")
                    val cid = jstr(m, "tool_call_id")
                    if (s.isNotBlank() && cid.isNotBlank())
                        // P2-C: proper function_call_output carrying the call's
                        // id — the old "[Tool result]" user text dropped the
                        // linkage, so a multi-call round could pair the wrong
                        // outputs with the wrong calls.
                        input.put(JSONObject().put("type", "function_call_output")
                            .put("call_id", cid).put("output", s))
                    else if (s.isNotBlank())
                        input.put(JSONObject().put("role", "user")
                            .put("content", JSONArray().put(inputText("[Tool result] " + s))))
                }
                else -> {
                    // P2-C: the assistant shell of a native tool round (the
                    // tail's tool_calls message) becomes function_call items —
                    // without them the model never saw its own calls.
                    val tcs = m.optJSONArray("tool_calls")
                    if (role == "assistant" && tcs != null && tcs.length() > 0) {
                        for (k in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(k) ?: continue
                            val fn = tc.optJSONObject("function") ?: continue
                            val nm = jstr(fn, "name")
                            if (nm.isBlank()) continue
                            input.put(JSONObject().put("type", "function_call")
                                .put("call_id",
                                    jstr(tc, "id").ifBlank { "call_" + (k + 1) })
                                .put("name", nm)
                                // batch-4 (item 31): a JSON null arguments
                                // value used to become the literal "null".
                                .put("arguments", (fn.opt("arguments") as? String) ?: "{}"))
                        }
                    }
                    val blocks = contentBlocks(m.opt("content"), role == "assistant")
                    if (blocks.length() > 0)
                        input.put(JSONObject().put("role", role).put("content", blocks))
                }
            }
        }
        val body = JSONObject()
            .put("model", model)
            .put("input", input)
            .put("stream", true)
            .put("store", false)
        // P2-C: empty instructions are rejected by some /responses relays —
        // the key is only sent when there is something to send.
        if (ins.isNotBlank()) body.put("instructions", ins.toString())
        return body
    }

    /** Text delta from a streaming event, or "" when the event carries none. */
    fun deltaOf(j: JSONObject): String = when (j.optString("type")) {
        "response.output_text.delta" -> {
            // P1-21: a literal JSON null delta must not stream the text "null".
            val d = j.opt("delta"); if (d is String) d else ""
        }
        // P2-C: a refusal delta IS user-visible answer text — the old code
        // dropped it, so a refusing model left an empty bubble.
        "response.refusal.delta" -> { val d = j.opt("delta"); if (d is String) d else "" }
        else -> ""
    }

    /** DeepThink: reasoning-summary text from a streaming event — the summary
     *  delta and the part-added event both carry text. "" for every other
     *  event type. deltaOf() stays unchanged. */
    fun reasoningDeltaOf(j: JSONObject): String = when (j.optString("type")) {
        // P1-21: JSON null is not a string.
        "response.reasoning_summary_text.delta" -> { val d = j.opt("delta"); if (d is String) d else "" }
        "response.reasoning_summary_part.added" -> { val p2 = j.optJSONObject("part")?.opt("text"); if (p2 is String) p2 else "" }
        // P2 part2 #21: raw reasoning-text stream (reasoning models that
        // expose it instead of a summary) — the delta only; the .done
        // event repeats the whole text and would double the card.
        "response.reasoning_text.delta" -> { val d = j.opt("delta"); if (d is String) d else "" }
        "response.reasoning_part.added" -> {
            val part = j.optJSONObject("part")
            val p2 = if (part?.optString("type") == "reasoning_text") part.opt("text") else null
            if (p2 is String) p2 else ""
        }
        else -> ""
    }

    /** DeepThink: all reasoning-summary text of a full response object (the
     *  200-with-JSON path), or "" when the response carries none. */
    fun summaryText(j: JSONObject): String {
        val resp = j.optJSONObject("response") ?: j
        val out = resp.optJSONArray("output") ?: return ""
        val sbt = StringBuilder()
        for (i in 0 until out.length()) {
            val it0 = out.optJSONObject(i) ?: continue
            if (it0.optString("type") != "reasoning") continue
            val parts = it0.optJSONArray("summary")
            if (parts != null) for (k in 0 until parts.length()) {
                val pp = parts.optJSONObject(k) ?: continue
                if (pp.optString("type") == "summary_text") {
                    // batch-4 (item 31): a JSON null text is not the string "null".
                    val t = pp.opt("text"); if (t is String) sbt.append(t)
                }
            }
            // P2 part2 #21: a reasoning item may carry raw text parts in
            // content[] instead of (or beside) summary[].
            val cparts = it0.optJSONArray("content")
            if (cparts != null && sbt.isEmpty()) for (k in 0 until cparts.length()) {
                val pp = cparts.optJSONObject(k) ?: continue
                if (pp.optString("type") == "reasoning_text") {
                    val t = pp.opt("text"); if (t is String) sbt.append(t)
                }
            }
        }
        return sbt.toString()
    }

    /** Error message from a failure event (response.failed / error), or null
     *  when the event is not a failure. */
    fun failMsg(j: JSONObject): String? = when (jstr(j, "type")) {
        "response.failed" ->
            j.optJSONObject("response")?.optJSONObject("error")?.let { jstr(it, "message") }
                ?.takeIf { it.isNotEmpty() } ?: "model failed"
        "error" -> jstr(j, "message").takeIf { it.isNotEmpty() } ?: "error"
        // P2-9: a reply that hit its cap arrives as response.incomplete —
        // the old code ignored it, so a truncated reply counted as success.
        "response.incomplete" ->
            "response incomplete" + (j.optJSONObject("response")
                ?.optJSONObject("incomplete_details")?.let { jstr(it, "reason") }
                ?.takeIf { it.isNotEmpty() }?.let { ": " + it } ?: "")
        else -> null
    }

    /** Full text of a completed response object (stream tail or the
     *  non-streaming body) — the safety net when no delta ever arrived. */
    fun completedText(j: JSONObject): String {
        val resp = j.optJSONObject("response") ?: j
        val out = StringBuilder()
        val items = resp.optJSONArray("output") ?: return ""
        for (i in 0 until items.length()) {
            val it0 = items.optJSONObject(i) ?: continue
            if (it0.optString("type") != "message") continue
            val parts = it0.optJSONArray("content") ?: continue
            for (k in 0 until parts.length()) {
                val p = parts.optJSONObject(k) ?: continue
                when (p.optString("type")) {
                    "output_text" -> { val t = p.opt("text"); if (t is String) out.append(t) }
                    // batch-4 (item 31): a refusal part is user-visible answer
                    // text too — the safety net returned "" for a refusal-only
                    // response and the caller read that as an empty reply.
                    "refusal" -> { val t = p.opt("refusal"); if (t is String) out.append(t) }
                }
            }
        }
        return out.toString()
    }
}
