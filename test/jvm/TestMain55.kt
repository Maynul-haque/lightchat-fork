package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** P2-C regression: Responses API body edges, search failure kinds, dedup
 *  and cap edges, cache identity and isolation, challenge false positive,
 *  cleanUrl schemes, catalog parse/matching, Net cap drain. */
private var fails = 0
private var total = 0
private fun ck(name: String, ok: Boolean, detail: String = "") {
    total++
    if (ok) println("PASS $name")
    else { fails++; println("FAIL $name ${if (detail.isNotEmpty()) "- " + detail else ""}") }
}

fun main() {
    // ---- Responses API body edges ----
    val blank = JSONArray().put(JSONObject().put("role", "").put("content", "hi"))
    val b1 = ResponsesApi.buildBody("m", blank)
    ck("blank role defaults to user",
        b1.getJSONArray("input").getJSONObject(0).optString("role") == "user")
    ck("no system, no instructions key", !b1.has("instructions"))
    val sys = JSONArray().put(JSONObject().put("role", "system").put("content", "be brief"))
        .put(JSONObject().put("role", "user").put("content", "q"))
    ck("system emits instructions",
        ResponsesApi.buildBody("m", sys).optString("instructions") == "be brief")

    val tail = JSONArray()
        .put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "call_1").put("type", "function")
                .put("function", JSONObject().put("name", "web_search")
                    .put("arguments", "{\"q\":\"x\"}")))))
        .put(JSONObject().put("role", "tool").put("tool_call_id", "call_1")
            .put("name", "web_search").put("content", "result text"))
    val b2 = ResponsesApi.buildBody("m", tail)
    val fc = b2.getJSONArray("input").getJSONObject(0)
    ck("assistant tool_calls become function_call",
        fc.optString("type") == "function_call" && fc.optString("call_id") == "call_1" &&
            fc.optString("name") == "web_search", fc.toString())
    val fco = b2.getJSONArray("input").getJSONObject(1)
    ck("tool result keeps its call id",
        fco.optString("type") == "function_call_output" &&
            fco.optString("call_id") == "call_1" && fco.optString("output") == "result text",
        fco.toString())

    val img = JSONArray().put(JSONObject().put("role", "assistant").put("content",
        JSONArray().put(JSONObject().put("type", "image_url")
            .put("image_url", JSONObject().put("url", "https://i.example/x.png")))))
    ck("assistant image is output_image",
        ResponsesApi.buildBody("m", img).getJSONArray("input").getJSONObject(0)
            .getJSONArray("content").getJSONObject(0).optString("type") == "output_image")

    ck("refusal delta streams",
        ResponsesApi.deltaOf(JSONObject("{\"type\":\"response.refusal.delta\",\"delta\":\"no\"}")) == "no")
    ck("text delta unchanged",
        ResponsesApi.deltaOf(JSONObject("{\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}")) == "hi")

    // ---- search failure kinds ----
    ck("401 is badkey", WebSearch.kindFor(401) == "badkey")
    ck("429 is limit", WebSearch.kindFor(429) == "limit")
    ck("500 is network", WebSearch.kindFor(500) == "network")

    // ---- dedup keeps query-distinct, strips trackers ----
    ck("query-distinct kept",
        WebSearch.normUrl("https://A.com/p?z=1") != WebSearch.normUrl("http://a.com/p"))
    ck("tracking params collapse",
        WebSearch.normUrl("https://a.com/p?utm_source=x") == WebSearch.normUrl("http://a.com/p/"))

    // ---- cap: an over-tall first entry is clipped, never dropped ----
    val tall = WebSearch.capAt(listOf(WebResult("t", "x".repeat(700), "https://a.example/x")), 5, 100)
    // Muse residual C36 r2 (Dec 15): the first row's room counts the TITLE
    // now, so the row itself fits maxChars (the old 73-char row was
    // 1+73+19+8 = 101 > 100 — exactly the overshoot Muse flagged).
    ck("capAt clips instead of returning zero",
        tall.size == 1 && tall[0].snippet.length == 72 &&
            tall[0].title.length + tall[0].snippet.length + tall[0].url.length + 8 <= 100,
        if (tall.isEmpty()) "empty" else tall[0].snippet.length.toString())

    // ---- cache: key identity + copy isolation ----
    val c1 = WebSearch.SearchCfg()
    val c2 = WebSearch.SearchCfg(braveKey = "other")
    val ch = WebSearch.chainFor(c1)
    ck("cache key stable for same config",
        WebSearch.cacheKeyFor(ch, c1, "q") == WebSearch.cacheKeyFor(ch, c1, "q"))
    ck("key change changes the cache key",
        WebSearch.cacheKeyFor(ch, c1, "q") !=
            WebSearch.cacheKeyFor(WebSearch.chainFor(c2), c2, "q"))
    WebSearch.cachePut("t55-cache", listOf(WebResult("a", "b", "https://u.example")))
    val got = WebSearch.cacheGet("t55-cache")!!
    (got as ArrayList<WebResult>).add(WebResult("junk", "", "https://j.example"))
    ck("cached list is not shared", WebSearch.cacheGet("t55-cache")!!.size == 1)

    // ---- challenge false positive ----
    ck("results page mentioning captcha is not blocked",
        !WebSearch.isChallenge("<html>how to pass a captcha " +
            "<a rel=\"nofollow\" href=\"https://x.example\">r</a></html>"))
    ck("bare challenge still detected", WebSearch.isChallenge("<html>prove you are human</html>"))

    // ---- cleanUrl ----
    ck("plus survives", WebSearch.cleanUrl("https://x.example/a+b?c=d+e") == "https://x.example/a+b?c=d+e")
    ck("arbitrary scheme dropped", WebSearch.cleanUrl("javascript:alert(1)") == "")
    ck("wrapped percent-2B decodes to plus",
        WebSearch.cleanUrl("//duckduckgo.com/l/?uddg=https%3A%2F%2Ft.example%2Fc%2B%2B") == "https://t.example/c++")
    ck("ampersand unescape kept",
        WebSearch.cleanUrl("https://x.example/a?b=1&amp;c=2") == "https://x.example/a?b=1&c=2")

    // ---- catalog parse: JSON nulls are not the text "null" ----
    val c0 = CatalogCore.parse(
        "{\"version\":null,\"platforms\":[{\"id\":\"p1\",\"name\":null}],\"models\":" +
        "[{\"platform\":\"p1\",\"modelId\":\"m1\",\"contextWindow\":8192,\"modality\":\"text\"}]}")
    ck("null version is empty", c0 != null && c0.version == "")
    ck("null platform name falls back to id", c0 != null && c0.entries[0].platformName == "p1")

    // ---- window overflow ----
    ck("absurd window stays sane", CatalogCore.historyChars(Long.MAX_VALUE) == 22_500_000L)

    // ---- catalog id matching ----
    val e1 = CatalogCore.Entry("openai", "OpenAI", "gpt-4o", 128_000L, false, false)
    val e2 = CatalogCore.Entry("azure", "Azure", "gpt-4o", 8_000L, false, false)
    CatalogSync.acceptCatalog(CatalogCore.Catalog("t", 0L, 2, 2, listOf(e1, e2)))
    ck("platform-prefixed id matches its platform",
        CatalogSync.contextWindowOf("openai:gpt-4o") == 128_000L)
    ck("other platform prefix picks its entry",
        CatalogSync.contextWindowOf("azure:gpt-4o") == 8_000L)
    ck("bare id falls back to the first", CatalogSync.contextWindowOf("gpt-4o") == 128_000L)
    CatalogSync.acceptCatalog(CatalogCore.Catalog("t", 0L, 1, 1, listOf(
        CatalogCore.Entry("ollama", "Ollama", "llama-3:free", 4_096L, false, false))))
    ck("colon id matches a catalog id that itself has a colon",
        CatalogSync.contextWindowOf("ollama:llama-3:free") == 4_096L)
    CatalogSync.acceptCatalog(null)

    // ---- Net: the truncate drain terminates and clips ----
    val kept = Net.cappedBytes(java.io.ByteArrayInputStream(ByteArray(2000)), 1024, truncateToEnd = true)
    ck("truncated read returns the cap", kept != null && kept.size == 1024)
    val over = Net.cappedBytes(java.io.ByteArrayInputStream(ByteArray(2000)), 1024)
    ck("over cap without truncate is null", over == null)

    println("TestMain55 TOTAL: $total PASS, $fails FAIL")
    if (fails > 0) exitProcess(1)
}
