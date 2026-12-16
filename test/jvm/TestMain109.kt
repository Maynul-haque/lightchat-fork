package bd.desertfox.lightchat

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.net.InetSocketAddress
import kotlin.system.exitProcess

/** TestMain109 — C12 r4 (Dec 16): sampling-param validation is no
 *  longer porous — bounded integer token cap, non-empty string stop
 *  elements (both spellings), applyApiParams validates a hand-built
 *  set too, and the 5xx non-streaming fallback carries the client's
 *  params end to end. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        // (a) huge / float max_tokens
        val huge = ModelParams.apiParamsFromOpenAI(
            JSONObject("{\"max_tokens\":1e20}"))
        ck("c12r4 max_tokens 1e20 dropped", huge == null, "$huge")
        val overCap = ModelParams.apiParamsFromOpenAI(
            JSONObject("{\"max_tokens\":1000001}"))
        ck("c12r4 max_tokens over cap dropped", overCap == null, "$overCap")
        val atCap = ModelParams.apiParamsFromOpenAI(
            JSONObject("{\"max_tokens\":1000000}"))
        ck("c12r4 max_tokens at cap kept as int",
            atCap != null && atCap.opt("max_tokens") is Int &&
                atCap.optInt("max_tokens") == 1_000_000, "$atCap")
        val floatTok = ModelParams.apiParamsFromOpenAI(
            JSONObject("{\"max_tokens\":512.0}"))
        ck("c12r4 max_tokens 512.0 emitted as integer 512",
            floatTok != null && floatTok.opt("max_tokens") is Int &&
                floatTok.optInt("max_tokens") == 512 &&
                !floatTok.toString().contains("512.0"), "$floatTok")
        val fracTok = ModelParams.apiParamsFromOpenAI(
            JSONObject("{\"max_tokens\":512.5}"))
        ck("c12r4 fractional max_tokens dropped", fracTok == null, "$fracTok")
        val hugeAnth = ModelParams.apiParamsFromAnthropic(
            JSONObject("{\"max_tokens\":1e20}"))
        ck("c12r4 anthropic max_tokens 1e20 dropped", hugeAnth == null)

        // (b) stop element types, both spellings
        ck("c12r4 stop [42,null] dropped",
            ModelParams.apiParamsFromOpenAI(
                JSONObject("{\"stop\":[42,null]}")) == null)
        ck("c12r4 stop empty string dropped",
            ModelParams.apiParamsFromOpenAI(
                JSONObject("{\"stop\":\"\"}")) == null)
        ck("c12r4 stop array with empty element dropped",
            ModelParams.apiParamsFromOpenAI(
                JSONObject("{\"stop\":[\"END\",\"\"]}")) == null)
        ck("c12r4 stop string array kept",
            ModelParams.apiParamsFromOpenAI(
                JSONObject("{\"stop\":[\"END\",\"STOP\"]}"))
                ?.optJSONArray("stop")?.length() == 2)
        ck("c12r4 stop_sequences [42,null] dropped",
            ModelParams.apiParamsFromAnthropic(
                JSONObject("{\"stop_sequences\":[42,null]}")) == null)
        ck("c12r4 stop_sequences strings kept",
            ModelParams.apiParamsFromAnthropic(
                JSONObject("{\"stop_sequences\":[\"a\",\"b\"]}"))
                ?.optJSONArray("stop")?.length() == 2)

        // (c) applyApiParams validates a hand-built set (defense in
        // depth), chat and Responses shapes.
        val dirty = JSONObject()
            .put("temperature", 9.0).put("max_tokens", 1e20)
            .put("top_p", 2.0).put("stop", org.json.JSONArray("[42,null]"))
            .put("top_k", 40)
        val body = JSONObject()
        ModelParams.applyApiParams(body, dirty, responses = false)
        ck("c12r4 applyApiParams refuses hand-built invalid set",
            body.length() == 0, "$body")
        val dirtyR = JSONObject().put("temperature", 0.5)
            .put("max_tokens", 512.0).put("stop", "END")
        val bodyR = JSONObject()
        ModelParams.applyApiParams(bodyR, dirtyR, responses = true)
        ck("c12r4 responses apply validates + integer cap",
            bodyR.optDouble("temperature") == 0.5 &&
                bodyR.opt("max_output_tokens") is Int &&
                bodyR.optInt("max_output_tokens") == 512 &&
                !bodyR.has("max_tokens") && !bodyR.has("stop"), "$bodyR")
        val dirtyR2 = JSONObject().put("max_tokens", 1e20)
        val bodyR2 = JSONObject()
        ModelParams.applyApiParams(bodyR2, dirtyR2, responses = true)
        ck("c12r4 responses apply drops huge cap", bodyR2.length() == 0)

        // (d) end to end: streaming attempt gets a 500, the
        // non-streaming fallback must carry the same client params.
        val bodies = ArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val text = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            synchronized(bodies) { bodies.add(text) }
            val streaming = JSONObject(text).optBoolean("stream", false)
            val (code, payload) = if (streaming)
                500 to "{\"error\":{\"message\":\"boom\"}}"
            else
                200 to "{\"choices\":[{\"message\":{\"role\":\"assistant\"," +
                    "\"content\":\"fallback hello\"}}]," +
                    "\"usage\":{\"total_tokens\":9}}"
            val bytes = payload.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val p = Provider("c12r4p", "C12R4",
                "http://127.0.0.1:" + server.address.port + "/v1", "k",
                mutableListOf("m1"))
            val params = ModelParams.apiParamsFromOpenAI(JSONObject(
                "{\"temperature\":0.7,\"max_tokens\":512,\"stop\":\"END\"}"))
            var doneText: String? = null
            var errText: String? = null
            ChatClient.streamChat(p, "m1", "sys",
                listOf(Msg("user", "hi", 1L)), StopFlag(),
                onDelta = {}, onDone = { t, _ -> doneText = t },
                onError = { m, _ -> errText = m },
                apiParams = params)
            ck("c12r4 fallback completed", doneText == "fallback hello",
                "done=$doneText err=$errText")
            ck("c12r4 two attempts (stream then fallback)",
                bodies.size == 2, "bodies=${bodies.size}")
            if (bodies.size == 2) {
                val first = JSONObject(bodies[0])
                val second = JSONObject(bodies[1])
                ck("c12r4 streaming body carried params",
                    first.optBoolean("stream") &&
                        first.optDouble("temperature") == 0.7 &&
                        first.optInt("max_tokens") == 512 &&
                        first.optString("stop") == "END", bodies[0])
                ck("c12r4 5xx fallback body carried params",
                    !second.optBoolean("stream") &&
                        second.optDouble("temperature") == 0.7 &&
                        second.optInt("max_tokens") == 512 &&
                        second.optString("stop") == "END", bodies[1])
            }
        } finally {
            server.stop(0)
        }
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain109 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
