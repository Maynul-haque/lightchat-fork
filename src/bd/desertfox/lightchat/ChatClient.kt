package bd.desertfox.lightchat

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A provider-side failure with an HTTP status. */
class HttpErr(val status: Int, msg: String) : Exception(msg)

class TestResult(val ok: Boolean, val detail: String)

/** Set from the UI thread, read by the worker thread. Cancels the live call. */
class StopFlag {
    val stop = AtomicBoolean(false)
    @Volatile var call: Call? = null
    fun stop() {
        stop.set(true)
        try { call?.cancel() } catch (e: Exception) {}
    }
}

object ChatClient {
    /** The provider/model that served the last successful reply, and whether
     *  the auto chain had to switch away from the first attempted model.
     *  Read by the chat UI to show the active model in the selector and in
     *  the "chat ok" log line. */
    @Volatile var lastServed: String? = null
    // P2-16: "providerId|model" of the same answer — the picker's last-reply
    // marker matches by pair, so two providers sharing a name don't both
    // get marked.
    @Volatile var lastServedKey: String? = null
    @Volatile var lastSwitched: Boolean = false
    private const val MAX_BODY = 8 * 1024 * 1024
    private const val MAX_MODELS_BODY = 1024 * 1024
    // P2-3: hard per-probe call timeout (Test-all must not hang on a dead endpoint).
    private const val PROBE_TIMEOUT_MS = 15_000L
    // P2-3: a fetched model list is deduped and hard-capped at this count.
    private const val MAX_FETCHED_MODELS = 500
    private const val HDR_LOG_CAP = 64
    private const val CONNECT_MS = 15000L
    // v1.3.1: this deadline is set ONCE per stream call. The mid-stream
    // resets below (source/call timeout) do NOT take effect on okhttp 4.12 —
    // verified in a live harness: a stream that already received its first
    // chunk still died at the original deadline. With 30 s here, every chat
    // longer than 30 s was cut off on device (TRACE 12-08). The deadline is
    // now the whole-stream ceiling; stalls are still caught by the 60 s
    // socket read timeout and the 15 s connect timeout.
    private const val STREAM_DEADLINE_MS = 600000L
    private const val READ_MS = 60000L
    // v1.4.2 combo: if no first response (first delta, first thinking piece,
    // or a tool call) arrives within this window, the candidate is cancelled
    // and the combo chain moves to its next entry. One named constant, one place.
    const val COMBO_FIRST_RESPONSE_MS = 30_000L
    // v1.4.2 combo: a slow first response parks the model briefly — the model
    // was slow, not broken, so it does not take the 90 s busy cooldown.
    private const val COMBO_SLOW_COOL_MS = 30_000L
    // v1.4.6 item 72: per-provider custom/agent header sets are logged once —
    // the same set was re-logged on every request (twice per send with
    // compaction running).
    // P2-3: the once-per-change header log map is hard-capped (see req()).
    private val hdrLogged = HashMap<String, String>()
    // v1.2.8 item 25: heavy reasoning "sol" models on the Responses API send
    // response.created fast, then go silent for minutes in the reasoning
    // phase; codex mode gets much wider first-chunk and idle windows so the
    // stream survives the think (the 30s/60s budgets killed them mid-think).
    private const val RESP_FIRST_MS = 180000L
    // Muse residual A20 r2 (Dec 15): idle-after-first-event was also
    // 180 s, so a stream silent >180 s after response.created died well
    // inside the 600 s whole-stream ceiling. After the first event the
    // ceiling itself is the bound (combo mode still bounds time to first
    // delta with the 180 s watchdog).
    private const val RESP_IDLE_MS = STREAM_DEADLINE_MS
    // P1-18: SSE memory caps. One data: line and one joined event are capped
    // at ~1 MB, the whole stream at ~8 MB — the longest on-device reply
    // (15k tokens) ran ~3 MB of SSE, so 8 MB keeps every real reply while a
    // 300 MB line or an endless stream (the OOM case the review measured)
    // dies with a clean error long before the heap is at risk.
    // P1-30: the non-streaming 5xx fallback used to have NO call timeout —
    // a slow-drip body could hold the chat thread for the full 600 s stream
    // deadline or longer. One bounded ceiling for the fallback call.
    private const val NONSTREAM_TIMEOUT_MS = 120_000L

    private const val SSE_LINE_CAP = 1 shl 20
    private const val SSE_EVENT_CAP = 1 shl 20
    private const val SSE_TOTAL_CAP = 8L * (1 shl 20)

    /** P1-18: bounded SSE line reader — reads one LF-terminated line without
     *  ever buffering more than cap bytes, so a hostile or broken provider
     *  streaming a 300 MB data: line cannot OOM the app. Returns null on EOF
     *  (like readUtf8Line); IllegalStateException when the cap is exceeded. */
    private fun readLineCapped(src: okio.BufferedSource, cap: Int): String? {
        if (src.exhausted()) return null
        val out = java.io.ByteArrayOutputStream(if (cap < 65536) cap else 65536)
        while (true) {
            val b = src.readByte()
            if (b == '\n'.code.toByte()) break
            if (b != '\r'.code.toByte()) {
                if (out.size() >= cap) throw IllegalStateException("SSE line exceeded " + cap + " bytes")
                out.write(b.toInt())
            }
            if (src.exhausted()) break
        }
        return out.toString("UTF-8")
    }
    /** Honest UA: a fake Chrome UA on top of OkHttp's TLS stack has the wrong
     *  fingerprint for Chrome, so Cloudflare-fronted gateways flag it as a bot
     *  (HTTP 403 "Just a moment..."). An honest app UA works on the same
     *  gateways, and the /models fetch depends on it. */
    private const val USER_AGENT = "LightChat/" + BuildInfo.VERSION_NAME
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    // P1-11: one shared client for everything. Per-call timeouts are set on
    // the Call (call.timeout()), never by building a new client per request.
    private val baseHttp = OkHttpClient.Builder()
        .connectTimeout(CONNECT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_MS, TimeUnit.MILLISECONDS)
        // P2-B: OkHttp's 10 s default write timeout killed large uploads —
        // a long prompt or a batch of image parts died mid-upload with
        // "timeout" before the server ever answered. One bounded ceiling.
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private fun http(): OkHttpClient = baseHttp

    // P1-32: the API/search client never auto-follows redirects. OkHttp
    // strips only Authorization on a redirect, so a 302/307 to another host
    // carried every custom header (provider keys, search tokens) to the new
    // host. API calls follow manually through execFollow(), which re-checks
    // the host per hop; image loads and public page fetches keep the
    // auto-following client (they carry no secrets).
    private val apiHttp = OkHttpClient.Builder()
        .connectTimeout(CONNECT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_MS, TimeUnit.MILLISECONDS)
        // P2-B: same bounded write ceiling as baseHttp (10 s default).
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    // Muse residual A20 r2 (Dec 15): the Responses first-response budget
    // only applied AFTER headers arrived — call.execute() read the headers
    // on apiHttp's 60 s read timeout, so a reasoning provider that took
    // 60-180 s to send headers (or a plain-JSON / fallback body) died
    // before RESP_FIRST_MS ever applied. This variant carries the 180 s
    // read budget; newBuilder() shares apiHttp's connection pool and
    // dispatcher, so there is no second pool.
    private val apiHttpResp = apiHttp.newBuilder()
        .readTimeout(RESP_FIRST_MS, TimeUnit.MILLISECONDS)
        .build()

    /** P1-32: the client API and search calls use (no auto-redirects). */
    fun apiClient(): OkHttpClient = apiHttp

    /** Muse residual A20 r2 (Dec 15): the API client for one attempt —
     *  Responses attempts read headers/body on the 180 s budget, plain
     *  chat on the 60 s read budget. */
    internal fun apiClientFor(responses: Boolean): OkHttpClient =
        if (responses) apiHttpResp else apiHttp

    /** Muse residual A20 r2 (Dec 15): pre-first-event SSE read budget.
     *  Responses 180 s; plain chat back to the 60 s read budget (it had
     *  inherited the 180 s). */
    internal fun firstEventTimeoutMs(responses: Boolean): Long =
        if (responses) RESP_FIRST_MS else READ_MS

    /** Muse residual A20 r2 (Dec 15): idle-after-first-event SSE read
     *  budget. Responses: the whole-stream ceiling; plain chat: 60 s. */
    internal fun idleTimeoutMs(responses: Boolean): Long =
        if (responses) RESP_IDLE_MS else READ_MS

    /** Muse residual A20 r2 (Dec 15): non-streaming fallback whole-call
     *  ceiling. Responses gets the 180 s first-response budget so its
     *  header/body read budget is reachable; plain chat keeps 120 s. */
    internal fun nonStreamTimeoutMs(responses: Boolean): Long =
        if (responses) RESP_FIRST_MS else NONSTREAM_TIMEOUT_MS

    /** P1-32: headers a redirect may carry to a DIFFERENT host. */
    internal val REDIRECT_SAFE_HEADERS = hashSetOf(
        "accept", "user-agent", "content-type", "accept-encoding", "content-length")

    /** P1-32: the next redirect hop's request. Same host: everything rides
     *  along. Different host: only the harmless headers — an API key, a
     *  search token or a custom header never reaches a host the user did
     *  not configure. POST 301/302/303 downgrades to GET without a body. */
    internal fun redirectRequest(prev: okhttp3.Request, code: Int, location: String?): okhttp3.Request? {
        if (location.isNullOrEmpty()) return null
        val next = prev.url.resolve(location) ?: return null
        // P1-32 r2 (Muse, Dec 15): same host on a DIFFERENT port is a
        // different endpoint — an API key must not ride it either.
        val sameHost = next.host == prev.url.host && next.port == prev.url.port
        // P1-32 residual: an https→http redirect keeps the same host but
        // drops TLS — an API key or a search token must not ride it in the
        // clear either. Downgrades are filtered like cross-host hops.
        val downgrade = prev.url.isHttps && !next.isHttps
        val rb = okhttp3.Request.Builder()
        if (prev.method == "POST" && code != 307 && code != 308) rb.url(next).get()
        else rb.url(next).method(prev.method, prev.body)
        for ((k, v) in prev.headers) {
            val l = k.lowercase()
            if (l == "host" || l == "content-length") continue
            if ((!sameHost || downgrade) && l !in REDIRECT_SAFE_HEADERS) continue
            rb.header(k, v)
        }
        return rb.build()
    }

    /** P2-19 (recheck part 3), testable: ms left of a wall-clock
     *  deadline; never negative. */
    internal fun remainingMs(deadlineMs: Long, nowMs: Long): Long =
        maxOf(0L, deadlineMs - nowMs)

    /** P1-32: execute with manual redirect following (max 4 hops).
     *  P2-19 (recheck part 3): timeoutMs is ONE wall-clock budget for
     *  the whole walk — each hop used to re-apply the full timeout,
     *  so a search fetch could run ~5x its budget through redirects.
     *  Every hop now gets only what is left; an exhausted budget
     *  returns the 3xx unfollowed. */
    internal fun execFollow(client: OkHttpClient, first: okhttp3.Call, timeoutMs: Long,
                            maxHops: Int = 4, onHop: (okhttp3.Call) -> Unit = {},
                            hopAllowed: (okhttp3.HttpUrl, okhttp3.HttpUrl) -> Boolean =
                                { _, _ -> true }): okhttp3.Response {
        var call = first
        var hops = 0
        val deadline = if (timeoutMs > 0L)
            System.currentTimeMillis() + timeoutMs else 0L
        while (true) {
            if (timeoutMs > 0L) {
                val rem = remainingMs(deadline, System.currentTimeMillis())
                if (rem <= 0L) throw java.net.SocketTimeoutException(
                    "redirect walk exceeded its " + timeoutMs + "ms budget")
                call.timeout().timeout(rem, TimeUnit.MILLISECONDS)
            }
            val resp = call.execute()
            if (resp.code !in intArrayOf(301, 302, 303, 307, 308) || hops >= maxHops) return resp
            if (timeoutMs > 0L &&
                remainingMs(deadline, System.currentTimeMillis()) <= 0L) return resp
            val next = redirectRequest(call.request(), resp.code, resp.header("location")) ?: return resp
            // R1-B P1-4: a caller carrying secrets in the request BODY
            // (search keys) can refuse the hop outright - header filtering
            // cannot strip a body, and 307/308 replay it verbatim. A
            // refused hop returns the 3xx itself, unfollowed.
            if (!hopAllowed(call.request().url, next.url)) return resp
            resp.close()
            call = client.newCall(next)
            // P2-19: the hop timeout is set from the deadline at the
            // top of the loop, not re-armed in full here.
            // P1-19: every hop's call is published so a stop or a watchdog
            // cancel targets the request that is actually running, never a
            // dead earlier hop.
            onHop(call)
            hops++
        }
    }

    /** Batch C: WebSearch uses the same shared client (one TLS session,
     *  one connection pool) instead of building its own. */
    fun sharedClient(): OkHttpClient = baseHttp

    private fun baseUrl(p: Provider): String {
        var b = p.baseUrl.trim()
        while (b.endsWith("/")) b = b.substring(0, b.length - 1)
        return b
    }

    /** P2-B: the keyless sentinel is no longer "x" — a REAL key could be
     *  "x" and was then silently dropped as keyless. */
    internal const val KEYLESS = "\u0000none"
    internal fun key(p: Provider): String = p.validKeys().firstOrNull() ?: KEYLESS

    /** v1.3.20 item 61: the testable auth decision. A provider with no key
     *  sends NO Authorization header at all — the old fake "Bearer x" made
     *  keyless gateways answer 401 INVALID_TOKEN. P2-B: only the sentinel
     *  is keyless now; a real key "x" is sent as Bearer x. */
    internal fun authHeader(k: String): String? =
        if (k.isNotBlank() && k != KEYLESS) "Bearer " + k else null

    private fun readBounded(ins: InputStream, cap: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > cap) throw RuntimeException("response too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun bodyText(r: Response, cap: Int): String =
        r.body?.byteStream()?.use { String(readBounded(it, cap), Charsets.UTF_8) } ?: ""

    private fun providerMsg(body: String): String {
        if (body.isBlank()) return ""
        // P2-10 (recheck part 3): upstream error text reaches the chat
        // UI, LAN clients and persisted test details — redact here, at
        // the one door every upstream body passes through (an upstream
        // echoing the API key must not ride out verbatim).
        return TraceLog.redact(try {
            val j = JSONObject(body)
            val e = j.optJSONObject("error")
            if (e != null) {
                // P2-C#21: a JSON null message used to surface as the text
                // "null"; nullSafe falls through to code/body like probeOnce.
                val m = e.optString("message")
                if (m.isNotEmpty() && m != "null") m
                else nullSafe(e.optString("code", body.take(200)), body.take(200))
            } else body.take(200)
        } catch (e: Exception) { body.take(200) })
    }

    /** True when a body is a Cloudflare bot-challenge page, not a provider error. */
    private fun isCloudflareChallenge(body: String): Boolean {
        val b = body.lowercase()
        return b.contains("just a moment") || b.contains("cf-chl") || b.contains("cloudflare")
    }

    private fun req(p: Provider, path: String, accept: String, bytes: ByteArray?,
                    keyOverride: String? = null): Request {
        val k = keyOverride ?: key(p)
        val b = Request.Builder()
            .url(baseUrl(p) + path)
        // v1.3.20 item 61: a provider with no key sends NO Authorization
        // header at all. Keyless gateways (Kilo kilo-auto/free, llm7,
        // api.airforce) reject the old fake "Bearer x" with 401
        // INVALID_TOKEN while the headerless request passes.
        val auth = authHeader(k)
        if (auth != null) b.header("Authorization", auth)
        b.header("Accept", accept)
            .header("User-Agent", USER_AGENT)
        // Per-provider custom headers (e.g. HTTP-Referer / X-Title for OpenRouter).
        // They must never override Authorization or the LightChat User-Agent.
        // Only header names are logged, never values (they may hold secrets).
        val names = ArrayList<String>()
        for ((name, value) in p.customHeaders) {
            val n = name.trim()
            if (n.isEmpty()) continue
            val lower = n.lowercase()
            if (lower == "authorization" || lower == "user-agent") continue
            if (value.contains('\n') || value.contains('\r')) continue
            try {
                b.header(n, value)
                names.add(n)
            } catch (e: Exception) {
                // Invalid header name/value — skip it, never fail the request.
            }
        }
        // v1.2.6 item 23: agent client identity — relays that refuse generic
        // API clients (AgentRouter, xingchiapi, ...) get the preset's
        // User-Agent and its characteristic headers; the preset wins over
        // both the LightChat UA and the custom-headers list.
        val agent = AgentKit.byId(p.agentMode)
        if (agent != null) {
            b.header("User-Agent", agent.ua)
            for ((n, v) in agent.headers) {
                if (n.equals("authorization", true)) continue
                try { b.header(n, v) } catch (e: Exception) {}
            }
            names.add("agent=" + agent.id)
        }
        // v1.4.6 item 72: the same header set was re-logged on every request
        // (and twice per send once compaction runs) — log once per provider,
        // again only when the set actually changes.
        if (names.isNotEmpty()) {
            val joined = names.joinToString(", ")
            synchronized(hdrLogged) {
                if (hdrLogged.size > HDR_LOG_CAP && !hdrLogged.containsKey(p.name)) {
                    hdrLogged.clear()  // P2-3: never grow without bound
                }
                if (hdrLogged[p.name] != joined) {
                    hdrLogged[p.name] = joined
                    Store.log("custom headers (" + p.name + "): " + joined)
                }
            }
        }
        if (bytes != null) b.post(bytes.toRequestBody(JSON_TYPE)) else b.get()
        return b.build()
    }

    // P1-3: trim sent history — last 20 messages and ~32k chars, system
    // prompt always kept. Long chats used to re-send 100k+ tokens per request.
    private const val MAX_HISTORY_MSGS = 20
    private const val MAX_HISTORY_CHARS = 32_000

    // v1.4.6 item 73: the shape of the history last built on THIS thread —
    // a provider 400 naming messages[N] gets a one-line answer of what that
    // index held (role + content kind), without dumping any message content.
    private val shapeTL = ThreadLocal<ArrayList<String>>()

    /** "messages[4] = role user, ARRAY content (…)" for a 400 that names an
     *  index; empty when the error names no index we can place. */
    /** P1-31 test hook: the shape lines of the last historyJson call on
     *  this thread. */
    internal fun lastShapes(): List<String> = shapeTL.get()?.toList() ?: emptyList()

    internal fun shapeHint(pmsg: String): String {
        val m = Regex("messages\\[(\\d+)\\]").find(pmsg) ?: return ""
        val idx = m.groupValues[1].toIntOrNull() ?: return ""
        val shapes = shapeTL.get() ?: return ""
        if (shapes.isEmpty()) return ""
        val s = shapes.getOrNull(idx)
            ?: return "messages[" + idx + "] — index beyond the history we sent (" + shapes.size + " messages)"
        return "messages[" + idx + "] = " + s
    }

    /** A35 r2: the part of a terminal payload's full text that has NOT
     *  already streamed. Deltas + held text are [current]; the completed/
     *  incomplete payload carries the whole answer again — appending it
     *  whole duplicated the reply, ignoring it dropped any tail the deltas
     *  missed. Returns only the missing suffix ("" when nothing is missing
     *  or the payload diverges from what streamed — never guess). */
    internal fun mergeTail(current: String, full: String): String = when {
        full.isEmpty() -> ""
        current.isEmpty() -> full
        full.startsWith(current) -> full.substring(current.length)
        else -> ""
    }

    /** A35 r2: the one cut-off note every incomplete path appends. */
    internal fun incompleteNote(reason: String): String =
        "\n\n[the reply was cut off" +
            (if (reason.isNotEmpty()) ": " + reason else "") + "]"

    /** P1-31/A31 r2: what one attachment costs on the wire. [home] is the
     *  attachments folder: Att.path and pagePaths are BARE file names inside
     *  it (Models.kt Att), so File(path) alone resolved against the process
     *  cwd and page images weighed 0 in production. Images and rendered
     *  pages weigh their ACTUAL base64 size (bytes x 4/3, no per-file cap —
     *  the old 3 MB cap let two 20 MB images weigh 8 MB against a ~53 MB
     *  wire payload). Text-bearing kinds keep the capped estimate: only
     *  extracted text (<= TEXT_CAP) plus pages actually ride along. */
    internal fun attWeight(a: Att, home: java.io.File? = null): Long {
        fun lenOf(name: String): Long {
            val f = java.io.File(name)
            val r = if (f.isAbsolute) f else home?.let { java.io.File(it, name) } ?: f
            return try { r.length() } catch (e: Exception) { 0L }
        }
        var bytes = lenOf(a.path)
        if (bytes <= 0L) bytes = a.size
        var w = if (a.kind == "image") bytes * 4 / 3
                else bytes.coerceAtMost(3_000_000L) * 4 / 3
        if (a.kind == "pdf") for (pp in a.pagePaths) {
            val pb = lenOf(pp)
            if (pb > 0L) w += pb * 4 / 3
        }
        return w
    }

    internal fun historyWeight(m: Msg, home: java.io.File? = null): Long {
        var w = m.content.length.toLong()
        for (a in m.atts) w += attWeight(a, home)
        return w
    }

    /** A31 r2: attachments dropped by the last historyJson bound on THIS
     *  thread, as a user-facing note ("" when nothing dropped). Consumed
     *  once by streamChat's onNotice — the drop used to be model-facing
     *  only, so the user never learned their file was left out.
     *  A31 r4: a COUNT now, accumulated — buildContent's own over-budget
     *  drops (pages rendered inside appendParts, never weighed by
     *  historyJson) add to the same notice instead of staying
     *  model-note + log only. historyJson clears it at the start of
     *  each request build, so a retry rebuild re-counts from zero. */
    private val attDropTL = ThreadLocal<Int>()
    internal fun noteAttDrop(count: Int) {
        if (count > 0) attDropTL.set((attDropTL.get() ?: 0) + count)
    }
    internal fun takeAttDropNote(): String {
        val n = attDropTL.get() ?: 0
        attDropTL.remove()
        return if (n > 0) n.toString() + " attachment(s) were too large to send " +
            "with this request and were left out" else ""
    }

    /** A31 r4: the image/page wire weight of one attachment — what
     *  buildContent's 8 MB budget actually counts. Text-bearing kinds
     *  weigh 0 here (only capped extracted text rides along, already
     *  bounded per message); a PDF weighs its rendered pages. */
    internal fun attImageWeight(a: Att, home: java.io.File? = null): Long {
        fun lenOf(name: String): Long {
            val f = java.io.File(name)
            val r = if (f.isAbsolute) f else home?.let { java.io.File(it, name) } ?: f
            return try { r.length() } catch (e: Exception) { 0L }
        }
        return when (a.kind) {
            "image" -> attWeight(a, home)
            "pdf" -> a.pagePaths.sumOf { pg ->
                val pb = lenOf(pg); if (pb > 0L) pb * 4 / 3 else 0L }
            else -> 0L
        }
    }

    internal fun historyJson(system: String, history: List<Msg>, tail: JSONArray? = null,
                            vision: Boolean = true, allowPages: Boolean = true,
                            identity: String = "", modelId: String = "",
                            stringify: Boolean = false): JSONArray {
        attDropTL.remove() // A31 r4: recount this request's drops from zero
        val arr = JSONArray()
        // v1.4.6 item 73: record what lands at each messages[] index.
        val shapes = ArrayList<String>()
        // P2-B: the agent identity's system signature used to be dropped
        // when the user's system prompt was blank — an agent client still
        // needs its signature with no user system text.
        val idBlock = AgentKit.byId(identity)?.system ?: ""
        if (idBlock.isNotBlank() || system.isNotBlank()) {
            // v1.2.6 item 23: the agent client's system signature leads.
            arr.put(JSONObject().put("role", "system").put("content", idBlock + system))
            shapes.add("role system, string content")
        }
        val kept = ArrayList<Msg>()
        for (m in history) if (m.role == "user" || m.role == "assistant") kept.add(m)
        var trimmed = false
        while (kept.size > MAX_HISTORY_MSGS) { kept.removeAt(0); trimmed = true }
        // A31 r2: bare attachment/page names resolve against the attachments
        // folder (null on JVM tests / before init — weights fall back to
        // Att.size and absolute paths).
        val home = try { Attachments.homeDir() } catch (e: Exception) { null }
        // P1-31/A31 r2: bound EACH kept message's attachment payload to 8 MB
        // of wire weight, whatever the model cap — the old bound ran only
        // for a lone over-cap message, so a large catalog cap (or several
        // messages) resent >8 MB unbounded, and a lone attachment was exempt.
        // Head-first PREFIX: keep attachments in order until the next would
        // overflow, drop it and everything after — the old skip-and-continue
        // dropped an over-bound FIRST attachment while sending later ones.
        // THIS request only; the chat's own history is untouched.
        val cut = HashMap<Msg, String>()
        val cutAtts = HashMap<Msg, List<Att>>()
        var droppedTotal = 0
        for (m in kept) {
            if (m.role != "user" || m.atts.isEmpty()) continue
            val totalW = m.atts.sumOf { attWeight(it, home) }
            if (totalW <= 8_000_000L) continue
            val bounded = ArrayList<Att>(); var w = 0L
            for (a in m.atts) {
                val aw = attWeight(a, home)
                if (w + aw > 8_000_000L) break
                bounded.add(a); w += aw
            }
            droppedTotal += m.atts.size - bounded.size
            cutAtts[m] = bounded
            Store.log("history: attachment payload bounded to " + bounded.size +
                " of " + m.atts.size + " attachments for this request")
        }
        // A31 r4 (owner residue, Dec 16): the 8 MB bound was PER MESSAGE,
        // so N kept messages could each carry 8 MB of images/pages
        // (~24 MB on the wire under a large catalog cap). Aggregate
        // per-request bound on the image/page weight, allocated
        // NEWEST message first — the current question's attachments are
        // the ones that must send; older resent images give way. Within
        // a message the head-first prefix rule stands.
        var requestImgBudget = 8_000_000L
        for (m in kept.asReversed()) {
            if (m.role != "user" || m.atts.isEmpty()) continue
            val atts = cutAtts[m] ?: m.atts
            if (atts.sumOf { attImageWeight(it, home) } <= requestImgBudget) {
                requestImgBudget -= atts.sumOf { attImageWeight(it, home) }
                continue
            }
            val bounded = ArrayList<Att>(); var w = 0L
            for (a in atts) {
                val aw = attImageWeight(a, home)
                if (w + aw > requestImgBudget) break
                bounded.add(a); w += aw
            }
            droppedTotal += atts.size - bounded.size
            cutAtts[m] = bounded
            requestImgBudget -= w
            Store.log("history: per-request attachment budget bounded to " +
                bounded.size + " of " + atts.size +
                " attachments on an older message")
        }
        noteAttDrop(droppedTotal)
        fun weightOf(m: Msg): Long = m.content.length.toLong() +
            (cutAtts[m] ?: m.atts).sumOf { attWeight(it, home) }
        // P1-31: attachments ride along too — a base64 image or a stack of
        // PDF page renders costs far more wire bytes than the caption text,
        // so the budget counts them; the old content-only count let a single
        // 5 MB paste or 20 PDF messages resent whole on every request.
        var chars = kept.sumOf { weightOf(it) }
        // P2-2: per-model char budget from the synced catalog's context window
        // (75% of the window for history), falling back to the blunt 32k cap
        // when the model is not in the catalog.
        val cap = CatalogSync.contextWindowOf(modelId).let {
            if (it > 0) CatalogCore.historyChars(it) else MAX_HISTORY_CHARS.toLong()
        }
        while (kept.size > 1 && chars > cap) {
            chars -= weightOf(kept.removeAt(0))
            trimmed = true
        }
        // P1-31: one message alone over the budget — trim its TEXT (a
        // multi-MB paste). The cut applies to THIS request only.
        if (kept.size == 1 && chars > cap) {
            val m = kept[0]
            val attW = (cutAtts[m] ?: m.atts).sumOf { attWeight(it, home) }
            val room = (cap - attW).coerceAtLeast(512)
            if (m.content.length > room) {
                cut[m] = m.content.take(room.toInt()) + " …[trimmed to fit the context budget]"
                Store.log("history: a single oversized message was trimmed to fit the context budget")
            }
        }
        // P2-4: a trim can leave the history starting on an assistant row and
        // several providers 400 on a leading assistant. Drop leading
        // assistants (kept holds only user/assistant) until a user row leads;
        // budgets above are untouched.
        while (kept.size > 1 && kept[0].role == "assistant") kept.removeAt(0)
        if (trimmed) Store.log("history trimmed to " + kept.size + " messages for this request")
        for (m in kept) {
            if (m.role == "user" && m.atts.isNotEmpty()) {
                // P1-31 residual: send the BOUNDED per-request view when the
                // single-oversized case dropped overflow attachments — the
                // chat's own history keeps everything.
                // P1-31 r2: the bounded view used to apply only when
                // attachments were DROPPED — a text-only cut was ignored and
                // the full text went out. Apply the cut when either map hit,
                // and tell the reader what was left out of THIS request.
                val mm = if (cutAtts.containsKey(m) || cut.containsKey(m)) {
                    val dcount = if (cutAtts.containsKey(m)) m.atts.size - cutAtts[m]!!.size else 0
                    val note = if (dcount > 0)
                        "\n\n[" + dcount + " of " + m.atts.size +
                            " attachments were left out of THIS request to fit the context budget]"
                    else ""
                    Msg(m.role, (cut[m] ?: m.content) + note, m.ts, m.tokens,
                        ArrayList(cutAtts[m] ?: m.atts), m.partial)
                } else m
                val nImg = mm.atts.count { it.kind == "image" } +
                    (if (allowPages) mm.atts.filter { it.kind == "pdf" }.sumOf { it.pagePaths.size } else 0)
                // v1.4.6 item 69: stringify=true sends a message that carries
                // attachments as PLAIN TEXT instead of the OpenAI content
                // array — for providers that reject arrays with "content
                // must be a string". Images are dropped, a note says so.
                if (stringify) {
                    arr.put(JSONObject().put("role", m.role).put("content",
                        Attachments.contentString(mm, allowPages)))
                    shapes.add("role " + m.role + ", string content (stringified; was " +
                        mm.atts.size + " attachment(s), " + nImg + " image part(s))")
                } else {
                    arr.put(JSONObject().put("role", m.role).put("content",
                        Attachments.buildContent(mm, allowPages, allowPages)))
                    shapes.add("role " + m.role + ", ARRAY content (" + mm.atts.size +
                        " attachment(s), " + nImg + " image part(s))")
                }
            } else if (m.content.isNotBlank()) {
                val ctext = cut[m] ?: m.content
                arr.put(JSONObject().put("role", m.role).put("content", ctext))
                shapes.add("role " + m.role + ", string content, " + ctext.length + " chars")
            }
        }
        if (tail != null) for (i in 0 until tail.length()) {
            arr.put(tail.get(i))
            shapes.add("tail entry (tool result)")
        }
        shapeTL.set(shapes)
        return arr
    }

    private fun netMsg(e: Exception, sawFirstChunk: Boolean, firstSec: Int = 30): String = when {
        e is SocketTimeoutException && !sawFirstChunk ->
            "No response in " + firstSec + " s — the model may be hanging, try another one"
        e.message != null && e.message!!.isNotEmpty() -> TraceLog.redact(e.message!!)
        else -> "Invalid response from provider"
    }

    /**
     * Blocking streaming chat. Call from a worker thread. A 200 whose payload
     * carries an error object is a failure, never a reply. onError receives
     * the message plus any partial text already streamed (P1-5: the partial
     * reply is kept, not discarded).
     */
    fun streamChat(p: Provider, model: String, system: String, history: List<Msg>,
                   flag: StopFlag, onDelta: (String) -> Unit,
                   onDone: (String, Int) -> Unit, onError: (String, String) -> Unit,
                   apiKey: String? = null, tools: JSONArray? = null, tail: JSONArray? = null,
                   promptTools: Boolean = false, allowPages: Boolean = true,
                   deepThink: Boolean = false, onThinking: (String) -> Unit = {},
                   onToolCalls: ((JSONArray) -> Unit)? = null,
                   onToolTokens: (Int) -> Unit = {},
                   watchdogMs: Long = 0L, timedOutFlag: AtomicBoolean? = null,
                   apiParams: JSONObject? = null,
                   onNotice: (String) -> Unit = {}) {
        // v1.4.2 combo watchdog: the "first response" is the first onDelta,
        // the first onThinking piece, or a tool call. Wrapping the callbacks
        // at the door catches every call site (SSE deltas, the plain-JSON
        // reply, prompt-mode flushes) without touching each one. watchdogMs
        // 0 (every non-combo caller) arms nothing — behaviour unchanged.
        val firstResp = AtomicBoolean(false)
        // P1-28: the watchdog cancels THIS attempt's call only. flag.call may
        // already point at the NEXT candidate's in-flight call by the time a
        // late watchdog fires — cancelling it would kill an innocent attempt.
        val myCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        var watchdog: Thread? = null
        val rawDelta = onDelta
        val rawThink = onThinking
        val onDelta2: (String) -> Unit
        val onThinking2: (String) -> Unit
        if (watchdogMs > 0L) {
            onDelta2 = { s -> noteFirstResponse(firstResp, watchdog); rawDelta(s) }
            onThinking2 = { s -> noteFirstResponse(firstResp, watchdog); rawThink(s) }
        } else {
            onDelta2 = rawDelta
            onThinking2 = rawThink
        }
        // v1.2.7 item 24: codex-mode providers speak the Responses API.
        val responses = ResponsesApi.uses(p)
        TraceLog.log("net", "stream start provider=" + p.name + " model=" + model +
            " history=" + history.size + (if (responses) " mode=responses" else ""))
        var sawFirstChunk = false
        var lastEvent = ""
        var resp: Response? = null
        var firstMs = STREAM_DEADLINE_MS
        val sb = StringBuilder()
        var tokens = -1
        // v1.2.4 item 18: native tool_calls accumulate across stream deltas;
        // prompt mode holds the text back until it is clearly not a tool call.
        // Muse residual A24 r2 (Dec 15): accumulation lives in
        // ToolCallAccumulator (id/index/anon keying, fragmented-name
        // reconstruction, same-tool parallel split) so the suite pins it.
        val tcAccum = ToolCallAccumulator(toolNameSet(tools))
        var finishTool = false
        // P1-23: a stream is complete only when a terminal marker arrived —
        // [DONE], any finish_reason, or the Responses completed/incomplete
        // event. A clean EOF without one is a cut-off stream, not a success.
        var sawTerminal = false
        // P1-35 residual: an incomplete stream that produced no text names
        // the reason instead of the bare "invalid response" error.
        var terminalNote = ""
        // A35 r2: non-null once the provider says the reply is incomplete
        // (stream event or plain-JSON status). Blocks prompt-mode tool
        // execution and drives the single cut-off note.
        var incompleteReason: String? = null
        // v1.2.7 item 24: native chat-completions tools don't exist on the
        // Responses API — the prompt-based tool protocol runs instead.
        var sys = system
        var promptMode2 = promptTools
        if (responses && tools != null && !promptTools) {
            promptMode2 = true
            sys = sys + ToolKit.promptBlock()
        }
        var held: StringBuilder? = if (promptMode2) StringBuilder() else null
        fun flushHeld() {
            val h = held
            if (h != null && h.isNotEmpty()) { held = null; sb.append(h); onDelta2(h.toString()) }
            else if (h != null) held = null
        }
        // R2-B P1-4: inline <think>...</think> in string content is routed
        // to the thinking channel (DeepThink on) or dropped (off), exactly
        // like the dedicated reasoning fields — never into sb/the answer.
        // The splitter holds a partial tag split across deltas back, so no
        // fragment of the tag itself can leak into the bubble either.
        val thinkSplit = Thinking.InlineSplitter()
        fun emitAnswer(piece: String) {
            val h = held
            if (h != null) {
                h.append(piece)
                // v1.4.2: even held (possible tool-call) text
                // means the provider answered.
                noteFirstResponse(firstResp, watchdog)
                val lead = h.toString().trimStart()
                if (lead.isNotEmpty() && !lead.startsWith("{")) {
                    held = null
                    sb.append(h)
                    onDelta2(h.toString())
                }
                // else: still possibly a JSON tool call — keep holding
            } else { sb.append(piece); onDelta2(piece) }
        }
        fun emitSplit(raw: String) {
            val parts = thinkSplit.feed(raw)
            if (deepThink && parts.second.isNotEmpty()) onThinking2(parts.second)
            if (parts.first.isNotEmpty()) emitAnswer(parts.first)
        }
        // End of the SSE loop: a held partial-tag tail is literal text on
        // whichever side of the block the stream ended (answer tail joins
        // held/sb so prompt-mode parsing and onDone see it whole).
        fun flushThinkTail() {
            val parts = thinkSplit.finish()
            if (deepThink && parts.second.isNotEmpty()) onThinking2(parts.second)
            if (parts.first.isNotEmpty()) {
                val h = held
                if (h != null) h.append(parts.first)
                else { sb.append(parts.first); onDelta2(parts.first) }
            }
        }
        try {
            // P1-4: no temperature parameter — reasoning models reject a
            // non-default temperature with HTTP 400.
            val vision = true   // v1.2.8 item 27: pages no longer gated on the vision catalog
            // DeepThink: one body builder so the unsupported-field retry can
            // rebuild the request without the reasoning fields.
            // v1.4.6 item 69: stringify rebuilds the history with string-only
            // content for the array-content rejection retry.
            fun reqBody(dropReasoning: Boolean, stringify: Boolean = false): JSONObject {
                val msgs = historyJson(sys, history, tail, vision, allowPages, p.agentMode, model, stringify)
                val b = if (responses) ResponsesApi.buildBody(model, msgs)
                else JSONObject()
                    .put("model", model)
                    .put("messages", msgs)
                    .put("stream", true)
                if (tools != null && !responses) { b.put("tools", tools); b.put("tool_choice", "auto") }
                // Wishlist item 3: the user's per-model temperature / max_tokens.
                // Only fields the user actually set are sent (P1-4: reasoning
                // models reject a non-default temperature with HTTP 400).
                // DeepThink: skip temperature whenever the toggle is on.
                ModelParams.apply(b, Store.params(p.id, model), responses, skipTemperature = deepThink)
                // Muse residual C12: sampling params a LAN client sent on
                // /v1/chat/completions or /v1/messages are applied last, so
                // an explicit client ask overrides the per-model defaults.
                ModelParams.applyApiParams(b, apiParams, responses)
                if (deepThink && !dropReasoning) {
                    if (responses) b.put("reasoning", JSONObject().put("effort", "medium").put("summary", "auto"))
                    else b.put("reasoning_effort", "medium")
                }
                return b
            }
            // P1-13 pattern: a 400 that looks like an unknown / unsupported
            // reasoning field gets ONE retry without it; the stream then
            // continues normally with thinking empty. Logged, never an error.
            var dropped = false
            // v1.4.6 item 69: spent after the ONE string-only content retry.
            var stringified = false
            var respX: Response? = null
            // v1.4.2: arm the combo watchdog once per attempt — no first
            // response within the budget cancels THIS candidate's call only
            // (never flag.stop, which would abort the whole message), so the
            // combo chain can move to its next entry.
            // P0-1: the arm/decide logic moved into armWatchdog() so the JVM
            // suite can pin "a first response disarms the watchdog".
            if (watchdogMs > 0L) watchdog = armWatchdog(watchdogMs, firstResp, flag, timedOutFlag, myCall)
            while (true) {
                val body = reqBody(dropped, stringified)
                // A31 r2: historyJson's attachment drop reaches the USER,
                // not only the model. takeAttDropNote consumes it once.
                val dropNote = takeAttDropNote()
                if (dropNote.isNotEmpty()) onNotice(dropNote)
                // P1-20: the Responses API gets the SAME 600 s whole-call
                // ceiling as chat — the old 180 s total timeout cancelled
                // long codex reasoning streams mid-delta; stalls are still
                // caught by the per-read timeouts set at first chunk.
                firstMs = STREAM_DEADLINE_MS
                // P1-32: API calls use the no-auto-redirect client.
                // Muse residual A20 r2 (Dec 15): Responses attempts execute
                // (and follow hops) on the 180 s-read client so the header
                // wait gets the first-response budget; plain chat keeps
                // the 60 s-read client.
                val client = apiClientFor(responses)
                val call = client.newCall(
                    req(p, if (responses) "/responses" else "/chat/completions", "text/event-stream",
                        body.toString().toByteArray(Charsets.UTF_8), apiKey))
                call.timeout().timeout(firstMs, TimeUnit.MILLISECONDS)
                // P1-19: a stop that landed while the body was built must not
                // send the request. Muse residual A19 r2 (Dec 15): the same
                // for a combo watchdog that fired while the body was built
                // (or between 400-retry iterations) — publishAttemptCall
                // cancels the fresh call when either is standing.
                publishAttemptCall(call, flag, myCall, timedOutFlag)
                if (flag.stop.get()) { onDone(sb.toString(), -1); return }
                if (timedOutFlag?.get() == true) {
                    onError("no first response in " + (watchdogMs / 1000) + "s", sb.toString())
                    return
                }
                val rr = execFollow(client, call, firstMs, onHop = { c ->
                    // Muse residual A19 (Dec 15): a stop that landed between
                    // the publish and the execute of a redirect hop was lost —
                    // the new call ran to completion. Muse residual A19 r2:
                    // a watchdog that fired in the same window lost the hop
                    // the same way. Publishing cancels the fresh call at
                    // once when either is standing.
                    publishAttemptCall(c, flag, myCall, timedOutFlag) })
                if (rr.code == 400) {
                    val eb = try { bodyText(rr, MAX_BODY) } catch (e: Exception) { "" }
                    val pmsg = providerMsg(eb)
                    rr.close()
                    // v1.4.6 item 73: the raw body joins the error ring buffer.
                    TraceLog.errorBody(400, p.name, model, eb)
                    // v1.4.6 item 69: array-content rejection — ONE retry with
                    // a string-only history (images dropped, a note says so).
                    if (!stringified && pmsg.contains("content must be a string", ignoreCase = true)) {
                        stringified = true
                        Store.log("chat 400 " + shapeHint(pmsg) + " — retrying once with string-only content (images dropped)")
                        continue
                    }
                    if (deepThink && !dropped && Thinking.looksUnsupported(eb)) {
                        dropped = true
                        Store.log("chat 400 looks like an unsupported reasoning field — retrying once without it")
                        continue
                    }
                    onError("400 — " + pmsg.ifEmpty { "HTTP 400" }, "")
                    return
                }
                respX = rr
                break
            }
            val r = respX!!
            resp = r
            val code = r.code
            if (code in 200..299) {
                // v1.0.0 edge case: some providers ignore stream:true and
                // answer a plain JSON completion. Serve that as one delta
                // instead of dying with "invalid response".
                // P2-B: an "Application/JSON" Content-Type used to miss this
                // check and the plain-JSON reply died as an SSE parse error.
                if ((r.header("Content-Type") ?: "").lowercase().contains("application/json")) {
                    // Wishlist item 33: the raw 200 body is kept outside the
                    // parse try so an unparseable one can be logged below.
                    val rawBody = try { bodyText(r, MAX_BODY) } catch (e: Exception) { "" }
                    try {
                        val j = JSONObject(rawBody)
                        // P1-22: some providers send {"error": "text"} — a
                        // string error is as fatal as the object form.
                        val jerr = j.opt("error")
                        // P1-22 regression: "error":null in a success payload is no error.
                        if (jerr != null && jerr != JSONObject.NULL && !(jerr is String && jerr.isBlank())) {
                            val m = when (jerr) {
                                is String -> jerr
                                is JSONObject -> jerr.optString("message").ifEmpty { jerr.optString("code", "error") }
                                else -> "error"
                            }
                            Store.log("chat 200-with-error: " + m)
                            onError(modelFail(m), sb.toString())
                            return
                        }
                        if (responses) {
                            if (deepThink) {
                                val sp = ResponsesApi.summaryText(j)
                                if (sp.isNotEmpty()) onThinking2(sp)
                            }
                            // A35 r2: a plain-JSON incomplete body was served
                            // as a complete reply (no note), its prompt-mode
                            // tool call executed, and an empty one died as
                            // generic "invalid response".
                            if (j.optString("status") == "incomplete") {
                                incompleteReason =
                                    j.optJSONObject("incomplete_details")
                                        ?.optString("reason").orEmpty()
                            }
                            // C22 r4: the usage total is read BEFORE the
                            // prompt-mode tool dispatch, so a Responses
                            // plain-JSON tool round exports the provider's
                            // real figure, never the text-length estimate.
                            val us2 = j.optJSONObject("usage")
                            if (us2 != null) { val t = us2.optInt("total_tokens", -1); if (t > 0) tokens = t }
                            val piece = ResponsesApi.completedText(j)
                            if (promptMode2 && piece.isNotEmpty() && incompleteReason == null) {
                                val pc = ToolKit.parseCall(piece)
                                if (pc != null && onToolCalls != null) {
                                // C22 r3: the round's token figure rides out with the calls.
                                onToolTokens(if (tokens > 0) tokens else estTokens(sb.length + piece.length + pc.second.toString().length))
                                onToolCalls(syntheticCalls(pc.first, pc.second)); return
                            }
                            }
                            if (piece.isNotEmpty()) {
                                sb.append(piece); onDelta2(piece)
                                incompleteReason?.let {
                                    val note = incompleteNote(it)
                                    sb.append(note); onDelta2(note)
                                }
                            }
                        } else {
                        val ch = j.optJSONArray("choices")
                        val msg0 = ch?.optJSONObject(0)?.optJSONObject("message")
                        // P1-22: a refusal inside the plain-JSON body is
                        // surfaced exactly like the SSE path's — the refusal
                        // text is the model's answer and must reach the user
                        // and the failover chain, never die as a bare
                        // "Invalid response from provider".
                        val jref = strOrEmpty(msg0, "refusal")
                        if (jref.isNotEmpty()) {
                            Store.log("chat 200 refusal: " + jref.take(120))
                            onError(modelFail(jref), sb.toString()); return
                        }
                        if (deepThink) {
                            val tp = Thinking.fromMessage(msg0)
                            if (tp.isNotEmpty()) onThinking2(tp)
                        }
                        // C22 r3: the usage total is read BEFORE the tool
                        // branch, so a tool round exports the real figure.
                        val us0 = j.optJSONObject("usage")
                        if (us0 != null) { val t0us = us0.optInt("total_tokens", -1); if (t0us > 0) tokens = t0us }
                        val tcs = msg0?.optJSONArray("tool_calls")
                        if (tcs != null && tcs.length() > 0 && onToolCalls != null) {
                            // P1-23 r2 (Muse, Dec 15): the non-streaming branch
                            // dispatched raw tool_calls — malformed arguments reached
                            // the executor, which ran the tool with {}. Validate
                            // first, like the streaming branch does.
                            if (!validTcs(tcs)) {
                                TraceLog.log("net", "malformed tool arguments — refusing to execute")
                                onError(modelFail("the model returned malformed tool arguments"), sb.toString()); return
                            }
                            onToolTokens(if (tokens > 0) tokens else estTokens(sb.length + tcs.toString().length))
                            onToolCalls(tcs); return
                        }
                        // P1-21: JSON null / array content must not stream the
                        // literal text "null" or raw array JSON.
                        val delta0 = ch?.optJSONObject(0)?.optJSONObject("delta")
                        val rawPiece = contentText(msg0).ifEmpty { contentText(delta0) }
                        // R2-B P1-4: reasoning array parts and inline think
                        // blocks go to thinking, never into the answer.
                        val splitPiece = Thinking.splitInline(rawPiece)
                        if (deepThink) {
                            val rp2 = contentReasoning(msg0)
                                .ifEmpty { contentReasoning(delta0) }
                            val thk2 = listOf(rp2, splitPiece.second)
                                .filter { it.isNotEmpty() }.joinToString("\n")
                            if (thk2.isNotEmpty()) onThinking2(thk2)
                        }
                        val piece = splitPiece.first
                        if (promptMode2 && piece.isNotEmpty()) {
                            val call = ToolKit.parseCall(piece)
                            if (call != null && onToolCalls != null) {
                                onToolTokens(if (tokens > 0) tokens else estTokens(sb.length + piece.length + call.second.toString().length))
                                onToolCalls(syntheticCalls(call.first, call.second)); return
                            }
                        }
                        if (piece.isNotEmpty()) { sb.append(piece); onDelta2(piece) }
                        val us = j.optJSONObject("usage")
                        if (us != null) { val t = us.optInt("total_tokens", -1); if (t > 0) tokens = t }
                        }
                    } catch (e: Exception) {
                        // Wishlist item 33: an unparseable 200 body is logged
                        // (first 200 chars) so the provider's junk is visible
                        // in the trace instead of vanishing into a dead end.
                        if (rawBody.isNotBlank())
                            TraceLog.log("net", "unparseable 200 body (" + rawBody.length + " chars)")
                    }
                    if (sb.isBlank()) {
                        val ir = incompleteReason
                        if (ir != null) onError(
                            "response incomplete" + (if (ir.isNotEmpty()) ": " + ir else ""), "")
                        else onError(modelFail("Invalid response from provider"), "")
                        return
                    }
                    TraceLog.log("net", "stream done (json body) tokens=" + tokens + " chars=" + sb.length)
                    onDone(sb.toString(), tokens)
                    return
                }
                var failed = false
                // P2-3: a 2xx SSE response with no body used to NPE on the
                // !! — a null body is a clean error instead.
                val sseBody = r.body
                if (sseBody == null) { onError("HTTP " + code + " — empty response body", ""); return }
                val source = sseBody.source()
                // Muse residual A20 (Dec 15): the wait for the FIRST event ran
                // on the client's 60 s read timeout — a slow provider died
                // before RESP_FIRST_MS could ever apply. Pre-first-event reads
                // get the first-response budget; the first chunk switches to
                // the idle/read budget below. Muse residual A20 r2: that
                // budget is Responses-only — plain chat is back to 60 s.
                try { source.timeout().timeout(firstEventTimeoutMs(responses), TimeUnit.MILLISECONDS) } catch (e: Exception) {}
                // P1-8: per the SSE spec, consecutive `data:` lines accumulate
                // until a blank line and the joined payload is ONE event;
                // `event:`/`id:` fields and comment lines are ignored as
                // before (the Responses dialect is told apart by the JSON's
                // own type field).
                var sseTotal = 0L
                val dataBuf = StringBuilder()
                loop@ while (true) {
                    if (flag.stop.get()) break
                    val line = try { readLineCapped(source, SSE_LINE_CAP) } catch (e: IllegalStateException) {
                        // P1-18: the cap threw — abort with a clean error
                        // instead of OOMing on a hostile or broken stream.
                        TraceLog.log("net", "sse line cap exceeded")
                        onError("provider stream too large — aborted", sb.toString())
                        return
                    } catch (e: Exception) {
                        if (flag.stop.get()) break@loop else throw e
                    }
                    if (line != null) {
                        sseTotal += line.length
                        if (sseTotal > SSE_TOTAL_CAP) {
                            TraceLog.log("net", "sse stream cap exceeded (" + sseTotal + " bytes)")
                            onError("provider stream too large — aborted", sb.toString())
                            return
                        }
                    }
                    var event: String
                    if (line == null) {
                        // P1-8: some servers omit the final blank line — flush.
                        if (dataBuf.isEmpty()) break
                        event = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (event == "[DONE]") sawTerminal = true
                        if (event.isEmpty() || event == "[DONE]") break
                    } else if (line.startsWith("data:")) {
                        // P1-18: one joined event is capped too — many data:
                        // lines cannot build an unbounded event.
                        if (dataBuf.length + line.length > SSE_EVENT_CAP) {
                            TraceLog.log("net", "sse event cap exceeded")
                            onError("provider stream too large — aborted", sb.toString())
                            return
                        }
                        dataBuf.append(line.substring(5).trim()).append('\n')
                        continue
                    } else if (line.isNotEmpty()) {
                        continue // event:/id:/retry/comment lines
                    } else {
                        // blank line ends the event
                        val p = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (p.isEmpty()) continue
                        if (p == "[DONE]") { sawTerminal = true; break }
                        event = p
                    }
                    val payload = event
                    lastEvent = event
                    if (!sawFirstChunk) {
                        sawFirstChunk = true
                        TraceLog.log("net", "stream first chunk")
                        try { source.timeout().timeout(idleTimeoutMs(responses), TimeUnit.MILLISECONDS) } catch (e: Exception) {}
                        // Muse residual A20 (Dec 15): the CALL timeout is the
                        // whole-stream ceiling (STREAM_DEADLINE_MS); shrinking
                        // it to the idle/read budget here killed long streams
                        // 180 s (responses) or 60 s (chat) after the first
                        // event. Only the per-read timeout changes (the source
                        // line above). Muse residual A20 r2: the Responses
                        // idle budget IS that ceiling now, so silence after
                        // response.created is bounded by the ceiling alone.
                    }
                    // Wishlist item 33: an event the JSON parser rejects is
                    // logged (first 200 chars) instead of vanishing silently.
                    val j = try { JSONObject(payload) } catch (e: Exception) {
                        TraceLog.log("net", "unparseable event (" + payload.length + " chars)")
                        continue
                    }
                    // P1-22: string-form errors count here too.
                    val errV = j.opt("error")
                    // P1-22 regression: "error":null in a success payload is no error.
                    if (errV != null && errV != JSONObject.NULL && !(errV is String && errV.isBlank())) {
                        failed = true
                        val m = when (errV) {
                            is String -> errV
                            is JSONObject -> errV.optString("message").ifEmpty { errV.optString("code", "error") }
                            else -> "error"
                        }
                        Store.log("chat 200-with-error: " + m)
                        TraceLog.errorBody(200, p.name, model, payload)
                        onError(modelFail(m), sb.toString())
                        return
                    }
                    if (responses) {
                        val type = j.optString("type")
                        // DeepThink: reasoning summary deltas and part-added
                        // events carry the thinking — never into sb.
                        if (deepThink) {
                            val rp = ResponsesApi.reasoningDeltaOf(j)
                            if (rp.isNotEmpty()) onThinking2(rp)
                        }
                        val piece = ResponsesApi.deltaOf(j)
                        if (piece.isNotEmpty()) {
                            val h = held
                            if (h != null) {
                                h.append(piece)
                                // v1.4.2: even held (possible tool-call) text
                                // means the provider answered.
                                noteFirstResponse(firstResp, watchdog)
                                val lead = h.toString().trimStart()
                                if (lead.isNotEmpty() && !lead.startsWith("{")) {
                                    held = null
                                    sb.append(h)
                                    onDelta2(h.toString())
                                }
                                // else: still possibly a JSON tool call — keep holding
                            } else { sb.append(piece); onDelta2(piece) }
                        }
                        // P1-35 r2 (Muse, Dec 15): an incomplete response is a
                        // truncation signal, not an error — failing over here ran
                        // BEFORE the completedText safety net, which left the
                        // terminalNote path dead code. Skip failMsg for it.
                        val fail = if (j.optString("type") == "response.incomplete") null
                                   else ResponsesApi.failMsg(j)
                        if (fail != null) {
                            Store.log("chat 200-with-error: " + fail)
                            TraceLog.errorBody(200, p.name, model, payload)
                            onError(modelFail(fail), sb.toString())
                            return
                        }
                        if (type == "response.completed" || type == "response.incomplete") {
                            sawTerminal = true
                            val us = j.optJSONObject("response")?.optJSONObject("usage")
                            if (us != null) { val t = us.optInt("total_tokens", -1); if (t > 0) tokens = t }
                            if (type == "response.incomplete") {
                                incompleteReason =
                                    j.optJSONObject("response")?.optJSONObject("incomplete_details")
                                        ?.optString("reason").orEmpty()
                            }
                            // A35 r2: merge the payload's full text with what
                            // already streamed (sb + held) by SUFFIX only.
                            // The old blank-sb check appended the whole
                            // payload on top of held text (answer twice),
                            // dropped the payload tail when sb was non-blank,
                            // and lost the cut-off note on the held path.
                            val full = ResponsesApi.completedText(j)
                            val current = sb.toString() + (held?.toString() ?: "")
                            val tail = mergeTail(current, full)
                            if (tail.isNotEmpty()) {
                                val h = held
                                if (h != null && incompleteReason == null) {
                                    // still possibly a prompt-mode tool call;
                                    // the end-of-stream parse decides
                                    h.append(tail)
                                } else {
                                    if (h != null) {
                                        held = null
                                        sb.append(h); onDelta2(h.toString())
                                    }
                                    sb.append(tail); onDelta2(tail)
                                }
                            }
                            val ir = incompleteReason
                            if (ir != null) {
                                // flush held as visible text (never a tool
                                // call), then the note exactly once
                                val h = held
                                if (h != null && h.isNotEmpty()) {
                                    held = null
                                    sb.append(h); onDelta2(h.toString())
                                } else held = null
                                if (sb.isNotBlank()) {
                                    val note = incompleteNote(ir)
                                    sb.append(note); onDelta2(note)
                                    Store.log("chat response.incomplete — kept the text with a cut-off note")
                                } else {
                                    terminalNote = "response incomplete" +
                                        (if (ir.isNotEmpty()) ": " + ir else "")
                                }
                            }
                            break@loop
                        }
                        continue@loop
                    }
                    val choices = j.optJSONArray("choices")
                    if (choices != null && choices.length() > 0) {
                        val c0 = choices.optJSONObject(0)
                        val delta = c0?.optJSONObject("delta")
                        if (tools != null) {
                            val tcs = delta?.optJSONArray("tool_calls")
                            if (tcs != null) for (k in 0 until tcs.length()) {
                                val tc = tcs.optJSONObject(k) ?: continue
                                // v1.4.2: a tool call is a first response too.
                                noteFirstResponse(firstResp, watchdog)
                                // Muse residual A24 r2 (Dec 15): keying,
                                // splitting and name reconstruction live in
                                // ToolCallAccumulator.feed — id without
                                // index binds no slot, index-then-id merges,
                                // anon fragments never stale-attach.
                                val fn = tc.optJSONObject("function")
                                tcAccum.feed(
                                    strOrEmpty(tc, "id"),
                                    tc.has("index"),
                                    tc.optInt("index", k),
                                    strOrEmpty(fn, "name"),
                                    strOrEmpty(fn, "arguments"))
                            }
                        }
                        // P1-23: ANY finish_reason is a terminal marker, with
                        // or without a tool round — a provider that ends with
                        // finish_reason=stop and no [DONE] completes normally
                        // instead of erroring as a cut-off. tool_calls
                        // additionally opens the tool round.
                        val fr = strOrEmpty(c0, "finish_reason")
                        if (fr.isNotEmpty()) sawTerminal = true
                        if (fr == "tool_calls") finishTool = true
                        // P1-22: a refusal arrives as a delta/message field —
                        // surface it instead of pretending the stream said
                        // nothing.
                        val refusal = strOrEmpty(delta, "refusal").ifEmpty { strOrEmpty(c0, "refusal") }
                        if (refusal.isNotEmpty()) {
                            failed = true
                            Store.log("chat 200 refusal: " + refusal.take(120))
                            onError(modelFail(refusal), sb.toString())
                            return
                        }
                        // DeepThink: reasoning_content first, then reasoning —
                        // into onThinking only, NEVER into the answer buffer.
                        if (deepThink) {
                            val rp = Thinking.pieceFromDelta(delta)
                            if (rp.isNotEmpty()) onThinking2(rp)
                            // R2-B P1-4: reasoning-type content parts too.
                            val rp3 = contentReasoning(delta)
                            if (rp3.isNotEmpty()) onThinking2(rp3)
                        }
                        // R2-B P1-4: inline think blocks split out of the
                        // string content before it can reach sb/held.
                        val piece = contentText(delta)
                        if (piece.isNotEmpty()) emitSplit(piece)
                    }
                    val usage = j.optJSONObject("usage")
                    if (usage != null) {
                        val t = usage.optInt("total_tokens", -1)
                        if (t > 0) tokens = t
                    }
                }
                if (failed) return
                flushThinkTail()
                if (flag.stop.get()) { flushHeld(); onDone(sb.toString(), tokens); return }
                // P1-23: a stream that ran out of bytes with no [DONE] and no
                // finish_reason is a cut-off — the partial must not pass as a
                // complete reply and half-streamed tool args must not execute.
                if (!sawTerminal) {
                    TraceLog.log("net", "stream truncated — no [DONE]/finish_reason")
                    flushHeld()
                    onError(modelFail("stream cut off before completion — try again"), sb.toString())
                    return
                }
                // v1.2.4: a native tool-call round ends with no visible text —
                // hand the calls to the caller instead of erroring. P1-23: only
                // on finish_reason=tool_calls — a truncated stream must not
                // execute half-streamed arguments.
                if (tcAccum.accs.isNotEmpty() && finishTool && onToolCalls != null) {
                    // P1-23: arguments are validated BEFORE they reach an
                    // executor — a provider that streams malformed args must
                    // produce a failure the chain can fail over on, never a
                    // call that dies inside the tool runner. Muse residual
                    // A24 r2 (Dec 15): a blank name (an args-only fragment
                    // that could not be attached) is malformed too — it
                    // must never dispatch as an unknown/empty tool.
                    var malformed = false
                    val arr = JSONArray()
                    for (k2 in tcAccum.accs.keys) {
                        val e = tcAccum.accs[k2]!!
                        val argStr = e.args.toString()
                        if (e.name.isBlank() || !validToolArgs(argStr)) { malformed = true; break }
                        arr.put(JSONObject()
                            .put("id", e.id.ifEmpty { "call_" + (arr.length() + 1) })
                            .put("type", "function")
                            .put("function", JSONObject()
                                .put("name", e.name)
                                .put("arguments", argStr.ifBlank { "{}" })))
                    }
                    if (malformed) {
                        TraceLog.log("net", "malformed tool arguments — refusing to execute")
                        onError(modelFail("the model returned malformed tool arguments"), sb.toString())
                        return
                    }
                    TraceLog.log("net", "stream tool_calls=" + arr.length())
                    // P1-35 r2: a held prompt-mode lead is not discarded — it is
                    // flushed as visible text before the tool calls hand off.
                    val hT = held
                    if (hT != null && hT.isNotEmpty()) { held = null; sb.append(hT); onDelta2(hT.toString()) }
                    onToolTokens(if (tokens > 0) tokens else estTokens(sb.length + arr.toString().length))
                    onToolCalls(arr)
                    return
                }
                val hEnd = held
                if (hEnd != null && hEnd.isNotEmpty()) {
                    // A35 r2: an incomplete reply's held text is shown, never
                    // executed as a tool call (its arguments may be cut off).
                    val call = if (incompleteReason == null)
                        ToolKit.parseCall(hEnd.toString()) else null
                    if (call != null && onToolCalls != null) {
                        TraceLog.log("net", "stream prompt tool call: " + call.first)
                        onToolTokens(if (tokens > 0) tokens else estTokens(sb.length + hEnd.length + call.second.toString().length))
                        onToolCalls(syntheticCalls(call.first, call.second))
                        return
                    }
                    held = null
                    sb.append(hEnd)
                    onDelta2(hEnd.toString())
                }
                if (sb.isBlank()) {
                    TraceLog.log("net", "stream empty (last event " + lastEvent.length + " chars)")
                    onError(modelFail(terminalNote.ifEmpty { "Invalid response from provider" }), ""); return
                }
                TraceLog.log("net", "stream done tokens=" + tokens + " chars=" + sb.length)
                onDone(sb.toString(), tokens)
            } else {
                // P1-8: fall back to non-streaming only on 5xx. Auth (401/403)
                // and rate-limit (429) errors must not be sent twice.
                val errBody = try { bodyText(r, MAX_BODY) } catch (e: Exception) { "" }
                var msg = code.toString() + " — " + providerMsg(errBody).ifEmpty { "HTTP " + code }
                // v1.4.6 item 73: rate-limit headers make the trace actionable.
                val ra = r.header("retry-after")
                if (!ra.isNullOrBlank()) {
                    val secs = ra.trim().toLongOrNull()
                    msg += if (secs != null) " (retry after " + secs + "s)"
                    else " (retry-after: " + ra.take(40) + ")"
                }
                // v1.4.6 item 73: the raw body joins the error ring buffer.
                TraceLog.errorBody(code, p.name, model, errBody)
                // v1.3.20 item 61: a keyless provider's 401/403 must say what
                // it means, not show a bare INVALID_TOKEN.
                if (code in 401..403 && p.validKeys().isEmpty())
                    msg += " — this provider has no API key: add one in Providers, or this model needs an account"
                if (code in 500..599) {
                    Store.log("chat HTTP " + code + " — retrying non-streaming once after backoff")
                    // P1-19: the backoff honours Stop — a user stop or a
                    // watchdog cancel ends the sleep within one 50 ms slice
                    // instead of after the full 750 ms.
                    stopAwareBackoff(flag.stop, 750L)
                    if (flag.stop.get()) { onDone(sb.toString(), -1); return }
                    // Muse residual A19 r2 (Dec 15): if the combo watchdog
                    // already fired (it was past its sleep before the 5xx
                    // disarm below could interrupt it), this attempt has
                    // timed out — the fallback must not run and report
                    // success over the timeout.
                    if (timedOutFlag?.get() == true) {
                        onError("no first response in " + (watchdogMs / 1000) + "s", sb.toString())
                        return
                    }
                    try {
                        // P0-1: the 5xx reply already answered, so the combo
                        // watchdog is disarmed here — a slow non-streaming
                        // fallback must run to completion, not be cancelled at
                        // the 30 s first-response mark.
                        noteFirstResponse(firstResp, watchdog)
                        // P0-1: thinking is emitted exactly ONCE through the
                        // wrapped callback below (nonStreaming gets a no-op),
                        // and StopFlag.call is pointed at the actually-running
                        // fallback call so a watchdog cancel or a user stop
                        // targets the live request, never the dead stream call.
                        // P2-3: the fallback retries with the key the stream
                        // actually used, not the provider's first key.
                        val r2 = nonStreaming(p, model, sys, history, tools, tail, promptMode2,
                            allowPages, deepThink = deepThink, onThinking = {},
                            // Muse residual A30 (Dec 15): the fallback call
                            // must not overwrite a standing stop — the publish
                            // cancels it instead of running it. Muse residual
                            // A19 r2: it also publishes to myCall, so a
                            // watchdog firing mid-fallback cancels the live
                            // fallback call, and a publish after the watchdog
                            // fired cancels at once.
                            callHook = { c -> publishAttemptCall(c, flag, myCall, timedOutFlag) },
                            apiKey = apiKey,
                            // C12 (Muse, Dec 15): the fallback carries the
                            // client's sampling params too.
                            apiParams = apiParams)
                        // Muse residual A19 r2 (Dec 15): a fallback that
                        // landed after the watchdog fired (cancel raced the
                        // body read) is the timeout outcome, not a success.
                        if (timedOutFlag?.get() == true && !flag.stop.get()) {
                            onError("no first response in " + (watchdogMs / 1000) + "s", sb.toString())
                            return
                        }
                        if (r2.calls != null) {
                            noteFirstResponse(firstResp, watchdog)
                            // P1-30: a tool-call reply with no tool handler is
                            // an error, never an empty success.
                            // C22 r3: the fallback round's token figure rides out too.
                            if (onToolCalls != null) {
                                onToolTokens(if (r2.tokens > 0) r2.tokens
                                    else estTokens(r2.content.length + r2.calls.toString().length))
                                onToolCalls(r2.calls)
                            }
                            else onError("the model tried to call a tool but tools are unavailable here",
                                sb.toString())
                        } else {
                            if (r2.thinking.isNotEmpty()) onThinking2(r2.thinking)
                            onDone(r2.content, r2.tokens)
                        }
                    } catch (he: HttpErr) {
                        onError(he.status.toString() + " — " + (he.message ?: "error"), sb.toString())
                    } catch (e: Exception) {
                        onError(netMsg(e, true), sb.toString())
                    }
                } else {
                    onError(msg, sb.toString())
                }
            }
        } catch (e: Exception) {
            TraceLog.log("net", "stream error: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
            if (flag.stop.get()) onDone(sb.toString(), -1)
            else onError(netMsg(e, sawFirstChunk, (firstMs / 1000).toInt()), sb.toString())
        } finally {
            watchdog?.interrupt()
            try { resp?.close() } catch (e: Exception) {}
        }
    }

    /** v1.4.2 combo: classify one candidate's failure. The 10 s first-response
     *  watchdog timeout counts as ONE failure outcome and the chain moves on
     *  (a short park, never the busy cooldown, never a user stop); a
     *  retryable provider error moves on too; anything else is a hard fail
     *  for the whole message. A user stop keeps today's path — the callers
     *  discard it. Pure, so the JVM tests pin the classification. */
    /** P0-1 seam: the combo first-response watchdog, extracted so the JVM
     *  suite can pin its behaviour. Sleeps watchdogMs; if by then no first
     *  response (a delta, a thinking piece, or a tool call) arrived and the
     *  whole message was not stopped, it marks THIS attempt timed out and
     *  cancels only this candidate's call (never flag.stop). An interrupt —
     *  what onDelta2/onThinking2 fire on the first response — disarms it. */
    /** Muse residual C22 r5 (Dec 16): token estimate floor. The plain
     *  length/4 estimate read 0 for any reply under 4 chars, so a real
     *  short answer recorded zero tokens in stats and the usage log.
     *  Any non-empty text estimates at least 1; empty stays 0. */
    internal fun estTokens(chars: Int): Int =
        if (chars <= 0) 0 else maxOf(1, chars / 4)

    /** Muse residual A19 r3 (Dec 16): firstResp is a CLAIM, not a flag
     *  two sides write independently. Exactly one of {first response,
     *  watchdog timeout} wins the false->true CAS; timedOutFlag says the
     *  watchdog was the winner. The old check-then-set let a descheduled
     *  watchdog cancel a stream whose first delta had just landed, or
     *  stamp timedOut after the 5xx fallback had disarmed, completed and
     *  passed its post-check. Returns true when this call won the claim. */
    internal fun noteFirstResponse(firstResp: java.util.concurrent.atomic.AtomicBoolean,
                                   watchdog: Thread?): Boolean {
        val won = firstResp.compareAndSet(false, true)
        watchdog?.interrupt()
        return won
    }

    /** Muse residual A19 r3 (Dec 16): the watchdog side of the claim.
     *  A user stop standing first means no timeout is stamped at all. */
    internal fun claimTimeout(firstResp: java.util.concurrent.atomic.AtomicBoolean,
                              flag: StopFlag,
                              timedOutFlag: java.util.concurrent.atomic.AtomicBoolean?): Boolean {
        if (flag.stop.get()) return false
        if (!firstResp.compareAndSet(false, true)) return false
        timedOutFlag?.set(true)
        return true
    }

    internal fun armWatchdog(watchdogMs: Long, firstResp: java.util.concurrent.atomic.AtomicBoolean,
                             flag: StopFlag, timedOutFlag: java.util.concurrent.atomic.AtomicBoolean?,
                             myCall: java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>? = null): Thread {
        val t = Thread {
            try { Thread.sleep(watchdogMs) } catch (e: InterruptedException) { return@Thread }
            if (claimTimeout(firstResp, flag, timedOutFlag)) {
                // P1-28: cancel THIS attempt's call only — flag.call may
                // already point at the next candidate's in-flight call.
                val c = myCall?.get()
                try { c?.cancel() } catch (e: Exception) {}
            }
        }
        t.isDaemon = true
        t.start()
        return t
    }

    /** Muse residual A19 r2 (Dec 15): publish THIS attempt's live call
     *  (initial, redirect hop, 400-retry, non-streaming fallback) so a
     *  stop or the combo watchdog cancels the request actually running.
     *  The watchdog sets timedOut BEFORE reading myCall; this sets myCall
     *  BEFORE reading timedOut — one side always sees the other, so a
     *  hop/retry/fallback call published after the watchdog fired is
     *  cancelled here instead of running to completion. Returns true
     *  when the call was cancelled (stop or timed out standing). */
    internal fun publishAttemptCall(c: okhttp3.Call, flag: StopFlag,
                                    myCall: java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>,
                                    timedOutFlag: java.util.concurrent.atomic.AtomicBoolean?): Boolean {
        flag.call = c
        myCall.set(c)
        val dead = flag.stop.get() || timedOutFlag?.get() == true
        if (dead) try { c.cancel() } catch (e: Exception) {}
        return dead
    }

    internal fun comboOutcome(msg: String, timedOut: Boolean, stopped: Boolean): String = when {
        stopped -> "fail"
        timedOut -> "next"
        Router.retryable(msg) -> "next"
        else -> "fail"
    }

    /** Muse residual A22 r2 (Dec 15): mark a failure this client already
     *  identified as model-level (provider-error payload, refusal field,
     *  malformed tool arguments, invalid/empty/truncated reply) so the
     *  failover chain moves on without keyword-guessing the payload.
     *  streamAuto strips the mark before display/parking. */
    internal fun modelFail(msg: String): String = Router.MODEL_FAIL_MARK + msg

    /** Muse residual A22 r2 (Dec 15): the user-visible form of a marked
     *  failure. */
    internal fun stripModelFail(msg: String): String =
        msg.replace(Router.MODEL_FAIL_MARK, "")

    /** A non-streaming result: normal content, or a tool-call round. */
    class NSResult(val content: String, val calls: JSONArray?, val tokens: Int,
                   val thinking: String = "")

    /** One tool call in OpenAI wire format (prompt mode / non-streaming use). */
    fun syntheticCalls(name: String, args: JSONObject): JSONArray {
        return JSONArray().put(JSONObject()
            .put("id", "call_1").put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args.toString())))
    }

    /** P1-19: a backoff that honours Stop — sleeps in slices and ends as soon
     *  as stop is set instead of holding the thread for the full window.
     *  Returns the ms actually slept. */
    internal fun stopAwareBackoff(stop: java.util.concurrent.atomic.AtomicBoolean, totalMs: Long): Long {
        var slept = 0L
        while (slept < totalMs && !stop.get()) {
            try { Thread.sleep(minOf(50L, totalMs - slept)) } catch (e: Exception) {}
            slept += 50L
        }
        return slept
    }

    /** P1-20: the combo first-response watchdog window. /responses streams
     *  (reasoning models) can stay silent for minutes before the first chunk —
     *  RESP_FIRST_MS (180 s) applies there; plain chat keeps the 30 s combo
     *  window; no watchdog off-combo. */
    internal fun comboWatchdogMs(responses: Boolean, combo: Boolean): Long =
        if (!combo) 0L else if (responses) RESP_FIRST_MS else COMBO_FIRST_RESPONSE_MS

    /** R2-A P1-2 (Dec 16): the combo first-response window belongs to
     *  the combo ENTRY (candidate), not to each key attempt. Every key
     *  attempt used to get a fresh watchdog, so an entry whose provider
     *  held K keys and never produced a first delta burned K x window
     *  before fallback reached the next entry. Key rotations inside one
     *  entry now share the entry's window: each later attempt gets only
     *  the time left, and once it is spent the entry is given up (the
     *  number of combo entries is NOT capped — owner decision, dedupe
     *  only; this removes only the per-key multiplier). Pure. */
    internal fun comboWatchdogRemainingMs(windowMs: Long, elapsedMs: Long): Long =
        if (windowMs <= 0L) 0L else maxOf(0L, windowMs - maxOf(0L, elapsedMs))

    /** P1-24: the set of tool names the caller offered, used to tell a NEW
     *  id/index-less tool call apart from an argument chunk of the open one. */
    internal fun toolNameSet(tools: JSONArray?): Set<String> {
        val out = HashSet<String>()
        if (tools == null) return out
        for (i in 0 until tools.length()) {
            val n = strOrEmpty(tools.optJSONObject(i)?.optJSONObject("function"), "name")
            if (n.isNotEmpty()) out.add(n)
        }
        return out
    }

    /** Muse residual A24 r2 (Dec 15): streamed tool-call accumulation,
     *  extracted so the JVM suite pins the interleavings. Keyed by call id
     *  ("id:x"), by announced slot ("idx:n"), or by anonymous sequence
     *  ("anon:n") for fragments carrying neither. The advertised tool
     *  names tell a fragmented name (web_ + search) from a new call, and
     *  a complete advertised name from a continuation. */
    internal class ToolCallAccumulator(private val toolNames: Set<String>) {
        class Acc {
            var id = ""; var name = ""; val args = StringBuilder()
            // P2 part2 #15: incremental args-completeness scan state —
            // argsComplete used to JSON-parse the whole args string on
            // every named fragment (quadratic for a name-repeating
            // provider with large args). The scan below only walks chars
            // appended since the last check; the strict parse runs once,
            // when the balance scan first says "complete".
            var scanLen = 0; var scanDepth = 0
            var scanInStr = false; var scanEsc = false
            var scanStarted = false; var scanBad = false
            var parsedLen = -1; var parsedOk = false
            fun resetScan() {
                scanLen = 0; scanDepth = 0; scanInStr = false
                scanEsc = false; scanStarted = false; scanBad = false
                parsedLen = -1; parsedOk = false
            }
        }

        private val accsMap = LinkedHashMap<String, Acc>()

        /** Settled calls in announcement order. Reading this settles any
         *  pending anonymous same-name repeats (below) — dispatch reads it
         *  once the stream is over. */
        val accs: LinkedHashMap<String, Acc>
            get() { flushPendingAnon(); return accsMap }

        private val slotOf = HashMap<Int, String>()
        private var anonKey: String? = null
        private var anonSeq = 0
        private var idxSeq = 0

        /** R1-C (full recheck, Dec 16): same-name anonymous re-announcements
         *  seen while the open call's args are still blank, not yet settled.
         *  A provider that repeats the name before the args arrive
         *  (name/blank, then name/args) is ONE call; splitting on the repeat
         *  dispatched the blank first half as a {} call and then ran the
         *  tool again with the real args. But two genuine no-arg calls to
         *  the same tool look identical until something else arrives, so the
         *  repeat is held pending: args arriving next settle it as a mere
         *  re-announcement (one call), while the stream moving on — a
         *  different call, an identified call, or dispatch reading [accs] —
         *  settles each pending repeat as its own no-arg call. */
        private var pendingAnonRepeats = 0

        private fun flushPendingAnon() {
            if (pendingAnonRepeats <= 0) return
            val open = anonKey?.let { accsMap[it] }
            val n = pendingAnonRepeats
            pendingAnonRepeats = 0
            if (open == null) return
            repeat(n) {
                anonKey = "anon:" + (anonSeq++)
                accsMap[anonKey!!] = Acc().also { it.name = open.name }
            }
        }

        private fun argsComplete(a: Acc): Boolean {
            // P2 part2 #15: advance the balance scan over only the chars
            // appended since the last check (args only ever appends on
            // this accumulator; the id/idx merge resets the scan).
            val sb = a.args
            while (a.scanLen < sb.length) {
                val ch = sb[a.scanLen++]
                when {
                    a.scanBad -> {}
                    a.scanInStr -> {
                        if (a.scanEsc) a.scanEsc = false
                        else if (ch == '\\') a.scanEsc = true
                        else if (ch == '"') a.scanInStr = false
                    }
                    !a.scanStarted -> {
                        if (ch == '{') { a.scanStarted = true; a.scanDepth = 1 }
                        else if (!ch.isWhitespace()) a.scanBad = true
                    }
                    a.scanDepth == 0 -> if (!ch.isWhitespace()) a.scanBad = true
                    ch == '"' -> a.scanInStr = true
                    ch == '{' || ch == '[' -> a.scanDepth++
                    ch == '}' || ch == ']' -> {
                        a.scanDepth--
                        if (a.scanDepth < 0) a.scanBad = true
                    }
                }
            }
            if (a.scanBad || !a.scanStarted || a.scanDepth != 0 || a.scanInStr)
                return false
            // Balanced single object: strict-parse once per length (a
            // balanced-but-invalid body like {,} must not read complete,
            // and a repeat check at the same length must not re-parse).
            if (a.parsedLen != sb.length) {
                a.parsedLen = sb.length
                a.parsedOk = ChatClient.validToolArgs(sb.toString().trim())
            }
            return a.parsedOk
        }

        /** P2 part2 #13: one strict complete-object check for a candidate
         *  merge order — balance scan plus parse, trailing junk refused. */
        private fun strictComplete(s: String): Boolean {
            val t = s.trim()
            if (!t.startsWith("{") || !t.endsWith("}")) return false
            var depth = 0; var inStr = false; var esc = false
            for (i in t.indices) {
                val ch = t[i]
                when {
                    inStr -> {
                        if (esc) esc = false
                        else if (ch == '\\') esc = true
                        else if (ch == '"') inStr = false
                    }
                    ch == '"' -> inStr = true
                    ch == '{' || ch == '[' -> depth++
                    ch == '}' || ch == ']' -> {
                        depth--
                        if (depth < 0) return false
                        if (depth == 0 && i != t.length - 1) return false
                    }
                }
            }
            return depth == 0 && !inStr && ChatClient.validToolArgs(t)
        }

        /** Name fragments APPEND (web_ + search -> web_search); a
         *  cumulative full name replaces its own prefix; a repeated
         *  fragment is ignored. The old acc.name = nm overwrote, so a
         *  fragmented name never reconstructed. */
        private fun mergeName(acc: Acc, nm: String) {
            if (nm.isEmpty() || nm == acc.name) return
            if (acc.name.isEmpty()) { acc.name = nm; return }
            if (nm.startsWith(acc.name)) { acc.name = nm; return }
            if (acc.name.startsWith(nm)) return
            val joined = acc.name + nm
            if (toolNames.any { it.startsWith(joined) } ||
                (acc.args.isEmpty() && acc.name !in toolNames)) {
                acc.name = joined
                return
            }
            acc.name = nm
        }

        /** The accumulator an id/index-less fragment belongs to. A name
         *  announcement opens a NEW call when the open name is already a
         *  complete advertised tool (a following web_ is the next call's
         *  first fragment, not a continuation), when a different complete
         *  advertised tool is announced, when the same name is
         *  re-announced after complete args (same-tool parallel call), or
         *  when the open args are complete and the fragment cannot
         *  continue the open name. A repeated name with args still
         *  incomplete continues the open call. */
        private fun anonAcc(nm: String, ar: String): Acc {
            val open = anonKey?.let { accsMap[it] }
            // R1-C: a same-name re-announcement while args are still blank
            // does not split yet (see pendingAnonRepeats). Blank again: hold
            // it pending. Args riding on the repeat: one call, pending
            // repeats were re-announcements and are dropped.
            if (open != null && nm.isNotEmpty() && nm == open.name &&
                open.args.toString().isBlank()) {
                if (ar.isBlank()) pendingAnonRepeats++ else pendingAnonRepeats = 0
                return open
            }
            // R1-C: args-only fragment after a blank-args announcement (and
            // any pending repeats) is that call's args arriving — one call.
            if (open != null && nm.isEmpty() && ar.isNotBlank() &&
                open.args.toString().isBlank()) {
                pendingAnonRepeats = 0
                return open
            }
            // Anything else settles pending repeats as no-arg calls first,
            // in announcement order, before this fragment is placed.
            flushPendingAnon()
            val open2 = anonKey?.let { accsMap[it] }
            if (open2 != null && nm.isNotEmpty() && open2.name.isNotEmpty()) {
                val split = when {
                    // Muse residual A24 r3 (Dec 16): a same-name
                    // re-announcement after COMPLETE args splits — a second
                    // parallel call to the same tool. (The blank-args shape
                    // is the pending-repeat case above, R1-C.) A repeated
                    // name with args still streaming (non-blank, incomplete)
                    // is a continuation and still merges.
                    nm == open2.name -> argsComplete(open2)
                    open2.name in toolNames -> true
                    nm in toolNames && !nm.startsWith(open2.name) -> true
                    argsComplete(open2) && !nm.startsWith(open2.name) &&
                        !toolNames.any { it.startsWith(open2.name + nm) } -> true
                    else -> false
                }
                if (!split) return open2
            } else if (open2 != null && nm.isEmpty() && argsComplete(open2)) {
                // Muse residual A24 r3 (Dec 16): an args-only fragment
                // after a COMPLETED anon call is an orphan, not a
                // continuation — it opens a nameless accumulator dispatch
                // refuses, instead of stale-attaching to the finished call.
                // (An args-only fragment while args are incomplete or
                // blank is the open call's continuation and attaches.)
            } else if (open2 != null) {
                return open2
            }
            anonKey = "anon:" + (anonSeq++)
            return accsMap.getOrPut(anonKey!!) { Acc() }
        }

        fun feed(id: String, hasIdx: Boolean, slot: Int, nm: String, ar: String) {
            val acc: Acc
            // R1-C: an identified/indexed fragment settles any pending
            // anonymous repeats as no-arg calls, in announcement order.
            if (id.isNotEmpty() || hasIdx) flushPendingAnon()
            if (id.isNotEmpty()) {
                val key = "id:" + id
                if (hasIdx) {
                    val bound = slotOf[slot]
                    if (bound != null && bound != key && bound.startsWith("idx:") &&
                        accsMap.containsKey(bound) && !accsMap.containsKey(key)) {
                        // Index-first, then id for the same slot: ONE call.
                        // Re-key the index accumulator to the id in place
                        // (order preserved) instead of splitting it.
                        val rebuilt = LinkedHashMap<String, Acc>()
                        for ((k, v) in accsMap) rebuilt[if (k == bound) key else k] = v
                        accsMap.clear()
                        accsMap.putAll(rebuilt)
                    } else if (bound != null && bound != key && bound.startsWith("idx:") &&
                        accsMap.containsKey(bound) && accsMap.containsKey(key)) {
                        // Muse residual A24 r3 (Dec 16): the id accumulator
                        // already exists (an id-only fragment landed first),
                        // so the re-key above was skipped and the index
                        // accumulator stayed orphaned as a separate partial
                        // call at dispatch. Merge it into the id accumulator:
                        // its name merges, its args fill/extend the id args
                        // (never duplicating a shared prefix/suffix).
                        val idxAcc = accsMap.remove(bound)!!
                        val idAcc = accsMap[key]!!
                        mergeName(idAcc, idxAcc.name)
                        val ia = idxAcc.args.toString()
                        val da = idAcc.args.toString()
                        when {
                            ia.isEmpty() -> {}
                            da.isEmpty() -> { idAcc.args.append(ia); idAcc.resetScan() }
                            da.endsWith(ia) || ia.endsWith(da) -> {
                                if (ia.length > da.length) {
                                    idAcc.args.setLength(0); idAcc.args.append(ia)
                                    idAcc.resetScan()
                                }
                            }
                            // P2 part2 #13: the idx fragment may be the
                            // PREFIX and the id fragment the suffix (idx
                            // "{\"q\":" then id "\"a\"}") — appending idx
                            // after id scrambled the order into malformed
                            // args. Pick the order that forms one strict
                            // complete object; neither complete keeps the
                            // old append (fails safe at dispatch).
                            strictComplete(ia + da) && !strictComplete(da + ia) -> {
                                idAcc.args.setLength(0); idAcc.args.append(ia).append(da)
                                idAcc.resetScan()
                            }
                            else -> { idAcc.args.append(ia); idAcc.resetScan() }
                        }
                        if (idAcc.id.isEmpty()) idAcc.id = id
                    }
                    // The latest id announced WITH this slot owns later
                    // index-only fragments for it (slot reuse). An id
                    // WITHOUT an index never binds: its slot value is only
                    // the array position, and binding it cross-attached a
                    // later index-only fragment to this call.
                    slotOf[slot] = key
                }
                // An identified call intervenes: a later anon fragment must
                // not stale-attach to an earlier anon accumulator.
                anonKey = null
                acc = accsMap.getOrPut(key) { Acc() }
                acc.id = id
            } else if (hasIdx) {
                var key = slotOf[slot] ?: ("idx:" + slot).also { slotOf[slot] = it }
                anonKey = null
                val existing = accsMap[key]
                if (existing != null && nm.isNotEmpty() && existing.name.isNotEmpty() &&
                    argsComplete(existing) && (ar.isNotEmpty() || nm != existing.name)) {
                    // Muse residual A24 r3 (Dec 16): index-only slot reuse —
                    // a new call re-announced on a slot whose args are
                    // already complete is a SECOND call, not a continuation;
                    // its args used to concatenate onto the first call's.
                    // A same-name repeat with no args is a provider's final
                    // repeat and does not split. Later index-only fragments
                    // follow the new accumulator via slotOf.
                    key = "idx:" + slot + "#" + (++idxSeq)
                    slotOf[slot] = key
                }
                acc = accsMap.getOrPut(key) { Acc() }
            } else {
                // P2 part2 #14: a whitespace-only args fragment after a
                // completed anon call used to open a nameless orphan
                // accumulator and the whole round was refused malformed.
                // Trailing whitespace is harmless: keep it only as a
                // continuation of an incomplete open call, else drop it
                // (and never settle pending repeats for it).
                if (nm.isEmpty() && ar.isNotEmpty() && ar.isBlank()) {
                    val open = anonKey?.let { accsMap[it] }
                    if (open != null && !argsComplete(open)) open.args.append(ar)
                    return
                }
                acc = anonAcc(nm, ar)
            }
            mergeName(acc, nm)
            if (ar.isNotEmpty()) acc.args.append(ar)
        }
    }

    /** P1-23: streamed tool arguments must parse as a JSON object before any
     *  executor sees them. Blank counts as valid (no arguments). */
    /** P1-23 r2 (Muse, Dec 15): a non-streaming tool_calls array is validated
     *  before it reaches an executor — every entry needs a function with a
     *  non-blank name and parseable arguments. */
    internal fun validTcs(tcs: JSONArray): Boolean {
        for (k in 0 until tcs.length()) {
            val tc = tcs.optJSONObject(k) ?: return false
            val fn = tc.optJSONObject("function") ?: return false
            if (fn.optString("name").isBlank()) return false
            if (!validToolArgs(fn.optString("arguments"))) return false
        }
        return true
    }

    internal fun validToolArgs(s: String): Boolean {
        if (s.isBlank()) return true
        return try { JSONObject(s); true } catch (e: Exception) { false }
    }

    /** P1-21: JSON null is not a string — optString turns a literal null
     *  content/arguments field into the text "null", which then streams into
     *  the bubble. String values only; anything else is empty. */
    internal fun strOrEmpty(j: JSONObject?, key: String): String {
        val v = j?.opt(key) ?: return ""
        return if (v is String) v else ""
    }

    // R2-B P1-4: content-part types that carry reasoning, not answer text.
    private val REASONING_PART_TYPES = setOf("reasoning", "thinking",
        "redacted_thinking", "reasoning_text", "summary_text", "thought")

    /** P1-21: multimodal content arrays ([{type:"text",text:...},...]) join
     *  their text parts with newlines; strings pass through; null is empty.
     *  R2-B P1-4: reasoning-type parts are skipped here (they belong to
     *  the thinking channel — see contentReasoning), so reasoning can no
     *  longer enter the answer, persist as the reply, or be resent as
     *  history. Parts with no type keep their text, as before. */
    internal fun contentText(j: JSONObject?, key: String = "content"): String {
        val v = j?.opt(key) ?: return ""
        if (v is String) return v
        if (v is JSONArray) {
            val outx = StringBuilder()
            for (i in 0 until v.length()) {
                val o = v.optJSONObject(i) ?: continue
                if (strOrEmpty(o, "type").lowercase() in REASONING_PART_TYPES) continue
                val t = strOrEmpty(o, "text")
                if (t.isNotEmpty()) { if (outx.isNotEmpty()) outx.append('\n'); outx.append(t) }
            }
            return outx.toString()
        }
        return ""
    }

    /** R2-B P1-4: the text of the reasoning-type content parts contentText
     *  skips — routed to onThinking by the callers when DeepThink is on,
     *  dropped when it is off, exactly like reasoning_content. The text
     *  rides in "text" on most shapes, "thinking"/"reasoning" on others. */
    internal fun contentReasoning(j: JSONObject?, key: String = "content"): String {
        val v = j?.opt(key) ?: return ""
        if (v !is JSONArray) return ""
        val outx = StringBuilder()
        for (i in 0 until v.length()) {
            val o = v.optJSONObject(i) ?: continue
            if (strOrEmpty(o, "type").lowercase() !in REASONING_PART_TYPES) continue
            var t = strOrEmpty(o, "text")
            if (t.isEmpty()) t = strOrEmpty(o, "thinking")
            if (t.isEmpty()) t = strOrEmpty(o, "reasoning")
            if (t.isNotEmpty()) { if (outx.isNotEmpty()) outx.append('\n'); outx.append(t) }
        }
        return outx.toString()
    }

    private fun tokensOf(j: JSONObject): Int {
        val t = j.optJSONObject("usage")?.optInt("total_tokens", -1) ?: -1
        return if (t > 0) t else -1
    }

    /** Non-streaming chat. Throws HttpErr on any failure (200-with-error included).
     *  P2-3: an optional keyOverride so the streaming 5xx fallback reuses the
     * SAME rotated key that failed, not always the provider's first valid
     * key (the old fallback re-hit a possibly-exhausted key). */
    private fun nonStreaming(p: Provider, model: String, system: String, history: List<Msg>,
                             tools: JSONArray? = null, tail: JSONArray? = null,
                             promptTools: Boolean = false, allowPages: Boolean = true,
                             deepThink: Boolean = false,
                             onThinking: (String) -> Unit = {},
                             callHook: (okhttp3.Call) -> Unit = {},
                             apiKey: String? = null,
                             apiParams: JSONObject? = null): NSResult {
        val vision = true   // v1.2.8 item 27: pages no longer gated on the vision catalog
        // P1-30: codex providers speak the Responses API — the fallback used
        // to always POST /chat/completions, which a Responses provider can
        // never answer. Same prompt-mode switch the streaming path uses.
        val responses = ResponsesApi.uses(p)
        var sys = system
        var promptMode2 = promptTools
        if (responses && tools != null && !promptTools) {
            promptMode2 = true
            sys = sys + ToolKit.promptBlock()
        }
        // v1.4.6 item 69: array-content rejection gets ONE retry with a
        // string-only history here too (the 5xx fallback path hits it).
        var stringified = false
        while (true) {
        try {
        val body = if (responses) {
            ResponsesApi.buildBody(model, historyJson(sys, history, tail, vision, allowPages, p.agentMode, model, stringified))
        } else JSONObject()
            .put("model", model)
            .put("messages", historyJson(system, history, tail, vision, allowPages, p.agentMode, model, stringified))
            .put("stream", false)
        if (tools != null && !responses) { body.put("tools", tools); body.put("tool_choice", "auto") }
        // P1-30: the streaming path honours the user's per-model params —
        // the fallback dropped them (temperature/max_tokens silently lost).
        ModelParams.apply(body, Store.params(p.id, model), responses, skipTemperature = deepThink)
        // C12 (Muse, Dec 15): the 5xx fallback rebuilt the body WITHOUT the
        // client's explicit sampling params — the streaming request carried
        // them, the fallback silently dropped them. Applied after the
        // per-model params, same order as the streaming path.
        ModelParams.applyApiParams(body, apiParams, responses)
        // DeepThink: the non-streaming fallback asks for reasoning too.
        if (deepThink) {
            if (responses) body.put("reasoning", JSONObject().put("effort", "medium").put("summary", "auto"))
            else body.put("reasoning_effort", "medium")
        }
        // Muse residual A20 r2 (Dec 15): a Responses fallback reads its
        // headers/body on the 180 s budget (apiClientFor), not 60 s.
        val client = apiClientFor(responses)
        val call = client.newCall(
            req(p, if (responses) "/responses" else "/chat/completions", "application/json",
                body.toString().toByteArray(Charsets.UTF_8), apiKey))
        // P1-30: the fallback had NO call timeout — a slow-drip body held the
        // chat thread forever. One bounded ceiling, like the streaming call.
        // Muse residual A20 r2: Responses ceiling is the 180 s budget.
        val ceilingMs = nonStreamTimeoutMs(responses)
        call.timeout().timeout(ceilingMs, TimeUnit.MILLISECONDS)
        // P0-1: the streaming caller points StopFlag.call at THIS call so a
        // watchdog cancel or a user stop targets the running request.
        callHook(call)
        val r = execFollow(client, call, ceilingMs, onHop = callHook)
        r.use { resp ->
            val code = resp.code
            if (code in 200..299) {
                val j = JSONObject(bodyText(resp, MAX_BODY))
                // P1-22: string-form 200 errors count here too.
                val errV = j.opt("error")
                // P1-22 regression: "error":null in a success payload is no error.
                if (errV != null && errV != JSONObject.NULL && !(errV is String && errV.isBlank())) throw HttpErr(200, modelFail(when (errV) {
                    is String -> errV
                    is JSONObject -> errV.optString("message").ifEmpty { "provider error" }
                    else -> "provider error"
                }))
                // P1-30 residual: the non-streaming fallback parsed the
                // Responses body as chat-completions choices — a /responses
                // body has no "choices", so a codex provider's fallback died
                // as "empty reply" even when the answer sat in the body.
                // P1-35 residual: an incomplete body with no text names why
                // it stopped instead of a bare "empty reply".
                if (responses) {
                    if (j.optString("status") == "failed")
                        throw HttpErr(200, modelFail(j.optJSONObject("error")?.optString("message")
                            ?.takeIf { it.isNotEmpty() } ?: "model failed"))
                    val content = ResponsesApi.completedText(j)
                    // A35 r2: never execute a prompt-mode tool call from an
                    // incomplete body; the text + cut-off note path below
                    // serves it as a truncated answer instead.
                    if (promptMode2 && content.isNotEmpty() &&
                        j.optString("status") != "incomplete") {
                        val call = ToolKit.parseCall(content)
                        if (call != null) return NSResult("", syntheticCalls(call.first, call.second), tokensOf(j))
                    }
                    if (content.isEmpty()) {
                        val reason = j.optJSONObject("incomplete_details")?.optString("reason").orEmpty()
                        throw HttpErr(200, modelFail(if (reason.isNotEmpty()) "response incomplete: " + reason else "empty reply"))
                    }
                    // Muse residual A30 (Dec 15): an incomplete body WITH text
                    // returned silently — the user saw a cut-off answer with
                    // no note. Same note the streaming path appends.
                    var out = content
                    if (j.optString("status") == "incomplete") {
                        val reason = j.optJSONObject("incomplete_details")?.optString("reason").orEmpty()
                        out = out + "\n\n[the reply was cut off" +
                            (if (reason.isNotEmpty()) ": " + reason else "") + "]"
                    }
                    return NSResult(out, null, tokensOf(j), "")
                }
                val choices = j.optJSONArray("choices")
                if (choices == null || choices.length() == 0) throw HttpErr(200, modelFail("empty reply"))
                val msg0 = choices.optJSONObject(0)?.optJSONObject("message")
                val think = if (deepThink) Thinking.fromMessage(msg0) else ""
                // R2-B P1-4: reasoning array parts and inline think blocks
                // join the thinking; the answer keeps neither. Computed
                // before the tool-call return so that path carries it too.
                val splitContent = Thinking.splitInline(contentText(msg0))
                val content = splitContent.first
                val thinkAll = if (!deepThink) "" else
                    listOf(think, contentReasoning(msg0), splitContent.second)
                        .filter { it.isNotEmpty() }.joinToString("\n")
                val tcs = msg0?.optJSONArray("tool_calls")
                if (tcs != null && tcs.length() > 0) {
                    // P1-23 r2: same validation as the streaming branch before
                    // the caller dispatches — a 200-with-junk fails over.
                    if (!validTcs(tcs)) throw HttpErr(200, modelFail("malformed tool arguments"))
                    return NSResult("", tcs, tokensOf(j), thinkAll)
                }
                // P1-21: null/array content; P1-22: a refusal is surfaced.
                val refusal = strOrEmpty(msg0, "refusal")
                if (refusal.isNotEmpty()) throw HttpErr(200, modelFail(refusal))
                if (promptMode2 && content.isNotEmpty()) {
                    val call = ToolKit.parseCall(content)
                    if (call != null) return NSResult("", syntheticCalls(call.first, call.second), tokensOf(j))
                }
                if (content.isEmpty()) throw HttpErr(200, modelFail("empty reply"))
                if (thinkAll.isNotEmpty()) onThinking(thinkAll)
                return NSResult(content, null, tokensOf(j), thinkAll)
            }
            throw HttpErr(code, providerMsg(bodyText(resp, MAX_BODY)).ifEmpty { "HTTP " + code })
        }
        } catch (he: HttpErr) {
            if (he.status == 400 && !stringified &&
                (he.message ?: "").contains("content must be a string", ignoreCase = true)) {
                stringified = true
                Store.log("chat 400 (non-streaming) " + shapeHint(he.message ?: "") +
                    " — retrying once with string-only content (images dropped)")
                continue
            }
            throw he
        }
        }
    }

    /**
     * v0.8.0 (v0.8.2 revised): auto-failover chat, the decoded FreeLLMAPI
     * auto-routing model. Tries the primary provider/model first; on a
     * retryable failure before any text streamed, the failed candidate is
     * cooled down and the next candidate that will actually be tried is
     * announced (cooled ones are skipped silently). Once a candidate has
     * streamed partial text the error surfaces as before, no mid-stream
     * switch. If the run ends with an auth failure and nothing served, the
     * error names the key problem instead of a generic busy message.
     */
    fun streamAuto(primary: Provider, model: String, auto: Boolean, system: String,
                   history: List<Msg>, flag: StopFlag, onDelta: (String) -> Unit,
                   onSwitch: (String) -> Unit,
                   onDone: (String, Int) -> Unit, onError: (String, String) -> Unit,
                   tools: JSONArray? = null, tail: JSONArray? = null,
                   promptTools: Boolean = false, allowPages: Boolean = true,
                   deepThink: Boolean = false, onThinking: (String) -> Unit = {},
                   onToolCalls: ((JSONArray) -> Unit)? = null,
                   combo: Boolean = false,
                   servedSink: ((String, String, Boolean) -> Unit)? = null,
                   apiParams: JSONObject? = null) {
        // v1.4.2: combo mode walks the user's favourite-combo chain IN COMBO
        // ORDER (no strategy reordering), and fallback happens regardless of
        // autoFailover — fallback is the point of the combo. A model outside
        // the combo is never tried; no Auto escape.
        val cands = if (combo) Router.comboCandidates() else Router.candidates(primary, model, auto)
        if (combo && cands.isEmpty()) {
            onError("Favourite combo is empty or all its models are unavailable — edit it in Routing", "")
            return
        }
        // P1-27: when every candidate is parked, the chain used to attempt
        // NOTHING and report a blanket error (sometimes naming an unrelated
        // provider). Try the candidate whose park expires soonest instead —
        // one real attempt beats a blind error, and its own failure names
        // itself.
        var lastResort: Router.Candidate? = null
        if (cands.isNotEmpty() && cands.all { Router.isCool(it) || Router.isDead(it) }) {
            val live = cands.filter { !Router.isDead(it) }
            if (live.isNotEmpty()) {
                // C26 r3: the pick moved into the router — it now prefers a
                // candidate whose keys can actually attempt (lastResortPick).
                val pick = Router.lastResortPick(live)
                if (pick != null) {
                    Router.clearCool(pick)
                    // A27 r3: clearCool no longer blanket-clears the
                    // provider park (that un-cooled every sibling), so the
                    // pick bypasses the isCool skip below by identity —
                    // this candidate only, this send only. Auth-only
                    // parks attempt too.
                    lastResort = pick
                    Store.log("failover: every candidate is cooling — trying " +
                        pick.p.name + " / " + pick.model + " anyway")
                }
            }
        }
        var idx = 0
        var authFail: String? = null
        var switched = false
        var attNoticeShown = false
        var firstTried = ""
        // v1.3.12 §10.5: the analytics event log records the candidate the
        // LAST key attempt was made on (a key rotation overwrites these).
        var evtTs = 0L; var evtModel = ""; var evtPid = ""
        while (idx < cands.size) {
            if (flag.stop.get()) { onDone("", -1); return }
            val cand = cands[idx]
            if (cand !== lastResort && (Router.isCool(cand) || Router.isDead(cand))) { idx++; continue }
            val candId = cand.p.name + " / " + cand.model
            if (firstTried.isEmpty()) firstTried = candId
            // v1.2.0: rotate through this provider's keys before the candidate
            // is given up — one exhausted key must not skip a provider that
            // still has quota on its other keys.
            // P1-5: the attempt is recorded once per candidate AFTER the key
            // loop, only when a key attempt actually ran and the user did not
            // stop — the old code counted it up-front, so a user-stopped
            // stream scored a success (stop fires onDone) and an untried
            // candidate scored a failure.
            val triedKeys = HashSet<Int>()
            var attempted = false
            var outcome = ""
            var donePair: Pair<String, Int>? = null
            var errPair: Pair<String, String>? = null
            var lastErrMsg = ""  // P2-12: non-final failures log usage too
            var toolArr: JSONArray? = null
            var toolTok = 0
            var doneLat = 0L
            var usedKeyIdx = -1
            // Muse residual C22 r5 (Dec 16): the round clock starts at the
            // FIRST key attempt on this candidate and is never reset by a
            // key rotation — latency used to measure only the last key's
            // attempt, so a slow refused key vanished from the stats and
            // the usage event. evtTs rides the same first-attempt time.
            var roundT0 = 0L
            while (true) {
                if (flag.stop.get()) { onDone("", -1); return }
                // R2-A P1-2: the first-response window is per combo entry.
                // Once this entry has spent it (a silent key attempt timed
                // out, or fast failures used it up), do not hand the next
                // key a fresh window — move to the next entry with the
                // outcome already standing ("next").
                val entryWindowMs = comboWatchdogMs(ResponsesApi.uses(cand.p), combo)
                val entryWatchdogMs = if (roundT0 == 0L) entryWindowMs
                    else comboWatchdogRemainingMs(entryWindowMs,
                        System.currentTimeMillis() - roundT0)
                if (combo && attempted && entryWatchdogMs <= 0L) break
                val kIdx = if (cand.p.keys.isEmpty()) 0 else Router.pickKey(cand.p, triedKeys)
                // C26 r4 (owner residue): -1 = every key row is blank — no
                // keyless send; skip the candidate and let the chain move on.
                if (kIdx < 0) break
                if (kIdx in triedKeys) break
                triedKeys.add(kIdx)
                usedKeyIdx = kIdx
                // P1-28: the watchdog flag is per ATTEMPT, not per candidate —
                // a late watchdog from an earlier key attempt can no longer
                // misclassify the next key's outcome as a timeout.
                val timedOut = AtomicBoolean(false)
                val keyStr = cand.p.keys.getOrNull(kIdx)?.takeIf { it.isNotBlank() } ?: KEYLESS
                if (roundT0 == 0L) roundT0 = System.currentTimeMillis()
                evtTs = roundT0; evtModel = cand.model; evtPid = cand.p.id
                attempted = true
                outcome = ""
                donePair = null
                errPair = null
                streamChat(cand.p, cand.model, system, history, flag, onDelta = onDelta,
                    onNotice = { n ->
                        if (!attNoticeShown) { attNoticeShown = true; onSwitch(n) }
                    },
                    apiKey = keyStr,
                    apiParams = apiParams,
                    watchdogMs = entryWatchdogMs,
                    timedOutFlag = timedOut,
                    tools = tools, tail = tail, promptTools = promptTools, allowPages = allowPages,
                    deepThink = deepThink, onThinking = onThinking,
                    onToolCalls = { c -> toolArr = c },
                    onToolTokens = { t -> toolTok = t },
                    onDone = { full, tokens ->
                        donePair = full to tokens; outcome = "done"
                        doneLat = System.currentTimeMillis() - roundT0
                    },
                    onError = { rawMsg, partial ->
                        // Muse residual A22 r2 (Dec 15): classification
                        // reads the raw (possibly model-fail-marked) text;
                        // everything below — auth detection, parking, logs,
                        // the error shown — uses the stripped form.
                        val msg = stripModelFail(rawMsg)
                        lastErrMsg = msg
                        val oc = if (combo) comboOutcome(rawMsg, timedOut.get(), flag.stop.get()) else ""
                        if (combo && oc == "next" && partial.isNotBlank()) {
                            // P1-25: the partial reply stands, but the failing
                            // candidate is parked for the NEXT message — a dead
                            // key must not lead the chain again, and an auth
                            // failure must still be reported.
                            if (Router.isAuthFailure(msg)) {
                                val lbl = cand.p.keyLabels.getOrNull(kIdx)
                                authFail = cand.p.name +
                                    (if (lbl.isNullOrBlank()) "" else " (" + lbl + ")")
                            }
                            Router.cool(cand, msg, kIdx)
                            // P0-1: text already streamed into the bubble — the
                            // chain must NOT append a second reply under it. Keep
                            // the partial as the reply, error row below it.
                            errPair = msg to partial
                            TraceLog.log("net", "chat final error on " + candId + ": " + msg)
                            outcome = "fail"
                        } else if (combo && oc == "next") {
                            if (timedOut.get()) {
                                // v1.4.2: the first-response timeout counts as
                                // ONE failure outcome — the chain moves on with
                                // a short park (the model was slow, not
                                // broken), never the busy cooldown, and never
                                // as a user stop.
                                Router.coolSlow(cand, COMBO_SLOW_COOL_MS)
                                // Muse residual A20 r2 (Dec 15): the log
                                // printed the 30 s plain-chat window even
                                // for a Responses candidate (180 s).
                                Store.log("combo: " + cand.p.name + " / " + cand.model +
                                    " no first response in " +
                                    (comboWatchdogMs(ResponsesApi.uses(cand.p), true) / 1000) +
                                    "s — moving on")
                            } else {
                                // P1-25: a retryable failure inside a combo is
                                // a real failure, not "slow" — park the key the
                                // provider would, report auth failures, move on.
                                if (Router.isAuthFailure(msg)) {
                                    val lbl = cand.p.keyLabels.getOrNull(kIdx)
                                    authFail = cand.p.name +
                                        (if (lbl.isNullOrBlank()) "" else " (" + lbl + ")")
                                }
                                Router.cool(cand, msg, kIdx)
                                Store.log("failover: cooling " + cand.p.name + " / " + cand.model +
                                    (if (cand.p.keys.size > 1) " key " + (kIdx + 1) else "") +
                                    " (" + msg + ")")
                            }
                            outcome = "next"
                        } else if (partial.isBlank() && !flag.stop.get() && Router.retryable(rawMsg)) {
                            if (Router.isAuthFailure(msg)) {
                                // v1.2.3: name the offending key's account label
                                val lbl = cand.p.keyLabels.getOrNull(kIdx)
                                authFail = cand.p.name +
                                    (if (lbl.isNullOrBlank()) "" else " (" + lbl + ")")
                            }
                            Router.cool(cand, msg, kIdx)
                            Store.log("failover: cooling " + cand.p.name + " / " + cand.model +
                                (if (cand.p.keys.size > 1) " key " + (kIdx + 1) else "") +
                                " (" + msg + ")")
                            outcome = "next"
                        } else {
                            errPair = msg to partial
                            // v1.4.6 item 73: the trace names who finally failed.
                            TraceLog.log("net", "chat final error on " + candId + ": " + msg)
                            outcome = "fail"
                        }
                    })
                val tcOut = toolArr
                if (tcOut != null) {
                    // P2-C: a round that ended in tool_calls used to exit
                    // before the stats block — the provider's work on that
                    // round went uncounted. The round IS a completed provider
                    // exchange (no reply text, so no token figure).
                    // C22 r3 (Dec 15): the zero/zero stats row is gone —
                    // the round's real latency and its token figure (the
                    // provider's usage total when a usage chunk arrived, else
                    // an estimate from the streamed text and the call
                    // arguments) are recorded.
                    val toolLat = System.currentTimeMillis() - roundT0
                    // C22 r4: a round with no tool handler never served the
                    // caller — it records a failure, not a success that is
                    // then followed by the error callback.
                    val handled = onToolCalls != null
                    if (attempted && !flag.stop.get()) {
                        Store.stat(cand.p.id).let {
                            it.addAttempt(); if (handled) it.addSuccess(toolTok, toolLat)
                        }
                        if (evtTs > 0L) {
                            if (handled) Store.logUsage(evtTs, evtPid, evtModel, true, toolTok, toolLat)
                            else Store.logUsage(evtTs, evtPid, evtModel, false, 0, toolLat,
                                "the model tried to call a tool but tools are unavailable here")
                        }
                    }
                    // C22 r3: a user-stopped tool round still spent upstream
                    // quota — noteUse runs outside the stop gate, matching the
                    // done branch's policy (a stopped stream counts the spent
                    // quota, never a success).
                    if (attempted) Router.noteUse(cand, usedKeyIdx)
                    // P1-29: a caller with no tool handler (LAN complete(),
                    // summarize) must still get a terminal callback — the old
                    // silent return left those callers waiting forever.
                    if (onToolCalls != null) onToolCalls(tcOut)
                    else onError("the model tried to call a tool but tools are unavailable here", "")
                    return
                }
                if (outcome != "next") break
                // A refused key is not the end of this provider: another key
                // may still have quota. Same model, next key.
                // v1.3.12: a single-key provider can never try a "next" key — announcing
                // the rotation anyway lied to the user right before the hard error.
                if (!Router.keyAvailable(cand.p) || cand.p.keys.size <= 1) break
                onSwitch(cand.p.name + ": key exhausted — trying its next key")
            }
            // P1-5: stats record only real outcomes — one attempt per
            // candidate, only when a key attempt actually ran; a user stop
            // records neither success nor failure; an untried candidate
            // records nothing.
            val stoppedNow = flag.stop.get()
            if (attempted && !stoppedNow) Store.stat(cand.p.id).addAttempt()
            when (outcome) {
                "done" -> {
                    // C22 r4: a stopped stream never finished a reply — the
                    // served-combo record and the switched note are not
                    // written, so the UI never points at a model that did
                    // not answer.
                    if (!stoppedNow) {
                    // Which model actually answered, and whether anything was
                    // switched away from the first attempted one — the chat
                    // UI reads these after the reply lands.
                    lastServed = candId
                    lastServedKey = cand.p.id + "|" + cand.model
                    // P2-C: the caller records the served combo for ITS OWN
                    // conversation — the global alone let a concurrent LAN
                    // completion's value leak into the chat UI's record.
                    // C22 r2 (Muse, Dec 15): the switched flag rides with the
                    // served combo — the global ChatClient.lastSwitched let a
                    // concurrent LAN completion's value leak into this chat's
                    // toolbar note.
                    servedSink?.invoke(candId, cand.p.id + "|" + cand.model, firstTried != candId)
                    lastSwitched = firstTried != candId
                    }
                    val d = donePair!!
                    val st = Store.stat(cand.p.id)
                    // P1-5 + C22: a user-stopped stream records neither success
                    // nor tokens/latency/usage event — the reply never finished;
                    // only the quota the attempt spent (noteUse) still counts.
                    if (!stoppedNow) st.addSuccess(
                        if (d.second > 0) d.second else estTokens(d.first.length), doneLat)
                    Router.noteUse(cand, usedKeyIdx)
                    if (!stoppedNow) Store.logUsage(evtTs, evtPid, evtModel, true,
                        if (d.second > 0) d.second else estTokens(d.first.length), doneLat)
                    onDone(d.first, d.second)
                    return
                }
                "fail" -> {
                    val e = errPair!!
                    // P1-5: a user stop is not a failure either.
                    // P2-12 (recheck part 3): failed candidates record
                    // their real latency, not zero.
                    if (!stoppedNow) Store.logUsage(evtTs, evtPid, evtModel, false, 0,
                        if (roundT0 > 0L) System.currentTimeMillis() - roundT0 else 0L, e.first)
                    onError(e.first, e.second); return
                }
                else -> {
                    // P2-12 (recheck part 3): a non-final failed
                    // candidate gets its usage event (real latency +
                    // error) — only the final failure used to log.
                    if (attempted && !stoppedNow && evtTs > 0L)
                        Store.logUsage(evtTs, evtPid, evtModel, false, 0,
                            if (roundT0 > 0L) System.currentTimeMillis() - roundT0 else 0L,
                            lastErrMsg.ifEmpty { "failed over" })
                    idx++
                    var next = -1
                    for (j in idx until cands.size) if (!Router.isCool(cands[j]) && !Router.isDead(cands[j])) { next = j; break }
                    if (next >= 0) {
                        switched = true
                        onSwitch((if (combo) "Favourite combo: switching to "
                            else "Provider busy — switching to ") +
                            cands[next].p.name + " / " + cands[next].model)
                        idx = next
                    }
                }
            }
        }
        // v1.3.12 §10.5: the loop broke without an answer (keys exhausted) —
        // the analytics event log records the failed attempt. evtTs is 0 when
        // no key attempt ever ran (stopped before the first try).
        if (evtTs > 0L && !flag.stop.get())
            Store.logUsage(evtTs, evtPid, evtModel, false, 0,
                System.currentTimeMillis() - evtTs, "keys exhausted")
        // P1-27: the auth error may name only a provider THIS send actually
        // attempted — authCoolProvider() can name an unrelated parked one.
        val parked = authFail
        if (parked != null)
            onError(parked + ": the API key is missing or invalid — add the correct key in Providers", "")
        else
            onError(if (combo)
                "Favourite combo: every entry failed or was unavailable — edit the combo in Routing"
            else "every provider is busy or out of free quota — add more keys or wait for the limits to reset", "")
    }

    /** v0.9.0: blocking full-reply call for the LAN server. Routes through the
     *  same auto chain as the chat UI and returns (text, error); text is empty
     *  when every candidate failed. Call from a worker thread. P1-2: the
     *  stream runs on its own thread so the 150 s latch is real — the LAN
     *  worker returns at the timeout instead of being held for the stream's
     *  600 s deadline — and on a timeout the flag stops (and cancels the
     *  call) BEFORE the snapshot below is taken. The returned text is that
     *  snapshot, so a late delta can never mutate what the caller sees.
     *  latchTimeoutMs defaults to the production 150 s; the JVM suite
     *  injects a short value to drive the timeout path. */
    fun complete(primary: Provider, model: String, system: String,
                 history: List<Msg>, latchTimeoutMs: Long = 150_000L,
                 apiParams: JSONObject? = null, stop: StopFlag? = null): Pair<String, String> {
        // Muse residual A14 r3 (Dec 15): the LAN's non-streaming path passes a
        // close watcher's flag — the moment the client vanishes the flag stops
        // and the P1-28 watchdog cancels the upstream call, instead of the
        // request running to completion for a reader that is gone.
        val flag = stop ?: StopFlag()
        // P1-29: the streaming worker appends while the caller may already be
        // snapshotting — every read and write of the buffer goes through one
        // lock, so a torn read is impossible.
        val sb = StringBuilder()
        val sbLock = Any()
        var err = ""
        val latch = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            try {
                streamAuto(primary, model, Store.settings.autoFailover, system, history, flag,
                    apiParams = apiParams,
                    onDelta = { synchronized(sbLock) { sb.append(it) } },
                    onSwitch = {},
                    onDone = { full, _ ->
                        synchronized(sbLock) { if (sb.isEmpty()) sb.append(full) }
                        latch.countDown()
                    },
                    onError = { m, partial ->
                        // P1-29: every err write rides the same lock as the
                        // buffer — the caller's snapshot can never tear.
                        synchronized(sbLock) {
                            err = m
                            if (partial.isNotEmpty() && sb.isEmpty()) sb.append(partial)
                        }
                        latch.countDown()
                    },
                    // P1-29: a tool-call round ends streamAuto without ever
                    // calling onDone/onError — the LAN caller used to get ("",
                    // ""), an empty failure with no message. The LAN has no
                    // tool executor: end the wait with a real note instead.
                    onToolCalls = { _ ->
                        synchronized(sbLock) {
                            if (err.isEmpty()) err =
                                "the model called a tool — tool execution is not available on the LAN server"
                        }
                        latch.countDown()
                    })
            } catch (e: Exception) {
                // P1-29: an exception on the worker must never leave the
                // caller waiting out the full latch.
                synchronized(sbLock) {
                    if (err.isEmpty()) err = "stream failed: " + TraceLog.redact(e.message ?: e.javaClass.simpleName)
                }
            } finally {
                latch.countDown()
            }
        }.apply { isDaemon = true; name = "lan-complete"; start() }
        if (!latch.await(latchTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            flag.stop()
            synchronized(sbLock) { err = "no response in 150s" }
        }
        // P1-29: give the worker a beat to finish its last append, then read
        // the buffer under the lock — never mid-write.
        try { worker.join(300) } catch (e: Exception) {}
        return Pair(synchronized(sbLock) { sb.toString() }, synchronized(sbLock) { err })
    }

    /** Wishlist item 34: one blocking summary call for context compression.
     *  Reuses the full streaming machinery (provider handling, codex mode,
     *  timeouts); returns null on ANY failure so the caller falls back to the
     *  plain history — nothing is lost. Call from a worker thread. */
    fun summarize(p: Provider, model: String, history: List<Msg>, prev: CompKit.State?): String? {
        val flag = StopFlag()
        var out: String? = null
        // P2-5 (recheck part 3): compaction goes through the SAME key
        // rotation/parks/quota as chat — it used to call streamChat
        // with no apiKey, so the first key always served (a dead first
        // key defeated summarisation while chat would rotate) and a
        // successful summary never counted against the daily quota.
        val kIdx = if (p.keys.isEmpty()) 0 else Router.pickKey(p)
        if (kIdx < 0) return null
        val cand = Router.Candidate(p, model)
        try {
            streamChat(p, model, "You compress chat history. Reply with the summary text only.",
                listOf(Msg("user", CompKit.summarizePrompt(history, prev), System.currentTimeMillis())),
                flag, onDelta = {},
                apiKey = p.keys.getOrNull(kIdx)?.takeIf { it.isNotBlank() },
                onDone = { full, _ ->
                    out = full.trim()
                    if (out!!.isNotBlank()) Router.noteUse(cand, kIdx)
                },
                onError = { msg, _ ->
                    out = null
                    Router.cool(cand, stripModelFail(msg), kIdx)
                })
        } catch (e: Exception) {
            TraceLog.log("net", "compaction summary error: " + e.javaClass.simpleName +
                ": " + (e.message ?: ""))
            return null
        }
        return out?.takeIf { it.isNotBlank() }?.take(CompKit.SUMMARY_CAP)
    }

    /** Strict probe: a real non-empty reply passes; 429 passes (proves entitlement).
     *  P1-13: no max_tokens on the probe — reasoning models reject it (they
     *  want max_completion_tokens or none). On a 400, retry once with
     *  max_completion_tokens. */
    fun testProvider(p: Provider, model: String): TestResult {
        try {
            // P2-B: Test all used to probe the FIRST key only — a provider
            // whose key 1 is dead but key 2 works reported FAIL. Rotate once
            // per remaining key on an auth failure.
            var idx = Router.pickKey(p)
            // C26 r4 (owner residue): an all-blank key list is no keyless
            // probe — report a clean FAIL instead of sending with no
            // Authorization.
            if (idx < 0) return TestResult(false, "HTTP 0 — provider has no usable key")
            val n = p.keys.size
            var authTries = 0
            while (true) {
                val first = probeOnce(p, model, null, idx)
                if (first.ok || !first.detail.startsWith("RETRY400:")) {
                    if (!first.ok && n > 1 && authTries < n - 1 &&
                        Router.isAuthFailure(first.detail)) {
                        // batch-4 (item 20): blank key rows no longer consume a
                        // rotation hop — advance to the next NON-blank key.
                        var nxt = idx
                        var hop = 0
                        do { nxt = (nxt + 1) % n; hop++ }
                        while (hop < n && p.keys.getOrNull(nxt)?.isNotBlank() != true)
                        idx = nxt
                        authTries++
                        continue
                    }
                    return first
                }
                // 400 on the plain probe: retry once with max_completion_tokens
                // (batch-4 item 20: /responses providers never take it — their
                // 400 on the plain probe is final).
                if (p.agentMode == "codex") return first
                val retry = probeOnce(p, model, JSONObject().put("max_completion_tokens", 16), idx)
                return if (retry.detail.startsWith("RETRY400:")) TestResult(false, retry.detail.removePrefix("RETRY400:")) else retry
            }
        } catch (e: Exception) {
            return TestResult(false, netMsg(e, false))
        }
    }

    /** P2-B: org.json's optString returns the literal string "null" for a
     *  JSON null — map it (and blanks) to the fallback. */
    internal fun nullSafe(s: String, fallback: String): String =
        if (s.isBlank() || s == "null") fallback else s

    private fun probeOnce(p: Provider, model: String, extra: JSONObject?, keyIdx: Int = -1): TestResult {
        // P2-B: a codex provider (agentMode "codex") speaks /responses —
        // probing /chat/completions on it failed while the model works.
        val responses = ResponsesApi.uses(p)
        val msgs = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val body = if (responses) ResponsesApi.buildBody(model, msgs).put("stream", false)
        else JSONObject()
            .put("model", model)
            .put("messages", msgs)
            .put("stream", false)
        if (extra != null) for (k in extra.keys()) body.put(k, extra.get(k))
        // P2-B: probe the key pickKey would rotate to, not blindly key 1.
        val keyOverride = if (keyIdx in 0 until p.keys.size) p.keys[keyIdx] else null
        // P2-3: Test-all probes get a hard 15 s call timeout — a hanging
        // endpoint used to block a probe slot for the full 60 s default.
        val call = apiHttp.newCall(
            req(p, if (responses) "/responses" else "/chat/completions", "application/json",
                body.toString().toByteArray(Charsets.UTF_8), keyOverride))
        call.timeout().timeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val r = execFollow(apiHttp, call, PROBE_TIMEOUT_MS)
        r.use { resp ->
            val code = resp.code
            if (code == 429) return TestResult(true, "rate limited — the key works")
            if (code in 200..299) {
                val j = JSONObject(bodyText(resp, MAX_BODY))
                val err = j.optJSONObject("error")
                if (err != null) return TestResult(false,
                    nullSafe(err.optString("message"), "provider error"))
                val content = if (responses) ResponsesApi.completedText(j)
                else contentText(j.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message"))
                return if (content.isNotEmpty()) TestResult(true, "ok")
                else TestResult(false, "empty reply")
            }
            // P2-B: org.json renders a JSON-null error message as the literal
            // string "null" — show the real fallback instead.
            var detail = "HTTP " + code + " — " +
                nullSafe(providerMsg(bodyText(resp, MAX_BODY)), "HTTP " + code)
            // v1.3.20 item 61: same plain hint inside Test all's per-row chips.
            if (code in 401..403 && p.validKeys().isEmpty())
                detail += " — no API key on this provider; add one in Providers or the model needs an account"
            return if (code == 400) TestResult(false, "RETRY400:" + detail)
            else TestResult(false, detail)
        }
    }

    /** GET /models. An empty list never wipes the stored one (throws instead). */
    fun fetchModels(p: Provider): List<String> {
        TraceLog.log("net", "fetchModels start provider=" + p.name)
        // P2-5 (recheck part 3): rotate through the keys like a send —
        // the first valid key only was tried, so a dead key 1 with a
        // working extra key failed Fetch (contra the editor comment).
        // Auth/rate failures park that key and try the next; the
        // serving key counts against quota (noteUse).
        val tried = HashSet<Int>()
        var lastErr: RuntimeException? = null
        while (true) {
            val kIdx = if (p.keys.isEmpty()) 0 else Router.pickKey(p, tried)
            if (kIdx < 0 || kIdx in tried) break
            tried.add(kIdx)
            val keyStr = p.keys.getOrNull(kIdx)?.takeIf { it.isNotBlank() }
            val call = apiHttp.newCall(req(p, "/models", "application/json", null,
                keyOverride = keyStr ?: KEYLESS))
            call.timeout().timeout(30000, TimeUnit.MILLISECONDS)
            val r = execFollow(apiHttp, call, 30000L)
            val out = r.use { resp ->
                val code = resp.code
                if (code != 200) {
                    TraceLog.log("net", "fetchModels HTTP " + code)
                    val body = bodyText(resp, MAX_MODELS_BODY)
                    if (code == 403 && isCloudflareChallenge(body)) {
                        throw RuntimeException("Cloudflare blocked (HTTP 403) — add the model id manually")
                    }
                    val msg = "HTTP " + code + " — " + providerMsg(body)
                    if (code in intArrayOf(401, 403, 429) && p.keys.size > 1) {
                        Router.cool(Router.Candidate(p, ""), msg, kIdx)
                        lastErr = RuntimeException(msg)
                        return@use null
                    }
                    throw RuntimeException(msg)
                }
                val j = JSONObject(bodyText(resp, MAX_MODELS_BODY))
                val data = j.optJSONArray("data") ?: throw RuntimeException("no data[] in response")
                // P2-3: dedupe the ids (a provider listing a model twice kept both)
                // and cap the list so a runaway /models payload cannot flood the
                // picker or storage.
                val list = ArrayList<String>()
                val seenIds = LinkedHashSet<String>()
                for (i in 0 until data.length()) {
                    val id = strOrEmpty(data.optJSONObject(i), "id")
                    if (id.isNotEmpty() && seenIds.add(id)) list.add(id)
                    if (list.size >= MAX_FETCHED_MODELS) break
                }
                if (list.isEmpty()) throw RuntimeException("no models in response — the saved list was kept")
                list
            }
            if (out != null) {
                Router.noteUse(Router.Candidate(p, out.firstOrNull() ?: ""), kIdx)
                TraceLog.log("net", "fetchModels ok models=" + out.size)
                return out
            }
            if (!Router.keyAvailable(p)) break
        }
        throw lastErr ?: RuntimeException("no usable key — add one in Providers")
    }
}

/** DeepThink: reasoning pieces arrive on provider-specific fields outside the
 *  answer. Pure helpers here so the JVM tests can exercise the parse and the
 *  400-classifier without a socket. */
object Thinking {
    /** delta.reasoning_content first, then delta.reasoning — string values
     *  only; a provider that puts a JSON object there gets "". */
    fun pieceFromDelta(d: JSONObject?): String = piece(d)

    /** message.reasoning_content first, then message.reasoning (string only). */
    fun fromMessage(m: JSONObject?): String = piece(m)

    private fun piece(d: JSONObject?): String {
        if (d == null) return ""
        // P1-21: JSON null is not a string — optString would return "null".
        val a = d.opt("reasoning_content")
        if (a is String && a.isNotEmpty()) return a
        val b = d.opt("reasoning")
        if (b is String && b.isNotEmpty()) return b
        // P2 part2 #21: OpenRouter-style reasoning_details[] — entries
        // carry the text in "text" (reasoning.text) or "summary"
        // (reasoning.summary); encrypted entries carry opaque "data"
        // and are skipped. Only consulted when the plain string fields
        // are empty, so a provider sending both never doubles the card.
        val arr = d.optJSONArray("reasoning_details") ?: return ""
        val out = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optString("type")
            if (type.contains("encrypted")) continue
            val t = o.opt("text")
            val s = o.opt("summary")
            val v = when {
                t is String && t.isNotEmpty() -> t
                s is String -> s
                else -> ""
            }
            if (v.isNotEmpty()) out.append(v)
        }
        return out.toString()
    }

    /** R2-B P1-4: splits inline <think>...</think> blocks out of string
     *  content, streaming-safe: a tag split across deltas ("<thi" + "nk>")
     *  is held back until it resolves, so no partial tag ever reaches the
     *  answer or the thinking. feed returns (answer, thinking) for the
     *  piece; finish flushes a held partial-tag tail as literal text on
     *  whichever side of the block the stream ended. A stray closing tag
     *  with no opening is dropped as markup; text before it stays answer
     *  (it was already streamed and cannot be retracted). Tag matching is
     *  case-insensitive; only the exact <think>/</think> shapes count, so
     *  "<thinking>" and friends stay literal answer text. */
    class InlineSplitter {
        private var inThink = false
        private var pending = ""

        fun feed(s: String): Pair<String, String> {
            val buf = pending + s
            pending = ""
            val ans = StringBuilder()
            val thk = StringBuilder()
            fun emit(t: String) {
                if (t.isNotEmpty()) (if (inThink) thk else ans).append(t)
            }
            var i = 0
            while (i < buf.length) {
                val lt = buf.indexOf('<', i)
                if (lt < 0) { emit(buf.substring(i)); break }
                emit(buf.substring(i, lt))
                val rem = buf.length - lt
                when {
                    !inThink && rem >= 7 &&
                        buf.regionMatches(lt, "<think>", 0, 7, true) -> {
                        inThink = true; i = lt + 7
                    }
                    rem >= 8 && buf.regionMatches(lt, "</think>", 0, 8, true) -> {
                        inThink = false; i = lt + 8
                    }
                    rem < 8 && isTagPrefix(buf.substring(lt)) -> {
                        pending = buf.substring(lt); i = buf.length
                    }
                    else -> { emit("<"); i = lt + 1 }
                }
            }
            return ans.toString() to thk.toString()
        }

        fun finish(): Pair<String, String> {
            val p = pending
            pending = ""
            return if (inThink) "" to p else p to ""
        }

        private fun isTagPrefix(rest: String): Boolean {
            if ("</think>".startsWith(rest, true)) return true
            return !inThink && rest.length < 7 && "<think>".startsWith(rest, true)
        }
    }

    /** One-shot split for a complete (non-streamed) content string. */
    fun splitInline(s: String): Pair<String, String> {
        val sp = InlineSplitter()
        val a = sp.feed(s)
        val b = sp.finish()
        return (a.first + b.first) to (a.second + b.second)
    }

    /** True when a 400 error body reads like an unknown / unsupported request
     *  field — the P1-13-style one-shot retry signal for the reasoning fields. */
    fun looksUnsupported(eb: String): Boolean {
        val s = eb.lowercase()
        return s.contains("reasoning") || s.contains("unknown") ||
            s.contains("unrecognized") || s.contains("unexpected") ||
            s.contains("unsupported") || s.contains("not supported") ||
            s.contains("extra_forbidden") || s.contains("additional properties") ||
            s.contains("extra fields") || s.contains("invalid field")
    }
}
