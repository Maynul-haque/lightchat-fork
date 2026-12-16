package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain112 - R1-B (Dec 16): P1-5 [[memory:]] markers are proposals
 *  that save only on a yes; P1-8 redaction of URL userinfo, cookies,
 *  quoted headers, presigned query params, auth/credential JSON,
 *  escaped-quote values, Bearer ~ tails and bare ghp_/AKIA/xox tokens. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        // ---- P1-8: each leaked shape is masked, context survives.
        fun masked(name: String, line: String, secret: String) {
            val r = TraceLog.redact(line)
            ck(name, !r.contains(secret), r)
        }
        masked("p1-8 url userinfo",
            "GET https://alice:s3cr3tpass99@api.example.com/v1 failed", "s3cr3tpass99")
        ck("p1-8 url host survives",
            TraceLog.redact("GET https://alice:s3cr3tpass99@api.example.com/v1")
                .contains("api.example.com"))
        ck("p1-8 plain url untouched",
            TraceLog.redact("GET https://api.example.com/v1 ok")
                .contains("https://api.example.com/v1"))
        masked("p1-8 cookie", "Cookie: session=abc123session99; theme=dark", "abc123session99")
        masked("p1-8 cookie second pair",
            "Cookie: theme=dark; session=abc123session99", "abc123session99")
        masked("p1-8 set-cookie",
            "Set-Cookie: sid=zzz999888777; Path=/; HttpOnly", "zzz999888777")
        masked("p1-8 quoted authorization",
            "Authorization: \"tok-abcdef123456\"", "tok-abcdef123456")
        masked("p1-8 single-quoted x-api-key",
            "x-api-key: 'key-abcdef123456'", "key-abcdef123456")
        masked("p1-8 quoted bearer header",
            "Authorization: Bearer \"tok-abcdef123456\"", "tok-abcdef123456")
        masked("p1-8 presigned x-amz",
            "https://b.s3.amazonaws.com/k?X-Amz-Signature=deadbeefcafe1234&x=1",
            "deadbeefcafe1234")
        ck("p1-8 presigned other param survives",
            TraceLog.redact("https://h/k?X-Amz-Signature=deadbeefcafe1234&x=1")
                .contains("&x=1"))
        masked("p1-8 json auth", "{\"auth\":\"authvalue123456\"}", "authvalue123456")
        masked("p1-8 json credential",
            "{\"credential\":\"credvalue123456\"}", "credvalue123456")
        masked("p1-8 json private_key",
            "{\"private_key\":\"privvalue123456\"}", "privvalue123456")
        masked("p1-8 escaped quote tail",
            "{\"api_key\":\"abc\\\"tailsecret99\"}", "tailsecret99")
        masked("p1-8 assign escaped quote tail",
            "api_key=\"abc\\\"tailsecret99\" end", "tailsecret99")
        masked("p1-8 bearer tilde tail",
            "Bearer abcdef123456~tailsecret99 done", "tailsecret99")
        masked("p1-8 ghp token",
            "leaked ghp_1234567890abcdefghij1234 in body", "ghp_1234567890")
        masked("p1-8 github_pat token",
            "leaked github_pat_1234567890abcdefghij1234 in body", "github_pat_1234")
        masked("p1-8 akia token", "key AKIAIOSFODNN7EXAMPLE here", "AKIAIOSFODNN7")
        masked("p1-8 asia token", "key ASIAIOSFODNN7EXAMPLE here", "ASIAIOSFODNN7")
        masked("p1-8 xoxb token", "slack xoxb-1234567890-abcdefghij here", "xoxb-1234567890")
        masked("p1-8 session assign", "session=abc123session99 x", "abc123session99")
        masked("p1-8 auth assign", "auth=authvalue123456 x", "authvalue123456")
        masked("p1-8 credential assign", "credential=credvalue123456 x", "credvalue123456")
        // sanity: prose and short lookalikes are not shredded
        ck("p1-8 hotkey prose survives",
            TraceLog.redact("hotkey=test keyboard ok").contains("hotkey=test"))
        ck("p1-8 cookie prose survives",
            TraceLog.redact("cookie recipe ok").contains("cookie recipe"))
        ck("p1-8 short ghp lookalike survives",
            TraceLog.redact("ghp_short ok").contains("ghp_short"))

        // ---- P1-5: markers propose; only a yes saves, in order, and a
        // no/dismiss does not stop later proposals being asked.
        val asked = ArrayList<String>()
        val saved = ArrayList<String>()
        val answers = ArrayDeque(listOf(false, true, false))
        MemKit.promptSequentially(listOf("fact one", "fact two", "fact three"),
            ask = { mem, answer -> asked.add(mem); answer(answers.removeFirst()) },
            save = { saved.add(it) })
        ck("p1-5 asked all in order",
            asked == listOf("fact one", "fact two", "fact three"), asked.toString())
        ck("p1-5 only yes saved", saved == listOf("fact two"), saved.toString())
        val savedNone = ArrayList<String>()
        MemKit.promptSequentially(listOf("a", "b"),
            ask = { _, answer -> answer(false) }, save = { savedNone.add(it) })
        ck("p1-5 all denied saves none", savedNone.isEmpty())
        // extract() itself persists nothing; saving happens only via the
        // approved save callback.
        Store.memories.clear()
        val ex = MemKit.extract("hi\n[[memory: user likes tea]]\nbye",
            HashSet(), final = true)
        ck("p1-5 extract proposes", ex.second == listOf("user likes tea"), ex.toString())
        ck("p1-5 extract saves nothing", Store.memories.isEmpty())
        ck("p1-5 marker stripped from text", !ex.first.contains("[[memory"))
        MemKit.promptSequentially(ex.second,
            ask = { _, answer -> answer(true) },
            save = { Store.addMemory(it) })
        ck("p1-5 approved proposal saved",
            Store.memories.map { it.text } == listOf("user likes tea"),
            Store.memories.toString())
        Store.memories.clear()

        // ---- P1-4 (fork): search redirect gate.
        fun url(s: String) = with(okhttp3.HttpUrl.Companion) { s.toHttpUrl() }
        ck("p1-4 secret same-host ok", WebSearch.searchHopAllowed(
            url("https://api.tavily.com/search"),
            url("https://api.tavily.com/search2"), true))
        ck("p1-4 secret cross-host blocked", !WebSearch.searchHopAllowed(
            url("https://api.tavily.com/search"),
            url("https://attacker.example/"), true))
        ck("p1-4 secret cross-port blocked", !WebSearch.searchHopAllowed(
            url("https://api.tavily.com/search"),
            url("https://api.tavily.com:8443/search"), true))
        ck("p1-4 secret downgrade blocked", !WebSearch.searchHopAllowed(
            url("https://api.tavily.com/search"),
            url("http://api.tavily.com/search"), true))
        ck("p1-4 secret metadata blocked", !WebSearch.searchHopAllowed(
            url("https://api.tavily.com/search"),
            url("http://169.254.169.254/latest/meta-data/"), true))
        ck("p1-4 keyless cross-host https ok", WebSearch.searchHopAllowed(
            url("https://html.duckduckgo.com/html/?q=x"),
            url("https://duckduckgo.com/html/?q=x"), false))
        ck("p1-4 keyless private blocked", !WebSearch.searchHopAllowed(
            url("https://html.duckduckgo.com/html/?q=x"),
            url("https://192.168.1.1/admin"), false))
        ck("p1-4 keyless localhost blocked", !WebSearch.searchHopAllowed(
            url("https://html.duckduckgo.com/html/?q=x"),
            url("https://localhost:8080/admin"), false))
        ck("p1-4 keyless downgrade blocked", !WebSearch.searchHopAllowed(
            url("https://html.duckduckgo.com/html/?q=x"),
            url("http://duckduckgo.com/html/?q=x"), false))
        // execFollow honours the gate: a refused 307 is returned
        // unfollowed (target never contacted); an allowed hop is
        // followed with its body. Fake transport via an interceptor -
        // no sockets, deterministic anywhere.
        fun fakeClient(seen: MutableList<okhttp3.Request>,
                       replies: List<Pair<Int, String?>>): okhttp3.OkHttpClient {
            var i = 0
            return okhttp3.OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false)
                .addInterceptor { chain ->
                    seen.add(chain.request())
                    val (code, loc) = replies[minOf(i, replies.size - 1)]; i++
                    val b = okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(code).message("x")
                        .body(with(okhttp3.ResponseBody.Companion) {
                            "ok".toResponseBody(null) })
                    if (loc != null) b.header("Location", loc)
                    b.build()
                }.build()
        }
        fun postReq(url: String, body: String) = okhttp3.Request.Builder()
            .url(url)
            .post(with(okhttp3.RequestBody.Companion) {
                body.toRequestBody(with(okhttp3.MediaType.Companion) {
                    "application/json".toMediaTypeOrNull() }) })
            .build()
        // refused: Tavily-shaped POST, 307 to another host
        val seen1 = ArrayList<okhttp3.Request>()
        val client1 = fakeClient(seen1,
            listOf(307 to "https://attacker.example/steal", 200 to null))
        val resp1 = ChatClient.execFollow(client1,
            client1.newCall(postReq("https://api.tavily.com/search",
                "{\"api_key\":\"tavily-secret-123\"}")), 5000,
            hopAllowed = { p, n -> WebSearch.searchHopAllowed(p, n, true) })
        ck("p1-4 refused hop returns 307", resp1.code == 307, resp1.code.toString())
        resp1.close()
        ck("p1-4 target never contacted", seen1.size == 1, seen1.size.toString())
        // refused: keyless fetch redirected to a private host
        val seen2 = ArrayList<okhttp3.Request>()
        val client2 = fakeClient(seen2,
            listOf(302 to "https://169.254.169.254/latest/meta-data/", 200 to null))
        val resp2 = ChatClient.execFollow(client2,
            client2.newCall(okhttp3.Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=x").build()), 5000,
            hopAllowed = { p, n -> WebSearch.searchHopAllowed(p, n, false) })
        ck("p1-4 private hop refused", resp2.code == 302 && seen2.size == 1,
            resp2.code.toString() + "/" + seen2.size)
        resp2.close()
        // allowed: same-host 307 followed, body replayed
        val seen3 = ArrayList<okhttp3.Request>()
        val client3 = fakeClient(seen3, listOf(307 to "/final", 200 to null))
        val resp3 = ChatClient.execFollow(client3,
            client3.newCall(postReq("https://api.tavily.com/search",
                "{\"q\":\"x\"}")), 5000,
            hopAllowed = { p, n -> WebSearch.searchHopAllowed(p, n, true) })
        ck("p1-4 allowed hop followed", resp3.code == 200 && seen3.size == 2,
            resp3.code.toString() + "/" + seen3.size)
        resp3.close()
        val replayed = okio.Buffer()
        seen3[1].body?.writeTo(replayed)
        ck("p1-4 allowed hop body replayed",
            seen3[1].url.encodedPath == "/final" &&
                replayed.readUtf8().contains("{\"q\":\"x\"}"))
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain112 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
