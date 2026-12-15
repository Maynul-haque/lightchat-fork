package bd.desertfox.lightchat

/** Phase 2 Group F (search/tools): P1-11 timeout threading, P1-12 late race
 *  registrant, P1-13 capped streaming read, P1-14 read_link redirects,
 *  P1-15 tool-result alignment, P1-16 backup validation. */
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.json.JSONArray
import org.json.JSONObject

fun main() {
    var pass = 0; var fail = 0
    fun check(name: String, cond: Boolean, note: String = "") {
        if (cond) pass++ else fail++
        println((if (cond) "PASS " else "FAIL ") + name + (if (note.isNotBlank()) "  $note" else ""))
    }

    // ---------- P1-11: the per-call timeout is threaded, not global ----------
    check("11a shared callTimeoutMs global is gone",
        WebSearch::class.java.declaredFields.none { it.name == "callTimeoutMs" })
    val fetchM = WebSearch::class.java.declaredMethods.first { it.name == "fetch" }
    check("11b fetch takes the timeout as a parameter",
        fetchM.parameterTypes.last() == java.lang.Long.TYPE,
        "params=${fetchM.parameterTypes.size}")
    val rp = WebSearch::class.java.declaredMethods.first { it.name == "runProvider" }
    check("11c runProvider threads the timeout",
        rp.parameterTypes.size == 5 && rp.parameterTypes.last() == java.lang.Long.TYPE)
    check("11d clamp keeps full cap for early attempts", WebSearch.clampTimeout(9_000L) == 6_000L)
    check("11e clamp shrinks a late attempt", WebSearch.clampTimeout(4_000L) == 4_000L)
    check("11f clamp never returns zero", WebSearch.clampTimeout(0L) > 0)

    // ---------- P1-12: a late race registrant is refused, not leaked ----------
    fun newCall() = ChatClient.sharedClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1:9/").build())
    val t1 = System.nanoTime()
    val c1 = newCall()
    WebSearch.registerForTest(t1, c1)
    check("12a registered call counted", WebSearch.registeredCount(t1) == 1)
    WebSearch.cancelRace(t1)
    check("12b cancelRace cancels the calls", c1.isCanceled())
    check("12c cancelRace clears the map", WebSearch.registeredCount(t1) == 0)
    // the fix: a call registering AFTER the race was decided
    val late = newCall()
    WebSearch.registerForTest(t1, late)
    check("12d late registrant cancelled on register", late.isCanceled())
    check("12e late registrant not stored", WebSearch.registeredCount(t1) == 0)
    // a brand-new race still registers normally
    val t2 = System.nanoTime()
    val fresh = newCall()
    WebSearch.registerForTest(t2, fresh)
    check("12f new token registers normally", WebSearch.registeredCount(t2) == 1 && !fresh.isCanceled())
    WebSearch.cancelRace(t2)

    // ---------- P1-13: capped streaming read ----------
    fun resp(body: okhttp3.ResponseBody?): okhttp3.Response =
        okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("http://localhost/t").build())
            .protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
            .body(body).build()
    fun strBody(s: String) = okhttp3.ResponseBody.create("text/plain".toMediaTypeOrNull(), s)
    check("13a in-cap body reads identically",
        Net.cappedString(resp(strBody("hello")), 512 * 1024) == "hello")
    check("13b over-cap body refused (no truncation)",
        Net.cappedString(resp(strBody("abcdef")), 3) == null)
    check("13c over-cap body truncates when asked",
        Net.cappedString(resp(strBody("abcdef")), 3, truncateToEnd = true) == "abc")
    check("13d absent body returns null",
        Net.cappedString(resp(null), 512 * 1024) == null)
    val big = okio.Buffer()
    val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
    for (i in 0 until 160) big.write(chunk) // 10 MB streamed in chunks
    val bigBody = okhttp3.ResponseBody.create(
        "application/octet-stream".toMediaTypeOrNull(), big.size, big)
    val t0 = System.currentTimeMillis()
    val over = Net.cappedString(resp(bigBody), 1024 * 1024)
    check("13e 10 MB body aborted at the 1 MB cap", over == null,
        "took " + (System.currentTimeMillis() - t0) + " ms")
    val big2src = okio.Buffer()
    for (i in 0 until 160) big2src.write(chunk)
    val big2 = okhttp3.ResponseBody.create(
        "application/octet-stream".toMediaTypeOrNull(), big2src.size, big2src)
    val trunc = Net.cappedString(resp(big2), 1024 * 1024, truncateToEnd = true)
    check("13f truncated read is exactly the cap", trunc != null && trunc.length == 1024 * 1024)

    // ---------- P1-14: read_link redirect following + per-hop gate ----------
    check("14a 301 + relative location resolves",
        ToolKit.redirectTarget("https://a.example/x", 301, "/y") == "https://a.example/y")
    check("14b 308 keeps the absolute target",
        ToolKit.redirectTarget("https://a.example/x", 308, "https://b.example/z") == "https://b.example/z")
    check("14c 303 + relative dotdot resolves",
        ToolKit.redirectTarget("https://a.example/x/y", 303, "../z") == "https://a.example/z")
    check("14d non-redirect status is not a hop",
        ToolKit.redirectTarget("https://a.example/x", 200, "/y") == null)
    check("14e missing location is not a hop",
        ToolKit.redirectTarget("https://a.example/x", 302, null) == null)
    // a location HttpUrl cannot resolve (a space) is refused...
    check("14f unresolvable location refused",
        ToolKit.redirectTarget("https://a.example/x", 301, "https://exa mple.com/y") == null)
    // ...and any location it does resolve is an absolute http(s) URL the
    // next hop's gate then re-validates, so ":::" cannot smuggle anything in.
    check("14f2 every resolved target is absolute http(s)",
        ToolKit.redirectTarget("https://a.example/x", 301, "::::")
            ?.startsWith("https://") == true)
    check("14g max hops is 5", ToolKit.MAX_REDIRECTS == 5)
    check("14h hop gate refuses loopback", ToolKit.hopGate("http://localhost/x").error != null)
    check("14i hop gate refuses a private literal IP", ToolKit.hopGate("http://10.0.0.1/x").error != null)
    check("14j hop gate refuses a non-http scheme", ToolKit.hopGate("ftp://example.com/x").error != null)
    check("14k hop gate refuses an empty url", ToolKit.hopGate("").error != null)
    check("14l hop gate refuses a hostless url", ToolKit.hopGate("http:///x").error != null)
    check("14m hop gate passes a public host",
        ToolKit.hopGate("https://example.com/").error == null)

    // ---------- P1-15: tool results align 1:1 with calls ----------
    val calls = JSONArray()
        .put(JSONObject().put("id", "call_1").put("type", "function")
            .put("function", JSONObject().put("name", "calculator")
                .put("arguments", JSONObject().put("expression", "1+1").toString())))
        .put("not an object")
        .put(JSONObject().put("id", "call_3").put("type", "function")
            .put("function", JSONObject().put("name", "now").put("arguments", "{}")))
        .put(JSONObject().put("id", "call_4"))
    val (results, labels) = ToolKit.runCalls(calls, gate = ToolKit.ApprovalGate { _, _ -> true })
    check("15a results align 1:1 with calls", results.size == 4,
        "results=${results.size} labels=${labels.length}")
    check("15b malformed slots carry error text",
        results[1].startsWith("error:") && results[3].startsWith("error:"))
    check("15c valid slots executed",
        results[0].contains("2") && results[2].isNotBlank())
    val tail = ToolKit.tailFor(calls, results)
    check("15d one tool message per call", tail.length() == 5,
        "tail=${tail.length()}") // assistant + 4 tool rows
    val ids = (1 until tail.length()).map { tail.getJSONObject(it).optString("tool_call_id") }
    check("15e ids match call order", ids == listOf("call_1", "call_2", "call_3", "call_4"),
        "ids=$ids")
    check("15f content lands under its own id",
        tail.getJSONObject(1).optString("content") == results[0] &&
        tail.getJSONObject(2).optString("content") == results[1])

    // ---------- P1-16: backup structural validation ----------
    fun bk(json: String) = Backup.validateBackup(json)
    check("16a valid empty backup accepted", bk(
        """{"app":"LightChat","backupVersion":1,"config":{"providers":[],"settings":{}},"chats":[]}""") == null)
    check("16b missing chats refused", bk(
        """{"app":"LightChat","config":{"providers":[]}}""")?.startsWith("Invalid backup") == true)
    check("16c empty config refused", bk(
        """{"app":"LightChat","config":{},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16d missing config refused", bk(
        """{"app":"LightChat","chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16e truncated json refused", bk(
        """{"app":"LightChat","config":{"pro""")?.startsWith("Invalid backup") == true)
    check("16f wrong app refused", bk(
        """{"app":"Other","config":{"providers":[]},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16g blank refused", bk("   ")?.startsWith("Invalid backup") == true)
    check("16h non-object provider refused", bk(
        """{"app":"LightChat","config":{"providers":["x"]},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16i non-object chat refused", bk(
        """{"app":"LightChat","config":{"providers":[]},"chats":["x"]}""")?.startsWith("Invalid backup") == true)
    check("16j future version refused", bk(
        """{"app":"LightChat","backupVersion":99,"config":{"providers":[]},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16k valid populated backup accepted", bk(
        """{"app":"LightChat","backupVersion":1,"config":{"providers":[{"id":"p1","name":"p"}]},"chats":[{"id":1,"title":"t"}]}""") == null)
    // Muse residual A6 r2 (Dec 15): blank provider/folder ids are refused
    // now (the old contract pinned tolerance), and a non-array "messages"
    // no longer passes as an empty chat.
    check("16l blank provider id refused", bk(
        """{"app":"LightChat","backupVersion":1,"config":{"providers":[{"name":"p"}]},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16m blank folder id refused", bk(
        """{"app":"LightChat","backupVersion":1,"config":{"providers":[],"folders":[{"id":"","name":"f"}]},"chats":[]}""")?.startsWith("Invalid backup") == true)
    check("16n non-array messages refused", bk(
        """{"app":"LightChat","backupVersion":1,"config":{"providers":[]},"chats":[{"id":"c1","messages":"x"}]}""")?.startsWith("Invalid backup") == true)

    println("TestMain38 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
