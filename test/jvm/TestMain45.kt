package bd.desertfox.lightchat

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress

/** Phase B milestone c: the MCP client. A local HTTP server stands in for
 *  a Streamable-HTTP MCP server: initialize + session id, tools/list,
 *  tools/call (echo, an error tool), JSON and SSE responses, a 404 for a
 *  stale session (re-init + retry), and prune/disconnect. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL " + name) } }

    fun resp(ex: HttpExchange, code: Int, body: String, sessionId: String? = null,
             ct: String = "application/json") {
        if (sessionId != null) ex.responseHeaders.add("Mcp-Session-Id", sessionId)
        ex.responseHeaders.add("Content-Type", ct)
        val b = body.toByteArray()
        ex.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) ex.responseBody.write(b)
        ex.close()
    }

    fun sseWrap(r: JSONObject): String = "event: message\ndata: " + r.toString() + "\n\n"

    fun handle(ex: HttpExchange, sse: Boolean) {
        try {
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val j = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
            val method = j.optString("method")
            val id = if (j.has("id")) j.optLong("id") else -1L
            if (method == "initialize") {
                val r = JSONObject().put("jsonrpc", "2.0").put("id", id)
                    .put("result", JSONObject()
                        .put("protocolVersion", "2025-03-26")
                        .put("capabilities", JSONObject())
                        .put("serverInfo", JSONObject().put("name", "stub").put("version", "1.0")))
                resp(ex, 200, if (sse) sseWrap(r) else r.toString(), "sess-42",
                    if (sse) "text/event-stream" else "application/json")
                return
            }
            val sid = ex.requestHeaders.getFirst("Mcp-Session-Id")
            if (sid != "sess-42") { resp(ex, 404, "{\"error\":\"session not found\"}"); return }
            when (method) {
                "notifications/initialized" -> resp(ex, 202, "")
                "tools/list" -> {
                    val tools = JSONArray()
                        .put(JSONObject().put("name", "echo").put("description", "Echoes the text back")
                            .put("inputSchema", JSONObject().put("type", "object")
                                .put("properties", JSONObject().put("text", JSONObject().put("type", "string")))
                                .put("required", JSONArray().put("text"))))
                        .put(JSONObject().put("name", "boom").put("description", "Always fails")
                            .put("inputSchema", JSONObject()))
                    val r = JSONObject().put("jsonrpc", "2.0").put("id", id)
                        .put("result", JSONObject().put("tools", tools))
                    resp(ex, 200, if (sse) sseWrap(r) else r.toString(), null,
                        if (sse) "text/event-stream" else "application/json")
                }
                "tools/call" -> {
                    val name = j.optJSONObject("params")?.optString("name") ?: ""
                    val args = j.optJSONObject("params")?.optJSONObject("arguments") ?: JSONObject()
                    val r = JSONObject().put("jsonrpc", "2.0").put("id", id)
                    when (name) {
                        "echo" -> r.put("result", JSONObject().put("isError", false)
                            .put("content", JSONArray().put(JSONObject().put("type", "text")
                                .put("text", "ECHO:" + args.optString("text")))))
                        "boom" -> r.put("result", JSONObject().put("isError", true)
                            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "kaput"))))
                        else -> r.put("error", JSONObject().put("code", -32601).put("message", "no such tool"))
                    }
                    resp(ex, 200, if (sse) sseWrap(r) else r.toString(), null,
                        if (sse) "text/event-stream" else "application/json")
                }
                else -> {
                    val r = JSONObject().put("jsonrpc", "2.0").put("id", id)
                        .put("error", JSONObject().put("code", -32601).put("message", "bad method"))
                    resp(ex, 200, if (sse) sseWrap(r) else r.toString(), null,
                        if (sse) "text/event-stream" else "application/json")
                }
            }
        } catch (e: Exception) {
            try { resp(ex, 500, "stub error") } catch (e2: Exception) {}
        }
    }

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/mcp") { ex -> handle(ex, sse = false) }
    server.createContext("/sse") { ex -> handle(ex, sse = true) }
    server.executor = null
    server.start()
    val base = "http://127.0.0.1:" + server.address.port

    // ---- connect (JSON responses) ----
    val s1 = McpServer("srv1", "TestSvc", base + "/mcp", true)
    Store.settings.mcpServers.add(s1)
    ck("connect json", McpKit.connect("srv1") == "")
    ck("state connected", McpKit.status("srv1") == McpKit.STATE_CONNECTED)
    val tools = McpKit.tools()
    ck("two tools", tools.size == 2)
    ck("wire name", tools.any { it.api == "mcp_testsvc-srv1_echo" })
    ck("schema normalized", tools.first { it.name == "boom" }.schema.optString("type") == "object" &&
        tools.first { it.name == "boom" }.schema.has("properties"))

    // ---- defs + promptBlock carry MCP tools ----
    val defs = ToolKit.defs()
    var found = false
    for (i in 0 until defs.length())
        if (defs.optJSONObject(i)?.optJSONObject("function")?.optString("name") == "mcp_testsvc-srv1_echo") found = true
    ck("defs carry mcp", found)
    ck("promptBlock carries mcp", ToolKit.promptBlock().contains("mcp_testsvc-srv1_echo"))

    // ---- runCalls: native + MCP in one array, 1:1 results ----
    val calls = JSONArray()
    calls.put(JSONObject().put("id", "a").put("type", "function").put("function",
        JSONObject().put("name", "calculator").put("arguments", "{\"expression\":\"6*7\"}")))
    calls.put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_testsvc-srv1_echo").put("arguments", "{\"text\":\"hi\"}")))
    val r = ToolKit.runCalls(calls, gate = ToolKit.ApprovalGate { _, _ -> true })
    ck("mixed size", r.first.size == 2)
    ck("native ok", r.first[0] == "6*7 = 42")
    ck("mcp echo", r.first[1] == "ECHO:hi")
    ck("label", r.second.contains("mcp_testsvc-srv1_echo"))

    // ---- error tool: isError surfaces as "error: ..." ----
    val c2 = JSONArray().put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_testsvc-srv1_boom").put("arguments", "{}")))
    ck("mcp error", ToolKit.runCalls(c2, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0] == "error: kaput")

    // ---- unknown MCP name still errors ----
    val c3 = JSONArray().put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_testsvc-srv1_nope").put("arguments", "{}")))
    ck("mcp unknown", ToolKit.runCalls(c3, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0] == "error: unknown tool 'mcp_testsvc-srv1_nope'")

    // ---- stale session: server answers 404, client re-inits and retries ----
    // P1-76 r2: the request must have CARRIED a session id for the 404 to
    // count as stale, so the stale case simulates a stale (non-blank) id.
    val sess = McpKit.session("srv1")!!
    sess.sessionId = "sess-stale"
    val c4 = JSONArray().put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_testsvc-srv1_echo").put("arguments", "{\"text\":\"again\"}")))
    ck("stale retry", ToolKit.runCalls(c4, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0] == "ECHO:again")

    // P1-76 r2: a call sent with NO session id that 404s must NOT
    // reconnect-and-retry — a possibly-executed tools/call would repeat.
    sess.sessionId = ""
    val c6 = JSONArray().put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_testsvc-srv1_echo").put("arguments", "{\"text\":\"nope\"}")))
    ck("blank session no retry", ToolKit.runCalls(c6, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0].startsWith("error:"))
    sess.sessionId = "sess-42"

    // ---- SSE responses ----
    val s2 = McpServer("srv2", "SseSvc", base + "/sse", true)
    Store.settings.mcpServers.add(s2)
    ck("connect sse", McpKit.connect("srv2") == "")
    val c5 = JSONArray().put(JSONObject().put("id", "b").put("type", "function").put("function",
        JSONObject().put("name", "mcp_ssesvc-srv2_echo").put("arguments", "{\"text\":\"sse\"}")))
    ck("sse call", ToolKit.runCalls(c5, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0] == "ECHO:sse")

    // ---- unreachable server ----
    val s3 = McpServer("srv3", "DeadSvc", "http://127.0.0.1:1/mcp", true)
    Store.settings.mcpServers.add(s3)
    ck("connect dead errors", McpKit.connect("srv3").isNotEmpty())
    ck("dead state error", McpKit.status("srv3") == McpKit.STATE_ERROR)

    // ---- call on a disconnected server ----
    ck("call unconnected", McpKit.callTool("srv3", "echo", JSONObject())
        .startsWith("error: MCP server not connected"))

    // ---- disabled server drops its session on prune ----
    s1.enabled = false
    McpKit.prune()
    ck("prune drops", McpKit.session("srv1") == null)
    s1.enabled = true

    // ---- auth header flows through (a second client to the same endpoint) ----
    val s4 = McpServer("srv4", "AuthSvc", base + "/mcp", true, "Authorization", "Bearer tok123")
    Store.settings.mcpServers.add(s4)
    ck("connect auth", McpKit.connect("srv4") == "")

    // ---- wire names are connection-order independent ----
    val s5 = McpServer("dupA", "Twin", base + "/mcp", true)
    val s6 = McpServer("dupB", "Twin", base + "/mcp", true)
    Store.settings.mcpServers.add(s5)
    Store.settings.mcpServers.add(s6)
    ck("twinA connect", McpKit.connect("dupA") == "")
    ck("twinB connect", McpKit.connect("dupB") == "")
    val tA = McpKit.findTool("mcp_twin-dupa_echo")
    val tB = McpKit.findTool("mcp_twin-dupb_echo")
    ck("twin distinct", tA != null && tB != null && tA.serverId == "dupA" && tB.serverId == "dupB")
    ck("twinA reconnect stable", McpKit.connect("dupA") == "" &&
        McpKit.findTool("mcp_twin-dupa_echo") != null)
    Store.settings.mcpServers.removeAll { it.id == "dupA" || it.id == "dupB" }
    McpKit.prune()
    // ---- tool-call outcomes (Phase B d: chat card data) ----
    val outs = ArrayList<ToolKit.CallOutcome>()
    val c9 = JSONArray().put(JSONObject().put("function", JSONObject()
        .put("name", "calculator").put("arguments", "{\"expression\":\"2+2\"}")))
    ToolKit.runCalls(c9, HashMap(), ToolKit.ToolCtx(), ToolKit.ApprovalGate { _, _ -> true }, outs)
    ck("outcome ok", outs.size == 1 && outs[0].name == "calculator" && outs[0].allowed &&
        outs[0].args.contains("2+2") && outs[0].result.contains("4"))
    val outs2 = ArrayList<ToolKit.CallOutcome>()
    val c10 = JSONArray().put(JSONObject().put("function", JSONObject()
        .put("name", "save_memory").put("arguments", "{\"fact\":\"x\"}")))
    ToolKit.runCalls(c10, HashMap(), ToolKit.ToolCtx(), ToolKit.ApprovalGate { _, _ -> false }, outs2)
    ck("outcome denied", outs2.size == 1 && !outs2[0].allowed &&
        outs2[0].result == "error: tool use denied by user")
    // Msg round-trip carries the card (P0-2 mirror discipline)
    val mm = Msg("note", "x", 7L)
    mm.toolCalls = JSONArray().put(JSONObject().put("n", "calculator")
        .put("a", "(2+2)").put("ok", true).put("r", "4")).toString()
    val rt = Msg.from(JSONObject(mm.toJson().toString()))
    ck("msg toolCalls roundtrip", rt.toolCalls == mm.toolCalls)
    ck("twins pruned", McpKit.session("dupA") == null && McpKit.session("dupB") == null)

    println("TestMain45: " + pass + "/" + (pass + fail) + " passed")
    server.stop(0)
    if (fail > 0) kotlin.system.exitProcess(1)
}
