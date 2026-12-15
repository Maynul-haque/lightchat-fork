package bd.desertfox.lightchat

import java.util.concurrent.CountDownLatch

/** Muse residual C22 (Stats): a tool round consumes real upstream quota
 *  (noteUse now fires there too), a user-stopped stream records neither
 *  success nor tokens/latency/usage, and the Stats counters are written
 *  from several threads (chat worker, LAN server threads) through
 *  synchronized mutators so concurrent streams can't lose updates. The
 *  chat UI's log line and toolbar note read THIS conversation's servedSink
 *  record instead of the process-wide global (device-side, code review). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // Stats mutators: semantics (attempt, success with tokens+latency,
    // tool-round success with neither, rolling latency).
    val s = Stats()
    s.addAttempt()
    s.addSuccess(120, 800L)
    s.addSuccess(0, 0L)
    s.addSuccess(80, 1200L)
    ck("stats semantics", s.attempts == 1 && s.successes == 3 && s.tokens == 200 &&
        s.latMs == 1000L && s.lastTouched > 0)

    // Stats mutators: concurrent streams must not lose updates.
    val rs = Stats()
    val threads = 4
    val per = 2000
    val latch = CountDownLatch(threads)
    (0 until threads).map {
        Thread {
            try { repeat(per) { rs.addSuccess(1, 0L); rs.addAttempt() } }
            finally { latch.countDown() }
        }
    }.forEach { it.start() }
    latch.await()
    ck("stats race-free (4 threads x 2000)", rs.successes == threads * per &&
        rs.tokens == threads * per && rs.attempts == threads * per)

    // Router.noteUse: quota counts per round and per key; an out-of-range or
    // negative key index is daily-only.
    val p = Provider("tp", "T", "https://t.example/v1", "k", mutableListOf("m"))
    p.keys.addAll(listOf("k1", "k2"))
    val cand = Router.Candidate(p, "m")
    Router.noteUse(cand, 0)
    ck("noteUse counts daily + key quota", p.dailyUsed == 1 && p.keyUsed.size == 3 &&
        p.keyUsed[0] == 1 && p.keyUsed[1] == 0 && p.keyUsed[2] == 0 &&
        p.keyDay[0].length == 10,
        "dailyUsed=" + p.dailyUsed + " keyUsed=" + p.keyUsed + " keyDay=" + p.keyDay +
        " keys=" + p.keys + " today=" + Router.todayUTC())
    Router.noteUse(cand, 9)
    ck("noteUse out-of-range key is daily-only", p.dailyUsed == 2 && p.keyUsed[0] == 1)
    Router.noteUse(cand, -1)
    ck("noteUse negative key is daily-only", p.dailyUsed == 3 && p.keyUsed[0] == 1)

    println("TestMain70 TOTAL: $total PASS ${total - fails} FAIL $fails")
    if (fails > 0) kotlin.system.exitProcess(1)
}
