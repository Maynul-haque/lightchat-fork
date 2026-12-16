package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONArray

/** TestMain89 — group-6 (Dec 15): C17 r3 secret masking — configured
 *  secrets beyond provider keys (the search provider keys, the LAN unified
 *  key, per-client LAN keys, provider custom-header values, and the fork's MCP auth header values) are
 *  masked like provider keys; bare secret= / client_secret= assignments,
 *  single-quoted credential values, base64url '+'/'/'/'=' inside values and
 *  short JWTs no longer leak; the password= value class stops at structural
 *  characters instead of swallowing the rest of the line. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    val savedUnified = Store.settings.unifiedKey
    val savedBrave = Store.settings.searchBraveKey
    val savedSerper = Store.settings.searchSerperKey
    val savedExa = Store.settings.searchExaKey
    try {
        // ---- C17 r3 (1): configured secrets beyond provider keys are
        // masked wherever a trace line carries them, prefix or not.
        Store.settings.unifiedKey = "lc-unified0000000000000000"
        Store.settings.searchBraveKey = "BSABRAVE1234567890abcd"
        Store.settings.searchSerperKey = "SPRSERPER1234567890ab"
        Store.settings.clientKeys.clear()
        Store.settings.clientKeys.add(ClientKey("c1", "Laptop", "lc-client1111111111111111", 1L))
        Store.providers.add(Provider("t89", "T89", "https://x/v1", "", ArrayList())
            .apply { customHeaders["X-Provider-Token"] = "HDRCUSTOMSECRET123456" })
        Store.settings.mcpServers.add(McpServer("m1", "S", "https://m", true, "Authorization", "MCPHEADERVAL1234567"))
        val r1 = TraceLog.redact("checking lc-unified0000000000000000 now")
        ck("c17: unifiedKey masked bare", !r1.contains("lc-unified0000000000000000"), r1)
        val r2 = TraceLog.redact("brave cfg BSABRAVE1234567890abcd end")
        ck("c17: searchBraveKey masked", !r2.contains("BSABRAVE1234567890abcd"), r2)
        val r3 = TraceLog.redact("serper cfg SPRSERPER1234567890ab end")
        ck("c17: searchSerperKey masked", !r3.contains("SPRSERPER1234567890ab"), r3)
        val r4 = TraceLog.redact("client lc-client1111111111111111 call")
        ck("c17: LAN client key masked", !r4.contains("lc-client1111111111111111"), r4)
        val r5 = TraceLog.redact("header HDRCUSTOMSECRET123456 sent")
        ck("c17: customHeader value masked", !r5.contains("HDRCUSTOMSECRET123456"), r5)
        val rm = TraceLog.redact("mcp MCPHEADERVAL1234567 call")
        ck("c17: MCP auth header value masked", !rm.contains("MCPHEADERVAL1234567"), rm)

        // ---- C17 r3 (2): bare secret= / client_secret= assignments leak no more
        val r6 = TraceLog.redact("config secret=abcdef123456 loaded")
        ck("c17: secret= masked", !r6.contains("abcdef123456"), r6)
        val r7 = TraceLog.redact("oauth client_secret=zzzz9999yyyy8888 sent")
        ck("c17: client_secret= masked", !r7.contains("zzzz9999yyyy8888"), r7)
        val r8 = TraceLog.redact("json \"client_secret\": \"wxy87654abcd\" end")
        ck("c17: quoted client_secret masked", !r8.contains("wxy87654abcd"), r8)

        // ---- C17 r3 (3): single-quoted credential values
        val r9 = TraceLog.redact("header key='abcdef123456' accepted")
        ck("c17: single-quoted key masked", !r9.contains("abcdef123456"), r9)
        val r10 = TraceLog.redact("field secret='zzz999888777' ok")
        ck("c17: single-quoted secret masked", !r10.contains("zzz999888777"), r10)

        // ---- C17 r3 (4): base64url '+' inside values no longer splits the mask
        val r11 = TraceLog.redact("query token=abcd1234+efgh5678 done")
        ck("c17: plus in token value masked", !r11.contains("abcd1234"), r11)
        val r12 = TraceLog.redact("query key=abcd1234/efgh5678 done")
        ck("c17: slash in key value masked", !r12.contains("abcd1234"), r12)

        // ---- C17 r3 (5): short JWT (two segments, short parts) masked
        val r13 = TraceLog.redact("auth eyJhbGciOi.abcd next")
        ck("c17: short JWT masked", !r13.contains("eyJhbGciOi"), r13)
        val r14 = TraceLog.redact("auth eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.sig part")
        ck("c17: full JWT still masked", !r14.contains("eyJhbGciOiJIUzI1NiJ9"), r14)

        // ---- C17 r3 (6): password= value stops at structural characters —
        // the next query parameter survives (was swallowed by \S before).
        val r15 = TraceLog.redact("login password=abc123&user=bob failed")
        ck("c17: password masked", !r15.contains("abc123"), r15)
        ck("c17: password stops at &", r15.contains("user=bob"), r15)
        val r16 = TraceLog.redact("form password=\"hunter22\" ok")
        ck("c17: quoted password value masked", !r16.contains("hunter22"), r16)

        // ---- C17 r4 (round-3 residue): quoted variants of the bare
        // assignment, comma-stopped password values, 4-segment JWTs and
        // short configured secrets.
        val r20 = TraceLog.redact("oauth client_secret='qqq888777666' sent")
        ck("c17: single-quoted client_secret masked", !r20.contains("qqq888777666"), r20)
        val r21 = TraceLog.redact("body 'client_secret':'rrr777666555' end")
        ck("c17: single-quoted JSON client_secret masked", !r21.contains("rrr777666555"), r21)
        val r22 = TraceLog.redact("json secret:\"sss666555444\" end")
        ck("c17: bare secret with quoted value masked", !r22.contains("sss666555444"), r22)
        val r23 = TraceLog.redact("cfg secret=abc!xyz999 ok")
        ck("c17: punctuation in secret value masked", !r23.contains("abc!xyz999"), r23)
        val r24 = TraceLog.redact("form password=abcdef,user=bob failed")
        ck("c17: password stops at comma", !r24.contains("abcdef,user") && !r24.contains("abcdef") && r24.contains("user=bob"), r24)
        val r25 = TraceLog.redact("jwe eyJaa.ee.xx.yy end")
        ck("c17: 4-segment JWT masked", !r25.contains("eyJaa"), r25)
        Store.settings.searchExaKey = "exa5"
        val r26 = TraceLog.redact("cfg exa5 in line")
        ck("c17: short configured secret masked", !r26.contains("exa5"), r26)

        // ---- sanity: the older masks still hold
        val r17 = TraceLog.redact("boom near sk-abcdefgh12345678 end")
        ck("c17: sk- still masked", !r17.contains("sk-abcdefgh12345678"), r17)
        val r18 = TraceLog.redact("auth Bearer abc123def456ghi failed")
        ck("c17: Bearer still masked", !r18.contains("abc123def456ghi"), r18)
    } finally {
        Store.settings.unifiedKey = savedUnified
        Store.settings.searchBraveKey = savedBrave
        Store.settings.searchSerperKey = savedSerper
        Store.settings.searchExaKey = savedExa
        Store.settings.clientKeys.clear()
        Store.providers.clear()
        Store.settings.mcpServers.clear()
    }


        // ---- C22 r3: a tool round's stats row carries the round's real
        // latency and token figure (the provider's usage total when a usage
        // chunk arrived), and the round counts its quota — the zero/zero row
        // and the stop-gated noteUse are gone.
        Router.reset()
        Store.providers.clear()
        synchronized(Store.events) { Store.events.clear() }
        val tprov = Provider("c22a", "C22Tool", "http://127.0.0.1:8931/tool/v1", "k22", mutableListOf("m1"))
        Store.providers.add(tprov)
        var tcalls: JSONArray? = null
        val hist22 = listOf(Msg("user", "hi", 1L))
        ChatClient.streamAuto(tprov, "m1", true, "sys", hist22, StopFlag(), onDelta = {}, onSwitch = {},
            onDone = { _, _ -> }, onError = { m, _ -> },
            tools = JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"parameters\":{}}}]"),
            onToolCalls = { tcalls = it })
        ck("c22: tool round dispatched", tcalls != null && tcalls!!.length() == 1, "calls=$tcalls")
        val lastEv = synchronized(Store.events) { Store.events.lastOrNull() }
        ck("c22: usage event carries tokens", lastEv != null && lastEv!!.ok && lastEv.tokens == 42, "$lastEv")
        ck("c22: usage event latency > 0", lastEv != null && lastEv.latMs > 0L, "lat=" + (lastEv?.latMs ?: -1L))
        ck("c22: tool round quota counted", tprov.dailyUsed >= 1, "daily=" + tprov.dailyUsed)
        ck("c22: stats row tokens", Store.stat(tprov.id).tokens == 42, "st=" + Store.stat(tprov.id).tokens)
        ck("c22: stats row latency", Store.stat(tprov.id).latMs > 0L, "stlat=" + Store.stat(tprov.id).latMs)

        // no-usage JSON tool round: the estimate stands in for the missing total
        synchronized(Store.events) { Store.events.clear() }
        Router.reset()
        Store.providers.clear()
        val jp = Provider("c22b", "C22Json", "http://127.0.0.1:8931/jsontool/v1", "k22", mutableListOf("m1"))
        Store.providers.add(jp)
        var tc2: JSONArray? = null
        ChatClient.streamAuto(jp, "m1", true, "sys", hist22, StopFlag(), onDelta = {}, onSwitch = {},
            onDone = { _, _ -> }, onError = { m, _ -> },
            tools = JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"parameters\":{}}}]"),
            onToolCalls = { tc2 = it })
        val ev2 = synchronized(Store.events) { Store.events.lastOrNull() }
        ck("c22: json tool round dispatched", tc2 != null && tc2!!.length() == 1, "calls=$tc2")
        ck("c22: estimate tokens > 0", ev2 != null && ev2!!.ok && ev2.tokens > 0 && ev2.tokens != 42, "$ev2")

        // ---- C22 r4 (a): a round with no tool handler records a failure,
        // never a success followed by the error callback.
        Router.reset()
        Store.providers.clear()
        synchronized(Store.events) { Store.events.clear() }
        val nprov = Provider("c22d", "C22NoH", "http://127.0.0.1:8931/tool/v1", "k22", mutableListOf("m1"))
        Store.providers.add(nprov)
        var noH: Pair<String, String>? = null
        ChatClient.streamAuto(nprov, "m1", true, "sys", hist22, StopFlag(), onDelta = {}, onSwitch = {},
            onDone = { _, _ -> }, onError = { m, p -> noH = m to p },
            tools = JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"parameters\":{}}}]"))
        val ev3 = synchronized(Store.events) { Store.events.lastOrNull() }
        ck("c22: no-handler round errors", noH?.first?.contains("tools are unavailable") == true, "$noH")
        ck("c22: no-handler round not success", ev3 != null && !ev3!!.ok, "$ev3")
        ck("c22: no-handler attempt counted", Store.stat(nprov.id).attempts >= 1, "at=" + Store.stat(nprov.id).attempts)
        ck("c22: no-handler no success tokens", Store.stat(nprov.id).tokens == 0, "st=" + Store.stat(nprov.id).tokens)
        ck("c22: no-handler quota counted", nprov.dailyUsed >= 1, "daily=" + nprov.dailyUsed)

        // ---- C22 r4 (b): a stopped stream records neither a success row nor
        // a usage event nor the served-combo writes — the quota it spent
        // still counts.
        Router.reset()
        Store.providers.clear()
        synchronized(Store.events) { Store.events.clear() }
        val sprov = Provider("c22e", "C22Stop", "http://127.0.0.1:8931/slow/v1", "k22", mutableListOf("m1"))
        Store.providers.add(sprov)
        val beforeServed = ChatClient.lastServed
        val beforeSwitched = ChatClient.lastSwitched
        var sinkCalls = 0
        var ended = false
        val sflag = StopFlag()
        val th = Thread {
            ChatClient.streamAuto(sprov, "m1", true, "sys", hist22, sflag, onDelta = {}, onSwitch = {},
                onDone = { _, _ -> ended = true }, onError = { _, _ -> ended = true },
                servedSink = { _, _, _ -> sinkCalls++ })
        }
        th.start()
        Thread.sleep(700)
        sflag.stop.set(true)
        th.join(15000)
        ck("c22: stopped stream ended", ended, "")
        ck("c22: stopped stream no success row", Store.stat(sprov.id).tokens == 0, "st=" + Store.stat(sprov.id).tokens)
        ck("c22: stopped stream no usage event", synchronized(Store.events) { Store.events.none { it.ok } }, "n=" + synchronized(Store.events) { Store.events.size })
        ck("c22: stopped stream quota counted", sprov.dailyUsed >= 1, "daily=" + sprov.dailyUsed)
        ck("c22: stopped stream no served write", ChatClient.lastServed == beforeServed && ChatClient.lastSwitched == beforeSwitched, "served=" + ChatClient.lastServed)
        ck("c22: stopped stream no sink call", sinkCalls == 0, "sink=" + sinkCalls)

        // ---- C22 r4 (c): a Responses plain-JSON tool round reads the body's
        // usage BEFORE dispatching, so the real total rides out, not the
        // text-length estimate.
        Router.reset()
        Store.providers.clear()
        synchronized(Store.events) { Store.events.clear() }
        val rprov = Provider("c22f", "C22RJ", "http://127.0.0.1:8931/rjtool/v1", "k22", mutableListOf("m1"))
            .apply { agentMode = "codex" }
        Store.providers.add(rprov)
        var tc3: JSONArray? = null
        ChatClient.streamAuto(rprov, "m1", true, "sys", hist22, StopFlag(), onDelta = {}, onSwitch = {},
            onDone = { _, _ -> }, onError = { _, _ -> },
            promptTools = true,
            onToolCalls = { tc3 = it })
        val ev4 = synchronized(Store.events) { Store.events.lastOrNull() }
        ck("c22: responses json tool dispatched", tc3 != null && tc3!!.length() == 1, "calls=$tc3")
        ck("c22: responses json usage not estimate", ev4 != null && ev4!!.ok && ev4.tokens == 77, "$ev4")

    println("TestMain89 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
