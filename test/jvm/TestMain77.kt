package bd.desertfox.lightchat

import java.net.ServerSocket
import java.net.Socket

/** Group A2-gap (Dec 15): regression tests for the A14 close-watcher fix,
 *  the A12 queued-socket reaper, the A17 disabled-merge gate and the A10
 *  vault-heal signal. */
fun main() {
    var pass = 0
    var fail = 0
    fun check(name: String, cond: Boolean) {
        if (cond) pass++ else { fail++; println("FAIL " + name) }
    }

    // T77.1 A14 regression: the watcher's read must carry NO timeout — a
    // request-deadline soTimeout used to fire SocketTimeoutException in the
    // parked read and stop the flag with the client still connected.
    run {
        val server = ServerSocket(0)
        val client = Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()
        accepted.soTimeout = 150
        val flag = StopFlag()
        val t = Thread { LanServer.closeWatch(accepted, flag) }
        t.isDaemon = true
        t.start()
        Thread.sleep(600)
        check("T77.1a timeout does not stop the flag", !flag.stop.get())
        // A14 r4: a plain close() is a FIN — indistinguishable from a
        // half-close client still reading — so it must NOT stop the flag.
        // A dead connection (RST via SO_LINGER 0) still does.
        client.setSoLinger(true, 0)
        client.close()
        Thread.sleep(500)
        check("T77.1b dead connection (RST) stops the flag", flag.stop.get())
        try { accepted.close() } catch (e: Exception) {}
        server.close()
    }

    // T77.2 A12: the reaper closes queued sockets past the enqueue-anchored
    // deadline and leaves fresh ones alone.
    run {
        val server = ServerSocket(0)
        val c1 = Socket("127.0.0.1", server.localPort); val s1 = server.accept()
        val c2 = Socket("127.0.0.1", server.localPort); val s2 = server.accept()
        val now = System.currentTimeMillis()
        synchronized(LanServer.queuedSockets) {
            LanServer.queuedSockets.clear()
            LanServer.queuedSockets[s1] = now - 600_000
            LanServer.queuedSockets[s2] = now
        }
        val n = LanServer.sweepQueued(now)
        check("T77.2a expired reaped and closed", n == 1 && s1.isClosed())
        val left = synchronized(LanServer.queuedSockets) { LanServer.queuedSockets.size }
        check("T77.2b fresh socket kept", left == 1 && !s2.isClosed())
        LanServer.sweepQueued(now + 600_000)
        synchronized(LanServer.queuedSockets) { LanServer.queuedSockets.clear() }
        try { s1.close(); s2.close(); c1.close(); c2.close() } catch (e: Exception) {}
        server.close()
    }

    // T77.3 A17: a DISABLED import must not merge into an ENABLED provider.
    run {
        check("T77.3a disabled import blocked from enabled provider", !mergeRespectsDisabled(true, false))
        check("T77.3b enabled import merges into enabled provider", mergeRespectsDisabled(true, true))
        check("T77.3c enabled import merges into disabled provider", mergeRespectsDisabled(false, true))
        check("T77.3d disabled import merges into disabled provider", mergeRespectsDisabled(false, false))
    }

    // T77.4 A10: decrypt failure then success fires the heal signal once; the
    // encrypt path fails closed on a locked backend and succeeds on a healed
    // one (the impl swap itself needs a real keystore, Android-side only).
    run {
        val failing = object : KeyVault.Impl {
            override fun enc(plain: String): String = throw RuntimeException("locked")
            override fun dec(data: String): String = throw RuntimeException("locked")
        }
        val working = object : KeyVault.Impl {
            override fun enc(plain: String): String = plain.reversed()
            override fun dec(data: String): String = data.reversed()
        }
        KeyVault.forceImpl(failing)
        check("T77.4a locked decrypt fails", KeyVault.decrypt("enc1:ABCD") == "")
        check("T77.4a2 locked encrypt fails closed", KeyVault.encryptRes("secret") == VaultRes.Fail)
        var fired = 0
        KeyVault.onVaultHealed = { fired++ }
        KeyVault.forceImpl(working)
        val healed = KeyVault.decrypt("enc1:" + working.enc("hello"))
        check("T77.4b heal fires on first success", healed == "hello" && fired == 1)
        KeyVault.decrypt("enc1:" + working.enc("again"))
        check("T77.4c heal fires once", fired == 1)
        check("T77.4d healed encrypt succeeds", KeyVault.encryptRes("secret").toString().contains("Ok"))
        KeyVault.onVaultHealed = null
        KeyVault.forceImpl(null)
    }

    println("TestMain77 TOTAL: " + pass + " PASS, " + fail + " FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
