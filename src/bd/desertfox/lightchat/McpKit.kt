package bd.desertfox.lightchat

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.create
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        // P2 fork-only: the protocol version the server actually answered
        // initialize with — echoed back on every later request and carried in
        // the Mcp-Protocol-Version header a strict server may require.
        @Volatile var protoVer: String = PROTOCOL_VERSION
        // P2 fork-only: a disconnect or server delete marks the session dead
        // and CANCELS the calls still running against it, instead of leaving
        // a worker streaming into a forgotten session.
        @Volatile var dead = false
        // P2 fork-only: a handshake in progress — a second Connect tap
        // neither duplicates it nor tears down the session mid-handshake.
        @Volatile var connecting = false
        internal val inflight = ArrayList<okhttp3.Call>()
        internal val tools = ArrayList<Tool>()
        internal fun snapshotTools(): List<Tool> = synchronized(tools) { ArrayList(tools) }
        internal fun register(c: okhttp3.Call) = synchronized(inflight) { inflight.add(c) }
        internal fun unregister(c: okhttp3.Call) = synchronized(inflight) { inflight.remove(c) }
        internal fun cancelInflight() = synchronized(inflight) {
            for (c in inflight) try { c.cancel() } catch (_: Exception) {}
            inflight.clear()
        }

    }

    // P1-79: the server's live call, so a tool-round timeout can cancel
    // the OkHttp call itself instead of only interrupting a thread OkHttp
    // happily ignores.
    // Muse regression: the live-call map was ONE slot per server — a second
    // concurrent call to the SAME server overwrote the first's entry, so a
    // cancel or the finished call's untrack hit the wrong call and one
    // orphaned request kept running. Live calls are tracked per CALL now;
    // a server-level cancel still cancels every in-flight call of that
    // server (a disconnect or Delete wants exactly that).
    private val live = HashMap<String, MutableSet<okhttp3.Call>>()
    internal fun trackLive(srvId: String, c: okhttp3.Call) = synchronized(live) {
        live.getOrPut(srvId) { HashSet() }.add(c)
    }
    internal fun untrackLive(srvId: String, c: okhttp3.Call) = synchronized(live) {
        live[srvId]?.let { s -> s.remove(c); if (s.isEmpty()) live.remove(srvId) }
    }
    internal fun cancelLive(srvId: String) = synchronized(live) {
        live.remove(srvId)?.forEach { c -> try { c.cancel() } catch (_: Exception) {} }
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val ids = AtomicLong(1)
    // P1-75: response-body cap for MCP posts — a hostile or broken server
    // cannot stream unbounded bytes into memory.
    private const val MCP_BODY_CAP = 2_000_000
    // R2-B P1-7: answer-POST recursion cap — a server answering every
    // answer-POST with another request gets at most this many nested
    // answer levels, not unbounded posts each with a fresh call timeout.
    internal const val MCP_ANSWER_DEPTH_CAP = 3
    // P2 fork-only: tools/list pages follow a cap too — a hostile or broken
    // server cannot make the handshake loop forever.
    private const val MCP_TOOL_CAP = 500
    private const val MCP_PAGE_CAP = 20
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        // P1-76: no redirects — a 3xx would otherwise carry the server's
        // auth header to whatever host it redirects to.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** The configured server (a snapshot of settings — never edited here). */
    fun server(id: String): McpServer? =
        // P2-16 (recheck part 3): snapshot under the store lock —
        // iterating the live list unlocked raced UI add/delete (CME
        // uncaught in connect/prune callers).
        Store.mcpServersSnapshot().firstOrNull { it.id == id }

    fun session(id: String): Session? = sessions[id]

    /** P2 part2 #17: an edit needs a disconnect+reconnect only when the
     *  connection itself changed (URL or auth header). A name-only edit
     *  used to disconnect unconditionally and reconnect only on URL
     *  change, silently dropping the live session (and a header-only
     *  change — the case that most needs a fresh handshake — never
     *  reconnected). Pure, so the JVM suite pins it. */
    internal fun editNeedsReconnect(oldUrl: String, oldHName: String,
        oldHVal: String, newUrl: String, newHName: String,
        newHVal: String): Boolean =
        oldUrl != newUrl || oldHName != newHName || oldHVal != newHVal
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
        for (s in Store.mcpServersSnapshot()) if (s.enabled) alive.add(s.id)
        for (id in sessions.keys) if (id !in alive) sessions.remove(id)?.let {
            // P2-D#42: mirror disconnect() — a pruned session's in-flight
            // calls must be cancelled too, not left streaming into a session
            // nobody owns any more.
            it.dead = true
            it.cancelInflight()
            cancelLive(id)  // P2-15: initialize/trackLive calls too
            it.state = STATE_IDLE; it.sessionId = ""
            synchronized(it.tools) { it.tools.clear() }
        }
    }

    fun disconnect(id: String) {
        // P2-15: cancel tracked calls even when no session object
        // exists yet (initialize in flight before registration).
        cancelLive(id)
        sessions.remove(id)?.let { s ->
            // P2 fork-only: disconnect (and Delete) also cancels every call
            // still running against this session — the worker gets a clean
            // failure instead of streaming into a session nobody owns.
            s.dead = true
            s.cancelInflight()
            cancelLive(id)  // P2-15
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
            // P2 fork-only: a double connect (Connect tapped twice, or a
            // background reconnect racing a manual one) no longer interleaves
            // two handshakes or tears down a healthy session — an in-progress
            // handshake is reported, an already-connected session is left
            // alone.
            // (An already-connected session may still be asked to
            // re-handshake — the Reconnect button and the stale-session
            // retry in callTool both rely on that — so only a handshake in
            // progress is refused, never a healthy session.)
            if (sess.connecting) return "connect already in progress"
            sess.connecting = true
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
                // P2-15 (recheck part 3): initialize registers on the
                // session like every other post — it used to pass
                // sess=null, so disconnect/delete during initialize
                // cancelled nothing and the handshake ran on with the
                // auth header to a deleted/turned-off server.
                val o1 = post(srv, "", init, 25, sess)
                if (sess.dead || sessions[serverId] !== sess)
                    return "server disconnected during connect"
                if (o1.err != null) throw McpErr(o1.err)
                val res = o1.res
                if (res == null) throw McpErr("no initialize result")
                sess.sessionId = o1.sessionId
                // P2 fork-only: protocol negotiation — the server answers
                // with the version IT chose; later requests echo it and carry
                // the Mcp-Protocol-Version header, which a strict server may
                // require before serving anything else.
                val sv = res.optString("protocolVersion", "").trim()
                if (sv.isNotEmpty()) sess.protoVer = sv
                TraceLog.log("mcp", srv.name + ": server " +
                    (res.optJSONObject("serverInfo")?.optString("name") ?: "?") +
                    " protocol " + sess.protoVer)
                // The initialized notification closes the handshake; a
                // server that does not want it answers 202, never an error.
                val note = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
                post(srv, sess.sessionId, note, 10, sess)
                if (sess.dead || sessions[serverId] !== sess)
                    return "server disconnected during connect"
                // P2 fork-only: tools/list pagination — a server may page its
                // tool list with nextCursor; the old single call silently
                // dropped every page after the first. The walk is capped so a
                // hostile or broken server cannot loop the handshake forever.
                val parsed = ArrayList<Tool>()
                var cursor = ""
                var pages = 0
                do {
                    if (sess.dead || sessions[serverId] !== sess)
                        return "server disconnected during connect"
                    val params = if (cursor.isEmpty()) JSONObject()
                        else JSONObject().put("cursor", cursor)
                    val list = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
                        .put("method", "tools/list").put("params", params)
                    val o2 = post(srv, sess.sessionId, list, 30, sess)
                    if (o2.err != null) throw McpErr(o2.err)
                    val res2 = o2.res ?: throw McpErr("no tools/list result")
                    val arr = res2.optJSONArray("tools") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        if (parsed.size >= MCP_TOOL_CAP) break
                        val t = arr.optJSONObject(i) ?: continue
                        val n = t.optString("name").trim()
                        if (n.isEmpty()) continue
                        // P2-20: description capped at parse; a hostile
                        // schema that still blows the stack skips ONE
                        // tool instead of killing the connect thread.
                        val tool = try {
                            Tool(serverId, srv.name, n,
                                t.optString("description").take(MCP_DESC_CAP),
                                normSchema(t.optJSONObject("inputSchema")), "")
                        } catch (e: StackOverflowError) { null }
                        if (tool != null) parsed.add(tool)
                    }
                    cursor = res2.optString("nextCursor", "")
                    pages++
                } while (cursor.isNotEmpty() && parsed.size < MCP_TOOL_CAP && pages < MCP_PAGE_CAP)
                if (parsed.size >= MCP_TOOL_CAP)
                    TraceLog.log("mcp", srv.name + ": tool list capped at " + MCP_TOOL_CAP)
                // P2 fork-only: a disconnect or Delete that raced this connect
                // must not resurrect the session — the dead or removed
                // session stays dead.
                if (sess.dead || sessions[serverId] !== sess)
                    return "server disconnected during connect"
                assignWireNames(serverId, parsed)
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
            } finally {
                sess.connecting = false
            }
        }
    }

    /** Calls one MCP tool. Blocking; the ToolKit loop already wraps it in
     *  its own timeout, so a hung server cannot hang a round. A stale
     *  session (server restarted) gets one re-initialize and retry. */
    /** Muse regression: the caller can grab THIS call's OkHttp handle the
     *  moment it is created, so a tool-round timeout cancels exactly the
     *  timed-out call instead of a server-wide slot. */
    /** Muse residual (item 76), pure for the JVM tests: when does a 404
     *  mean the SESSION died (reconnect-and-retry) vs a bare not-found
     *  (never retries)? The body must talk about the session AND the
     *  response must not echo the session id we sent. */
    internal fun stale404(code: Int, err: String?, respSession: String,
                          sentSession: String): Boolean =
        // r2 (Muse residual): the request must have CARRIED a session id —
        // a first call sent with none cannot be "stale", and re-running a
        // possibly-executed tools/call would repeat its effect.
        code == 404 && sentSession.isNotBlank() &&
            (err ?: "").lowercase().contains("session") &&
            !(respSession.isNotBlank() && respSession == sentSession)

    fun callTool(serverId: String, toolName: String, args: JSONObject,
                 onLive: ((okhttp3.Call) -> Unit)? = null): String {
        val srv = server(serverId) ?: return "error: MCP server no longer configured"
        val sess = sessions[serverId]
        if (sess == null || sess.state != STATE_CONNECTED || sess.dead)
            return "error: MCP server not connected (connect it in Settings > MCP servers)"
        return try {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
                .put("method", "tools/call")
                .put("params", JSONObject().put("name", toolName).put("arguments", args))
            val o = post(srv, sess.sessionId, body, 125, sess, onLive)
            if (o.err != null) {
                // P1-76: only a real 404 (expired session) earns the
                // reconnect-and-retry — the old "session" substring match
                // retried on any error text that happened to mention it.
                // Muse residual (item 76): a bare 404 — unknown route, wrong
                // path — is NOT a dead session and must not retry. The 404
                // only earns the reconnect when the error body itself talks
                // about the session AND the response does not echo our
                // session id (a server that still knows the session has a
                // route problem, not a session problem).
                val stale = stale404(o.httpCode, o.err, o.sessionId, sess.sessionId)
                if (!stale) throw McpErr(o.err)
                // P2 fork-only: the disconnect that dropped the session also
                // cancelled this call — no retry into a dead session.
                if (sess.dead || sessions[serverId] !== sess)
                    throw McpErr("server disconnected mid-call")
                val c = connect(serverId)
                if (c.isNotEmpty()) throw McpErr("reconnect failed: " + c)
                val s2 = sessions[serverId]
                if (s2 == null) throw McpErr("reconnect failed")
                val o2 = post(srv, s2.sessionId, body, 125, s2, onLive)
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

    // batch-4 (item 76): the HTTP status travels STRUCTURALLY — the old
    // substring match on the error text retried on any error mentioning 404.
    private class RpcOut(val res: JSONObject?, val err: String?, val sessionId: String,
                         val httpCode: Int = 0)

    /** One JSON-RPC POST. A request (id >= 0) expects a result or error
     *  object, as JSON or wrapped in an SSE data line; a notification
     *  (id < 0) only needs an accepted POST. */
    private fun post(srv: McpServer, sessionId: String, body: JSONObject,
                     readSec: Long, sess: Session? = null,
                     onLive: ((okhttp3.Call) -> Unit)? = null,
                     depth: Int = 0): RpcOut {
        val req = Request.Builder().url(srv.url)
            .header("Accept", "application/json, text/event-stream")
            .post(create("application/json".toMediaType(), body.toString()))
        if (sessionId.isNotBlank()) req.header("Mcp-Session-Id", sessionId)
        // P2 fork-only: after initialize every request carries the protocol
        // version the server itself answered with.
        if (sessionId.isNotBlank() && !sess?.protoVer.isNullOrBlank())
            req.header("Mcp-Protocol-Version", sess!!.protoVer)
        if (srv.headerName.isNotBlank() && srv.headerValue.isNotBlank())
            req.header(srv.headerName.trim(), srv.headerValue)
        val client = http.newBuilder().readTimeout(readSec, TimeUnit.SECONDS).build()
        val call = client.newCall(req.build())
        onLive?.invoke(call)
        // P2 fork-only: the call is registered on its session so a
        // disconnect or Delete cancels it mid-flight instead of abandoning it.
        sess?.register(call)
        trackLive(srv.id, call)
        try {
            return call.execute().use { r ->
                val sid = r.header("Mcp-Session-Id") ?: ""
                val ct = r.header("Content-Type") ?: ""
                if (r.code == 202) return@use RpcOut(null, null, sid)
                if (!r.isSuccessful) {
                    // P1-75: bounded read — at most MCP_BODY_CAP bytes.
                    val err = try { boundedText(r.body?.byteStream(), MCP_BODY_CAP) }
                        catch (e: Exception) { "" }
                    return@use RpcOut(null, "HTTP " + r.code +
                        (if (err.isNotBlank()) ": " + err.take(300) else ""), sid, r.code)
                }
                if (ct.contains("text/event-stream"))
                    // P2 fork-only: the SSE body is consumed AS IT ARRIVES —
                    // the read stops the moment OUR response event lands,
                    // instead of reading to EOF behind a server that keeps
                    // the stream open (progress events, logs) or hangs it.
                    return@use readSse(r.body?.byteStream(), body.optLong("id", -1),
                        sid, srv, sess, depth)
                // P1-75: bounded read — at most MCP_BODY_CAP bytes.
                val txt = try { boundedText(r.body?.byteStream(), MCP_BODY_CAP) }
                    catch (e: Exception) { "" }
                if (txt.isBlank()) return@use if (r.isSuccessful) RpcOut(null, null, sid)
                    else RpcOut(null, "HTTP " + r.code, sid)
                val j = try { JSONObject(txt) } catch (e: Exception) {
                    return@use RpcOut(null, "invalid JSON response: " + txt.take(120), sid) }
                unpack(j, body.optLong("id", -1), sid)
            }
        } finally {
            sess?.unregister(call)
            untrackLive(srv.id, call)
        }
    }

    /** P1-75/P2: reads at most cap bytes from a stream into a string. */
    private fun boundedText(inp: java.io.InputStream?, cap: Int): String {
        if (inp == null) return ""
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val n = inp.read(chunk)
            if (n <= 0) break
            total += n
            if (total > cap) break
            buf.write(chunk, 0, n)
        }
        return buf.toString("UTF-8")
    }

    /** P2 fork-only: streams an SSE response event by event. Each event is
     *  one or more "data:" lines followed by a blank line; the read ends as
     *  soon as the event answering OUR request id lands (or the first
     *  result/error when the request carries no id, e.g. a notification).
     *  A REQUEST the server sends us during the stream is answered
    *   best-effort after the stream closes: ping gets a result, any other
     *  method a -32601 error — the old code left the server waiting forever
     *  and then read to EOF behind it. */
    private fun readSse(inp: java.io.InputStream?, reqId: Long, sid: String,
                        srv: McpServer, sess: Session?, depth: Int): RpcOut {
        val r = readSseStream(inp, reqId, MCP_BODY_CAP)
        // R2-B P1-7: answers are posted only within the depth cap; past
        // it the server's further requests go unanswered instead of
        // driving another round of posts.
        if (sess != null && !sess.dead && answerDepthAllowed(depth))
            for (a in r.answers) try {
                post(srv, sid, a, 10, sess, depth = depth + 1)
            } catch (_: Exception) {}
        val match = r.match
        if (match == null) return RpcOut(null, "no response in SSE stream", sid)
        return unpack(match, reqId, sid)
    }

    /** R2-B P1-7, test-visible: may answers collected at this recursion
     *  depth still be posted? */
    internal fun answerDepthAllowed(depth: Int): Boolean =
        depth < MCP_ANSWER_DEPTH_CAP

    /** R2-B P1-7, test-visible: one SSE stream's outcome — the event
     *  answering our request (if it landed) and the answers owed to
     *  server->client requests seen along the way (capped at 5). */
    internal class SseRead(val match: JSONObject?, val answers: List<JSONObject>)

    /** R2-B P1-7: the SSE event loop, split out so the JVM suite pins it
     *  without a socket. Lines are read through readSseLine with the
     *  REMAINING cap, so one newline-less line can no longer buffer
     *  unboundedly past the body cap; a final event at EOF with no
     *  trailing blank line is flushed instead of discarded. */
    internal fun readSseStream(inp: java.io.InputStream?, reqId: Long,
                               cap: Int): SseRead {
        val answers = ArrayList<JSONObject>()
        var match: JSONObject? = null
        var total = 0
        val data = StringBuilder()
        fun flush() {
            if (data.isEmpty()) return
            val j = try { JSONObject(data.toString()) } catch (e: Exception) { null }
            data.setLength(0)
            if (j == null) return
            when (val cl = sseClassify(j, reqId)) {
                CL_MATCH -> if (match == null) match = j
                CL_PING, CL_UNSUPPORTED ->
                    if (answers.size < 5) answers.add(if (cl == CL_PING)
                        JSONObject().put("jsonrpc", "2.0")
                            .put("id", j.optLong("id"))
                            .put("result", JSONObject())
                    else JSONObject().put("jsonrpc", "2.0")
                        .put("id", j.optLong("id"))
                        .put("error", JSONObject().put("code", -32601)
                            .put("message", "method not supported by this client")))
            }
        }
        try {
            if (inp != null) {
                val br = java.io.PushbackReader(java.io.BufferedReader(
                    java.io.InputStreamReader(inp, Charsets.UTF_8)))
                while (match == null && total <= cap) {
                    val line = readSseLine(br, cap - total) ?: break
                    total += line.length + 1
                    when {
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.removePrefix("data:").trimStart())
                        }
                        line.isEmpty() -> flush()
                    }
                }
                // R2-B P1-7: EOF (or the cap) with a complete final event
                // still buffered — flush it; partial JSON simply fails
                // to parse inside flush and is ignored as before.
                if (match == null) flush()
                try { inp.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            // A timeout, a closed stream, or an over-cap line ends the
            // read; whatever complete event already landed still counts.
            if (match == null) try { flush() } catch (_: Exception) {}
        }
        return SseRead(match, answers)
    }

    /** R2-B P1-7, test-visible: one SSE line, bounded DURING the read —
     *  at most cap chars are ever buffered, and a longer line throws
     *  instead of growing memory without limit. Terminators mirror
     *  BufferedReader.readLine (LF, CRLF, or a lone CR); null is a clean
     *  EOF with nothing pending, and a final unterminated line is
     *  returned whole before the next call reports EOF. */
    internal fun readSseLine(r: java.io.PushbackReader, cap: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val c = r.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            if (c == '\r'.code) {
                val n = r.read()
                if (n >= 0 && n != '\n'.code) r.unread(n)
                return sb.toString()
            }
            if (sb.length >= cap)
                throw IllegalStateException("SSE line exceeded " + cap + " chars")
            sb.append(c.toChar())
        }
    }

    /** P2 fork-only, test-visible: what one SSE event means to us. */
    internal const val CL_IGNORE = 0
    internal const val CL_MATCH = 1
    internal const val CL_PING = 2
    internal const val CL_UNSUPPORTED = 3

    internal fun sseClassify(j: JSONObject, reqId: Long): Int {
        val isResponse = j.has("result") || j.has("error")
        if (isResponse) {
            if (reqId < 0) return CL_MATCH
            return if (j.optLong("id", Long.MIN_VALUE) == reqId) CL_MATCH else CL_IGNORE
        }
        // A server->client request carries a method and an id; a
        // notification carries neither a response nor an id.
        if (j.has("method") && j.has("id"))
            return if (j.optString("method") == "ping") CL_PING else CL_UNSUPPORTED
        return CL_IGNORE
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

    /** P2 fork-only: an MCP server's JSON Schema used to pass through WHOLE —
     *  $schema, type arrays, oneOf trees and friends are valid JSON Schema,
     *  but several OpenAI-compatible endpoints reject the whole request the
     *  moment one appears, so every tool of such a server was unusable. The
     *  schema is now sanitised to the shape the tools array needs: a flat
     *  {"type":"object", properties, required} whose properties keep only
     *  type/description/format/enum (+ a sanitised items for arrays). */
    // P2-20 (recheck part 3): aggregate bounds for MCP tool metadata
    // — count caps existed but 500 tools x ~4 KB descriptions rode
    // into EVERY model request, and schemaNode recursed unboundedly
    // on nested items (StackOverflowError is not an Exception).
    internal const val MCP_DESC_CAP = 1000
    internal const val MCP_DEFS_BUDGET = 65536
    private const val MCP_PROP_CAP = 64
    private const val MCP_SCHEMA_DEPTH = 8

    internal fun normSchema(sch: JSONObject?): JSONObject {
        val out = JSONObject().put("type", "object").put("properties", JSONObject())
        val props = sch?.optJSONObject("properties")
        val names = HashSet<String>()
        if (props != null) for (k in props.keys()) {
            if (names.size >= MCP_PROP_CAP) break
            val p = props.optJSONObject(k) ?: continue
            names.add(k)
            out.getJSONObject("properties").put(k, schemaNode(p))
        }
        val req = sch?.optJSONArray("required")
        if (req != null) {
            val r = JSONArray()
            for (i in 0 until req.length()) {
                val n = req.optString(i)
                if (n.isNotEmpty() && n in names) r.put(n)
            }
            if (r.length() > 0) out.put("required", r)
        }
        return out
    }

    /** One sanitised property schema: type is always a single string (a type
     *  array keeps its first non-null entry), and only the fields the
     *  function-calling format accepts survive. */
    internal fun schemaNode(p: JSONObject, depth: Int = 0): JSONObject {
        val np = JSONObject()
        val t = p.opt("type")
        when (t) {
            is String -> np.put("type", t)
            is JSONArray -> np.put("type",
                (0 until t.length()).mapNotNull { n -> t.opt(n) as? String }
                    .firstOrNull { it != "null" } ?: "string")
            else -> np.put("type", "string")
        }
        val d = p.optString("description")
        if (d.isNotBlank()) np.put("description", d.take(500))
        val f = p.optString("format")
        if (f.isNotBlank()) np.put("format", f.take(64))
        val en = p.optJSONArray("enum")
        if (en != null && en.length() > 0) {
            // P2-20: enum rebuilt bounded (count + entry length).
            val capped = JSONArray()
            for (i in 0 until minOf(en.length(), 32)) {
                val e = en.opt(i)
                capped.put(if (e is String) e.take(100) else e)
            }
            np.put("enum", capped)
        }
        val items = p.optJSONObject("items")
        if (np.optString("type") == "array" && items != null &&
            depth < MCP_SCHEMA_DEPTH)
            np.put("items", schemaNode(items, depth + 1))
        return np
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
    /** P2-17 (recheck part 3): the identity an "Always allow" grant
     *  is bound to — server id + URL + tool name/description/schema.
     *  Editing the server URL or redefining the tool changes the
     *  fingerprint, so the gate asks again instead of running calls
     *  to a new endpoint on an old grant. Pure. */
    internal fun toolFingerprint(serverId: String, url: String,
                                 toolName: String, desc: String,
                                 schemaJson: String): String {
        val raw = serverId + "\u0001" + url + "\u0001" + toolName +
            "\u0001" + desc + "\u0001" + schemaJson
        return Integer.toHexString(raw.hashCode()) + ":" + raw.length
    }

    /** P2-17: current fingerprint for a wire name, or null when the
     *  tool/server is gone (a grant for it must not apply). Built-in
     *  tools fingerprint as their own name. */
    fun gateFingerprint(api: String): String? {
        val t = findTool(api) ?: return if (api in ToolKit.KNOWN) api else null
        val srv = server(t.serverId) ?: return null
        return toolFingerprint(t.serverId, srv.url, t.name, t.desc,
            t.schema.toString())
    }

    /** P2-17: who the gate dialog is really asking about. */
    fun gateInfo(api: String): String? {
        val t = findTool(api) ?: return null
        val srv = server(t.serverId)
        return t.serverName + " (" + (srv?.url ?: "?") + ") — tool " + t.name
    }

    /** P2-18 (recheck part 3): the host OkHttp will actually connect
     *  to. java.net.URL and OkHttp disagree on backslash authority
     *  ("http://evil.example\\@192.168.1.1/mcp": URL sees the LAN
     *  host and skips the plain-http auth warning, OkHttp connects
     *  to evil.example) — parse with OkHttp and refuse backslashes. */
    internal fun mcpUrlHost(url: String): String? {
        if (url.contains('\\')) return null
        return url.trim().toHttpUrlOrNull()?.host
    }

    /** P2-18, pure: must the plain-http auth warning show? */
    internal fun plainHttpAuthWarn(url: String, hasAuth: Boolean): Boolean {
        if (!hasAuth) return false
        if (!url.trim().lowercase().startsWith("http://")) return false
        val host = mcpUrlHost(url) ?: return true
        return !ToolKit.isLanHost(host)
    }

    internal fun assignWireNames(serverId: String, parsed: List<Tool>) {
        // P2 fork-only: the used-set used to start empty on every connect, so
        // two servers exposing the same slug could trade names depending on
        // connect order, and one server's duplicate tool names numbered _2, _3
        // in the server's JSON order. Names are now assigned over a
        // name-sorted list, seeded with every OTHER live session's names —
        // same input, same names, no matter when or in what order we connect.
        val used = HashSet<String>()
        for (s in sessions.values) if (s.serverId != serverId)
            for (t in s.snapshotTools()) if (t.api.isNotEmpty()) used.add(t.api)
        for (t in parsed.sortedBy { it.name }) {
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
