package bd.desertfox.lightchat

/** Muse residual Part C round 2 (Dec 15): C9 r2 roster JSON-null leak,
 *  C16 r2 logNow redaction (redact() itself tested), C17 r2 bare key=/token=,
 *  password and lowercase-bearer masking, C22 r2 noteUse write-through to the
 *  LIVE provider row (deep-copy candidates used to drop the counters),
 *  C26 r2 pickKey fallback avoids parked/quota-dead keys + persisted-cursor
 *  reset, C12 r2 top_k carried + Responses-body sampling mapping, C31 r2
 *  Responses null-safe field reads, C33 r2 failure-kind keep-max. */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }
    fun j(s: String) = org.json.JSONObject(s)

    // ---- C17 r2: masking patterns ----
    ck("redact lowercase bearer", !TraceLog.redact("auth bearer abcdefgh1234 done").contains("abcdefgh1234"))
    ck("redact uppercase Bearer still", !TraceLog.redact("Bearer abcdefgh1234").contains("abcdefgh1234"))
    ck("redact bare key=", !TraceLog.redact("key=abcdefgh123456 x").contains("abcdefgh123456"))
    ck("redact bare token=", !TraceLog.redact("token: abcdefgh123456").contains("abcdefgh123456"))
    ck("redact password=", !TraceLog.redact("password=hunter2222 ok").contains("hunter2222"))
    ck("redact quoted key", !TraceLog.redact("""{"key":"abcdefgh1234"}""").contains("abcdefgh1234"))
    ck("redact quoted password", !TraceLog.redact("""{"password":"abcdefgh1234"}""").contains("abcdefgh1234"))
    // C17 r5: no length floor — a short key= value masks too (deliberate
    // over-redaction; the old "keeps short prose" expectation is superseded).
    ck("redact masks short key= value", TraceLog.redact("key=v1 ok") == "key=[redacted] ok")
    ck("redact keeps non-key words", TraceLog.redact("hotkey=test keyboard ok").contains("hotkey=test"))

    // ---- C9 r2: roster pass JSON-null leak ----
    val rk = KeyImport.parse("""{"keys":[{"platform":"groq","key":"gq-9"}],
        "models":[{"platform":"groq","modelId":null},
                  {"platform":"groq","modelId":"llama-3.3-70b"},
                  {"platform":"groq","modelId":"llama-3.1-8b-instant","apiKey":null,"baseUrl":null}]}""")
    val rp = rk.firstOrNull()
    ck("roster: JSON-null modelId never merges", rp?.models?.contains("null") == false,
        "models=" + rp?.models)
    ck("roster: real roster model still merges", rp?.models?.contains("llama-3.3-70b") == true)
    ck("roster: null apiKey/baseUrl row still roster-only", rp?.models?.contains("llama-3.1-8b-instant") == true)

    // ---- C22 r2: noteUse write-through ----
    val tw = Provider("tw", "TW", "https://t.example/v1", "k", mutableListOf("m"))
    tw.keys.addAll(listOf("k1", "k2"))
    Store.providers.add(tw)
    val copy = tw.deepCopy()
    Router.noteUse(Router.Candidate(copy, "m"), 0)
    ck("noteUse counts on the in-chain copy", copy.dailyUsed == 1 && copy.keyUsed[0] == 1,
        "copy daily=" + copy.dailyUsed + " keyUsed=" + copy.keyUsed)
    ck("noteUse writes through to the live provider", tw.dailyUsed == 1 && tw.keyUsed[0] == 1,
        "live daily=" + tw.dailyUsed + " keyUsed=" + tw.keyUsed)
    ck("noteUse never double-counts", tw.dailyUsed == 1 && copy.dailyUsed == 1)
    Store.providers.remove(tw)

    // ---- C26 r2: pickKey fallback + persisted cursor ----
    // keys: the ctor seeds one row, so 0="k", 1="k1", 2="k2" (three slots).
    val pf = Provider("pk", "PK", "https://t.example/v1", "k", mutableListOf("m"))
    pf.keys.addAll(listOf("k1", "k2"))
    pf.dailyLimit = 1
    val cand = Router.Candidate(pf, "m")
    Router.cool(cand, "401 — upstream auth", keyIdx = 0)   // key 0 auth-parked
    Router.noteUse(cand, 1)                                 // key 1 quota-dead
    Router.cool(cand, "429 — limit", keyIdx = 2)            // key 2 cooled only
    ck("pickKey fallback avoids the parked/quota-dead keys",
        Router.pickKey(pf, tried = setOf(0, 1, 2)) == 2,
        "picked=" + Router.pickKey(pf, tried = setOf(0, 1, 2)))
    val pf2 = Provider("pk2", "PK2", "https://t.example/v1", "k", mutableListOf("m"))
    pf2.keys.addAll(listOf("k1", "k2"))
    val cand2 = Router.Candidate(pf2, "m")
    Router.cool(cand2, "401 — upstream auth", keyIdx = 0)
    Router.cool(cand2, "401 — upstream auth", keyIdx = 1)
    Router.cool(cand2, "401 — upstream auth", keyIdx = 2)
    ck("pickKey fallback: every key parked → first non-blank",
        Router.pickKey(pf2, tried = setOf(0, 1, 2)) == 0,
        "picked=" + Router.pickKey(pf2, tried = setOf(0, 1, 2)))
    val pz = Provider("pz", "PZ", "https://t.example/v1", "k", mutableListOf("m"))
    pz.keys.addAll(listOf("k1", "k2"))
    pz.keyCursorIdx = 1
    Store.providers.add(pz)
    Router.reset()
    ck("reset clears the persisted cursor", pz.keyCursorIdx == 0, "idx=" + pz.keyCursorIdx)
    Store.providers.remove(pz)

    // ---- C12 r2 -> r3 (owner residue, Dec 15): 5xx fallback keeps client
    //  params but validates them, and top_k is no longer forwarded — several
    //  OpenAI-compatible upstreams 400 on it. The r2 checks below pinned the
    //  old carry-through, so they now assert the validated drop instead
    //  (TestMain87 exercises the same surface end to end). ----
    val ap = ModelParams.apiParamsFromAnthropic(j("""{"temperature":0.5,"max_tokens":100,"top_k":40}"""))
    ck("anthropic top_k dropped, valid params kept", ap != null && !ap.has("top_k") &&
        ap.optDouble("temperature") == 0.5 && ap.optInt("max_tokens") == 100, "ap=" + ap)
    val ao = ModelParams.apiParamsFromOpenAI(j("""{"top_k":40,"stop":["x"]}"""))
    ck("openai top_k dropped, stop kept", ao != null && !ao.has("top_k") && ao.optJSONArray("stop")?.optString(0) == "x")
    val rb = org.json.JSONObject()
    ModelParams.applyApiParams(rb, ModelParams.apiParamsFromOpenAI(j("""{"max_tokens":128,"stop":"END","top_k":5}""")), true)
    ck("responses body maps the token cap", rb.optInt("max_output_tokens") == 128 &&
        !rb.has("max_tokens") && !rb.has("stop") && !rb.has("top_k"), "b=" + rb)
    val cb = org.json.JSONObject()
    ModelParams.applyApiParams(cb, ModelParams.apiParamsFromOpenAI(j("""{"max_tokens":128,"stop":"END","top_k":5}""")), false)
    ck("chat body keeps raw spellings minus top_k", cb.optInt("max_tokens") == 128 &&
        cb.optString("stop") == "END" && !cb.has("top_k"), "b=" + cb)

    // ---- C31 r2: Responses null-safe field reads ----
    val msgs = org.json.JSONArray(
        """[{"role":null,"content":"hi"},
            {"role":"tool","content":null,"tool_call_id":null},
            {"role":"assistant","tool_calls":[{"id":null,"function":{"name":null,"arguments":"{}"}}]}]""")
    val rb2 = ResponsesApi.buildBody("mm", msgs)
    val s = rb2.toString()
    ck("responses: JSON nulls never leak as literal null", !s.contains("null"), s.take(160))
    ck("responses: null role defaults to user",
        rb2.optJSONArray("input")?.optJSONObject(0)?.optString("role") == "user")
    ck("responses: null-name tool call skipped", rb2.optJSONArray("input")?.length() == 1,
        "input=" + rb2.optJSONArray("input"))
    ck("failMsg: null message falls back",
        ResponsesApi.failMsg(j("""{"type":"error","message":null}""")) == "error")
    ck("failMsg: null-type is not a failure",
        ResponsesApi.failMsg(j("""{"type":null,"message":"x"}""")) == null)

    // ---- C33 r2: failure-kind keep-max ----
    ck("strongerKind: blocked survives none/network",
        WebSearch.strongerKind("blocked", "none") == "blocked" &&
        WebSearch.strongerKind("blocked", "network") == "blocked")
    ck("strongerKind: limit survives none",
        WebSearch.strongerKind("limit", "none") == "limit")
    // C33 (Muse residual, Dec 15): a network fault outranks "none" — a leg
    // that could not be REACHED says nothing about whether it had results,
    // so "none" must never mask it. The old batch-4 rank ("none survives
    // network") pinned exactly that masking; C33 inverts it on purpose.
    ck("strongerKind: network outranks none (C33)",
        WebSearch.strongerKind("none", "network") == "network" &&
        WebSearch.strongerKind("network", "none") == "network")

    println("TestMain79 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    if (fails > 0) kotlin.system.exitProcess(1)
}
