package bd.desertfox.lightchat

import kotlin.system.exitProcess
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** TestMain98 — Muse residual A19 r3 (Dec 16): the watchdog
 *  first-response decision is a CAS claim. Exactly one of {first
 *  response, timeout} wins; the losing side cannot flip the outcome,
 *  cancel a healthy stream, or stamp timedOut after a disarm. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun call(): okhttp3.Call = okhttp3.OkHttpClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1:9/").build())

    // Response wins first: the watchdog claim must lose, timedOut stays
    // false, and the live call is not cancelled.
    run {
        val firstResp = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val flag = StopFlag()
        val mine = AtomicReference<okhttp3.Call?>(call())
        ck("a19r3.1 response claims", ChatClient.noteFirstResponse(firstResp, null))
        ck("a19r3.2 timeout claim loses after response",
            !ChatClient.claimTimeout(firstResp, flag, timedOut) && !timedOut.get())
        // The armed watchdog thread agrees: it fires and does nothing.
        ChatClient.armWatchdog(40L, firstResp, flag, timedOut, mine)
        Thread.sleep(200L)
        ck("a19r3.3 watchdog does not cancel a responded stream",
            !timedOut.get() && mine.get()?.isCanceled() == false)
    }

    // Timeout wins first: a late response cannot un-stamp timedOut.
    run {
        val firstResp = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val flag = StopFlag()
        val mine = AtomicReference<okhttp3.Call?>(call())
        ChatClient.armWatchdog(40L, firstResp, flag, timedOut, mine)
        Thread.sleep(200L)
        ck("a19r3.4 watchdog claims + cancels + stamps",
            timedOut.get() && mine.get()?.isCanceled() == true)
        ck("a19r3.5 late response loses, timedOut stands",
            !ChatClient.noteFirstResponse(firstResp, null) && timedOut.get())
    }

    // The 5xx-fallback disarm shape: disarm (claim) then complete — a
    // watchdog descheduled past the disarm cannot stamp timedOut after
    // the fallback's post-check has passed.
    run {
        val firstResp = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val flag = StopFlag()
        ChatClient.noteFirstResponse(firstResp, null)  // fallback disarm
        val postCheckPassed = !timedOut.get()
        val stamped = ChatClient.claimTimeout(firstResp, flag, timedOut)
        ck("a19r3.6 disarmed fallback cannot be stamped after the fact",
            postCheckPassed && !stamped && !timedOut.get())
    }

    // A user stop standing first: no timeout is stamped at all.
    run {
        val firstResp = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val flag = StopFlag(); flag.stop()
        ck("a19r3.7 stop wins over timeout claim",
            !ChatClient.claimTimeout(firstResp, flag, timedOut) &&
                !timedOut.get() && !firstResp.get())
    }

    // Concurrent race: exactly one winner per round, and timedOut agrees
    // with who won. 200 rounds, both sides released together.
    run {
        var bad = 0
        repeat(200) {
            val firstResp = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val flag = StopFlag()
            val gate = java.util.concurrent.CountDownLatch(1)
            var respWon = false
            var timeoutWon = false
            val t1 = Thread { gate.await(); respWon = ChatClient.noteFirstResponse(firstResp, null) }
            val t2 = Thread { gate.await(); timeoutWon = ChatClient.claimTimeout(firstResp, flag, timedOut) }
            t1.start(); t2.start(); gate.countDown(); t1.join(); t2.join()
            if (respWon == timeoutWon) bad++
            if (timedOut.get() != timeoutWon) bad++
            if (!firstResp.get()) bad++
        }
        ck("a19r3.8 exactly one winner in 200 races", bad == 0, "bad=$bad")
    }

    println("TestMain98 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
