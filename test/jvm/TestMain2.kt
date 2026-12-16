package bd.desertfox.lightchat

var p2 = 0; var f2 = 0
fun check2(name: String, cond: Boolean, extra: String = "") {
    if (cond) { p2++; println("PASS  $name") } else { f2++; println("FAIL  $name  $extra") }
}

fun main() {
    // Bug hunt: clear the shared mock counts file so the count check sees
    // only this run's upstream requests.
    java.io.File("/tmp/mockcount").delete()
    val bad = Provider("bad", "KiloMock", "http://127.0.0.1:8931/bad/v1", "badkey", mutableListOf("m1", "m2", "m3"))
    val good = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk", mutableListOf("g1"))
    val hist = listOf(Msg("user", "hi", System.currentTimeMillis()))

    // A: only the broken-key provider — exactly one attempt, clear key error
    Store.providers.clear(); Store.providers.add(bad)
    var errA = ""; var swA = 0; var doneA = false
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = {},
        onSwitch = { swA++ }, onDone = { _, _ -> doneA = true }, onError = { m, _ -> errA = m })
    check2("A: one attempt only", !doneA && swA == 0, "sw=$swA done=$doneA")
    check2("A: key error is clear", errA.contains("API key is missing or invalid") && errA.contains("KiloMock"), "err=$errA")

    // B: bad key + healthy provider — switch announced once, real streamed reply
    Router.reset(); Store.providers.add(good)
    var replyB = ""; var noteB = ""; var errB = ""; var swB = 0
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { replyB += it },
        onSwitch = { noteB = it; swB++ }, onDone = { full, _ -> replyB = full },
        onError = { m, _ -> errB = m })
    check2("B: one switch to the good provider", swB == 1 && noteB.contains("Good"), "sw=$swB note=$noteB")
    check2("B: streamed reply hello", replyB == "hello" && errB.isEmpty(), "reply=$replyB err=$errB")

    // C: cooldown persists within the process — bad provider skipped silently
    var swC = 0; var errC = ""; var replyC = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { replyC += it },
        onSwitch = { swC++ }, onDone = { full, _ -> replyC = full }, onError = { m, _ -> errC = m })
    check2("C: cooled provider skipped, good serves again", errC.isEmpty() && swC == 0 && replyC == "hello", "err=$errC sw=$swC")

    val counts = java.io.File("/tmp/mockcount").readText().lines().filter { it.isNotBlank() }
    check2("upstream request count bad=2 good=2", counts.count { it == "bad" } == 2 && counts.count { it == "good" } == 2, counts.toString())
    println("RESULT2 pass=$p2 fail=$f2")
    // Recheck P2 (Muse, Dec 16): counted failures must fail CI —
    // this suite used to exit 0 however many checks failed.
    if (f2 > 0) kotlin.system.exitProcess(1)
}
