package bd.desertfox.lightchat

import org.json.JSONObject

/** Muse residual C12: the LAN proxy's sampling params ride through.
 *  /v1/chat/completions and /v1/messages used to DROP the client's
 *  temperature / max_tokens / top_p / stop; the helpers now build an
 *  explicit params set (stop_sequences remaps to OpenAI's stop) that is
 *  applied to the upstream chat body AFTER the per-model params, so a
 *  client's explicit ask overrides the per-model defaults. The streamAuto /
 *  complete threading itself is device-side, covered by code review. */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // apiParamsFromOpenAI
    val po = ModelParams.apiParamsFromOpenAI(
        JSONObject("{\"temperature\":0.7,\"max_tokens\":512,\"top_p\":0.9,\"stop\":\"END\"}"))
    ck("openai params copied", po != null &&
        po!!.getDouble("temperature") == 0.7 && po.getInt("max_tokens") == 512 &&
        po.getDouble("top_p") == 0.9 && po.getString("stop") == "END")
    ck("openai no params -> null",
        ModelParams.apiParamsFromOpenAI(JSONObject("{\"model\":\"x\",\"messages\":[]}")) == null)
    val pn = ModelParams.apiParamsFromOpenAI(JSONObject("{\"temperature\":null,\"top_p\":0.5}"))
    ck("openai null temperature skipped", pn != null && !pn!!.has("temperature") && pn.getDouble("top_p") == 0.5)
    val pm = ModelParams.apiParamsFromOpenAI(JSONObject("{\"max_completion_tokens\":2048}"))
    ck("openai max_completion_tokens carried", pm != null && pm!!.getInt("max_completion_tokens") == 2048)

    // apiParamsFromAnthropic
    val pa = ModelParams.apiParamsFromAnthropic(
        JSONObject("{\"temperature\":0.5,\"max_tokens\":1024,\"stop_sequences\":[\"a\",\"b\"]}"))
    ck("anthropic params copied + stop_sequences remap", pa != null &&
        pa!!.getDouble("temperature") == 0.5 && pa.getInt("max_tokens") == 1024 &&
        pa.has("stop") && pa.getJSONArray("stop").length() == 2)
    ck("anthropic empty stop_sequences -> no stop key",
        ModelParams.apiParamsFromAnthropic(JSONObject("{\"stop_sequences\":[]}")) == null)
    ck("anthropic no params -> null",
        ModelParams.apiParamsFromAnthropic(JSONObject("{\"system\":\"s\",\"messages\":[]}")) == null)
    val pb = ModelParams.apiParamsFromAnthropic(JSONObject("{\"stop\":\"X\"}"))
    ck("anthropic bare stop carried", pb != null && pb!!.getString("stop") == "X")

    // applyApiParams: applied AFTER the per-model apply, client wins
    val body = JSONObject("{\"model\":\"m\",\"temperature\":1.0,\"messages\":[]}")
    ModelParams.applyApiParams(body, pa)
    ck("client params override per-model", body.getDouble("temperature") == 0.5 &&
        body.getInt("max_tokens") == 1024 && body.has("stop"))
    val before = body.toString()
    ModelParams.applyApiParams(body, null)
    ck("null params leave body alone", body.toString() == before)

    println("TestMain69 TOTAL: $total PASS ${total - fails} FAIL $fails")
    if (fails > 0) kotlin.system.exitProcess(1)
}
