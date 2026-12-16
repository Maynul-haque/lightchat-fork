package bd.desertfox.lightchat

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/** A single web-search hit: title, snippet and source URL. */
class WebResult(val title: String, val snippet: String, val url: String)

/**
 * Batch C — manual web search (DuckDuckGo, free, no API key, no new
 * dependency). Runs on the caller's worker thread; never on the UI thread.
 *
 * DuckDuckGo's lightweight HTML endpoints are scraped with plain string /
 * regex extraction — no HTML parser library. Both known markups are handled:
 * html.duckduckgo.com/html/ (`result__a` / `result__snippet`) and
 * lite.duckduckgo.com/lite/ (`result-link` / `result-snippet`).
 *
 * Honest limitation: DuckDuckGo serves a bot-challenge ("anomaly") page to
 * some datacenter IPs, so from some networks the search returns nothing.
 * That is never fatal — the caller keeps the chat going without results
 * and says so (see MainActivity.startStream). On a normal phone connection
 * the endpoints return real results.
 */
object WebSearch {

    /** Deep Research (owner request): armed deep research runs when the
     *  Settings deep-search flag is on OR the per-message arm from the + menu
     *  is set. Pure truth table; JVM-tested in TestMain58. */
    fun deepEnabled(settingOn: Boolean, armed: Boolean): Boolean = settingOn || armed

    /** R2-B P1-10: the one-shot arm is spent only by a send that can
     *  actually run the search — an attachment-only / blank-text send
     *  keeps the arm for the next message with text instead of burning
     *  it on a search that never runs. Pure; JVM-tested in TestMain115. */
    fun deepArmSpends(armed: Boolean, query: String): Boolean =
        armed && query.isNotBlank()

    /** Deep Research (owner request): the system-prompt instruction for an
     *  armed deep-research reply. The pre-send pass already gathered the
     *  first results; this tells the model to keep searching further angles
     *  (built-in web_search + any connected MCP search tools), open the key
     *  pages, and answer as a structured report with numbered citations and
     *  a Sources list — and to keep going, never fail, when a search tool
     *  errors. Pure text; JVM-tested in TestMain58. */
    fun deepNudge(): String =
        "Deep research mode: the results above are a first pass. Search further " +
        "angles of the question with the web_search tool and any connected search " +
        "tools, and open the most important pages with fetch_url. Then answer as a " +
        "structured report: a short lead, the key findings under clear sections, " +
        "every claim cited inline as [1], [2] matching the source numbers, and a " +
        "Sources list at the end naming each source you used. If a search tool " +
        "errors or returns nothing, keep going with what you have instead of failing."

    /** v1.3.0 wishlist item 1: which search provider runs first and what it
     *  needs. provider: "auto" (every credentialed provider in order, then
     *  DuckDuckGo), or a fixed "ddg"/"brave"/"tavily"/"serper"/"exa" choice — a
     *  fixed choice still keeps DuckDuckGo as the last-resort fallback, per
     *  the wishlist text. dateFilter: "", "day", "week", "month" or "year".
     *  Pure data: JVM tests build one directly without touching Store. */
    class SearchCfg(val provider: String = "auto", val braveKey: String = "",
                    val tavilyKey: String = "", val serperKey: String = "",
                    val exaKey: String = "", val dateFilter: String = "",
                    /* Wishlist item 36: a ticked-off API is skipped without
                     * deleting its key. */
                    val braveOn: Boolean = true,
                    val tavilyOn: Boolean = true,
                    val serperOn: Boolean = true,
                    val exaOn: Boolean = true,
                    /* Opt-in parallel race: faster, but every enabled API
                     * gets called each search, so it burns N quotas at once.
                     * Credit saver (sequential) is the default. */
                    val race: Boolean = false)

    /** P1-1: the doc promise and the code now agree — 8 results max. */
    private const val MAX_RESULTS = 8
    /** test-visible alias of MAX_RESULTS */
    internal val MAX_RESULTS_PUBLIC = 8
    private const val MAX_CHARS = 10000
    private const val TIMEOUT_MS = 6000L

    /** Item 4: an overall budget for ONE search — every API provider plus
     *  DuckDuckGo combined. A search with all providers dead finishes
     *  inside the budget and reports the failure kind, instead of running
     *  4 x 6 s + DDG with no deadline. */
    const val BUDGET_MS = 13_000L

    /** P1-11: the per-call timeout is no longer shared mutable state. It
     *  travels as a fetch() parameter through runProvider and every
     *  provider, so a sequential chain's clamped value can never poison a
     *  later race-mode search and concurrent searches never overwrite each
     *  other's timeout. The budget clamp (clampTimeout) and its values are
     *  unchanged. */

    // P1-37: hostile HTML could make the DOTALL (.*?) scans run to EOF per
    // match attempt (quadratic on 512 KB of unclosed anchors). The text
    // captures are tempered and length-bounded, so each attempt costs a
    // bounded window instead of the whole document.
    // A37 r4 (Muse round-3 residue, Dec 16): the windows are widened
    // (attrs/tags 200->2000, href 500->2000, title 400->800, snippet
    // 600->1200) so a legitimate page with long attributes, long tags
    // or long titles keeps its results — each attempt is still bounded
    // by its window, and the parse()'s single wall-clock budget bounds
    // the whole harvest, so the scans stay linear and deadline-safe.
    private val A_TAG = Pattern.compile(
        "<a[^>]{0,2000}class=\"result__a\"[^>]{0,2000}href=\"([^\"]{0,2000})\"[^>]{0,2000}>((?:(?!</a>).){0,800}?)</a>", Pattern.DOTALL)
    private val A_TAG_LITE = Pattern.compile(
        "<a[^>]{0,2000}class=\"result-link\"[^>]{0,2000}href=\"([^\"]{0,2000})\"[^>]{0,2000}>((?:(?!</a>).){0,800}?)</a>", Pattern.DOTALL)
    private val SNIP = Pattern.compile(
        "<a[^>]{0,2000}class=\"result__snippet\"[^>]{0,2000}>((?:(?!</a>).){0,1200}?)</a>", Pattern.DOTALL)
    private val SNIP_LITE = Pattern.compile(
        "<td[^>]{0,2000}class=\"result-snippet\"[^>]{0,2000}>((?:(?!</td>).){0,1200}?)</td>", Pattern.DOTALL)
    /** Item 6: tolerant fallback for when DuckDuckGo's classes are gone or
     *  the attribute order changed — any plain http(s) link with text. */
    private val A_GENERIC = Pattern.compile(
        "<a[^>]{0,2000}href=\"((?:https?:)?//[^\"]{0,2000})\"[^>]{0,2000}>((?:(?!</a>).){0,800}?)</a>", Pattern.DOTALL)
    private val TAG = Pattern.compile("<[^>]{0,2000}>")

    /** A37 (Muse residual, Dec 15): wall-clock budget for one parse() pass —
     *  a hostile page cannot make the harvest grind forever. */
    private const val PARSE_MS = 1500L
    private val WS = Pattern.compile("\\s+")

    /** Why a search produced nothing: "blocked" (bot challenge), "network"
     *  (no connectivity / DNS / timeout) or "none" (a clean empty result page).
     *  P1-1: the caller must be able to tell the user which one happened
     *  instead of quietly answering without results. */
    data class Outcome(val results: List<WebResult>, val fail: String?)

    /** P2-C: a non-200 search response, carrying its HTTP code so the
     *  provider can name the real failure (bad key, rate limit) instead of
     *  collapsing every non-200 into "network". */
    class HttpErr(val code: Int) : Exception("HTTP " + code)

    /** P2-C: the failure kind for an HTTP code from a keyed provider. */
    fun kindFor(code: Int): String = when (code) {
        401, 403 -> "badkey"
        429 -> "limit"
        else -> "network"
    }

    /** batch-4 (item 33): the chain keeps the STRONGEST failure kind — an
     *  early badkey/limit/blocked no longer gets overwritten by a later
     *  provider's plain "none" or "network". */
    /** B79 (Muse residual, Dec 15): a fresh positive race token — searchOut
     *  mints one for the API legs and another for the DDG leg, so a caller
     *  cancel reaches both. Pure so the JVM suite can pin it. */
    internal fun freshToken(): Long {
        var t = System.nanoTime()
        if (t < 0L) t = if (t == Long.MIN_VALUE) 1L else -t
        return t
    }

    internal fun strongerKind(cur: String, next: String): String {
        // C33 (Muse residual, Dec 15): a network fault must outrank a plain
        // "none" — a leg that could not be REACHED says nothing about
        // whether it had results, so "none" may never mask it. "nokey" and
        // unknown kinds rank lowest: a provider skipped for lack of a
        // credential is not evidence about results either.
        fun rank(k: String) = when (k) {
            "badkey", "limit", "blocked" -> 3
            "network" -> 2
            "none" -> 1
            else -> 0
        }
        return if (rank(next) > rank(cur)) next else cur
    }

    /** C33 r4 (owner residue, Dec 16): fold ONE DDG endpoint outcome into the
     *  running kind. A fetch that returned no body is an unobserved network
     *  failure, not a silent skip; an HttpErr maps through kindFor (403 =
     *  the challenge gate, "blocked"). Pure so the JVM suite pins the exact
     *  rule the live leg runs. */
    internal fun ddgKind(kind: String, fetchedNull: Boolean, err: Exception?): String =
        when {
            fetchedNull -> strongerKind(kind, "network")
            err is HttpErr -> strongerKind(kind, if (err.code == 403) "blocked" else kindFor(err.code))
            err != null -> strongerKind(kind, "network")
            else -> kind
        }

    /** C33 r4 (owner residue, Dec 16): fold ONE race outcome (or its absence
     *  at the deadline) into the running kind — a provider still pending
     *  when the race window closed is an unobserved timeout (network), not
     *  silence. Pure so the JVM suite pins the exact rule the race runs. */
    internal fun raceKind(kind: String, outcome: Pair<List<WebResult>, String>?): String =
        when {
            outcome == null -> strongerKind(kind, "network")
            outcome.second != "nokey" -> strongerKind(kind, outcome.second)
            else -> kind
        }

    /** P1-1: identical queries within 10 minutes are served from memory. */
    private val cache = HashMap<String, Pair<Long, List<WebResult>>>()
    private const val CACHE_MS = 10 * 60 * 1000L

    internal fun cacheGet(q: String): List<WebResult>? = synchronized(cache) {
        val hit = cache[q] ?: return null
        if (System.currentTimeMillis() - hit.first > CACHE_MS) { cache.remove(q); return null }
        // P2-C: a copy — the old code handed out the cached list itself, so
        // one caller sorting or trimming it mutated every later reader's view.
        return java.util.ArrayList(hit.second)
    }
    internal fun cachePut(q: String, r: List<WebResult>) = synchronized(cache) {
        if (cache.size > 32) cache.clear()
        cache[q] = System.currentTimeMillis() to java.util.ArrayList(r)
    }

    /** P2-C, testable: the cache key — provider chain, date filter, the
     *  API keys (a key change must not serve the old key's results) and
     *  the query. */
    internal fun cacheKeyFor(chain: List<String>, cfg: SearchCfg, q: String): String {
        val keySig = (cfg.braveKey + "|" + cfg.tavilyKey + "|" + cfg.serperKey +
            "|" + cfg.exaKey).hashCode()
        return chain.joinToString(",") + "|" + cfg.dateFilter + "|" + keySig + "|" + q
    }

    /** The provider order for [cfg]: "auto" = Brave, Tavily, Serper, Exa
     *  for whichever has its credential, then DuckDuckGo; a fixed choice runs
     *  that provider first and keeps DuckDuckGo as the fallback (wishlist
     *  item 1: "DuckDuckGo stays only as fallback"). Public for tests. */
    fun chainFor(cfg: SearchCfg): List<String> {
        val out = ArrayList<String>()
        val braveOk = cfg.braveOn && cfg.braveKey.isNotBlank()
        val tavilyOk = cfg.tavilyOn && cfg.tavilyKey.isNotBlank()
        val serperOk = cfg.serperOn && cfg.serperKey.isNotBlank()
        val exaOk = cfg.exaOn && cfg.exaKey.isNotBlank()
        when (cfg.provider) {
            "auto" -> {
                if (braveOk) out.add("brave")
                if (tavilyOk) out.add("tavily")
                if (serperOk) out.add("serper")
                if (exaOk) out.add("exa")
                out.add("ddg")
            }
            "ddg" -> out.add("ddg")
            "brave" -> { if (braveOk) out.add("brave"); out.add("ddg") }
            "serper" -> { if (serperOk) out.add("serper"); out.add("ddg") }
            "exa" -> { if (exaOk) out.add("exa"); out.add("ddg") }
            "tavily" -> { if (tavilyOk) out.add("tavily"); out.add("ddg") }
            else -> out.add("ddg")
        }
        return out
    }

    /** Search the web for [query] through the configured provider chain.
     *  Never throws for ordinary failure; [Outcome.fail] says why nothing
     *  came back. The cache key carries provider + date filter so a Brave
     *  "week" search never serves a cached DuckDuckGo "any" answer. */
    /** P1-79 (Muse residual): cancels every in-flight search HTTP call — a
     *  timed-out web_search tool call fires this instead of leaving the
     *  request running behind an already-answered round. The registry is
     *  shared with fetch_url (Net), per call, no slot overwrite. */
    fun cancelInFlight() = Net.cancelFetches()

    fun searchOut(query: String, cfg: SearchCfg = SearchCfg(), onToken: (Long) -> Unit = {}): Outcome {
        val q = normalizeQuery(query)
        if (q.isEmpty()) return Outcome(emptyList(), "none")
        // P2-10: the resolved provider chain is part of the key — toggling a
        // provider or changing its key used to serve 10 minutes of the old
        // chain's cached results.
        val chain = chainFor(cfg)
        val cacheKey = cacheKeyFor(chain, cfg, q)
        cacheGet(cacheKey)?.let {
            TraceLog.log("search", "cache hit results=" + it.size)
            return Outcome(it, null)
        }
        TraceLog.log("search", "start query len=" + q.length + " provider=" + cfg.provider +
            (if (cfg.dateFilter.isNotBlank()) " fresh=" + cfg.dateFilter else ""))
        val t0 = System.currentTimeMillis()
        // Wishlist item 37 + the speed fix: with more than one credentialed
        // API provider, (a) rotate the starting provider so quota and rate
        // limits spread across them, and (b) run them in PARALLEL and take
        // the first useful answer, so one dead key no longer costs its full
        // 10-second timeout before the next provider even starts.
        // P1-79 r2 (Muse residual): this search's own cancel token — the
        // caller's tool timeout cancels exactly THIS search's in-flight
        // calls (race and sequential alike), never another run's traffic.
        val token = freshToken()
        onToken(token)
        val api = chain.filter { it != "ddg" }
        val rotated = if (cfg.provider == "auto" && api.size > 1) {
            val off = Math.floorMod(rot.getAndIncrement(), api.size)
            if (off > 0) TraceLog.log("search", "rotation offset=" + off)
            api.drop(off) + api.take(off)
        } else api
        var kind = "none"  // C33: starts weakest — only an OBSERVED failure strengthens it
        // Credit saver is the DEFAULT: providers run one at a time and the
        // first success stops the chain, so a search spends exactly ONE
        // provider's quota. Rotation still moves the starting point each
        // search so the load spreads. The parallel race is opt-in (Settings);
        // it is faster but every enabled API is called on every search.
        if (cfg.race && api.size > 1) {
            val t0 = System.currentTimeMillis()
            val r = raceApi(rotated, q, cfg, token)
            if (r.first.isNotEmpty()) {
                TraceLog.log("search", "done results=" + r.first.size + " in " +
                    (System.currentTimeMillis() - t0) + " ms via " + r.second)
                cachePut(cacheKey, r.first)
                return Outcome(r.first, null)
            }
            // A provider skipped for lack of its credential must not mask a
            // real failure further down the chain.
            if (r.third != "nokey") kind = strongerKind(kind, r.third)  // batch-4 (item 33)
        } else {
            for (name in rotated) {
                if (isCancelled(token)) break  // P2-19: Stop reached us
                // Item 4: the whole search lives inside a 12-15 s budget;
                // once it is spent no new provider is started. Each attempt
                // logs what is being tried and gets only the remaining time.
                val rem = BUDGET_MS - (System.currentTimeMillis() - t0)
                if (rem <= 0) { TraceLog.log("search", "budget over before " + name); break }
                TraceLog.log("search", "trying " + name + " (budget " + rem + " ms left)")
                val attempt = try { runProvider(name, q, cfg, token, clampTimeout(rem)) }
                    catch (e: Exception) {
                        TraceLog.log("search", "fail " + name + ": " + e.javaClass.simpleName)
                        emptyList<WebResult>() to "network"
                    }
                if (attempt.first.isNotEmpty()) {
                    TraceLog.log("search", "done results=" + attempt.first.size + " via " + name)
                    cachePut(cacheKey, attempt.first)
                    return Outcome(attempt.first, null)
                }
                if (attempt.second != "nokey") kind = strongerKind(kind, attempt.second)  // batch-4 (item 33)
            }
        }
        if (chain.contains("ddg")) {
            // Item 4: DuckDuckGo runs inside the same budget.
            val rem = BUDGET_MS - (System.currentTimeMillis() - t0)
            if (rem <= 0) {
                TraceLog.log("search", "budget over before ddg")
            } else {
                TraceLog.log("search", "trying ddg (budget " + rem + " ms left)")
                // B79 (Muse residual, Dec 15): the DDG leg used to run with
                // token=-1 — untracked, so a caller timeout left it orphaned
                // and it could still write the cache after the caller had
                // given up. The leg carries its own fresh token, handed to
                // the caller like the API token, so a cancel reaches it. It
                // cannot reuse the API token: a lost race has already
                // race-closed it.
                val dToken = freshToken()
                onToken(dToken)
                val attempt = try { ddg(q, cfg.dateFilter, dToken, clampTimeout(rem)) }
                    catch (e: Exception) {
                        TraceLog.log("search", "fail ddg: " + e.javaClass.simpleName)
                        emptyList<WebResult>() to "network"
                    }
                if (attempt.first.isNotEmpty()) {
                    TraceLog.log("search", "done results=" + attempt.first.size + " via ddg")
                    cachePut(cacheKey, attempt.first)
                    return Outcome(attempt.first, null)
                }
                // P2-C#33: the ddg branch overwrote the chain kind — a
                // later "blocked" masked an earlier "badkey"/"limit".
                if (attempt.second != "nokey") kind = strongerKind(kind, attempt.second)
            }
        }
        TraceLog.log("search", "fail - " + kind)
        return Outcome(emptyList(), kind)
    }

    /** Item 13: deep research — explicit opt-in. Runs EVERY provider in the
     *  chain (still inside the item-4 budget), merges and dedups the
     *  results and returns up to twice the normal cap. Costs one quota per
     *  enabled API, which the Settings toggle warns about. */
    fun deepSearch(query: String, cfg: SearchCfg, onToken: (Long) -> Unit = {}): Outcome {
        val q = normalizeQuery(query)
        if (q.isEmpty()) return Outcome(emptyList(), "none")
        // P2-10: chain fingerprint in the deep-search key too.
        val chain = chainFor(cfg)
        // batch-4 (item 37): the deep key carries the same key-signature the
        // normal key does — a key change must not serve the old key's results.
        val cacheKey = cacheKeyFor(chain, cfg, q) + "|deep"
        cacheGet(cacheKey)?.let { return Outcome(it, null) }
        val t0 = System.currentTimeMillis()
        // B79 (Muse residual): the deep legs used to run token=-1 —
        // untracked, so a caller timeout left every provider call orphaned
        // and a late finish could still write the cache. Deep mints its own
        // fresh token like searchOut does and hands it to the caller the
        // same way; registerCall's closed-token check cancels a call that
        // starts after the caller already gave up.
        val token = freshToken()
        onToken(token)
        val merged = ArrayList<WebResult>()
        var kind = "none"  // C33: starts weakest — only an OBSERVED failure strengthens it
        for (name in chain) {
            if (isCancelled(token)) break  // P2-19
            val rem = BUDGET_MS - (System.currentTimeMillis() - t0)
            if (rem <= 0) { TraceLog.log("search", "budget over before " + name); break }
            TraceLog.log("search", "deep trying " + name + " (budget " + rem + " ms left)")
            val r = try { runProvider(name, q, cfg, token, clampTimeout(rem)) }
                catch (e: Exception) {
                    TraceLog.log("search", "fail " + name + ": " + e.javaClass.simpleName)
                    emptyList<WebResult>() to "network"
                }
            if (r.first.isNotEmpty()) merged.addAll(r.first)
            else if (r.second != "nokey") kind = strongerKind(kind, r.second)  // batch-4 (item 33)
        }
        val out = capAt(merged, 2 * MAX_RESULTS, 2 * MAX_CHARS)
        TraceLog.log("search", "deep done results=" + out.size)
        return if (out.isEmpty()) Outcome(emptyList(), kind)
        else { cachePut(cacheKey, out); Outcome(out, null) }
    }

    /** Wishlist item 37: rotation counter. Each auto search starts at the
     *  next enabled provider in the chain, so quota and rate limits spread. */
    private val rot = java.util.concurrent.atomic.AtomicInteger(0)

    /** A long chat message makes a poor search query: collapse whitespace
     *  and cap it at ~200 characters on a word boundary. Public for tests. */
    fun normalizeQuery(q: String): String {
        val t = q.replace(Regex("\\s+"), " ").trim()
        if (t.length <= 200) return t
        val cut = t.lastIndexOf(' ', 200)
        return if (cut > 80) t.substring(0, cut) else t.substring(0, 200)
    }

    /** Item 5: the HTTP calls in flight for one race-mode search token, so
     *  the winner can cancel the losers' calls instead of letting them
     *  finish and burn quota. */
    private val flightLock = Object()
    private val flight = HashMap<Long, MutableList<okhttp3.Call>>()
    /** P1-12: tokens whose race is already decided. A call registering after
     *  the winner is chosen is cancelled on the spot and never enters the
     *  map — before this it ran to its full timeout burning quota, and each
     *  occurrence leaked a permanent flight-map entry. The timestamp lets
     *  stale closed tokens be pruned. */
    private val raceClosed = HashMap<Long, Long>()
    private fun registerCall(token: Long, call: okhttp3.Call) {
        if (token < 0L) return
        synchronized(flightLock) {
            if (raceClosed.containsKey(token)) { call.cancel(); return }
            if (raceClosed.size > 32) {
                val cutoff = System.nanoTime() - 60_000_000_000L
                raceClosed.entries.removeAll { it.value < cutoff }
            }
            flight.getOrPut(token) { ArrayList() }.add(call)
        }
    }
    private fun unregisterCall(token: Long, call: okhttp3.Call) {
        if (token < 0L) return
        synchronized(flightLock) {
            val l = flight[token] ?: return
            l.remove(call)
            // P1-12: an emptied list must not leave its key behind.
            if (l.isEmpty()) flight.remove(token)
        }
    }
    /** Cancel every in-flight HTTP call registered under [token]. Public for tests. */
    /** P2-19 (recheck part 3): was this search's token cancelled
     *  (Stop / tool timeout)? Checked between providers so a
     *  cancelled pre-send search starts no new provider leg. */
    internal fun isCancelled(token: Long): Boolean =
        synchronized(flightLock) { raceClosed.containsKey(token) }

    fun cancelRace(token: Long) {
        val calls: List<okhttp3.Call>
        synchronized(flightLock) {
            raceClosed[token] = System.nanoTime()
            calls = flight.remove(token) ?: emptyList()
        }
        for (c in calls) try { c.cancel() } catch (_: Exception) {}
    }
    /** Item 5, test hook: register a call under [token] as fetch would. */
    fun registerForTest(token: Long, call: okhttp3.Call) = registerCall(token, call)
    /** Item 5, test hook: how many calls are still registered under [token]. */
    fun registeredCount(token: Long): Int = synchronized(flightLock) { flight[token]?.size ?: 0 }

    /** Item 6: the markers a DuckDuckGo bot-challenge page carries, matched
     *  against the lowercased page. */
    private val CHALLENGE_MARKS = arrayOf("anomaly", "challenge", "captcha",
        "unusual traffic", "prove you are human", "verify you are human",
        "are you a robot", "bots use duckduckgo")

    /** Item 6, testable: does this page look like a bot challenge rather
     *  than a clean empty result page? */
    fun isChallenge(html: String): Boolean {
        val lower = html.lowercase()
        if (!CHALLENGE_MARKS.any { lower.contains(it) }) return false
        // P2-C: a results page that merely MENTIONS captchas ("captcha
        // bypass tutorial") must not be called blocked — a real challenge
        // page carries no result links at all. DDG result anchors carry
        // nofollow or the result class; either one present means results.
        // batch-4 (item 37): generic result links count as results too — a
        // real results page from a provider without DDG's markers still
        // carries several absolute links; a challenge page carries none.
        if (lower.contains("rel=\"nofollow\"") || lower.contains("class=\"result")) return false
        // P2-C#37: >=3 links was too strict — a page with 1-2 real result
        // links plus the word "captcha" in the text was called blocked. A
        // challenge page carries no external result links at all.
        return lower.split("href=\"http").size - 1 < 1
    }

    /** Item 4, testable: a late attempt in the chain gets only what the
     *  overall budget has left, never more than the per-provider cap. */
    fun clampTimeout(remMs: Long): Long = if (remMs <= 0L) TIMEOUT_MS else minOf(TIMEOUT_MS, remMs)

    /** Opt-in fast mode: run the API providers in parallel and take the
     *  first that returns results. Chain order breaks ties between finished
     *  providers. Item 5: the providers run on a bounded executor, and once
     *  a winner returns the losers' in-flight HTTP calls are cancelled, so
     *  a losing provider no longer runs to completion and burns quota.
     *  Costs one quota per enabled API. Returns
     *  (results, winnerName, fail-kind). */
    private fun raceApi(names: List<String>, q: String, cfg: SearchCfg, token: Long): Triple<List<WebResult>, String, String> {
        // the token comes from searchOut now (it also covers the sequential
        // path), already normalised positive — registerCall treats any
        // negative token as "no race", which silently disabled loser
        // cancellation.
        val outcomes = HashMap<String, Pair<List<WebResult>, String>>()
        val lock = Object()
        var pending = names.size
        val pool = java.util.concurrent.Executors.newFixedThreadPool(
            names.size.coerceAtMost(4)) { r -> Thread(r).apply { isDaemon = true; name = "lightchat-race" } }
        val futures = ArrayList<java.util.concurrent.Future<*>>()
        for (name in names) {
            futures.add(pool.submit(Runnable {
                val r = try { runProvider(name, q, cfg, token, TIMEOUT_MS) }
                    catch (e: Exception) {
                        TraceLog.log("search", "fail " + name + ": " + e.javaClass.simpleName)
                        emptyList<WebResult>() to "network"
                    }
                synchronized(lock) {
                    outcomes[name] = r; pending--; (lock as java.lang.Object).notifyAll()
                }
            }))
        }
        val deadline = System.currentTimeMillis() + TIMEOUT_MS + 1000
        synchronized(lock) {
            while (System.currentTimeMillis() < deadline && pending > 0) {
                if (names.any { outcomes[it]?.first?.isNotEmpty() == true }) break
                try { (lock as java.lang.Object).wait(200) } catch (e: InterruptedException) { break }
            }
        }
        // Item 5: a winner (or the deadline) ends the race — the losers'
        // in-flight calls are cancelled and the pool torn down.
        for (f in futures) f.cancel(true)
        pool.shutdownNow()
        cancelRace(token)
        var kind = "none"  // C33: starts weakest — only an OBSERVED failure strengthens it
        for (name in names) {
            val r = synchronized(lock) { outcomes[name] }
            if (r != null && r.first.isNotEmpty()) return Triple(r.first, name, "")
            // P2-C#33: same overwrite bug in the race-failure path.
            // C33 r4 (owner residue): a provider still pending at the
            // deadline used to `continue` with no outcome — an all-pending
            // race reported kind "none" ("no matches") instead of the
            // network timeout it actually was.
            kind = raceKind(kind, r)
        }
        return Triple(emptyList(), "", kind)
    }

    /** Run one provider; (results, fail-kind). [token] ties the provider's
     *  HTTP calls to one search so a race winner can cancel the losers. */
    private fun runProvider(name: String, q: String, cfg: SearchCfg, token: Long = -1L,
                            timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> =
        when (name) {
            "brave" -> brave(q, cfg, token, timeoutMs)
            "tavily" -> tavily(q, cfg, token, timeoutMs)
            "serper" -> serper(q, cfg, token, timeoutMs)
            "exa" -> exa(q, cfg, token, timeoutMs)
            else -> ddg(q, cfg.dateFilter, token, timeoutMs)
        }

    /** Compat wrapper for existing callers and tests. */
    fun search(query: String): List<WebResult> = searchOut(query).results

    /** The app's saved search config as a SearchCfg, so callers keep this
     *  object free of Store dependencies (JVM tests stay runnable). */
    fun cfgFrom(s: Settings): SearchCfg = SearchCfg(
        s.searchProvider, s.searchBraveKey, s.searchTavilyKey,
        s.searchSerperKey, s.searchExaKey, s.searchDateFilter,
        s.searchBraveOn, s.searchTavilyOn, s.searchSerperOn, s.searchExaOn,
        s.searchParallelRace)


    /** R1-B P1-4: may a search redirect hop be followed? Secret-bearing
     *  requests (a key in a header or in the POST body - Tavily's body
     *  key rides a 307/308 verbatim, past the header filter) stay on the
     *  exact host+port they started on. Keyless fetches (DDG) may move
     *  between public https hosts, but never downgrade to http and never
     *  to a private/localhost literal (SSRF into the LAN/metadata). */
    internal fun searchHopAllowed(prev: okhttp3.HttpUrl, next: okhttp3.HttpUrl,
                                  secretBearing: Boolean): Boolean {
        if (next.scheme != "https" && next.scheme != "http") return false
        if (prev.isHttps && !next.isHttps) return false
        val host = next.host.lowercase()
        if (host == "localhost" || host.endsWith(".local") ||
            host.endsWith(".internal")) return false
        // IP-literal hosts only: getByName on a name would do DNS here.
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) {
            val addr = try { java.net.InetAddress.getByName(host) }
                catch (e: Exception) { return false }
            if (ToolKit.isPrivateInet(addr)) return false
        }
        if (secretBearing &&
            (next.host != prev.host || next.port != prev.port)) return false
        return true
    }

    private fun fetch(url: String, headers: Map<String, String> = emptyMap(),
                      postJson: String? = null, token: Long = -1L,
                      timeoutMs: Long = TIMEOUT_MS): String? {
        val rb = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", "LightChat/" + BuildInfo.VERSION_NAME)
        if (postJson != null) {
            rb.header("Accept", "application/json")
                .post(postJson.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
        } else {
            rb.header("Accept", "text/html").get()
        }
        for ((k, v) in headers) rb.header(k, v)
        val req = rb.build()
        // P1-32: the search client never auto-follows redirects — Brave/
        // Tavily/Serper/Exa tokens ride custom headers, and a redirect to
        // another host must not carry them.
        val call = ChatClient.apiClient().newCall(req)
        // P1-79 (Muse residual): the call is also tracked for tool-timeout
        // cancellation — a timed-out web_search cancels the orphaned request
        // instead of leaving it running behind an answered round.
        Net.trackFetch(call)
        // Item 4 + P1-11: the timeout follows the search budget and travels
        // with THIS call — no shared global for concurrent searches to fight over.
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        // Item 5: register the call so a race-mode winner can cancel the
        // losers' in-flight HTTP calls.
        registerCall(token, call)
        // B79 (Muse residual): execFollow's redirect hops were invisible to
        // the registries — a hop in flight at a timeout was never cancelled
        // and its result could still land in the cache after the caller had
        // given up. Each hop swaps the token registration and the Net
        // tracking to the call actually running, so a cancel reaches the
        // live request; registerCall's closed-token check also cancels a
        // hop that starts after the search already closed its token.
        var live = call
        val onHop: (okhttp3.Call) -> Unit = { hop ->
            unregisterCall(token, live); Net.untrackFetch(live)
            registerCall(token, hop); Net.trackFetch(hop)
            live = hop
        }
        try {
            // R1-B P1-4: a POST body or a non-Accept header means a search
            // key is on this request; its redirects stay same-host (above).
            val secretBearing = postJson != null || headers.keys.any {
                it.lowercase() !in setOf("accept", "user-agent") }
            val r = ChatClient.execFollow(ChatClient.apiClient(), call, timeoutMs,
                onHop = onHop,
                hopAllowed = { p, n -> searchHopAllowed(p, n, secretBearing) })
            r.use { resp ->
                if (resp.code != 200) {
                    TraceLog.log("search", "HTTP " + resp.code + " from " + url.substring(8, 28))
                    // P2-C: a wrong API key (401/403) or a rate limit (429)
                    // must not read as "network" — throw the code through.
                    throw HttpErr(resp.code)
                }
                // P1-13: capped streaming read — the cap applies DURING the
                // read, so a huge body is no longer fully materialised before
                // the size check runs.
                return Net.cappedString(resp, 512 * 1024)
            }
        } finally {
            unregisterCall(token, live)
            Net.untrackFetch(live)
        }
    }

    /** Brave Search API: q + count, freshness pd/pw/pm/py; the subscription
     *  token rides the X-Subscription-Token header. Blank key = skipped
     *  ("nokey"), so the chain falls through without a fake failure. */
    private fun brave(q: String, cfg: SearchCfg, token: Long = -1L, timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> {
        if (cfg.braveKey.isBlank()) return Pair(emptyList(), "nokey")
        val fresh = when (cfg.dateFilter) {
            "day" -> "&freshness=pd"; "week" -> "&freshness=pw"
            "month" -> "&freshness=pm"; "year" -> "&freshness=py"; else -> ""
        }
        val url = "https://api.search.brave.com/res/v1/web/search?q=" +
            URLEncoder.encode(q, "UTF-8") + "&count=" + MAX_RESULTS + fresh
        val body = (try {
            fetch(url, mapOf("X-Subscription-Token" to cfg.braveKey,
                             "Accept" to "application/json"), token = token,
                  timeoutMs = timeoutMs)
        } catch (e: HttpErr) { return Pair(emptyList(), kindFor(e.code)) })
            ?: return Pair(emptyList(), "network")
        val rs = parseBrave(body)
        return if (rs.isEmpty()) Pair(emptyList(), "none") else Pair(cap(rs), "")
    }

    /** Tavily: POST /search with the key in the body (their classic scheme,
     *  still accepted), time_range day/week/month/year for the date filter; advanced
     *  search depth since the basic depth was returning thin results. */
    private fun tavily(q: String, cfg: SearchCfg, token: Long = -1L, timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> {
        if (cfg.tavilyKey.isBlank()) return Pair(emptyList(), "nokey")
        val j = org.json.JSONObject()
            .put("api_key", cfg.tavilyKey)
            .put("query", q)
            .put("max_results", MAX_RESULTS)
            .put("search_depth", "advanced")
        when (cfg.dateFilter) {
            "day", "week", "month", "year" -> j.put("time_range", cfg.dateFilter)
        }
        val body = (try {
            fetch("https://api.tavily.com/search",
                postJson = j.toString(), token = token, timeoutMs = timeoutMs)
        } catch (e: HttpErr) { return Pair(emptyList(), kindFor(e.code)) })
            ?: return Pair(emptyList(), "network")
        val rs = parseTavily(body)
        return if (rs.isEmpty()) Pair(emptyList(), "none") else Pair(cap(rs), "")
    }

    /** Serper.dev (google.serper.dev): POST /search, the key rides the
     *  X-API-KEY header, {q, num} body, tbs=qdr:* for the date filter.
     *  Blank key = skipped ("nokey"), so the chain falls through. */
    private fun serper(q: String, cfg: SearchCfg, token: Long = -1L, timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> {
        if (cfg.serperKey.isBlank()) return Pair(emptyList(), "nokey")
        val j = org.json.JSONObject()
            .put("q", q)
            .put("num", MAX_RESULTS)
        when (cfg.dateFilter) {
            "day" -> j.put("tbs", "qdr:d")
            "week" -> j.put("tbs", "qdr:w")
            "month" -> j.put("tbs", "qdr:m")
            "year" -> j.put("tbs", "qdr:y")
        }
        val body = (try {
            fetch("https://google.serper.dev/search",
                mapOf("X-API-KEY" to cfg.serperKey), j.toString(), token = token, timeoutMs = timeoutMs)
        } catch (e: HttpErr) { return Pair(emptyList(), kindFor(e.code)) })
            ?: return Pair(emptyList(), "network")
        val rs = parseSerper(body)
        return if (rs.isEmpty()) Pair(emptyList(), "none") else Pair(cap(rs), "")
    }

    /** Exa (api.exa.ai): POST /search, the key rides the x-api-key header,
     *  numResults + startPublishedDate for the date filter; the contents
     *  block asks for a 600-char text snippet so the reply stays small. */
    private fun exa(q: String, cfg: SearchCfg, token: Long = -1L, timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> {
        if (cfg.exaKey.isBlank()) return Pair(emptyList(), "nokey")
        val j = org.json.JSONObject()
            .put("query", q)
            .put("numResults", MAX_RESULTS)
            .put("contents", org.json.JSONObject().put("text",
                org.json.JSONObject().put("maxCharacters", 600)))
        when (cfg.dateFilter) {
            "day", "week", "month", "year" -> {
                val days = if (cfg.dateFilter == "day") 1
                    else if (cfg.dateFilter == "week") 7
                    else if (cfg.dateFilter == "month") 30 else 365
                val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                df.timeZone = java.util.TimeZone.getTimeZone("UTC")
                j.put("startPublishedDate",
                    df.format(java.util.Date(System.currentTimeMillis() - days * 86400000L)))
            }
        }
        val body = (try {
            fetch("https://api.exa.ai/search",
                mapOf("x-api-key" to cfg.exaKey), j.toString(), token = token, timeoutMs = timeoutMs)
        } catch (e: HttpErr) { return Pair(emptyList(), kindFor(e.code)) })
            ?: return Pair(emptyList(), "network")
        val rs = parseExa(body)
        return if (rs.isEmpty()) Pair(emptyList(), "none") else Pair(cap(rs), "")
    }

    /** DuckDuckGo, unchanged except the freshness hint: the html endpoint
     *  accepts df=d/w/m/y; the lite endpoint ignores it, which is fine. */
    private fun ddg(q: String, fresh: String, token: Long = -1L, timeoutMs: Long = TIMEOUT_MS): Pair<List<WebResult>, String> {
        val encoded = try { URLEncoder.encode(q, "UTF-8") }
            catch (e: Exception) { return Pair(emptyList(), "none") }
        val df = when (fresh) { "day"->"d"; "week"->"w"; "month"->"m"; "year"->"y"; else->"" }
        val endpoints = arrayOf(
            "https://html.duckduckgo.com/html/?q=" + encoded + (if (df.isNotEmpty()) "&df=" + df else ""),
            "https://lite.duckduckgo.com/lite/?q=" + encoded
        )
        // Muse residual C33 r2 (Dec 15): the loop used to OVERWRITE the
        // failure kind per endpoint — a "blocked"/"limit" from the first
        // endpoint was masked by the second endpoint's plain "none" or
        // "network". Every outcome now runs through strongerKind, so the
        // strongest failure seen is the one reported.
        var kind = "none"
        // P2-C: both endpoints each got the full timeout — a dead first one
        // doubled the budget. The second endpoint gets only what is left.
        val deadline = System.currentTimeMillis() + timeoutMs
        for (url in endpoints) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 100L) { kind = strongerKind(kind, "network"); break }
            try {
                val html = fetch(url, token = token, timeoutMs = minOf(timeoutMs, rem))
                if (html == null) {
                    // C33 r4 (owner residue): a fetch with no body is an
                    // unobserved failure — it used to `continue` silently, so
                    // both endpoints coming back empty read as kind "none"
                    // ("no matches") instead of the network fault it was.
                    kind = ddgKind(kind, fetchedNull = true, err = null)
                    TraceLog.log("search", "empty response from " + url.substring(8, 28))
                    continue
                }
                // P1-1: DuckDuckGo serves a bot-challenge page to flagged IPs —
                // a 200 with no results is not the same as "no matches".
                val results = parse(html)
                if (results.isEmpty() && isChallenge(html)) {
                    kind = strongerKind(kind, "blocked")
                    TraceLog.log("search", "bot challenge from " + url.substring(8, 28))
                    continue
                }
                if (results.isNotEmpty()) {
                    TraceLog.log("search", "done results=" + results.size + " via " + url.substring(8, 28))
                    return Pair(results, "")
                }
                kind = strongerKind(kind, "none")
                TraceLog.log("search", "no results from " + url.substring(8, 28))
            } catch (e: Exception) {
                // P2-C: a 403 from DDG is the challenge gate, not a network
                // fault — report it as "blocked" so the UI says the right thing.
                // batch-4 (item 33): DDG's own codes map through kindFor now
                // — a 429 is a rate limit, not a network fault.
                kind = ddgKind(kind, fetchedNull = false, err = e)
                TraceLog.log("search", "fail " + url.substring(8, 28) + ": " + e.javaClass.simpleName)
            }
        }
        return Pair(emptyList(), kind)
    }

    /** Parse a Brave JSON reply: {web:{results:[{title,url,description}]}}. */
    fun parseBrave(json: String): List<WebResult> {
        val out = ArrayList<WebResult>()
        try {
            val arr = org.json.JSONObject(json).optJSONObject("web")?.optJSONArray("results") ?: return out
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val t = str(r, "title").trim(); val u = str(r, "url").trim()
                if (t.isEmpty() || u.isEmpty()) continue
                out.add(WebResult(t, str(r, "description").trim(), u))
            }
        } catch (e: Exception) { }
        return out
    }

    /** Parse a Tavily reply: {results:[{title,url,content}]}. */
    fun parseTavily(json: String): List<WebResult> {
        val out = ArrayList<WebResult>()
        try {
            val arr = org.json.JSONObject(json).optJSONArray("results") ?: return out
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val t = str(r, "title").trim(); val u = str(r, "url").trim()
                if (t.isEmpty() || u.isEmpty()) continue
                out.add(WebResult(t, str(r, "content").trim(), u))
            }
        } catch (e: Exception) { }
        return out
    }

    /** Parse a Serper reply: {organic:[{title,link,snippet}]}. */
    fun parseSerper(json: String): List<WebResult> {
        val out = ArrayList<WebResult>()
        try {
            val arr = org.json.JSONObject(json).optJSONArray("organic") ?: return out
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val t = str(r, "title").trim(); val u = str(r, "link").trim()
                if (t.isEmpty() || u.isEmpty()) continue
                out.add(WebResult(t, str(r, "snippet").trim(), u))
            }
        } catch (e: Exception) { }
        return out
    }

    /** Parse an Exa reply: {results:[{title,url,text|summary}]}. */
    fun parseExa(json: String): List<WebResult> {
        val out = ArrayList<WebResult>()
        try {
            val arr = org.json.JSONObject(json).optJSONArray("results") ?: return out
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val t = str(r, "title").trim(); val u = str(r, "url").trim()
                if (t.isEmpty() || u.isEmpty()) continue
                val sum = str(r, "summary").trim()
                out.add(WebResult(t, if (sum.isNotEmpty()) sum else str(r, "text").trim(), u))
            }
        } catch (e: Exception) { }
        return out
    }

    /** P2-C: org.json's optString renders a JSON null as the text "null" —
     *  an Exa result with a null title/summary used to display as "null". */
    private fun str(j: org.json.JSONObject, k: String): String =
        if (j.isNull(k)) "" else j.optString(k)

    /** The 8-result / 10000-char cap, applied to API results the same way
     *  parse() caps its scraped HTML results (P1-1). */
    fun cap(results: List<WebResult>): List<WebResult> = capAt(results, MAX_RESULTS, MAX_CHARS)

    /** Item 13: the same dedup + char cap with caller-chosen limits. */
    fun capAt(results: List<WebResult>, maxResults: Int, maxChars: Int): List<WebResult> {
        val out = ArrayList<WebResult>()
        val seen = HashSet<String>()
        var total = 0
        for (r in results) {
            if (out.size >= maxResults) break
            if (!seen.add(normUrl(r.url))) continue
            var snippet = r.snippet
            if (snippet.length > 600) snippet = snippet.substring(0, 600)
            // batch-4 (item 36): a huge title used to eat the char budget by
            // itself — clip it like the snippet.
            var title = r.title
            if (title.length > 200) title = title.substring(0, 200)
            val len = title.length + snippet.length + r.url.length + 8
            if (total + len > maxChars) {
                // P2-C: one over-tall first entry used to return ZERO results
                // — a real hit was thrown away instead of clipped to the cap.
                if (out.isEmpty() && maxResults > 0 && maxChars > 0) {
                    // Muse residual C36 r2 (Dec 15): the room ignored the
                    // title — a 200-char title with a small cap still
                    // produced a first row longer than maxChars. The title
                    // counts against the room now.
                    // C36 (Muse residual, Dec 15): title+URL alone could
                    // still overrun the cap — the title clips further so
                    // the row fits.
                    // C36 r4: the URL clips too — a pathological URL alone
                    // no longer overruns the cap. The scheme+host stay
                    // visible and a "…" marks the cut; the row is a context
                    // line, not the tap target.
                    var u = r.url
                    val budget = (maxChars - total - 8).coerceAtLeast(1)
                    if (u.length > budget) u = u.substring(0, budget - 1) + "…"
                    var t = title
                    val hard = (maxChars - total - u.length - 8).coerceAtLeast(0)
                    if (t.length > hard) t = t.substring(0, hard)
                    val room = (maxChars - total - t.length - u.length - 8).coerceAtLeast(0)
                    out.add(WebResult(t, snippet.substring(0, minOf(snippet.length, room)), u))
                }
                break
            }
            total += len
            // P2-C#36: the ADDING path used the raw r.title — the clipped
            // 200-char title existed but was only used in the overflow row.
            out.add(WebResult(title, snippet, r.url))
        }
        return out
    }

    /** Shared URL normalisation used by the dedup paths. P2-C: the query is
     *  kept (minus common tracking parameters) — the old query-stripping
     *  collapsed genuinely different pages that differ only by query. */
    fun normUrl(u: String): String {
        // batch-4 (item 36): only the scheme and host lowercase — the old
        // whole-string lowercase collapsed case-distinct URLs (paths and
        // queries are case-sensitive on real servers).
        var s = u.trim()
        val hm = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]+)").find(s)
        if (hm != null)
            s = hm.groupValues[1].lowercase() + "://" + hm.groupValues[2].lowercase() +
                s.substring(hm.groupValues[0].length)
        // Muse residual C36 r2 (Dec 15): a schemeless URL used to lowercase
        // the WHOLE string — paths are case-sensitive on real servers.
        // Only the host part (before the first '/') lowercases now.
        else if (s.startsWith("//")) {
            // C36 (Muse residual, Dec 15): a protocol-relative host lowercases
            // like an absolute one — //Example.com and //example.com used to
            // dedup apart.
            val slash = s.indexOf('/', 2)
            if (slash >= 0) {
                s = s.substring(0, slash).lowercase() + s.substring(slash)
            } else {
                // C36 r4: the same boundary — with no path, lowercase stops
                // before the query/fragment too.
                var he = s.length
                for (c in charArrayOf('?', '#')) {
                    val i = s.indexOf(c)
                    if (i in 0 until he) he = i
                }
                s = s.substring(0, he).lowercase() + s.substring(he)
            }
        } else {
            // C36 r4: with no path the lowercase still stops before the
            // query/fragment — "Example.com?Q=Keep" keeps the query's case.
            var he = s.length
            for (c in charArrayOf('/', '?', '#')) {
                val i = s.indexOf(c)
                if (i in 0 until he) he = i
            }
            s = s.substring(0, he).lowercase() + s.substring(he)
        }
        // C36 (Muse residual, Dec 15): a leading "//" (protocol-relative)
        // strips with the scheme — //Example.com and https://example.com
        // dedup to one key, exactly like cleanUrl's https: prefix implies.
        s = s.replaceFirst("^(https?:)?//".toRegex(), "")
        val frag = s.indexOf('#')
        if (frag >= 0) s = s.substring(0, frag)
        val q = s.indexOf('?')
        if (q >= 0) {
            val path = s.substring(0, q)
            val keep = ArrayList<String>()
            for (p in s.substring(q + 1).split('&', ';')) {
                if (p.isEmpty()) continue
                val k = p.substringBefore('=')
                // C36 (Muse residual, Dec 15): tracker parameter names are
                // matched case-insensitively — UTM_Source etc. stripped too.
                // C36 r4: the name URL-decodes before matching ("%55tm_source"
                // is a tracker too); ';' splits like '&' (some servers take
                // both), and the utm match needs the '_' boundary so a real
                // parameter like utmfoo is no longer over-stripped.
                val kl = try { java.net.URLDecoder.decode(k, "UTF-8") } catch (e: Exception) { k }.lowercase()
                if (kl == "utm" || kl.startsWith("utm_") || kl == "ref" || kl == "fbclid" ||
                    kl == "gclid" || kl == "msclkid") continue
                keep.add(p)
            }
            s = path + if (keep.isEmpty()) "" else "?" + keep.joinToString("&")
        }
        return s.trimEnd('/')
    }

    /** Extract results from DuckDuckGo HTML (either endpoint's markup). */
    fun parse(html: String): List<WebResult> {
        // P1-37: a page with NO closing anchor tag cannot match any link
        // pattern — skip the scans outright instead of letting the regex
        // engine grind over 512 KB of unclosed anchors.
        if (!html.contains("</a>")) return emptyList()
        val out = ArrayList<WebResult>()
        var total = 0
        // P2-10: results are (url, title, snippet) triples bound in document
        // order — the old parallel lists attached snippet i to result i, so
        // a single result without a snippet shifted every later snippet up
        // a row onto the wrong result.
        class Raw(val url: String, val title: String, var snip: String)
        val raws = ArrayList<Raw>()
        // A37 r4 (Muse round-3 residue, Dec 16): ONE wall-clock budget for
        // the WHOLE parse() — collect() used to mint a fresh t0 per pass, so
        // a page that walked all three scans could spend 3x PARSE_MS.
        val t0 = System.currentTimeMillis()
        fun collect(linkPat: java.util.regex.Pattern, snipPat: java.util.regex.Pattern?) {
            val lm = linkPat.matcher(html)
            val links = ArrayList<Pair<Int, Pair<String, String>>>()
            // P1-37: cap the link harvest — a page stuffed with anchors
            // cannot turn one parse into thousands of regex hits.
            // A37 r4 (Muse round-3 residue, Dec 16): the deadline is checked
            // BEFORE each find() so no scan starts once the budget is spent,
            // and the budget itself is the ONE t0 captured for the whole
            // parse() (see below) — the fallback chain no longer buys a
            // fresh 1500 ms per collect pass.
            while (links.size < 50) {
                if (System.currentTimeMillis() - t0 > PARSE_MS) break
                if (!lm.find()) break
                links.add(Pair(lm.start(), Pair(cleanUrl(lm.group(1)), cleanText(lm.group(2)))))
            }
            if (links.isEmpty()) return
            val ss = ArrayList<Pair<Int, String>>()
            if (snipPat != null) {
                val sm = snipPat.matcher(html)
                // P1-37 residual: cap the snippet harvest like the link
                // harvest — a page of hundreds of snippets cannot bloat the
                // parse.
                while (ss.size < 200) {
                    if (System.currentTimeMillis() - t0 > PARSE_MS) break
                    if (!sm.find()) break
                    ss.add(Pair(sm.start(), cleanText(sm.group(1))))
                }
            }
            for ((idx, l) in links.withIndex()) {
                val nextLink = if (idx + 1 < links.size) links[idx + 1].first else html.length
                var snip = ""
                for ((sStart, sTxt) in ss)
                    if (sStart > l.first && sStart < nextLink) { snip = sTxt; break }
                raws.add(Raw(l.second.first, l.second.second, snip))
            }
        }
        // P1-37 residual: the class-anchored scans ran over the whole
        // document even when the classes were absent — guard each scan on
        // its marker string so a page without DDG markup never pays for it.
        if (html.contains("result__a")) collect(A_TAG, SNIP)
        if (raws.isEmpty() && html.contains("result-link")) collect(A_TAG_LITE, SNIP_LITE)
        if (raws.isEmpty()) {
            collect(A_GENERIC, null)
            // Item 6's duck-host filter, kept from the old fallback pass.
            raws.removeAll { val h = it.url.substringAfter("://").substringBefore('/')
                h.endsWith("duckduckgo.com") || h.endsWith("duck.co") }
        }
        // P1-1: dedup by normalised URL (scheme/host-insensitive, no query),
        // then enforce the context cap on the deduped list.
        val seen = HashSet<String>()
        for (r in raws) {
            if (out.size >= MAX_RESULTS) break
            val title = r.title
            val url = r.url
            if (title.isEmpty() || url.isEmpty()) continue
            if (!seen.add(normUrl(url))) continue
            var snippet = r.snip
            if (snippet.length > 600) snippet = snippet.substring(0, 600)
            val len = title.length + snippet.length + url.length + 8
            if (total + len > MAX_CHARS) {
                // P2-C: same zero-result guard as capAt — clip, never drop.
                if (out.isEmpty()) {
                    // C36 (Muse residual, Dec 15): the twin of capAt's
                    // overflow row — the title counts and clips like there.
                    var tt = title
                    val hard = (MAX_CHARS - total - url.length - 8).coerceAtLeast(0)
                    if (tt.length > hard) tt = tt.substring(0, hard)
                    val room = (MAX_CHARS - total - tt.length - url.length - 8).coerceAtLeast(0)
                    out.add(WebResult(tt, snippet.substring(0, minOf(snippet.length, room)), url))
                }
                break
            }
            total += len
            out.add(WebResult(title, snippet, url))
        }
        return out
    }

    /** DuckDuckGo wraps result links as //duckduckgo.com/l/?uddg=<urlencoded>.
     *  Unwrap to the real URL so sources are readable and tappable. */
    /** P2-C: percent-decode that leaves '+' alone — URLDecoder turns every
     *  '+' into a space, corrupting real URLs like ".../c++/docs". */
    private fun pctDecode(s: String): String {
        // batch-4 (item 38): consecutive %XX bytes decode as one UTF-8 run —
        // the old per-byte toChar() turned multi-byte UTF-8 into mojibake.
        val out = StringBuilder(s.length)
        val bytes = java.io.ByteArrayOutputStream()
        fun flush() {
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), Charsets.UTF_8)); bytes.reset()
            }
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi shl 4) or lo); i += 3; continue
                }
            }
            flush(); out.append(c); i++
        }
        flush()
        return out.toString()
    }

    /** P2-C: only web URLs survive cleaning — javascript:, data: and other
     *  arbitrary schemes DDG may wrap are dropped ("" = no result). */
    private fun schemeOk(u: String): Boolean =
        // batch-4 (item 38): the scheme check is case-insensitive.
        u.lowercase().startsWith("http://") || u.lowercase().startsWith("https://")

    fun cleanUrl(raw: String): String {
        var u = raw.trim()
        if (u.startsWith("//")) u = "https:" + u
        val marker = "uddg="
        val idx = u.indexOf(marker)
        if (u.contains("duckduckgo.com/l/") && idx >= 0) {
            val enc = u.substring(idx + marker.length)
            val end = enc.indexOf('&').let { if (it < 0) enc.length else it }
            // P2-10: hrefs carry HTML-escaped ampersands — unescape so the
            // cleaned URL matches what the page really links to.
            val dec = pctDecode(enc.substring(0, end)).replace("&amp;", "&")
            return if (schemeOk(dec)) dec else ""
        }
        val out = u.replace("&amp;", "&")
        return if (schemeOk(out)) out else ""
    }

    private fun cleanText(raw: String): String {
        var t = TAG.matcher(raw).replaceAll("")
        t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
        t = WS.matcher(t.trim()).replaceAll(" ")
        return t
    }

    /** A36 (Muse residual, Dec 15): web text is untrusted — the same
     *  fence/structure flattening contextBlock applies to snippets also
     *  applies to the query line and to every field the web_search TOOL
     *  result prints, so a result can never pose as prompt structure. */
    internal fun flatField(s: String): String =
        s.replace("\r", " ").replace("\n", " ").replace("[", "(").replace("]", ")")

    /** The context block appended to the system prompt for a search message,
     *  so the model summarises the answer from the results and cites them. */
    fun contextBlock(query: String, results: List<WebResult>): String {
        // P1-36: snippets are untrusted web text — a newline or a forged
        // "[...]" fence must not be able to pose as prompt structure.
        fun flat(s: String) = flatField(s)
        val sb = StringBuilder()
        sb.append("\n\n[Web search results for \"").append(flat(query.take(120))).append("\" — ")
        sb.append("use these results and give a thorough, detailed answer in complete sentences. ")
        sb.append("Cite sources inline with bracketed numbers like [1] or [2] that match the numbered results below; ")
        sb.append("never paste raw URLs in the answer text. ")
        sb.append("If the results do not cover the question, say so plainly.]\n")
        for ((i, r) in results.withIndex()) {
            sb.append("[").append(i + 1).append("] ").append(flat(r.title)).append("\n")
            if (r.snippet.isNotEmpty()) sb.append("    ").append(flat(r.snippet)).append("\n")
            sb.append("    URL: ").append(flat(r.url)).append("\n")
        }
        return sb.toString()
    }
}
