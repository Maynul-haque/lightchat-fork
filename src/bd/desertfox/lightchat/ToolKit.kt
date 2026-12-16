package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** v1.2.4 wishlist item 18: tool calling. An extensible registry offers the built-in tools (web search, date/time,
 *  calculator, link reader, document search, memory read and write; MCP
 *  tools join the same registry in a later phase); when it answers with a
 *  tool call the app executes it and feeds the result back. Two transports: native (the OpenAI-compatible "tools" request field)
 *  and prompt (the tool list goes into the system prompt and the model is
 *  asked to answer with one JSON object {"tool": name, "args": {...}} — works
 *  on any provider that ignores "tools"). No android.* imports so the pure
 *  parts compile and test on the JVM. */
object ToolKit {
    const val MAX_ROUNDS = 5
    private const val LINK_CHARS = 6000
    private val WS = Pattern.compile("\\s+")
    // v1.2.8 efficiency: compiled once instead of per read_link call
    private val PRIV_172 = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.")

    // Phase B: extensible tool registry. Built-in tools live in one list and
    // MCP tools (later milestone) join the same list; every entry carries its
    // own timeout, result-size cap and approval policy. Two renames from
    // v1.2.4: "now" -> "get_datetime", "read_link" -> "fetch_url".

    /** Approval policy: AUTO tools run silently, REQUIRED ones ask first. */
    enum class Approval { AUTO, REQUIRED }

    /** Asked before a REQUIRED tool runs. The default approves everything
     *  (the pre-registry behaviour); the app passes a real gate. */
    fun interface ApprovalGate {
        fun approve(name: String, args: JSONObject): Boolean
    }

    /** Per-call context the app fills in: the current chat's documents for
     *  search_documents and the memory store for save_memory/read_memory. */
    class ToolCtx(
        val docPages: () -> List<DocPage> = { emptyList() },
        // Muse residual (item 78) r2: what the supply layer could not or did
        // not hand over — a skipped document (too large, unextractable) or a
        // fair-share cut — so the tool result can say WHY instead of a
        // silent skip. Read after docPages in the same call.
        val docNotes: () -> List<String> = { emptyList() },
        val memories: () -> List<String> = { emptyList() },
        val saveMemory: (String) -> Boolean = { false },
    ) {
        class DocPage(val doc: String, val page: Int, val text: String)

        // P1-79 r2 (Muse residual): the HTTP calls and search tokens THIS
        // tool run has started. The run's timeout cancels exactly these —
        // never another run's traffic and never the whole process's.
        val liveCalls: MutableList<okhttp3.Call> = java.util.concurrent.CopyOnWriteArrayList()
        val liveTokens: MutableList<Long> = java.util.concurrent.CopyOnWriteArrayList()
    }

    class ToolDef(
        val name: String,
        val desc: String,
        val props: List<Pair<String, String>>, // arg name -> description
        val timeoutMs: Long,
        val resultCap: Int,
        val approval: Approval,
        val noArgs: Boolean = false,
        // P1-79 (Muse residual): what a timed-out tool call cancels — the
        // web/network tools hand this their in-flight HTTP call registry so
        // an orphaned request stops running behind an answered round.
        val onCancel: () -> Unit = {},
        val exec: (args: JSONObject, memo: MutableMap<String, String>, ctx: ToolCtx) -> String,
    )

    val KNOWN: List<String> get() = REGISTRY.map { it.name }

    val REGISTRY: List<ToolDef> = listOf(
        ToolDef("web_search",
            "Search the web. Use it for anything recent, time-sensitive, or that you are not certain about.",
            listOf("query" to "The search query."), 20_000, 3_000, Approval.AUTO,
            onCancel = {}) { a, memo, ctx ->
            val q = flattenQuery(a.opt("query"))
            if (q.isEmpty()) "error: empty query"
            else {
                // v1.2.6 item 20: the same query twice in one turn runs the
                // search once; repeats get the cached results.
                val key = "search:" + q.lowercase()
                val hit = memo[key]
                if (hit != null) hit + "\n(cached - same query already searched this turn)"
                else {
                    val rs = WebSearch.searchOut(q, WebSearch.cfgFrom(Store.settings),
                        onToken = { t -> ctx.liveTokens.add(t) }).results
                    if (rs.isEmpty()) "No results found for this query."
                    else {
                        val sb = StringBuilder()
                        for ((i, r) in rs.withIndex()) {
                            // A36 (Muse residual, Dec 15): tool-result
                            // fields are web text — flattened like the
                            // context block, so no result can forge prompt
                            // structure.
                            sb.append("[").append(i + 1).append("] ").append(WebSearch.flatField(r.title)).append("\n")
                            if (r.snippet.isNotEmpty()) sb.append(WebSearch.flatField(r.snippet)).append("\n")
                            sb.append("URL: ").append(WebSearch.flatField(r.url)).append("\n")
                        }
                        val out = sb.toString()
                        memo[key] = out
                        out
                    }
                }
            }
        },
        ToolDef("get_datetime",
            "The current date and time in the device's timezone. Use it whenever the current date or time matters.",
            emptyList(), 2_000, 200, Approval.AUTO, noArgs = true) { _, _, _ ->
            val tz = TimeZone.getDefault()
            val df = SimpleDateFormat("EEEE, d MMMM yyyy, h:mm a", Locale.US)
            df.timeZone = tz
            val off = tz.getOffset(System.currentTimeMillis())
            val hrs = Math.abs(off) / 3_600_000
            val mins = Math.abs(off) / 60_000 % 60
            // P2: the sign came from the whole-hours value, so a negative
            // offset smaller than an hour (GMT-0:30) printed as "+0:30".
            df.format(Date()) + String.format(Locale.US, " (GMT%s%d:%02d)",
                if (off >= 0) "+" else "-", hrs, mins)
        },
        ToolDef("calculator",
            "Evaluate an arithmetic expression (+ - * / % ^, parentheses). Use it instead of doing arithmetic in your head.",
            listOf("expression" to "The expression, e.g. (1250*12)/7"), 2_000, 2_000, Approval.AUTO) { a, _, _ ->
            val e = a.optString("expression").trim()
            val v = Calc.eval(e)
            if (v == null) "error: could not parse the expression"
            // P2-D#47: a huge echoed expression used to push the answer out of
            // the tool's own size budget — cap the echo, never the answer.
            else (if (e.length > 120) e.take(120) + "\u2026" else e) + " = " + v
        },
        ToolDef("fetch_url",
            "Fetch a web page and return its readable text. Use it when the user gives a link to read or summarize.",
            listOf("url" to "The full http(s) URL."), 30_000, 6_000, Approval.AUTO,
            onCancel = {}) { a, _, ctx ->
            readLink(a.optString("url")) { c -> ctx.liveCalls.add(c) }
        },
        ToolDef("search_documents",
            "Search the documents attached to this chat (PDF etc.) and return the matching passages with their page references. Use it whenever the answer may be inside an attachment.",
            listOf("query" to "What to search for in the documents."), 30_000, 4_000, Approval.AUTO) { a, _, ctx ->
            searchDocs(flattenQuery(a.opt("query"), 100_000), ctx)
        },
        ToolDef("read_memory",
            "Read the facts saved about the user from earlier chats.",
            emptyList(), 2_000, 3_000, Approval.AUTO, noArgs = true) { _, _, ctx ->
            val ms = ctx.memories()
            if (ms.isEmpty()) "No saved memories yet."
            else ms.mapIndexed { i, m -> (i + 1).toString() + ". " + m }.joinToString("\n")
        },
        ToolDef("save_memory",
            "Save a durable fact about the user for future chats. The app asks the user for permission before saving.",
            listOf("fact" to "The fact to remember, one sentence."), 2_000, 600, Approval.REQUIRED) { a, _, ctx ->
            val f = a.optString("fact").trim()
            if (f.isEmpty()) "error: empty fact"
            else if (f.length > 500) "error: fact too long (max 500 chars)"
            else if (ctx.saveMemory(f)) "Memory saved."
            else "error: could not save the memory (duplicate or storage full)"
        },
    )

    /** The tools as an OpenAI "tools" array, built from the registry. */
    fun defs(): JSONArray {
        val arr = JSONArray()
        for (d in REGISTRY) {
            val p = JSONObject()
            val req = JSONArray()
            if (!d.noArgs) {
                for ((n, dd) in d.props) {
                    p.put(n, JSONObject().put("type", "string").put("description", dd))
                    req.put(n)
                }
            }
            arr.put(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", d.name).put("description", d.desc)
                    .put("parameters", JSONObject().put("type", "object")
                        .put("properties", p).put("required", req))))
        }
        // Phase B: connected MCP servers' tools join the native ones as
        // ordinary function tools (their JSON Schema passes through).
        // P2-20 (recheck part 3): aggregate budget across MCP tools —
        // descriptions truncate and tools past the budget are left
        // out of THIS request instead of adding ~2 MB to every call.
        var mcpBudget = McpKit.MCP_DEFS_BUDGET
        for (t in McpKit.tools()) {
            if (mcpBudget <= 200) break
            val schemaLen = t.schema.toString().length
            val descCap = minOf(McpKit.MCP_DESC_CAP,
                maxOf(0, mcpBudget - schemaLen))
            val desc = (if (t.desc.isBlank()) "MCP tool" else t.desc)
                .take(descCap) + " (via MCP server " + t.serverName + ")"
            mcpBudget -= schemaLen + desc.length
            arr.put(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", t.api)
                    .put("description", desc)
                    .put("parameters", t.schema)))
        }
        return arr
    }

    /** Prompt-mode system block: the registry tools described in prose,
     *  plus any connected MCP tools. */
    fun promptBlock(): String {
        val sb = StringBuilder()
        sb.append("\n\n[You can use tools. Available: web_search(query) to search the web; get_datetime() for the ")
        sb.append("current date and time; calculator(expression) for arithmetic (+ - * / % ^ and parentheses); ")
        sb.append("fetch_url(url) to fetch a web page's text; search_documents(query) to search the documents ")
        sb.append("attached to this chat; read_memory() to recall facts saved about the user; save_memory(fact) to ")
        sb.append("remember something new (asks the user first).")
        val mcp = McpKit.tools()
        if (mcp.isNotEmpty()) {
            sb.append(" Also MCP tools from servers the user connected (call them the same way): ")
            for ((i, t) in mcp.withIndex()) {
                if (i > 0) sb.append("; ")
                // P1-77: the prompt named MCP tools with no argument list —
                // the model guessed arg names and calls failed. The real
                // names come from the tool's own input schema.
                // batch-4 (item 73): the prompt now carries each argument's
                // type and the required list — name-only lists still left the
                // model guessing shapes for typed schemas.
                val argSpec = try {
                    val props = t.schema.optJSONObject("properties")
                    if (props == null) ""
                    else {
                        val names = props.keys().asSequence().joinToString(", ") { k ->
                            val ty = props.optJSONObject(k)?.optString("type") ?: ""
                            if (ty.isNotBlank()) k + ":" + ty else k
                        }
                        val req = try { t.schema.optJSONArray("required") } catch (e: Exception) { null }
                        val reqPart = if (req != null && req.length() > 0)
                            " (required: " + (0 until req.length()).joinToString(", ") { req.optString(it) } + ")"
                        else ""
                        if (names.isNotBlank()) names + reqPart else reqPart.trim()
                    }
                } catch (e: Exception) { "" }
                // P2-20: arg spec capped like the description.
                sb.append(if (argSpec.isNotBlank())
                    t.api + "(" + argSpec.take(500) + ")" else t.api)
                if (t.desc.isNotBlank()) sb.append(" - ").append(t.desc.take(80))
            }
        }
        sb.append(" To use one, reply with ONLY a JSON object and nothing else: {\"tool\": \"<name>\", \"args\": {<arguments>}}. ")
        sb.append("The app will run it, give you the result, and you then answer the user. ")
        sb.append("If no tool is needed, just answer normally with no JSON.]")
        return sb.toString()
    }

    /** Parses a prompt-mode reply as a tool call. Only a reply that starts
     *  with a JSON object naming a known tool counts; anything else is a
     *  normal answer. Returns (name, args) or null. */
    fun parseCall(text: String): Pair<String, JSONObject>? {
        var t = text.trim()
        if (t.startsWith("```")) {
            val nl = t.indexOf('\n')
            if (nl in 1 until t.length - 1) t = t.substring(nl + 1).trim()
        }
        if (!(t.startsWith("{") && t.take(60).contains("\"tool\""))) return null
        val end = t.lastIndexOf('}')
        if (end <= 0) return null
        val j = try { JSONObject(t.substring(0, end + 1)) } catch (e: Exception) { return null }
        val name = j.optString("tool")
        // P1-73: the prompt block offers MCP tools by their wire names — the
        // parser has to accept them too, or a prompt-mode MCP call was
        // silently read as a normal answer.
        if (!KNOWN.contains(name) && McpKit.findTool(name) == null) return null
        val args = j.optJSONObject("args") ?: JSONObject()
        return Pair(name, args)
    }

    /** Runs a native tool_calls array (OpenAI format); returns the result
     *  texts, one per call, plus a short human label for the chat note.
     *  Phase B: registry-driven; a REQUIRED-approval tool goes through the
     *  gate first (a denial feeds the model an error it can react to), and
     *  every result passes through its tool's timeout and size cap. */
    /** Phase B (d): one executed tool call, for the chat's tool-call card —
     *  wire name, args summary, whether the approval gate allowed it, and
     *  the result capped for display. */
    data class CallOutcome(val name: String, val args: String,
                           val allowed: Boolean, val result: String)

    /** P1-53: at most this many tool calls EXECUTE per round — a hostile or
     *  buggy model emitting 500 calls used to fire 500 upstream fetches
     *  (quota, battery, tail blow-up). The skipped calls still get their own
     *  result slot so results stay aligned 1:1 with the calls. */
    const val MAX_CALLS_PER_ROUND = 8

    fun runCalls(calls: JSONArray, memo: MutableMap<String, String> = HashMap(),
                 ctx: ToolCtx = ToolCtx(),
                 gate: ApprovalGate,
                 outcomes: MutableList<CallOutcome>? = null,
                 stop: () -> Boolean = { false },
                 // P2 part2 #18: onStart fires before the gate/executor
                 // with a "running" outcome, and onCall now fires for
                 // EVERY settled outcome (malformed/unknown/skipped/
                 // stopped/denied too) — the live card used to stay a
                 // plain "tools running..." label until the first
                 // executed call landed, and denied/skipped calls only
                 // appeared after the round.
                 onStart: (CallOutcome) -> Unit = {},
                 onCall: (CallOutcome) -> Unit = {}): Pair<List<String>, String> {
        val results = ArrayList<String>()
        val labels = ArrayList<String>()
        var executed = 0
        for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i)
            val fn = c?.optJSONObject("function")
            // P1-15: a malformed call still gets its slot - results must
            // align 1:1 with the calls so tailFor lands every result under
            // the tool_call_id it belongs to (the old loop shortened the
            // list and every later result drifted one call up).
            if (c == null || fn == null) {
                results.add("error: malformed tool call")
                labels.add("malformed tool call")
                val oc0 = CallOutcome("", "", false, "error: malformed tool call")
                outcomes?.add(oc0); onCall(oc0)
                continue
            }
            val name = fn.optString("name")
            val def = REGISTRY.firstOrNull { it.name == name }
            val mcpT = if (def == null) McpKit.findTool(name) else null
            if (def == null && mcpT == null) {
                results.add("error: unknown tool '" + name + "'")
                labels.add("unknown tool " + name)
                val oc0 = CallOutcome(name, safeTake(fn.optString("arguments"), 60),
                    false, "error: unknown tool '" + name + "'")
                outcomes?.add(oc0); onCall(oc0)
                continue
            }
            val args = try { JSONObject(fn.optString("arguments")) } catch (e: Exception) { JSONObject() }
            // P1-53: past the per-round cap the call gets an error slot
            // instead of executing — checked BEFORE the approval gate so a
            // large MCP round cannot flood the user with dialogs (P1-72).
            if (executed >= MAX_CALLS_PER_ROUND) {
                val msg = "error: skipped — this round already ran " + MAX_CALLS_PER_ROUND + " tool calls"
                results.add(msg)
                labels.add(name + " (skipped)")
                val oc0 = CallOutcome(name, argLabel(name, args), false, "skipped: round call limit")
                outcomes?.add(oc0); onCall(oc0)
                continue
            }
            // P1-74: a Stop mid-round ends the round — checked per call and
            // before the gate, so stopping also closes a waiting dialog.
            if (stop()) {
                results.add("error: stopped by user")
                labels.add(name + " (stopped)")
                val oc0 = CallOutcome(name, argLabel(name, args), false, "stopped by user")
                outcomes?.add(oc0); onCall(oc0)
                continue
            }
            // P1-72: an MCP tool (no registry def) used to walk straight past
            // the approval gate — every MCP call now asks through the same
            // gate a REQUIRED tool uses, and a denial still feeds the model
            // an error it can react to.
            // P2 part2 #18: the live card shows this call as running
            // (name + args) from before the gate, not after it lands.
            onStart(CallOutcome(name, argLabel(name, args), true, "running\u2026"))
            val required = def == null || def.approval == Approval.REQUIRED
            // P1-72 (Muse residual): a DENIED call counts toward the round
            // cap too — the old counting let a model keep naming the same
            // denied tool forever, re-opening the gate dialog every round
            // (a denial flood). The cap now bounds total gate asks per round;
            // past it calls skip without asking.
            val allowed = !required || gate.approve(name, args)
            executed++
            // R1-C (full recheck, Dec 16): Stop pressed while the approval
            // gate was up must not let the call start at all.
            val stoppedAfterGate = allowed && stop()
            val res = when {
                !allowed -> "error: tool use denied by user"
                stoppedAfterGate -> "error: stopped by user"
                def != null -> runOne(def, args, memo, ctx, stop)
                // P1-79: the ceiling now clears every inner McpKit timeout
                // (per-post 125 s, client callTimeout 150 s), and the cancel
                // hook kills the live OkHttp call on timeout instead of
                // leaving it running behind the round.
                mcpT != null -> {
                    // P1-79 + Muse regression: the cancel hook kills THIS
                    // call, not whatever currently occupies the server's live
                    // slot — a concurrent call to the same server used to be
                    // cancelled by another call's timeout.
                    val live = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
                    capped(withTimeout(160_000,
                        onCancel = { live.get()?.let { c -> try { c.cancel() } catch (_: Exception) {} } },
                        stop = stop) {
                        McpKit.callTool(mcpT.serverId, mcpT.name, args) { c -> live.set(c) }
                    }, 4_000)
                }
                else -> "error: no usable tool call"
            }
            results.add(res)
            // Follow-up: the caller gets every executed call the moment it
            // lands, so the UI tool card can fill in live during the round.
            val oc = CallOutcome(name, argLabel(name, args), allowed, capped(res, 800))
            outcomes?.add(oc)
            onCall(oc)
            labels.add(name + argLabel(name, args))
        }
        if (results.isEmpty()) results.add("error: no usable tool call")
        // P1-53: the joined label line is capped too.
        return Pair(results, capped(labels.joinToString(", "), 4_000))
    }

    private fun runOne(def: ToolDef, args: JSONObject, memo: MutableMap<String, String>,
                       ctx: ToolCtx, stop: () -> Boolean = { false }): String {
        return try {
            // P1-79 (Muse residual): the timeout's cancel hook now reaches the
            // tool's own HTTP calls (web_search / fetch_url), not just MCP.
            capped(withTimeout(def.timeoutMs, onCancel = {
                // P1-79 r2 (Muse residual): cancel THIS run's own calls and
                // search races. The old static def.onCancel killed every
                // search and fetch process-wide — one slow call's timeout
                // could take down a concurrent run's in-flight traffic.
                for (c in ctx.liveCalls) try { c.cancel() } catch (_: Exception) {}
                for (t in ctx.liveTokens) WebSearch.cancelRace(t)
            }, stop = stop) {
                def.exec(args, memo, ctx)
            }, def.resultCap)
        } catch (e: Exception) {
            "error: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** Runs block on a worker thread and gives up after timeoutMs; a timed
     *  out tool returns an error text instead of hanging the round.
     *  R1-C (full recheck, Dec 16): [stop] is polled while the tool runs —
     *  Stop used to be checked only BEFORE each call, so a running MCP /
     *  fetch_url / search_documents call ran to its full timeout (up to
     *  160 s) with the UI stuck streaming and a side-effecting tool
     *  completing anyway. On stop the worker is interrupted and [onCancel]
     *  fires (cancelling its HTTP call / search race) exactly as on
     *  timeout, and the round gets a stopped result at once. */
    internal fun withTimeout(timeoutMs: Long, onCancel: () -> Unit = {},
                             stop: () -> Boolean = { false },
                             block: () -> String): String {
        if (stop()) return "error: stopped by user"
        if (timeoutMs <= 0) {
            return try { block() } catch (e: Exception) { "error: " + (e.message ?: e.javaClass.simpleName) }
                catch (e: StackOverflowError) { "error: input nested too deeply" }
        }
        var out: String? = null
        val t = Thread {
            out = try { block() } catch (e: Exception) { "error: " + (e.message ?: e.javaClass.simpleName) }
                catch (e: StackOverflowError) { "error: input nested too deeply" }
        }
        t.isDaemon = true
        t.start()
        val deadline = System.currentTimeMillis() + timeoutMs
        var stopped = false
        while (t.isAlive) {
            if (stop()) { stopped = true; break }
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            t.join(minOf(50L, left))
        }
        return if (t.isAlive) {
            // P1-79: the orphaned worker used to run to completion in the
            // background — interrupt it so a cooperative block (the document
            // scan, parser loops) stops burning CPU once the round moved on,
            // and cancel any OkHttp call the block holds (network tools would
            // otherwise keep running behind an already-answered round).
            t.interrupt()
            try { onCancel() } catch (_: Exception) {}
            if (stopped) "error: stopped by user"
            else "error: tool timed out after " + (timeoutMs / 1000) + "s"
        } else out ?: "error: tool returned no output"
    }

    /** Result-size cap: long tool output is cut short, never dumped whole.
     *  P2 fork-only: the cut never lands between the two halves of a
     *  surrogate pair — the old take() could slice an emoji into a broken
     *  half that then round-tripped into persisted history. */
    internal fun capped(s: String, cap: Int): String {
        if (cap <= 0 || s.length <= cap) return s
        return safeTake(s, cap) + "\n[truncated at " + cap + " chars]"
    }

    /** P2 fork-only: truncation that never splits a surrogate pair. */
    internal fun safeTake(s: String, n: Int): String {
        if (n < 0 || s.length <= n) return s
        var cut = n
        if (cut > 0 && Character.isHighSurrogate(s[cut - 1]) &&
            cut < s.length && Character.isLowSurrogate(s[cut])) cut--
        return s.substring(0, cut)
    }

    /** P1-36 r2 (Muse, Dec 15): a structured query arg is flattened to its
     *  string values instead of being interpolated raw — optString on an
     *  object returns its JSON toString, which used to go into the search
     *  URL verbatim. E r6 (Muse residue): optString still JSON-stringified
     *  a NESTED object or array, so {"a":{"b":"x"}} flattened to a JSON
     *  fragment; the flattening now recurses into nested containers and
     *  takes plain scalars through their toString, like optString did. */
    // P2-20 (recheck part 3): depth + size bounded — a deeply nested
    // query object recursed to StackOverflowError, which the tool
    // guard's catch (Exception) does not catch.
    internal fun flattenQuery(v: Any?, maxChars: Int = 2000): String =
        flattenQueryDepth(v, 0).take(maxChars)

    private fun flattenQueryDepth(v: Any?, depth: Int): String = when {
        depth > 8 -> ""
        else -> when (v) {
        // E r7 (owner residue): an explicit JSON null arrives as
        // JSONObject.NULL, whose toString is the literal "null" — it used
        // to land in the search query as a word. Null (either shape)
        // flattens to nothing; empty parts are dropped so no double
        // spaces survive. A real string "null" still passes through.
        null, JSONObject.NULL -> ""
        is String -> v.trim()
        is JSONObject -> {
            val parts = ArrayList<String>()
            v.keys().forEach { k ->
                val p = flattenQueryDepth(v.opt(k), depth + 1)
                if (p.isNotEmpty()) parts.add(p)
            }
            parts.joinToString(" ")
        }
        is JSONArray -> {
            val parts = ArrayList<String>()
            for (i in 0 until v.length()) {
                val p = flattenQueryDepth(v.opt(i), depth + 1)
                if (p.isNotEmpty()) parts.add(p)
            }
            parts.joinToString(" ")
        }
        else -> v?.toString()?.trim() ?: ""
        }
    }

    private fun argLabel(name: String, args: JSONObject): String {
        val shown = when (name) {
            "web_search" -> flattenQuery(args.opt("query"))
            "calculator" -> args.optString("expression")
            "fetch_url" -> args.optString("url")
            "search_documents" -> flattenQuery(args.opt("query"))
            "save_memory" -> args.optString("fact")
            else -> cut60(args.toString())
        }
        return if (shown.isNotBlank()) "(" + cut60(shown) + ")" else "()"
    }

    /** P2-D#50: a blind take(60) could split a surrogate pair and end the
     *  label on a lone high surrogate (rendered as "?"). Cut on a code-point
     *  boundary instead. */
    internal fun cut60(s: String): String {
        if (s.length <= 60) return s
        var n = 60
        if (s[n - 1].isHighSurrogate()) n -= 1
        return s.substring(0, n)
    }

    // ---------- search_documents ----------

    /** Muse residual (item 78) r2: the search-supply extract cap per doc
     *  kind — a PDF's pages extract to 1.5M chars total, a DOCX to the
     *  600k search cap; the old result note used 600k for both. Pure. */
    internal fun extractCapFor(kind: String): Int =
        if (kind == "pdf") 1_500_000 else Attachments.SEARCH_DOC_TEXT_CAP

    /** Muse residual (item 78) r2: the multi-doc supply builder. Lays the
     *  attached docs on the fair-share supply budget and returns the pages
     *  plus a note for every skip (over the size cap, unextractable) and
     *  every cut (fair share, extract cap), so the tool result says WHY a
     *  document contributed nothing or less than its full text instead of
     *  skipping it silently. Pure, so the JVM suite pins it. */
    internal fun supplyDocPages(
        docs: List<Triple<String, String, List<String>>>,
        skips: List<Pair<String, String>> = emptyList(),
        supplyTotal: Long = 2_000_000L,
    ): Pair<List<ToolCtx.DocPage>, List<String>> {
        val pages = ArrayList<ToolCtx.DocPage>()
        val notes = ArrayList<String>()
        for ((name, why) in skips) notes.add(name + ": skipped — " + why)
        if (docs.isNotEmpty()) {
            val perDoc = (supplyTotal / docs.size).toInt()
            for ((name, kind, ps) in docs) {
                val total = ps.sumOf { it.length }
                var used = 0
                var cut = false
                var partialTail = false
                for ((i, t) in ps.withIndex()) {
                    if (used >= perDoc) { cut = true; break }
                    val take = minOf(t.length, perDoc - used)
                    pages.add(ToolCtx.DocPage(name, i + 1, t.take(take)))
                    used += take
                    // B78 (Muse residual): a share that ends INSIDE a page is
                    // a cut too — the old note fired only when a further page
                    // existed, so a truncated last page stayed silent.
                    if (take < t.length) partialTail = true
                }
                if (cut || partialTail)
                    notes.add(name + ": supplied ~" + (used / 1000) + "k of ~" +
                        (total / 1000) + "k chars (the supply is split fairly across " +
                        docs.size + " documents)")
                else if (total > extractCapFor(kind))
                    notes.add(name + ": searched only up to its extract cap (~" +
                        (extractCapFor(kind) / 1000) + "k chars); text past it was not extracted")
            }
        }
        return Pair(pages, notes)
    }

    private const val SD_CHUNK = 700
    private const val SD_TOP = 6
    // P1-77: scan budgets for search_documents — per page and total.
    private const val SD_PAGE_CAP = 200_000
    private const val SD_TOTAL_CAP = 2_000_000

    /** Splits into letter/digit runs, lowercased. P2 fork-only: Bengali
     *  vowel signs (matras) and other combining marks are NOT
     *  letter-or-digit — the old split tore "কি" into "ক" and starved
     *  every query containing one. Marks and the soft joiners (ZWJ/ZWNJ)
     *  now ride the current token instead of ending it. */
    internal fun tokens(s: String): Set<String> {
        val out = HashSet<String>()
        val sb = StringBuilder()
        for (ch in s) {
            val t = Character.getType(ch)
            val keep = Character.isLetterOrDigit(ch) ||
                t == Character.NON_SPACING_MARK.toInt() ||
                t == Character.COMBINING_SPACING_MARK.toInt() ||
                t == Character.ENCLOSING_MARK.toInt() ||
                ((ch == '\u200C' || ch == '\u200D') && sb.isNotEmpty())
            if (keep) sb.append(Character.toLowerCase(ch))
            else if (sb.isNotEmpty()) { out.add(sb.toString()); sb.setLength(0) }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    private fun searchDocs(q: String, ctx: ToolCtx): String {
        val pages = ctx.docPages()
        if (pages.isEmpty()) {
            val ns = ctx.docNotes()
            if (ns.isNotEmpty()) return "error: no document could be searched:\n" +
                ns.joinToString("\n") { "(note: " + it + ")" }
            return "error: no documents attached in this chat"
        }
        // P2-13 (recheck part 3): query-token count capped — tens of
        // thousands of distinct tokens x 5 indexOf scans per page was
        // billions of comparisons and the orphan worker outlived the
        // tool timeout. Longest (most distinctive) tokens win.
        val qt = tokens(q).filter { it.length > 1 }
            .sortedByDescending { it.length }.take(32)
        if (qt.isEmpty()) return "error: empty query"
        val hits = ArrayList<Pair<Int, ToolCtx.DocPage>>()
        // P1-77: fairness + scan budget — every document gets a look before
        // any document gets a second look, a huge page is only scanned to its
        // per-page cap, and the whole scan stops at the total budget (or when
        // the tool thread is interrupted — P1-79), so one big attachment
        // cannot make every query read the whole set.
        val byDoc = LinkedHashMap<String, MutableList<ToolCtx.DocPage>>()
        for (p in pages) byDoc.getOrPut(p.doc) { ArrayList() }.add(p)
        var scanned = 0L
        var round = 0
        var budgetHit = false
        scan@ while (true) {
            if (Thread.currentThread().isInterrupted) break
            var any = false
            for ((_, list) in byDoc) {
                if (Thread.currentThread().isInterrupted) break@scan
                if (round >= list.size) continue
                any = true
                val p = list[round]
                scanned += minOf(p.text.length, SD_PAGE_CAP)
                if (scanned > SD_TOTAL_CAP) { budgetHit = true; break@scan }
                val lt = if (p.text.length > SD_PAGE_CAP) p.text.substring(0, SD_PAGE_CAP).lowercase()
                         else p.text.lowercase()
                var score = 0
                for (t in qt) {
                    if (Thread.currentThread().isInterrupted) break
                    var idx = 0
                    var n = 0
                    while (n < 5) {
                        val at = lt.indexOf(t, idx)
                        if (at < 0) break
                        n++
                        idx = at + t.length
                    }
                    score += n
                }
                if (score > 0) hits.add(Pair(score, p))
            }
            if (!any) break
            round++
        }
        // Muse residual (item 78): a document whose extracted text was cut
        // at the extract cap — or a scan stopped by the budget — must SAY so
        // in the result: "No matches" past a cap is a lie, not an answer.
        // Muse residual (item 78) r2: the per-doc bound now comes from the
        // supply layer itself — a skipped document (over the size cap, or
        // unextractable), a fair-share cut, or a real extract cap, each with
        // the right number per doc kind (PDF 1.5M, DOCX 600k), not one
        // guessed 600k for everything.
        val note = StringBuilder()
        if (budgetHit)
            note.append("\n(note: the scan stopped at the search budget — later pages of some documents were not searched)")
        for (n in ctx.docNotes()) note.append("\n(note: ").append(n).append(")")
        val notes = note.toString()
        if (hits.isEmpty()) return "No matches in the attached documents for this query." + notes
        hits.sortWith(compareBy({ -it.first }, { it.second.doc }, { it.second.page }))
        // P1-77: the top slots are fair too — one document can no longer take
        // all of them; the picks go round-robin across matching documents,
        // best score first, then render in score order.
        val buckets = LinkedHashMap<String, MutableList<Pair<Int, ToolCtx.DocPage>>>()
        for (h in hits) buckets.getOrPut(h.second.doc) { ArrayList() }.add(h)
        val picked = ArrayList<Pair<Int, ToolCtx.DocPage>>()
        var bi = 0
        while (picked.size < SD_TOP) {
            var added = false
            for ((_, list) in buckets) {
                if (bi < list.size) {
                    picked.add(list[bi]); added = true
                    if (picked.size >= SD_TOP) break
                }
            }
            if (!added) break
            bi++
        }
        picked.sortWith(compareBy({ -it.first }, { it.second.doc }, { it.second.page }))
        val sb = StringBuilder()
        for ((sc, p) in picked) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            // P1-78: a document without real pages no longer reports the
            // misleading "page 1" of its one pseudo-page — the label drops
            // the page part there, and the excerpt window now centres on an
            // actual match instead of always showing the page opening.
            sb.append("[").append(p.doc)
            if (p.page > 1 || p.text.length > SD_PAGE_CAP) sb.append(" - page ").append(p.page)
            sb.append(" - score ").append(sc).append("]\n")
            val lt = p.text.lowercase()
            var at = -1
            for (t in qt) {
                val i = lt.indexOf(t)
                if (i >= 0 && (at < 0 || i < at)) at = i
            }
            val from = if (at < 0) 0 else (at - SD_CHUNK / 4).coerceAtLeast(0)
            sb.append(p.text.substring(from, minOf(p.text.length, from + SD_CHUNK)).trim())
        }
        return sb.toString() + notes
    }

    /** The messages appended after the history for the next round: the
     *  assistant's tool_calls message, then one tool result per call. */
    fun tailFor(calls: JSONArray, results: List<String>, content: String = ""): JSONArray {
        val t = JSONArray()
        val am = JSONObject().put("role", "assistant").put("tool_calls", calls)
        if (content.isNotBlank()) am.put("content", content)
        t.put(am)
        for (i in 0 until calls.length()) {
            // P1-15: one tool message per call, in order, malformed calls
            // included — the id falls back to the positional call_N so the
            // result still lands under the right slot.
            val c = calls.optJSONObject(i)
            val fn = c?.optJSONObject("function")
            val id = c?.optString("id")?.takeIf { it.isNotEmpty() } ?: "call_" + (i + 1)
            t.put(JSONObject().put("role", "tool")
                .put("tool_call_id", id)
                .put("name", fn?.optString("name") ?: "")
                .put("content", results.getOrNull(i) ?: "error: missing result"))
        }
        return t
    }

    /** v1.2.6 item 20: appended on the LAST round. The tools are dropped
     *  from that request, so the model must answer from the results it has
     *  instead of looping until the round cap. */
    fun finalNudge(): String {
        return ("\n\n[You have used all your tool rounds. The tool results above are all you " +
            "will get. Answer the user's question now in your own words — do NOT call any " +
            "more tools. If the results are thin, say so briefly and answer with what you have.]")
    }

    /** Fetches a page's readable text. Local/private hosts are refused. */
    /** P1-2: true when the address is loopback, RFC1918, CGNAT, link-local
     *  or an IPv6 loopback/ULA/link-local/mapped-private address. */
    fun isPrivateInet(a: java.net.InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress ||
            a.isSiteLocalAddress) return true
        val b = a.address
        if (b.size == 4) {
            if (b[0] == 10.toByte()) return true
            if (b[0] == 172.toByte() && (b[1].toInt() and 0xF0) == 16) return true
            if (b[0] == 192.toByte() && b[1] == 168.toByte()) return true
            if (b[0] == 100.toByte() && (b[1].toInt() and 0xC0) == 64) return true // CGNAT
            if (b[0] == 169.toByte() && b[1] == 254.toByte()) return true
            if (b[0] == 0.toByte()) return true
            // P2-14 (recheck part 3): special-use ranges that are not
            // public destinations — benchmarking 198.18.0.0/15,
            // 192.0.0.0/24, documentation TEST-NETs.
            val u1 = b[1].toInt() and 0xFF
            if (b[0] == 198.toByte() && (u1 == 18 || u1 == 19)) return true
            if (b[0] == 192.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte()) return true
            if (b[0] == 192.toByte() && b[1] == 0.toByte() && b[2] == 2.toByte()) return true
            if (b[0] == 198.toByte() && b[1] == 51.toByte() && b[2] == 100.toByte()) return true
            if (b[0] == 203.toByte() && b[1] == 0.toByte() && b[2] == 113.toByte()) return true
            // P2-8: multicast 224-239 and reserved 240-255 are not public
            // either — SSRF gates must refuse them like the rest.
            val u0 = b[0].toInt() and 0xFF
            if (u0 >= 224) return true
            return false
        }
        // IPv6
        if (b.size == 16) {
            // P2-8: validate the FULL ::ffff:0:0/96 prefix before trusting
            // the embedded IPv4 — the old check looked only at bytes 10-11,
            // so e.g. ::fffe:102:304 read as a mapped address.
            val zero96 = b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte() &&
                b[3] == 0.toByte() && b[4] == 0.toByte() && b[5] == 0.toByte() &&
                b[6] == 0.toByte() && b[7] == 0.toByte() && b[8] == 0.toByte() &&
                b[9] == 0.toByte()
            if (zero96 && b[10] == 0xff.toByte() && b[11] == 0xff.toByte())
                return isPrivateInet(java.net.Inet4Address.getByAddress(b.copyOfRange(12, 16)))
            // NAT64 64:ff9b::/96 — well-known prefix, embedded IPv4 at the tail.
            if (b[0] == 0.toByte() && b[1] == 0x64.toByte() && b[2] == 0xff.toByte() &&
                b[3] == 0x9b.toByte() && b[4] == 0.toByte() && b[5] == 0.toByte() &&
                b[6] == 0.toByte() && b[7] == 0.toByte() && b[8] == 0.toByte() &&
                b[9] == 0.toByte() && b[10] == 0.toByte() && b[11] == 0.toByte())
                return isPrivateInet(java.net.Inet4Address.getByAddress(b.copyOfRange(12, 16)))
            // P2-14: documentation 2001:db8::/32, Teredo 2001::/32,
            // local-use NAT64 64:ff9b:1::/48, discard 100::/64.
            if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() &&
                b[2] == 0x0d.toByte() && b[3] == 0xb8.toByte()) return true
            if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() &&
                b[2] == 0.toByte() && b[3] == 0.toByte()) return true
            if (b[0] == 0.toByte() && b[1] == 0x64.toByte() && b[2] == 0xff.toByte() &&
                b[3] == 0x9b.toByte() && b[4] == 0.toByte() && b[5] == 1.toByte())
                return true
            if (b[0] == 1.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte() &&
                b[3] == 0.toByte() && b[4] == 0.toByte() && b[5] == 0.toByte() &&
                b[6] == 0.toByte() && b[7] == 0.toByte()) return true
            // 6to4 2002::/16 — the embedded IPv4 sits at bytes 2-5.
            if (b[0] == 0x20.toByte() && b[1] == 0x02.toByte())
                return isPrivateInet(java.net.Inet4Address.getByAddress(b.copyOfRange(2, 6)))
        }
        if (b[0] == 0xfe.toByte() && (b[1].toInt() and 0xC0) == 0x80) return true // fe80::
        if ((b[0].toInt() and 0xFE) == 0xFC) return true // fc00::/7 unique-local
        if (b[0] == 0xff.toByte()) return true // multicast
        return false
    }

    /** P1-14: how many redirects read_link follows (1 original + 5 hops). */
    const val MAX_REDIRECTS = 5

    /** P1-14, testable: parse, resolve and SSRF-gate ONE hop of a read_link
     *  walk. error != null means the hop is refused for that reason;
     *  otherwise host/addrs are what the connection must be pinned to. The
     *  per-hop re-check is what makes a redirect to a private IP refused
     *  exactly like a direct request (resolve-all + pinning, per hop). */
    class Hop(val error: String?, val host: String, val addrs: List<java.net.InetAddress>)
    /** P2-14: DNS resolution with a wall-clock bound (daemon worker;
     *  a timeout abandons the lookup instead of hanging the caller). */
    internal fun resolveBounded(host: String, timeoutMs: Long): List<java.net.InetAddress> {
        val fut = java.util.concurrent.CompletableFuture.supplyAsync(
            { java.net.InetAddress.getAllByName(host).toList() },
            { r -> Thread(r, "lc-dns").apply { isDaemon = true }.start() })
        return fut.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun hopGate(urlStr: String): Hop {
        val u = urlStr.trim()
        if (u.isEmpty()) return Hop("error: no url", "", emptyList())
        // P2-D#22: the scheme check was case-sensitive — "HTTPS://..." was
        // rejected as a non-link. Compare lowercased; the original string is
        // still what gets parsed below.
        if (!(u.lowercase().startsWith("http://") || u.lowercase().startsWith("https://")))
            return Hop("error: only http(s) links can be read", "", emptyList())
        // P2: java.net.URI rejects IDN hosts (https://বাংলা.example.com) —
        // host came back null and the URL was refused as invalid. Fall back
        // to a hand parse and normalize through IDN (punycode).
        val host = try {
            // P2-14: OkHttp's canonical host first (numeric IP forms,
            // IDN punycode) so the gate and the connection agree on
            // the host the pinned DNS will be asked for.
            val h = u.toHttpUrlOrNull()?.host ?: java.net.URI(u).host
            val raw = if (!h.isNullOrEmpty()) h else {
                val rest = u.substringAfter("://")
                val auth = rest.substringBefore('/').substringBefore('?').substringBefore('#')
                    .substringAfterLast("@")
                if (auth.startsWith("[")) auth.substringBefore(']') else auth.substringBefore(':')
            }
            if (raw.isEmpty()) "" else java.net.IDN.toASCII(raw).lowercase()
        } catch (e: Exception) { "" }
        if (host.isEmpty()) return Hop("error: invalid url", "", emptyList())
        // P1-2: name-level fast path (localhost, .local/.internal mDNS names).
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal"))
            return Hop("error: local addresses cannot be read", host, emptyList())
        // P1-2: resolve the host and refuse if ANY resolved address is private.
        // This catches decimal/hex/octal-encoded private IPs too — they all
        // come back as real addresses. The resolved answer is then pinned onto
        // the connection, so a rebinding DNS server cannot swap it in mid-call.
        // P2-14: bounded DNS — getAllByName has no timeout of its
        // own and a hostile resolver could hang the tool worker.
        val addrs = try { resolveBounded(host, 5000L) }
            catch (e: Exception) { return Hop("error: could not resolve the host", host, emptyList()) }
        if (addrs.isEmpty()) return Hop("error: could not resolve the host", host, emptyList())
        if (addrs.any { isPrivateInet(it) })
            return Hop("error: local addresses cannot be read", host, emptyList())
        return Hop(null, host, addrs)
    }

    /** P1-14, testable: the absolute URL a redirect response points at, or
     *  null when the response is not one of the redirect statuses or the
     *  Location cannot be resolved against the current URL. Relative
     *  locations resolve; HttpUrl only ever produces http(s). */
    fun redirectTarget(current: String, code: Int, location: String?): String? {
        if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return null
        if (location.isNullOrBlank()) return null
        val base = current.toHttpUrlOrNull() ?: return null
        val next = base.resolve(location.trim()) ?: return null
        return next.toString()
    }

    /** Muse residual (item 77): a host counts as LAN only when it parses as
     *  a dotted-quad private IP (127/10/192.168/172.16-31) or is
     *  localhost/.local. "192.168.evil.com" is NOT LAN. Pure, so the JVM
     *  tests can pin it. */
    internal fun isLanHost(host: String): Boolean {
        if (host.equals("localhost", true) || host.equals("127.0.0.1", true) ||
            host.endsWith(".local", true)) return true
        val parts = host.split(".")
        if (parts.size != 4) return false
        val oct = ArrayList<Int>(4)
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            for (ch in part) if (ch !in '0'..'9') return false
            val v = part.toInt()
            if (v > 255) return false
            oct.add(v)
        }
        val a = oct[0]; val b = oct[1]
        return a == 10 || a == 127 || (a == 192 && b == 168) ||
            (a == 172 && b in 16..31)
    }

    /** P2-14, testable: DNS pinned to the gate's vetted addresses;
     *  any other host is refused outright. */
    internal fun pinnedDns(host: String,
                           addrs: List<java.net.InetAddress>): okhttp3.Dns =
        object : okhttp3.Dns {
            override fun lookup(h: String): List<java.net.InetAddress> =
                if (h.equals(host, ignoreCase = true)) addrs
                else throw java.net.UnknownHostException(
                    "refusing unvetted host " + h)
        }

    fun readLink(rawUrl: String, onCall: (okhttp3.Call) -> Unit = {}): String {
        // P1-14: redirects are followed by hand — each hop re-runs the full
        // SSRF gate (scheme, name fast path, resolve-all, private refusal)
        // and pins DNS to that hop's own addresses, so a redirect to a
        // private IP is refused exactly like a direct request. Max 5 hops.
        var current = rawUrl.trim()
        for (hop in 0..MAX_REDIRECTS) {
            val g = hopGate(current)
            if (g.error != null) return g.error
            try {
                // P2-14: a host mismatch must REFUSE, never fall back
                // to unguarded system DNS — any canonical form the
                // gate did not vet would resolve again unchecked.
                val pinned = pinnedDns(g.host, g.addrs)
                val client = ChatClient.sharedClient().newBuilder()
                    .followRedirects(false) // P1-14: redirects are followed by hand, one gate per hop
                    .dns(pinned)
                    .build()
                val req = okhttp3.Request.Builder().url(current)
                    .header("User-Agent", "LightChat/" + BuildInfo.VERSION_NAME)
                    .header("Accept", "text/html,application/xhtml+xml,text/plain").get().build()
                val call = client.newCall(req)
                call.timeout().timeout(15000, TimeUnit.MILLISECONDS)
                // P1-79 (Muse residual): the hop's call is tracked so a
                // timed-out fetch_url tool cancels the orphaned request.
                Net.trackFetch(call)
                onCall(call)
                var done: String? = null
                try {
                call.execute().use { resp ->
                    val next = redirectTarget(current, resp.code, resp.header("Location"))
                    if (next != null) { current = next } // follow the hop
                    else if (resp.code != 200) done = "HTTP " + resp.code + " — could not read the page"
                    else {
                        // P1-13: capped streaming read — the 512 K cap now
                        // bounds the read itself instead of truncating after
                        // a full load.
                        val body = Net.cappedString(resp, 512 * 1024, truncateToEnd = true)
                            ?: "error: empty page"
                        var text = body
                        if ((resp.header("Content-Type") ?: "").contains("html")) text = stripHtml(text)
                        text = WS.matcher(text.trim()).replaceAll(" ")
                        done = if (text.isEmpty())
                            "error: the page has no readable text (it may need JavaScript)"
                        else if (text.length > LINK_CHARS)
                            text.substring(0, LINK_CHARS) + " […] text truncated"
                        else text
                    }
                }
                } finally { Net.untrackFetch(call) }
                if (done != null) return done!!
            } catch (e: Exception) {
                return "error: could not fetch the page (" + (e.message ?: e.javaClass.simpleName) + ")"
            }
        }
        return "error: too many redirects"
    }

    fun stripHtml(html: String): String {
        // R1-C (full recheck P1-6, Dec 16): linear tag scan with the old
        // regex's exact semantics ("<" + 1-or-more non-">" + ">" becomes one
        // space; "<>" and an unterminated "<..." stay literal). The regex
        // was quadratic on a hostile page of repeated "<a" with no ">":
        // every match attempt rescanned to end of input, and a tool timeout
        // interrupt does not stop regex matching. Here each indexOf either
        // consumes through its ">" or fails once and the rest is copied
        // verbatim, so the whole pass is O(n).
        val out = StringBuilder(html.length)
        var i = 0
        while (i < html.length) {
            val c = html[i]
            if (c != '<') { out.append(c); i++; continue }
            val gt = html.indexOf('>', i + 1)
            if (gt < 0) { out.append(html, i, html.length); break }
            if (gt == i + 1) { out.append(c); i++; continue }
            out.append(' ')
            i = gt + 1
        }
        var t = out.toString()
        t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
        return t
    }

    /** Recursive-descent arithmetic: + - * / % ^ (and × ÷), parentheses,
     *  unary minus, decimals. Returns null on any parse or zero-division. */
    object Calc {
        fun eval(src: String): String? {
            val s = src.replace("_", "").replace(",", "").filterNot { it.isWhitespace() }
            // P0-5: model-controlled input — a prompt injection emitting
            // thousands of "(" or unary signs drove the recursive parser to
            // StackOverflowError (an Error, not caught by the tool guard).
            // Cap the input and the nesting it can drive; the caller turns
            // null into a tool error string.
            if (s.length > 500) return null
            var depth = 0; var maxDepth = 0
            var run = 0; var maxRun = 0
            for (ch in s) when {
                ch == '(' -> { depth++; if (depth > maxDepth) maxDepth = depth }
                ch == ')' -> if (depth > 0) depth--
                ch == '-' || ch == '+' -> { run++; if (run > maxRun) maxRun = run }
                else -> run = 0
            }
            if (maxDepth > 64 || maxRun > 64) return null
            val p = Parser(s)
            val v = p.parse() ?: return null
            if (!p.atEnd()) return null
            if (v.isNaN() || v.isInfinite()) return null
            return if (v == Math.floor(v) && Math.abs(v) < 1e15) v.toLong().toString()
            else {
                // P1-54: trimming the WHOLE formatted string ate the
                // exponent's zero — 1e20 printed as "1.000000000e+2",
                // wrong by 1e18 and fed to the model. Strip the mantissa
                // only.
                val f = String.format(Locale.US, "%.10g", v)
                val e = f.indexOf('e')
                val mant = if (e < 0) f else f.substring(0, e)
                val exp = if (e < 0) "" else f.substring(e)
                // only a mantissa WITH a decimal point may lose its zeros —
                // "500" and "250000000" must survive untouched.
                (if (mant.contains('.')) mant.trimEnd('0').trimEnd('.') else mant) + exp
            }
        }

        private class Parser(val s: String) {
            var i = 0
            fun atEnd(): Boolean = i >= s.length
            fun parse(): Double? = expr()
            fun expr(): Double? {
                var v = term() ?: return null
                while (i < s.length && (s[i] == '+' || s[i] == '-')) {
                    val op = s[i]; i++
                    val r = term() ?: return null
                    v = if (op == '+') v + r else v - r
                }
                return v
            }
            fun term(): Double? {
                var v = unary() ?: return null
                while (i < s.length && (s[i] == '*' || s[i] == '/' || s[i] == '%' || s[i] == '×' || s[i] == '÷')) {
                    val op = s[i]; i++
                    val r = unary() ?: return null
                    v = when (op) {
                        '*', '×' -> v * r
                        '/', '÷' -> if (r == 0.0) return null else v / r
                        else -> if (r == 0.0) return null else v % r
                    }
                }
                return v
            }
            fun unary(): Double? {
                if (i < s.length && s[i] == '-') { i++; val v = unary() ?: return null; return -v }
                if (i < s.length && s[i] == '+') { i++; return unary() }
                return power()
            }
            fun power(): Double? {
                val base = atom() ?: return null
                if (i < s.length && s[i] == '^') { i++; val e = unary() ?: return null; return Math.pow(base, e) }
                return base
            }
            fun atom(): Double? {
                if (i < s.length && s[i] == '(') {
                    i++
                    val v = expr() ?: return null
                    if (i >= s.length || s[i] != ')') return null
                    i++
                    return v
                }
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                if (i == st) return null
                return s.substring(st, i).toDoubleOrNull()
            }
        }
    }
}
