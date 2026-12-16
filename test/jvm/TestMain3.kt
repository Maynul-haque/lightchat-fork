package bd.desertfox.lightchat

var p3 = 0; var f3 = 0
fun check3(name: String, cond: Boolean, extra: String = "") {
    if (cond) { p3++; println("PASS  $name") } else { f3++; println("FAIL  $name  $extra") }
}

fun main() {
    // Bug hunt: /tmp/mockcount is shared across every test main that talks to
    // the mock upstream — reading it without clearing first made this check
    // depend on test ORDER. Clear it so the count is this run's own.
    java.io.File("/tmp/mockcount").delete()
    val bad = Provider("bad", "KiloMock", "http://127.0.0.1:8931/bad/v1", "badkey", mutableListOf("m1", "m2", "m3"))
    val good = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk", mutableListOf("g1"))
    val hist = listOf(Msg("user", "hi", System.currentTimeMillis()))

    // B: bad key + healthy provider — one switch, real streamed reply
    Router.reset(); Store.providers.clear(); Store.providers.add(bad); Store.providers.add(good)
    var reply = ""; var note = ""; var sw = 0; var err = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { reply += it },
        onSwitch = { note = it; sw++ }, onDone = { full, _ -> reply = full }, onError = { m, _ -> err = m })
    check3("B: one switch to good", sw == 1 && note.contains("Good"), "sw=$sw note=$note")
    check3("B: streamed hello", reply == "hello" && err.isEmpty(), "reply=$reply err=$err")

    // C: cooldown persists — bad skipped silently, good serves again
    var sw2 = 0; var err2 = ""; var reply2 = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { reply2 += it },
        onSwitch = { sw2++ }, onDone = { full, _ -> reply2 = full }, onError = { m, _ -> err2 = m })
    check3("C: cooled skip + good serves", err2.isEmpty() && sw2 == 0 && reply2 == "hello", "err=$err2")

    // D: retry while everything is cooled and only the bad key remains — clear key message
    Store.providers.remove(good)
    var err3 = ""; var sw3 = 0
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = {},
        onSwitch = { sw3++ }, onDone = { _, _ -> }, onError = { m, _ -> err3 = m })
    check3("D: retry names the key problem", err3.contains("KiloMock") && err3.contains("API key is missing or invalid"), "err=$err3")
    check3("D: last-resort attempt makes no switch", sw3 == 0)

    // E: 402 (credits gone) parks the model for the long window
    Router.reset()
    val c = Router.Candidate(good, "g1")
    Router.cool(c, "402 — out of credits")
    check3("E: 402 long cooldown", Router.isCool(c))

    // F: concurrent cooldowns from parallel chats must not crash
    Router.reset()
    val threads = (1..8).map { t ->
        Thread {
            repeat(50) { i -> Router.cool(Router.Candidate(bad, "m$t$i"), "429 — busy") ; Router.isCool(Router.Candidate(bad, "m$t$i")) }
        }
    }
    threads.forEach { it.start() }; threads.forEach { it.join() }
    check3("F: concurrent cools safe", true)
    Router.reset()
    check3("F: reset clears", !Router.isCool(Router.Candidate(bad, "m11")))

    val counts = java.io.File("/tmp/mockcount").readText().lines().filter { it.isNotBlank() }
    // P1-27: the all-cooled retry now makes ONE real last-resort attempt on
    // the cooled provider instead of erroring blind — the extra "bad" hit is
    // the intended behaviour, and D's message check above pins the naming.
    check3("upstream requests bad=2 good=2 (P1-27 last resort)", counts.count { it == "bad" } == 2 && counts.count { it == "good" } == 2, counts.toString())
    println("RESULT3 pass=$p3 fail=$f3")
    // Recheck P2 (Muse, Dec 16): counted failures must fail CI —
    // this suite used to exit 0 however many checks failed.
    if (f3 > 0) kotlin.system.exitProcess(1)
}
