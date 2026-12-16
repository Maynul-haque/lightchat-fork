package bd.desertfox.lightchat

var p4 = 0; var f4 = 0
fun check4(name: String, cond: Boolean, extra: String = "") {
    if (cond) { p4++; println("PASS  $name") } else { f4++; println("FAIL  $name  $extra") }
}

fun http4(url: String, method: String, body: String? = null,
          auth: String? = null): Pair<Int, String> {
    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
    c.requestMethod = method
    c.connectTimeout = 5000
    c.readTimeout = 90_000
    if (auth != null) c.setRequestProperty("Authorization", auth)
    if (body != null) { c.doOutput = true; c.getOutputStream().write(body.toByteArray()) }
    val code = c.responseCode
    val text = (if (code < 400) c.inputStream else c.errorStream).bufferedReader().readText()
    return code to text
}

fun main() {
    val hist = listOf(Msg("user", "hi", 0L))

    // G: the ONE strategy — Test-all results float the ready provider first
    // (v1.4.0 removed the thompson/priority/fastest strategies; the chain is
    // now ordered by Store.settings.comboResults: Ready fastest first)
    Router.reset(); Store.stats.clear(); Store.providers.clear()
    Store.settings.comboResults.clear()
    val a = Provider("a", "Alpha", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("ma"))
    val b = Provider("b", "Beta", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("mb"))
    val c2 = Provider("c", "Gamma", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("mc"))
    Store.providers.addAll(listOf(a, b, c2))
    Store.settings.comboResults["b|mb"] = Router.ComboResult(true, false, 300)
    Store.settings.comboResults["c|mc"] = Router.ComboResult(true, false, 5000)
    check4("G: ready-fastest provider floats to the top",
        Router.candidates(a, "ma", true)[1].p.id == "b",
        "got ${Router.candidates(a, "ma", true)[1].p.id}")

    // H: daily quota skips a provider; a new UTC day resets the counter
    b.dailyLimit = 1; b.dailyUsed = 1
    // Bug hunt: v1.2.0 made per-key keyUsed the real quota gate — the test
    // must exhaust the KEY, not just the legacy display counter.
    b.keyUsed[0] = 1
    check4("H: quota-exhausted provider skipped",
        Router.candidates(a, "ma", true).none { it.p.id == "b" })
    b.dailyDay = "2000-01-01"
    val chain2 = Router.candidates(a, "ma", true)
    check4("H: new UTC day resets quota", b.dailyUsed == 0 && chain2.any { it.p.id == "b" },
        "used=${b.dailyDay}/${b.dailyUsed}")

    // I: complete() routes and records stats + daily usage
    Router.reset(); Store.stats.clear(); Store.providers.clear()
    val good = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk", mutableListOf("g1"))
    Store.providers.add(good)
    val (text, err) = ChatClient.complete(good, "g1", "sys", hist)
    check4("I: complete returns the full reply", text == "hello" && err.isEmpty(), "text=$text err=$err")
    val st = Store.stat("good")
    check4("I: stats + quota recorded",
        st.attempts == 1 && st.successes == 1 && st.tokens > 0 && good.dailyUsed == 1,
        "a=${st.attempts} s=${st.successes} t=${st.tokens} q=${good.dailyUsed}")

    // J: LAN server end to end — models, failover chat, Anthropic shape, SSE
    Router.reset(); Store.stats.clear(); Store.providers.clear()
    val bad = Provider("bad", "KiloMock", "http://127.0.0.1:8931/bad/v1", "bk", mutableListOf("m1", "m2", "m3"))
    val good2 = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk", mutableListOf("g1"))
    Store.providers.add(bad); Store.providers.add(good2)
    // Bug hunt: since P0-4 + wishlist item 8 the LAN server never serves
    // without an access key — a blank unified key gets 503/401, which is the
    // intended fail-closed behavior. Set a known key and send it.
    Store.settings.unifiedKey = "lc-test4"
    LanServer.port = 8792
    LanServer.start()
    Thread.sleep(500)
    check4("J: server up", LanServer.isRunning())
    var r = http4("http://127.0.0.1:8792/v1/models", "GET", auth = "Bearer lc-test4")
    check4("J: aggregated models", r.first == 200 && r.second.contains("bad/m1") && r.second.contains("good/g1"),
        r.second.take(120))
    r = http4("http://127.0.0.1:8792/v1/chat/completions", "POST",
        "{\"model\":\"bad/m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", auth = "Bearer lc-test4")
    val content = try {
        org.json.JSONObject(r.second).optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content")
    } catch (e: Exception) { null }
    check4("J: OpenAI chat via failover", r.first == 200 && content == "hello", r.second.take(160))
    r = http4("http://127.0.0.1:8792/v1/messages", "POST",
        "{\"model\":\"good/g1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", auth = "Bearer lc-test4")
    val atext = try {
        org.json.JSONObject(r.second).optJSONArray("content")?.optJSONObject(0)?.optString("text")
    } catch (e: Exception) { null }
    check4("J: Anthropic shape", r.first == 200 && atext == "hello", r.second.take(160))
    val sseConn = java.net.URL("http://127.0.0.1:8792/v1/chat/completions").openConnection() as java.net.HttpURLConnection
    sseConn.requestMethod = "POST"; sseConn.doOutput = true; sseConn.readTimeout = 90_000
    sseConn.setRequestProperty("Authorization", "Bearer lc-test4")
    sseConn.getOutputStream().write(
        "{\"model\":\"good/g1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}".toByteArray())
    val sse = sseConn.inputStream.bufferedReader().readText()
    val assembled = sse.lineSequence()
        .filter { it.startsWith("data: ") && !it.contains("[DONE]") && !it.contains("\"error\"") }
        .mapNotNull { runCatching {
            org.json.JSONObject(it.removePrefix("data: ")).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("delta")?.optString("content")
        }.getOrNull() }
        .joinToString("")
    check4("J: SSE stream assembles the reply", assembled == "hello", sse.take(200))
    check4("J: LAN records routing stats", Store.stat("bad").attempts >= 1, "bad=${Store.stat("bad").attempts}")
    LanServer.stop()
    Thread.sleep(200)
    check4("J: server stops", !LanServer.isRunning())

    println("RESULT4 pass=$p4 fail=$f4")
    // Recheck P2 (Muse, Dec 16): counted failures must fail CI —
    // this suite used to exit 0 however many checks failed.
    if (f4 > 0) kotlin.system.exitProcess(1)
}
