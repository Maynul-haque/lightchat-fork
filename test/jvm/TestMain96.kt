package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain96 — Muse residual C22 r5 (Dec 16): whole-round latency and the
 *  token-estimate floor. A candidate whose first key is refused slowly and
 *  whose second key answers a 2-char reply with no usage figure must
 *  record the WHOLE round's latency (first key included) and 1 token,
 *  not the last key's latency and 0 tokens. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // Estimate floor: empty stays 0, any non-empty text is at least 1.
    ck("c22r5.1 estTokens floor",
        ChatClient.estTokens(0) == 0 && ChatClient.estTokens(1) == 1 &&
            ChatClient.estTokens(3) == 1 && ChatClient.estTokens(4) == 1 &&
            ChatClient.estTokens(8) == 2 && ChatClient.estTokens(41) == 10)

    // Production shape: embedded provider, key 1 refused after 450 ms,
    // key 2 answers "hi" at once with no usage chunk.
    val server = com.sun.net.httpserver.HttpServer.create(
        java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/chat/completions") { ex ->
        val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
        ex.requestBody.readBytes()
        if (auth.contains("k-bad96")) {
            Thread.sleep(450)
            val b = """{"error":{"message":"invalid api key"}}""".toByteArray()
            ex.responseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(401, b.size.toLong())
            ex.responseBody.write(b)
        } else {
            val b = ("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}," +
                "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray()
            ex.responseHeaders.set("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.write(b)
        }
        ex.close()
    }
    server.start()
    try {
        Router.reset()
        Store.providers.clear()
        synchronized(Store.events) { Store.events.clear() }
        val prov = Provider("c22r5", "C22R5",
            "http://127.0.0.1:" + server.address.port + "/v1", "k-bad96",
            mutableListOf("m1"))
        prov.keys.add("k-good96")
        prov.syncKeyUsage()
        Store.providers.add(prov)
        var doneText: String? = null
        var errText: String? = null
        ChatClient.streamAuto(prov, "m1", true, "sys",
            listOf(Msg("user", "hi", 1L)), StopFlag(),
            onDelta = {}, onSwitch = {},
            onDone = { full, _ -> doneText = full },
            onError = { m, _ -> errText = m })
        ck("c22r5.2 second key served", doneText == "hi" && errText == null,
            "done=$doneText err=$errText")
        val ev = synchronized(Store.events) { Store.events.lastOrNull() }
        ck("c22r5.3 usage event ok", ev != null && ev.ok, "$ev")
        ck("c22r5.4 latency covers the refused first key (>=350ms)",
            ev != null && ev.latMs >= 350L, "lat=" + (ev?.latMs ?: -1L))
        ck("c22r5.5 short reply records 1 token, not 0",
            ev != null && ev.tokens == 1, "tok=" + (ev?.tokens ?: -1))
        ck("c22r5.6 stats row carries the same floor + round latency",
            Store.stat(prov.id).tokens == 1 && Store.stat(prov.id).latMs >= 350L,
            "tok=" + Store.stat(prov.id).tokens + " lat=" + Store.stat(prov.id).latMs)
    } finally {
        server.stop(0)
        Store.providers.clear()
        Router.reset()
    }

    println("TestMain96 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
