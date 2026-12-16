package bd.desertfox.lightchat

/** P1 items 4, 5 and 6: the overall search budget, race-mode loser
 *  cancellation and the hardened DuckDuckGo parser. */
fun main() {
    var pass = 0; var fail = 0
    fun check(name: String, cond: Boolean, note: String = "") {
        if (cond) pass++ else fail++
        println((if (cond) "PASS " else "FAIL ") + name + (if (note.isNotBlank()) "  $note" else ""))
    }

    // Item 4: the budget lives inside the promised 12-15 s window and the
    // clamp a late attempt gets behaves.
    check("budget inside 12-15s", WebSearch.BUDGET_MS in 12_000..15_000,
        "budget=" + WebSearch.BUDGET_MS)
    check("clamp keeps full cap for early attempts", WebSearch.clampTimeout(9_000L) == 6_000L)
    check("clamp shrinks a late attempt", WebSearch.clampTimeout(4_000L) == 4_000L)
    check("clamp never returns zero", WebSearch.clampTimeout(0L) > 0)

    // Item 6: challenge detection.
    check("challenge page detected", WebSearch.isChallenge(
        "<html>Unfortunately, bots use DuckDuckGo too. Please complete the captcha</html>"))
    check("verify-you-are-human detected", WebSearch.isChallenge("<p>Verify you are human</p>"))
    check("clean page not a challenge", !WebSearch.isChallenge(
        "<html><a class=\"result__a\" href=\"https://x.com\">x</a></html>"))

    // Item 6: tolerant parsing — classes gone, attribute order changed.
    val fallback = WebSearch.parse(
        "<div><a href=\"https://example.com/page\" class=\"weird\">Example page</a>" +
        "<a href=\"https://other.org/doc\">Other doc</a></div>")
    check("generic fallback finds links without ddg classes", fallback.size == 2,
        "got ${fallback.size}")
    check("fallback skips duckduckgo hosts", WebSearch.parse(
        "<a href=\"https://duckduckgo.com/y.js\">ad</a>").isEmpty())
    check("empty page parses empty", WebSearch.parse("").isEmpty())

    // Item 5: the race registry cancels registered in-flight calls.
    val call = ChatClient.sharedClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1:9/").build())
    val token = System.nanoTime()
    WebSearch.registerForTest(token, call)
    WebSearch.cancelRace(token)
    check("race cancel marks the call cancelled", call.isCanceled())
    check("cancelRace clears the registry", WebSearch.registeredCount(token) == 0)

    // B79: a call registered AFTER its token was closed is cancelled at
    // once — the narrow window where a leg starts after the search gave up.
    val call2 = ChatClient.apiClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1:9/").build())
    val token2 = System.nanoTime()
    WebSearch.cancelRace(token2)
    WebSearch.registerForTest(token2, call2)
    check("b79: a call registered after the close is cancelled", call2.isCanceled())
    check("b79: a closed token holds no live calls", WebSearch.registeredCount(token2) == 0)

    // B79: execFollow publishes every redirect hop through onHop — the
    // hook WebSearch.fetch uses to swap the cancellation registry onto the
    // hop that is actually running.
    val srv = java.net.ServerSocket(0)
    val port = srv.localPort
    val th = Thread {
        try {
            val s1 = srv.accept()
            val br = java.io.BufferedReader(java.io.InputStreamReader(s1.getInputStream()))
            var line = br.readLine()
            while (!line.isNullOrEmpty()) line = br.readLine()
            s1.getOutputStream().write(
                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/b\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
            s1.getOutputStream().flush(); s1.close()
            val s2 = srv.accept()
            val br2 = java.io.BufferedReader(java.io.InputStreamReader(s2.getInputStream()))
            var l2 = br2.readLine()
            while (!l2.isNullOrEmpty()) l2 = br2.readLine()
            val body = "ok".toByteArray()
            s2.getOutputStream().write(
                ("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + body.size + "\r\n\r\n").toByteArray())
            s2.getOutputStream().write(body)
            s2.getOutputStream().flush(); s2.close()
        } catch (_: Exception) {}
    }
    th.isDaemon = true; th.start()
    val hops = ArrayList<okhttp3.Call>()
    val first = ChatClient.apiClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1:$port/a").build())
    val resp = ChatClient.execFollow(ChatClient.apiClient(), first, 5000L,
        onHop = { hops.add(it) })
    val bodyTxt = try { resp.body?.string() ?: "" } finally { resp.close() }
    check("b79: execFollow lands on 200 after the hop", resp.code == 200 && bodyTxt == "ok")
    check("b79: execFollow published the hop call", hops.size == 1)
    srv.close()

    println("TestMain19 TOTAL: $pass PASS, $fail FAIL")
    // Item 5: a FAILing suite must fail CI, not just print it.
    if (fail > 0) kotlin.system.exitProcess(1)
}
