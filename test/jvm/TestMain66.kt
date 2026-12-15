package bd.desertfox.lightchat

import org.json.JSONObject

/** Group-6 cluster 1 regression checks (Muse residual round). */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }

    // C9: JSON-null alias must not let the literal "null" win (KeyImport.nz).
    ck("nz-null", KeyImport.nz("null") == "" && KeyImport.nz("") == "")
    ck("nz-real", KeyImport.nz("sk-abc123") == "sk-abc123")

    // P2-D50: cut60 never ends on a lone high surrogate.
    val emoji = "😀".repeat(40) // 80 chars
    val cut = ToolKit.cut60(emoji)
    ck("cut60-len", cut.length == 60)
    ck("cut60-boundary", !cut.last().isHighSurrogate())

    // P2-D22: uppercase scheme accepted.
    ck("hopgate-upper", ToolKit.hopGate("HTTPS://example.com/docs").error == null)
    ck("hopgate-ftp", ToolKit.hopGate("ftp://example.com").error != null)

    // C37: 1-2 result links + captcha mention is NOT a challenge.
    val page1 = "<html>are you a robot? <a href=\"http://x.example.com/r1\">r</a></html>"
    ck("challenge-1link", !WebSearch.isChallenge(page1))
    ck("challenge-0link", WebSearch.isChallenge("<html>unusual traffic — captcha</html>"))

    // C36: capAt clips the title in the ADDED row too.
    val big = WebResult("T".repeat(500), "snip", "https://a.example.com")
    val capped = WebSearch.capAt(listOf(big), 10, 4000)
    ck("capAt-title", capped.isNotEmpty() && capped[0].title.length <= 200)

    // C42: JSON null modelId is dropped, not the text "null".
    val feed = JSONObject()
        .put("platforms", org.json.JSONArray().put(JSONObject().put("id", "p1").put("name", "P")))
        .put("models", org.json.JSONArray()
            .put(JSONObject().put("platform", "p1").put("modelId", JSONObject.NULL).put("enabled", true))
            .put(JSONObject().put("platform", "p1").put("modelId", "m-ok").put("enabled", true)))
        .put("counts", JSONObject().put("models", 2)).toString()
    val parsed = CatalogCore.parse(feed)
    ck("catalog-null-modelId", parsed != null && parsed!!.entries.size == 1 &&
        parsed.entries[0].modelId == "m-ok")

    // C30: cool() code extraction agrees with retryable().
    val p1 = Provider("t66a", "t66a", "https://t66a.example", "k1", mutableListOf("m1"))
    p1.keys.clear(); p1.keys.add("k1"); p1.keys.add("k2")
    p1.keyUsed.clear(); p1.keyUsed.add(0); p1.keyUsed.add(0)
    p1.keyDay.clear(); p1.keyDay.add(""); p1.keyDay.add("")
    val c1 = Router.Candidate(p1, "m1")
    Router.cool(c1, "Error: HTTP/1.1 401 unauthorized", 0)
    Router.cool(c1, "Error: HTTP/1.1 401 unauthorized", 1)
    val authCool = Router.keyAvailable(p1) == false
    ck("cool-statusline-401", authCool)

    // C26: all-keys-dead fallback never returns a blank slot; cursor persists.
    val p2 = Provider("t66b", "t66b", "https://t66b.example", "kx", mutableListOf("m1"))
    p2.keys.clear(); p2.keys.add(""); p2.keys.add(""); p2.keys.add("realkey")
    p2.keyUsed.clear(); for (i in 0 until 3) p2.keyUsed.add(0)
    p2.keyDay.clear(); for (i in 0 until 3) p2.keyDay.add("")
    val pick = Router.pickKey(p2)
    ck("pickKey-not-blank", p2.keys[pick].isNotBlank())
    ck("pickKey-cursor-persisted", p2.keyCursorIdx >= 0)
    val p2b = Provider("t66c", "t66c", "https://t66c.example", "only", mutableListOf("m1"))
    ck("pickKey-single", Router.pickKey(p2b) == 0)

    // P2-D33: rankPages word-boundary + dup-term dedupe.
    val sub = RagKit.rankPages("cat", listOf("category glossary entry", "cat here"))
    ck("rank-no-substring", sub.firstOrNull() == 1)
    val dupA = RagKit.rankPages("apple apple", listOf("apple pie", "banana"))
    val dupB = RagKit.rankPages("apple", listOf("apple pie", "banana"))
    ck("rank-dup-terms", dupA == dupB && dupA.firstOrNull() == 0)

    // C17: redact catches quoted JSON keys, JWTs, AIza keys, Basic auth.
    val leak = """{"api_key":"sk-abcdef123456","token":"eyJhbGciOiJIUzI1NiJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c.TJVA95OrM7EaxcBf4ktQDf4v2cKSmR_MqXs1ZjZbCME"}""" +
        " AIzaSyD-1234567890abcdefghijklmnopqrstuv Basic dXNlcm5hbWU6cGFzc3dvcmQxMjM0NQ==" +
        " eyJhbGciOiJIUzI1NiJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c.TJVA95OrM7EaxcBf4ktQDf4v2cKSmR_MqXs1ZjZbCME"
    val red = TraceLog.redact(leak)
    ck("redact-json-key", !red.contains("sk-abcdef123456"))
    ck("redact-jwt", !red.contains("eyJhbGciOi"))
    ck("redact-jwt-bare", !red.contains("SflKxwRJSMeKKF2Q"))
    ck("redact-aiza", !red.contains("AIzaSyD"))
    ck("redact-basic", !red.contains("dXNlcm5hbWU6"))

    println("TestMain66 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
