package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

/** P2 fork-only group (MCP/tools): the pure pieces — schema sanitisation,
 *  SSE event classification, deterministic wire names, the surrogate-safe
 *  caps, the Bengali tokeniser, the calculator cap and the MCP auth-header
 *  rekey on backup restore. */
private var fails = 0
private var total = 0
private fun ck(name: String, ok: Boolean, detail: String = "") {
    total++
    if (ok) println("PASS $name")
    else { fails++; println("FAIL $name ${if (detail.isNotEmpty()) "- " + detail else ""}") }
}

fun main() {
    // ---- normSchema: hostile passthrough shapes collapse to a clean
    //      object schema the function-calling format accepts ----
    val raw = JSONObject()
        .put("\$schema", "https://json-schema.org/draft/2020-12/schema")
        .put("type", JSONArray().put("object").put("null"))
        .put("additionalProperties", false)
        .put("oneOf", JSONArray())
        .put("title", "t")
        .put("properties", JSONObject()
            .put("q", JSONObject().put("type", "string").put("title", "Q")
                .put("description", "the query"))
            .put("n", JSONObject().put("type", JSONArray().put("integer").put("null")))
            .put("xs", JSONObject().put("type", "array")
                .put("items", JSONObject().put("type", "string").put("format", "date"))))
        .put("required", JSONArray().put("q").put("ghost").put("n"))
    val norm = McpKit.normSchema(raw)
    ck("schema top type object", norm.optString("type") == "object")
    ck("schema \$schema dropped", !norm.has("\$schema"))
    ck("schema oneOf dropped", !norm.has("oneOf"))
    ck("schema additionalProperties dropped", !norm.has("additionalProperties"))
    ck("schema title dropped", !norm.has("title"))
    val props = norm.optJSONObject("properties")!!
    ck("schema q keeps description", props.optJSONObject("q")?.optString("description") == "the query")
    ck("schema q drops title", props.optJSONObject("q")?.has("title") != true)
    ck("schema type array -> first non-null", props.optJSONObject("n")?.optString("type") == "integer")
    ck("schema array keeps sanitised items", props.optJSONObject("xs")?.optJSONObject("items")
        ?.optString("type") == "string")
    ck("schema required filtered to real props",
        norm.optJSONArray("required")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            == listOf("q", "n"))
    // a schema with NO properties at all still yields the object shape
    val bare = McpKit.normSchema(JSONObject().put("type", "string").put("maxLength", 5))
    ck("schema bare -> object shape",
        bare.optString("type") == "object" && bare.has("properties") && !bare.has("maxLength"))
    ck("schema null -> object shape", McpKit.normSchema(null).optString("type") == "object")

    // ---- sseClassify: response vs server request vs noise ----
    ck("sse result matching id -> match",
        McpKit.sseClassify(JSONObject().put("id", 5).put("result", JSONObject()), 5) == McpKit.CL_MATCH)
    ck("sse result other id -> ignore",
        McpKit.sseClassify(JSONObject().put("id", 5).put("result", JSONObject()), 6) == McpKit.CL_IGNORE)
    ck("sse result, notification caller -> match",
        McpKit.sseClassify(JSONObject().put("id", 5).put("result", JSONObject()), -1) == McpKit.CL_MATCH)
    ck("sse error -> match",
        McpKit.sseClassify(JSONObject().put("id", 7).put("error", JSONObject().put("code", 1)), 7) == McpKit.CL_MATCH)
    ck("sse server ping -> answer ping",
        McpKit.sseClassify(JSONObject().put("id", 3).put("method", "ping"), 9) == McpKit.CL_PING)
    ck("sse server request unknown -> error answer",
        McpKit.sseClassify(JSONObject().put("id", 3).put("method", "sampling/createMessage"), 9)
            == McpKit.CL_UNSUPPORTED)
    ck("sse notification -> ignore",
        McpKit.sseClassify(JSONObject().put("method", "notifications/progress"), 9) == McpKit.CL_IGNORE)

    // ---- assignWireNames: same input, same names, whatever the order ----
    fun tool(nm: String) = McpKit.Tool("srv-11111111", "Serv", nm, "", JSONObject(), "")
    val l1 = listOf(tool("z_search"), tool("a_fetch"), tool("mid"))
    val l2 = listOf(tool("mid"), tool("a_fetch"), tool("z_search"))
    McpKit.assignWireNames("srv-11111111", l1)
    McpKit.assignWireNames("srv-11111111", l2)
    val m1 = l1.associate { it.name to it.api }
    val m2 = l2.associate { it.name to it.api }
    ck("wire names order-independent", m1 == m2)
    ck("wire name shape", m1["z_search"] == "mcp_serv-srv-111_search" ||
        (m1["z_search"] ?: "").startsWith("mcp_"))
    val dup = listOf(tool("search"), tool("search"))
    McpKit.assignWireNames("srv-11111111", dup)
    ck("duplicate tool names still distinct",
        dup[0].api != dup[1].api && dup[1].api == dup[0].api + "_2")

    // ---- surrogate-safe truncation ----
    val em = "\uD83D\uDE00" // one emoji = one surrogate pair
    ck("safeTake backs off a split pair", ToolKit.safeTake("a" + em + "b", 2) == "a")
    ck("safeTake exact is exact", ToolKit.safeTake(em + em, 4) == em + em)
    ck("safeTake boundary keeps whole pair", ToolKit.safeTake(em + em, 3) == em)
    val cap = ToolKit.capped(em + em + em, 5)
    ck("capped never splits a pair", cap.startsWith(em + em) && cap.contains("[truncated"))
    ck("capped short text untouched", ToolKit.capped("hi", 10) == "hi")

    // ---- Bengali tokeniser keeps matras attached ----
    val tk = ToolKit.tokens("আমি কিরণ")
    ck("matra stays attached", tk.contains("কিরণ") && !tk.contains("ক") && !tk.contains("রণ"))
    ck("plain word tokenises", tk.contains("আমি"))
    val zwj = ToolKit.tokens("a\u200Cb")
    ck("ZWJ stays inside a token", zwj == setOf("a\u200Cb"))

    // ---- calculator: full answer survives the cap ----
    val calc = ToolKit.REGISTRY.first { it.name == "calculator" }
    ck("calculator cap widened", calc.resultCap >= 2_000)
    val out = calc.exec(JSONObject().put("expression", "(2+2)*3"), HashMap(), ToolKit.ToolCtx())
    ck("calculator still evaluates", out == "(2+2)*3 = 12")

    // ---- backup: MCP auth header re-encrypted for THIS device, undecryptable
    //      ciphertext reported, never silently dropped (fake vault backend,
    //      same pattern TestMain53 uses — the JVM has no keystore) ----
    val fake = object : KeyVault.Impl {
        override fun enc(s: String): String = "X" + s.reversed() + "X"
        override fun dec(s: String): String =
            if (s.startsWith("X") && s.endsWith("X") && s.length > 2)
                s.substring(1, s.length - 1).reversed()
            else throw IllegalArgumentException("not ours")
    }
    KeyVault.forceImpl(fake)
    // MCP servers live in Store.settings.mcpServers, the shape the real
    // backup walk reads (a top-level array was the old, never-fired path).
    val cfg = JSONObject()
        .put("settings", JSONObject()
            .put("mcpServers", JSONArray()
                .put(JSONObject().put("id", "m1").put("name", "Tools A")
                    .put("headerValue", "Bearer plain"))
                .put(JSONObject().put("id", "m2").put("name", "Tools B")
                    .put("headerValue", "enc1:notakeywillopenthis"))))
    val broken = ArrayList<String>()
    Backup.prepareConfig(cfg, broken)
    val msArr = cfg.optJSONObject("settings")!!.optJSONArray("mcpServers")!!
    val a = msArr.optJSONObject(0)!!
    val b = msArr.optJSONObject(1)!!
    ck("plain MCP header re-encrypted", a.optString("headerValue").startsWith("enc1:"))
    ck("plain MCP header round-trips", KeyVault.decrypt(a.optString("headerValue")) == "Bearer plain")
    // P0-4 contract: undecryptable ciphertext is EMPTIED and the owner is
    // reported in the broken list — never silently carried into the store.
    ck("foreign ciphertext emptied + reported",
        b.optString("headerValue") == "" && broken.any { it.contains("MCP server Tools B") })
    ck("foreign ciphertext reported", broken.any { it.contains("MCP server Tools B") })
    KeyVault.forceImpl(null)

    println("TestMain59: " + (total - fails) + "/" + total + " passed")
    if (fails > 0) exitProcess(1)
}
