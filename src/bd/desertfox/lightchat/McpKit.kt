package bd.desertfox.lightchat

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.create
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Phase B: MCP (Model Context Protocol) client over Streamable HTTP.
 *  Pure Kotlin + OkHttp + org.json: the initialize handshake, tools/list
 *  and tools/call, session-id tracking, JSON and SSE responses, and one
 *  re-initialize + retry when a server has dropped our session. Servers
 *  live in Store.settings.mcpServers; live sessions here, keyed by server
 *  id. A connect() runs on a worker thread and never on the UI thread. */
object McpKit {
    const val PROTOCOL_VERSION = "2025-03-26"
    private const val CLIENT_NAME = "LightChat"
    const val STATE_IDLE = "idle"
    const val STATE_CONNECTING = "connecting"
    const val STATE_CONNECTED = "connected"
    const val STATE_ERROR = "error"

    private class McpErr(message: String) : Exception(message)

    /** One MCP tool of one server, as it will be offered to the model.
     *  [api] is the wire name: "mcp_<server>-<id8>_<tool>", derived from
     *  the server's stable id (never connection order), so a reconnect
     *  never renames a tool and two servers can both expose "search". */
    class Tool(val serverId: String, val serverName: String, val name: String,
               val desc: String, val schema: JSONObject, var api: String)

    /** Live state of one server connection. */
    class Session internal constructor(val serverId: String) {
        @Volatile var state: String = STATE_IDLE
        @Volatile var sessionId: String = ""
        @Volatile var lastError: String = ""
        @Volatile var connectedAt: Long = 0
        internal val tools = ArrayList<Tool>()
        internal fun snapshotTools(): List<Tool> = synchronized(tools) { ArrayList(tools) }
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val ids = AtomicLong(1)
    // P1-75: response-body cap for MCP posts — a hostile or broken server
    // cannot stream unbounded bytes into memory.
    private const val MCP_BODY_CAP = 2_000_000
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        // P1-76: no redirects — a 3xx would otherwise carry the server's
        // auth header to whatever host it redirects to.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** The configured server (a snapshot of settings — never edited here). */
    fun server(id: String): McpServer? = Store.settings.mcpServers.firstOrNull { it.id == id }

    fun session(id: String): Session? = sessions[id]
    fun status(id: String): String = sessions[id]?.state ?: STATE_IDLE
    fun statusText(id: String): String {
        val s = sessions[id] ?: return "not connected"
        return when (s.state) {
            STATE_CONNECTED -> "connected, " + s.snapshotTools().size + " tool(s)"
            STATE_CONNECTING -> "connecting…"
            STATE_ERROR -> "error: " + s.lastError
            else -> "not connected"
        }
    }

    /** Every tool of every connected, enabled server (cached; no network). */
    fun tools(): List<Tool> =
        sessions.values.filter { it.state == STATE_CONNECTED }.flatMap { it.snapshotTools() }

    fun findTool(api: String): Tool? = tools().firstOrNull { it.api == api }

    private fun sessionFor(id: String): Session = sessions.computeIfAbsent(id) { Session(it) }

    /** Drops sessions of servers that are gone from the settings or off. */
    fun prune() {
        val alive = HashSet<String>()
        val ss = Store.settings
        for (s in ss.mcpServers) if (s.enabled) alive.add(s.id)
        for (id in sessions.keys) if (id !in alive) sessions.remove(id)?.let {
            it.state = STATE_IDLE; it.sessionId = ""
            synchronized(it.tools) { it.tools.clear() }
        }
    }

    fun disconnect(id: String) {
        sessions.remove(id)?.let { s ->
            s.state = STATE_IDLE; s.sessionId = ""
            synchronized(s.tools) { s.tools.clear() }
        }
    }

    /** Connects (or re-connects) one server: initialize handshake, then
     *  tools/list. Blocking; call from a worker thread. "" on success,
     *  else the error text (also stored in the session). */
    fun connect(serverId: String): String {
        val srv = server(serverId) ?: return "no such server"
        if (!srv.enabled) { disconnect(serverId); return "server is off" }
        val sess = sessionFor(serverId)
        synchronized(sess) {
            sess.state = STATE_CONNECTING
            sess.lastError = ""
            sess.sessionId = ""
            try {
                val init = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
                    .put("method", "initialize")
                    .put("params", JSONObject()
                        .put("protocolVersion", PROTOCOL_VERSION)
                        .put("capabilities", JSONObject())
                        .put("clientInfo", JSONObject()
                            .put("name", CLIENT_NAME).put("version", BuildInfo.VERSION_NAME)))
                val o1 = post(srv, "", init, 25)
                if (o1.err != null) throw McpErr(o1.err)
                val res = o1.res
                if (res == null) throw McpErr("no initialize result")
                sess.sessionId = o1.sessionId
                TraceLog.log("mcp", srv.name + ": server " +
                    (res.optJSONObject("serverInfo")?.optString("name") ?: "?") +
                    " protocol " + res.optString("protocolVersion", "?"))
                // The initialized notification closes the handshake; a
                // server that does not want it answers 202, never an error.
                val note = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
                post(srv, sess.sessionId, note, 10)
                val list = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
                    .put("method", "tools/list").put("params", JSONObject())
                val o2 = post(srv, sess.sessionId, list, 30)
                if (o2.err != null) throw McpErr(o2.err)
                val arr = o2.res?.optJSONArray("tools") ?: JSONArray()
                val parsed = ArrayList<Tool>()
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val n = t.optString("name").trim()
                    if (n.isEmpty()) continue
                    parsed.add(Tool(serverId, srv.name, n, t.optString("description"),
                        normSchema(t.optJSONObject("inputSchema")), ""))
                }
                assignWireNames(parsed)
                synchronized(sess.tools) { sess.tools.clear(); sess.tools.addAll(parsed) }
                sess.state = STATE_CONNECTED
                sess.connectedAt = System.currentTimeMillis()
                TraceLog.log("mcp", srv.name + " connected, " + parsed.size + " tools")
                return ""
            } catch (e: Exception) {
                sess.state = STATE_ERROR
                sess.lastError = (e.message ?: e.javaClass.simpleName).take(300)
                TraceLog.log("mcp", srv.name + " connect failed: " + sess.lastError)
                return sess.lastError
            }
        }
    }

    /** Calls one MCP tool. Blocking; the ToolKit loop already wraps it in
     *  its own timeout, so a hung server cannot hang a round. A stale
     *  session (server restarted) gets one re-initialize and retry. */
    fun callTool(serverId: String, toolName: String, args: JSONObject): String {
        val srv = server(serverId) ?: return "error: MCP server no longer configured"
        val sess = sessions[serverId]
        if (sess == null || sess.state != STATE_CONNECTED)
            return "error: MCP server not connected (connect it in Settings > MCP servers)"
        return try {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
                .put("method", "tools/call")
                .put("params", JSONObject().put("name", toolName).put("arguments", args))
            val o = post(srv, sess.sessionId, body, 125)
            if (o.err != null) {
                // P1-76: only a real 404 (expired session) earns the
                // reconnect-and-retry — the old "session" substring match
                // retried on any error text that happened to mention it.
                val stale = o.err.contains("HTTP 404")
                if (!stale) throw McpErr(o.err)
                val c = connect(serverId)
                if (c.isNotEmpty()) throw McpErr("reconnect failed: " + c)
                val s2 = sessions[serverId]
                if (s2 == null) throw McpErr("reconnect failed")
                val o2 = post(srv, s2.sessionId, body, 125)
                if (o2.err != null) throw McpErr(o2.err)
                format(o2.res)
            } else format(o.res)
        } catch (e: Exception) {
            "error: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** MCP tool result content -> one text string for the model. */
    internal fun format(res: JSONObject?): String {
        if (res == null) return "error: empty MCP response"
        val isError = res.optBoolean("isError", false)
        val sb = StringBuilder()
        val c = res.optJSONArray("content")
        if (c != null) for (i in 0 until c.length()) {
            val p = c.optJSONObject(i) ?: continue
            if (sb.isNotEmpty()) sb.append("\n")
            when (p.optString("type")) {
                "text" -> sb.append(p.optString("text"))
                "image" -> sb.append("[image data returned; this client shows text only]")
                "resource" -> sb.append("[resource ").append(
                    p.optJSONObject("resource")?.optString("uri") ?: "").append("]")
                else -> sb.append(p.toString().take(200))
            }
        }
        if (sb.isEmpty()) {
            val sc = res.optJSONObject("structuredContent")
            if (sc != null) sb.append(sc.toString())
        }
        if (sb.isEmpty()) sb.append("(no output)")
        return if (isError) "error: " + sb.toString() else sb.toString()
    }

    // ---------- wire protocol ----------

    private class RpcOut(val res: JSONObject?, val err: String?, val sessionId: String)

    /** One JSON-RPC POST. A request (id >= 0) expects a result or error
     *  object, as JSON or wrapped in an SSE data line; a notification
     *  (id < 0) only needs an accepted POST. */
    private fun post(srv: McpServer, sessionId: String, body: JSONObject,
                     readSec: Long): RpcOut {
        val req = Request.Builder().url(srv.url)
            .header("Accept", "application/json, text/event-stream")
            .post(create("application/json".toMediaType(), body.toString()))
        if (sessionId.isNotBlank()) req.header("Mcp-Session-Id", sessionId)
        if (srv.headerName.isNotBlank() && srv.headerValue.isNotBlank())
            req.header(srv.headerName.trim(), srv.headerValue)
        val client = http.newBuilder().readTimeout(readSec, TimeUnit.SECONDS).build()
        client.newCall(req.build()).execute().use { r ->
            val sid = r.header("Mcp-Session-Id") ?: ""
            val ct = r.header("Content-Type") ?: ""
            // P1-75: bounded read — at most MCP_BODY_CAP bytes.
            val txt = try {
                val inp = r.body?.byteStream()
                if (inp == null) ""
                else {
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = inp.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > MCP_BODY_CAP) break
                        buf.write(chunk, 0, n)
                    }
                    buf.toString("UTF-8")
                }
            } catch (e: Exception) { "" }
            if (r.code == 202 || txt.isBlank())
                return if (r.isSuccessful) RpcOut(null, null, sid)
                else RpcOut(null, "HTTP " + r.code, sid)
            if (!r.isSuccessful)
                return RpcOut(null, "HTTP " + r.code +
                    (if (txt.isNotBlank()) ": " + txt.take(300) else ""), sid)
            if (ct.contains("text/event-stream"))
                return fromSse(txt, body.optLong("id", -1), sid)
            val j = try { JSONObject(txt) } catch (e: Exception) {
                return RpcOut(null, "invalid JSON response: " + txt.take(120), sid) }
            return unpack(j, body.optLong("id", -1), sid)
        }
    }

    /** Pulls the message for our request id out of an SSE body: each event
     *  is one or more "data:" lines followed by a blank line. */
    private fun fromSse(txt: String, reqId: Long, sid: String): RpcOut {
        val events = ArrayList<JSONObject>()
        val data = StringBuilder()
        fun flush() {
            if (data.isNotEmpty()) {
                val j = try { JSONObject(data.toString()) } catch (e: Exception) { null }
                if (j != null) events.add(j)
                data.setLength(0)
            }
        }
        for (raw in txt.split("\n")) {
            val l = raw.trimEnd('\r')
            when {
                l.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append("\n")
                    data.append(l.removePrefix("data:").trimStart())
                }
                l.isEmpty() -> flush()
            }
        }
        flush()
        var match: JSONObject? = null
        for (e in events) if (reqId >= 0 && e.optLong("id", Long.MIN_VALUE) == reqId) { match = e; break }
        if (match == null) match = events.firstOrNull { it.has("result") || it.has("error") }
        if (match == null) return RpcOut(null, "no response in SSE stream", sid)
        return unpack(match, reqId, sid)
    }

    private fun unpack(j: JSONObject, reqId: Long, sid: String): RpcOut {
        val e = j.optJSONObject("error")
        if (e != null) return RpcOut(null,
            e.optString("message", "JSON-RPC error " + e.optInt("code", 0)), sid)
        val res = j.optJSONObject("result")
        if (reqId >= 0 && res == null) return RpcOut(null, "no result in response", sid)
        return RpcOut(res, null, sid)
    }

    // ---------- names + schemas ----------

    /** JSON-Schema passthrough with the guards the OpenAI format needs:
     *  always {"type":"object", properties:{...}}. */
    internal fun normSchema(sch: JSONObject?): JSONObject {
        val s = sch ?: JSONObject()
        val out = JSONObject()
        for (k in s.keys()) out.put(k, s.opt(k))
        if (out.optString("type").isBlank()) out.put("type", "object")
        if (!out.has("properties")) out.put("properties", JSONObject())
        return out
    }

    private fun slug(s: String): String {
        val sb = StringBuilder()
        for (ch in s.lowercase()) {
            if (ch in 'a'..'z' || ch in '0'..'9') sb.append(ch)
            else if (sb.isNotEmpty() && sb.last() != '_') sb.append('_')
        }
        var r = sb.toString().trim('_')
        if (r.isEmpty()) r = "srv"
        return r.take(24)
    }

    /** Wire names derive deterministically from each server's stable id —
     *  never from connection order — so a reconnect can never rename a
     *  tool: mcp_<server>-<id8>_<tool>; _2, _3… appear only when one
     *  server repeats a tool name. */
    private fun assignWireNames(parsed: List<Tool>) {
        val used = HashSet<String>()
        for (t in parsed) {
            var base = "mcp_" + slug(t.serverName).take(12) + "-" +
                t.serverId.trim().lowercase().take(8) + "_" + slug(t.name).take(20)
            if (base.length > 60) base = base.take(60)
            var api = base
            var n = 2
            while (api in used) { api = base + "_" + n; n++ }
            used.add(api)
            t.api = api
        }
    }
}
