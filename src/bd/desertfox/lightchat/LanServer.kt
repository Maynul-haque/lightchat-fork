package bd.desertfox.lightchat

import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** v0.9.0: the decoded FreeLLMAPI "LAN server" idea, reimplemented as our
 *  own free feature. While it runs, any OpenAI- or Anthropic-shaped client on
 *  the same Wi-Fi can call this phone as its API endpoint, and every request
 *  is served through the auto-routing chain (all enabled keyed providers,
 *  cooldowns, failover and quota checks included). Raw ServerSocket, no extra
 *  dependency. Wishlist item 8 (v1.3.0): HTTPS with a self-signed cert
 *  (TlsKit), per-client access keys and a real Anthropic SSE stream. It runs
 *  while the app process is alive. */
object LanServer {
    var port = 3001
    private var server: ServerSocket? = null
    private val running = AtomicBoolean(false)
    /** Wishlist item 8: true while the live listener is TLS (the setting can
     *  say on while a fallback started plain HTTP). */
    private var activeTls = false
    fun activeTls(): Boolean = activeTls

    /** P0-3: why the last start() refused to run (TLS failure); shown on the
     *  Server screen. Null when the last start succeeded. */
    @Volatile var lastError: String? = null

    /** P0-4: at most 8 worker threads and 16 queued connections; a reject
     *  closes the socket instead of growing without bound. */
    private val pool = ThreadPoolExecutor(4, 8, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue(16), { r -> Thread(r, "lan-pool").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())

    fun isRunning(): Boolean = running.get()

    private val startLock = Any()
    private var startGen = 0
    /** P1-6: true while the TLS listener is being brought up off-thread
     *  (the RSA-2048 keygen takes seconds) — the Server screen shows it. */
    @Volatile var tlsStarting = false
        private set

    /** C11 (Muse, Dec 15): the warm thread currently in its TLS bring-up, or
     *  null. A fresh start waits (bounded) for the previous one to finish its
     *  warm phase — two bring-ups used to be able to overlap and fight over
     *  the port. */
    @Volatile internal var warmThread: Thread? = null

    /** C11 (Muse, Dec 15): the shared bounded bind retry — 20 x 250 ms (5 s),
     *  every attempt re-checks the caller's staleness, and the sleep NEVER
     *  holds startLock (the plain path used to sleep inside it, blocking
     *  stop() and every other start() for the whole window). Extracted so the
     *  JVM suite can pin the window, the stale check and the attempt count. */
    internal fun bindWithRetries(
        maxAttempts: Int, delayMs: Long,
        stale: () -> Boolean,
        bind: () -> ServerSocket?
    ): ServerSocket? {
        var attempt = 0
        while (attempt < maxAttempts) {
            if (stale()) return null
            attempt++
            try {
                return bind()
            } catch (e: Exception) {
                if (attempt < maxAttempts) {
                    try { Thread.sleep(delayMs) } catch (ie: InterruptedException) { Thread.currentThread().interrupt(); return null }
                } else {
                    Store.log("lan bind failed after " + attempt + " attempts: " + (e.message ?: e.javaClass.simpleName))
                }
            }
        }
        return null
    
    }

    /** Muse residual C11 (round 3): the TLS bring-up's bounded wait for a
     *  previous warm thread, then the bind — and if the bind STILL failed
     *  while that previous thread was alive, wait for its death and give
     *  the bind one more window instead of leaving the server stopped.
     *  Production passes the real stale check and the real TLS bind; the
     *  JVM suite drives the same function with real sockets and short
     *  windows. */
    internal fun tlsWarmBind(
        prevWarm: Thread?, attempts: Int, delayMs: Long, waitMs: Long,
        waitMs2: Long = waitMs,
        stale: () -> Boolean,
        bind: () -> ServerSocket?
    ): ServerSocket? {
        fun waitForPrev(bound: Long): Boolean {
            val pw = prevWarm ?: return true
            if (pw === Thread.currentThread()) return true
            var waited = 0
            while (pw.isAlive && waited < bound) {
                if (stale()) return false
                try { Thread.sleep(100) } catch (ie: InterruptedException) { Thread.currentThread().interrupt(); return false }
                waited += 100
            }
            return !pw.isAlive
        }
        waitForPrev(waitMs)
        var sock = bindWithRetries(attempts, delayMs, stale, bind)
        if (sock == null && !stale() && prevWarm?.isAlive == true) {
            // Muse residual C11 (round 3): a stale warm thread outlived the
            // first bind window entirely — wait for it to die and try the
            // bind once more rather than give up with the server stopped.
            waitForPrev(waitMs2)
            sock = bindWithRetries(attempts, delayMs, stale, bind)
        }
        return sock
    }

    /** P1-67: the app context the battery guard reads the battery through
     *  (always an application context, never an activity). Null until the
     *  first caller that has a Context starts the server; the guard simply
     *  does not run without it. */
    @Volatile private var appCtx: Context? = null

    fun start(ctx: Context? = null) {
        // C11 (Muse, Dec 15): the plain (HTTP) path binds OUTSIDE startLock —
        // the bind attempt and its retry sleeps must never hold the lock.
        // These two carry the prepared plain start out of the locked region.
        var plainGen = -1
        var plainAddr: InetAddress? = null
        synchronized(startLock) {
            if (running.get() || tlsStarting) return
            if (ctx != null) appCtx = ctx.applicationContext
            // P0-4: the server must never run without an access key. Generate a
            // random one on first enable (never logged); the Server screen shows it.
            if (Store.settings.unifiedKey.isBlank()) {
                Store.settings.unifiedKey =
                    "lc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24)
                Store.save()
                Store.log("lan server access key generated")
            }
            try {
                val addr = InetAddress.getByName("0.0.0.0")
                // Wishlist item 8: HTTPS (self-signed) when enabled.
                // P0-3: a failed TLS socket must NOT silently become a plain HTTP
                // listener — the server stays stopped and the Server screen shows
                // the error. Any future fallback needs an explicit user choice.
                // P1-6: cert generation is a seconds-long RSA keygen — bring the
                // TLS listener up on a background thread, never on the caller
                // (UI) thread. A stop() while warming up aborts the bring-up
                // (generation counter) instead of going live afterwards.
                if (Store.settings.serverTls) {
                    startGen += 1
                    val myGen = startGen
                    tlsStarting = true
                    val prevWarm = warmThread
                    val warmT = Thread {
                        var wentLive = false
                        try {
                            // Muse residual C11 (round 3): the bounded wait
                            // for a previous warm thread and the bind (with
                            // the recovery pass) live in tlsWarmBind() — the
                            // JVM suite drives the SAME function with real
                            // sockets, so the overlap guard can no longer be
                            // dead code while its helper tests stay green.
                            // Muse residual C11: stop() during warm-up bumps the
                            // generation, and the OLD warm thread may still hold
                            // the port for a moment while it notices — a start()
                            // racing it used to fail ONCE with "Address already
                            // in use" and report "TLS failed". Bind with a few
                            // bounded retries instead of giving up on first clash.
                            val tlsFactory = TlsKit.sslContext()?.serverSocketFactory
                            var tlsSock: ServerSocket? = null
                            if (tlsFactory != null) {
                                // C11 (Muse, Dec 15): 20 x 250 ms (5 s) now — a
                                // stale warm thread could hold the port a beat
                                // longer than the old 1.25 s window, and the
                                // fresh start gave up and left the server
                                // stopped.
                                tlsSock = tlsWarmBind(prevWarm, 20, 250L, 5000L,
                                    stale = { synchronized(startLock) { startGen != myGen } },
                                    bind = { tlsFactory.createServerSocket(port, 32, addr) })
                                if (tlsSock != null &&
                                    synchronized(startLock) { startGen != myGen }) {
                                    // C11: a bind that raced a generation change
                                    // is stale the moment it succeeded — close it
                                    // at once instead of holding the port until
                                    // the install check.
                                    try { tlsSock!!.close() } catch (e2: Exception) {}
                                    tlsSock = null
                                }
                            }
                            synchronized(startLock) {
                                if (tlsSock == null) {
                                    // Muse residual C11 r2 (Dec 15): a STALE
                                    // warm thread's bind failure must not write
                                    // "TLS failed" into a generation it no
                                    // longer owns; the plain restart's clean
                                    // state kept getting clobbered.
                                    if (startGen == myGen)
                                        lastError = "TLS failed \u2014 server stopped (HTTPS is on)"
                                    Store.log("lan server NOT started: TLS failed, no plain-HTTP fallback (P0-3)")
                                    return@synchronized
                                }
                                if (startGen != myGen) {  // stop() ran while warming up
                                    try { tlsSock.close() } catch (e: Exception) {}
                                    return@synchronized
                                }
                                server = tlsSock
                                lastError = null
                                running.set(true)
                                startQueueReaper()
                                // P2-A: activeTls used to flip TRUE during the
                                // warm-up (before the stop check) — a stop while
                                // warming left the flag claiming TLS was on.
                                activeTls = true
                                wentLive = true
                            }
                            if (wentLive) {
                                // R4 (Muse, Dec 15): tlsStarting used to stay
                                // true until this warm thread ENDED — i.e.
                                // until acceptLoop() returned — so the
                                // battery guard's wait loop never got past it
                                // and the guard never polled. It is a
                                // "starting" flag: clear it the moment the
                                // listener is live.
                                synchronized(startLock) {
                                    if (startGen == myGen) {
                                        tlsStarting = false
                                        if (warmThread === Thread.currentThread()) warmThread = null
                                    }
                                }
                                startBatteryGuard()
                                Store.log("lan server started on port " + port + " (https)")
                                acceptLoop(tlsSock!!, myGen)  // wentLive implies non-null
                            }
                        } finally {
                            // Non-live exits (TLS failed, stop() mid
                            // warm-up) still land here; already-cleared is a
                            // no-op. (C11: the warmThread slot clears too, so
                            // the next start's wait sees a free lane; a stale
                            // thread never clears a NEWER thread's slot.)
                            synchronized(startLock) {
                                if (startGen == myGen) {
                                    tlsStarting = false
                                    if (warmThread === Thread.currentThread()) warmThread = null
                                }
                            }
                        }
                    }.apply { isDaemon = true; name = "lan-tls-start" }
                    // Muse residual C11 (round 3): the slot must actually
                    // hold THIS bring-up's thread — it was declared, read
                    // and cleared but never written, so the next start's
                    // bounded wait saw null every time and two TLS bring-ups
                    // could still overlap and fight over the port.
                    warmThread = warmT
                    warmT.start()
                } else {
                    activeTls = false
                    // C11 (Muse, Dec 15): the plain bind (and its sleeps) used
                    // to run while start() still HELD startLock — a busy port
                    // blocked stop() and every other start() for the whole
                    // retry window. The bind now runs in startPlain(), outside
                    // the lock; only the install takes it back, and the
                    // generation bump here serialises two racing starts.
                    startGen += 1
                    plainGen = startGen
                    plainAddr = addr
                }
            } catch (e: Exception) {
                tlsStarting = false
                running.set(false)
                // Muse residual C11 r2 (Dec 15): the failure reaches the
                // Server screen too; the screen used to show nothing while
                // only the log line carried the reason.
                lastError = "Start failed \u2014 " + (e.message ?: e.javaClass.simpleName)
                Store.log("lan server start failed: " + (e.message ?: e.javaClass.simpleName))
            }
        }
        // C11: the plain bind runs OUTSIDE startLock — see the comment above.
        if (plainAddr != null) startPlain(plainGen, plainAddr!!)
    }

    /** C11 (Muse, Dec 15): the plain (HTTP) bind lives OUTSIDE startLock —
     *  the retry sleeps no longer block stop() or a racing start(). The
     *  caller stays synchronous (the Server toggle still sees the final
     *  state when start() returns); only the install takes the lock back,
     *  and it re-checks the generation so a stop() during the bind window
     *  still wins. The battery guard now spawns at go-live, not at
     *  start()-time: a guard spawned before the bind could poll while
     *  nothing was listening and exit before the server ever went live. */
    private fun startPlain(myGen: Int, addr: InetAddress) {
        try {
            var ss = bindWithRetries(20, 250L,
                { synchronized(startLock) { startGen != myGen } },
                { ServerSocket(port, 32, addr) })
            var wentLive = false
            synchronized(startLock) {
                if (ss == null) {
                    if (startGen == myGen)
                        lastError = "Start failed — port " + port + " still busy after 20 bind attempts"
                    Store.log("lan server NOT started: plain bind failed")
                } else if (startGen != myGen) {
                    // a stop() (or a newer start) ran during the bind window
                    try { ss!!.close() } catch (e: Exception) {}
                } else {
                    server = ss
                    lastError = null
                    running.set(true)
                    startQueueReaper()
                    wentLive = true
                }
            }
            if (wentLive) {
                startBatteryGuard()
                Thread { acceptLoop(ss!!, myGen) }.apply { isDaemon = true; name = "lan-server" }.start()
                Store.log("lan server started on port " + port + " (http)")
            }
        } catch (e: Exception) {
            running.set(false)
            lastError = "Start failed — " + (e.message ?: e.javaClass.simpleName)
            Store.log("lan server start failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** C11 (Muse, Dec 15): the guard spawn moved from the end of start() to
     *  each go-live point (TLS + plain). P1-67 semantics unchanged: a tiny
     *  daemon polls every 3 s while the server runs and stops it past the
     *  10 % threshold; the Server screen's own tick still stops and toasts. */
    private fun startBatteryGuard() {
        if (appCtx == null) return
        Thread {
            while (running.get()) {
                try { Thread.sleep(3000) } catch (e: InterruptedException) { return@Thread }
                if (!running.get()) return@Thread
                val c = appCtx ?: return@Thread
                if (!Store.settings.serverBatteryGuard) continue
                try {
                    val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    if (i != null) {
                        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                        val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale
                        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING ||
                            st == BatteryManager.BATTERY_STATUS_FULL
                        if (lvl in 0..10 && !charging) {
                            Store.log("battery guard stopped the lan server (" + lvl + "%)")
                            stop()
                        }
                    }
                } catch (e: Exception) { /* transient read failure: next poll */ }
            }
        }.apply { isDaemon = true; name = "lan-battery-guard" }.start()
    }

    fun stop() {
        // P1-11: the WHOLE stop now happens under startLock. The old version
        // released the lock after bumping the generation and closed/nulled
        // the socket outside it, so a rapid stop→start could install a fresh
        // listener between the two — the old stop then closed the NEW socket
        // and left a "running" server that accepted nothing and could never
        // be stopped again.
        synchronized(startLock) {
            startGen += 1
            tlsStarting = false
            running.set(false)
            activeTls = false
            val s = server
            server = null
            // P1-14: active in-flight sockets are closed with the listener —
            // a stop/revoke used to leave a streaming reply consuming
            // upstream quota after the UI already showed "stopped".
            // Muse residual A14 r2: the clear() used to run OUTSIDE the sync
            // that copied the keys — a socket registering between the copy
            // and the clear was dropped untracked (never closed, never
            // revocable). Copy and clear now share the lock.
            val actives = synchronized(activeSockets) {
                val keys = ArrayList(activeSockets.keys); activeSockets.clear(); keys
            }
            try { s?.close() } catch (e: Exception) {}
            for (a in actives) try { a.close() } catch (e2: Exception) {}
            // Muse residual A14 r3: queued sockets drained too — a stop/start
            // cycle used to hand the new generation the old queue's requests.
            val queued = synchronized(queuedSockets) {
                val ks = ArrayList(queuedSockets.keys); queuedSockets.clear(); ks
            }
            for (q in queued) try { q.close() } catch (e2: Exception) {}
        }
        Store.log("lan server stopped")
    }

    /** P1-14: sockets currently being served; closed when the server stops. */
    /** P1-14, Muse residual A14: every socket from accept() to close(),
     *  mapped to the key id that authenticated it ("" until auth resolves) —
     *  stop() closes them all, revokeKey() closes one key's sockets. */
    internal val activeSockets = HashMap<Socket, String>()

    /** Muse residual A12/A14 r3 (Dec 15): sockets still waiting in the
     *  executor queue, mapped to their enqueue time — the reaper closes them
     *  at the enqueue-anchored deadline and stop() drains them, so a queued
     *  connection can neither out-live its budget nor survive a stop/start
     *  and get served by the new generation. */
    internal val queuedSockets = HashMap<Socket, Long>()

    /** P1-8: the accept loop is bound to ONE socket instance and exits the
     *  moment that socket closes — the old loop keyed on the `running` flag
     *  alone, so after a stop→start the superseded thread spun on a closed
     *  socket (accept() throwing instantly, `continue` forever). Transient
     *  accept errors (EMFILE etc.) back off with a growing sleep instead of
     *  hot-spinning a core. */
    internal fun acceptLoop(ss: ServerSocket, gen: Int = -1) {
        var backoff = 100L
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: Exception) {
                if (ss.isClosed) break
                try { Thread.sleep(backoff) } catch (ie: Exception) {}
                backoff = (backoff * 2).coerceAtMost(500L)
                continue
            }
            backoff = 100L
            // Muse residual A14 r4 (Dec 15): registration is generation-
            // checked under startLock, the same lock stop() clears under.
            // A socket accepted just before stop() used to register AFTER
            // the clear and survive — and after a restart the OLD
            // generation's socket was served by the new one. A stale-
            // generation accept is closed here, never registered.
            val enqueuedAt = System.currentTimeMillis()
            val stale = synchronized(startLock) {
                if ((gen >= 0 && gen != startGen) || !running.get()) {
                    true
                } else {
                    // Muse residual A14: the socket is tracked the moment
                    // it is ACCEPTED, not when its handler starts — a
                    // connection waiting in the executor queue was
                    // invisible to stop() before.
                    try { synchronized(activeSockets) { activeSockets[s] = "" } } catch (e: Exception) {}
                    // Muse residual A12: a connection can sit in the
                    // executor queue with no deadline — a burst of long
                    // streams used to hold it indefinitely. The queue-wait
                    // is now stamped and bounded.
                    try { synchronized(queuedSockets) { queuedSockets[s] = enqueuedAt } } catch (e: Exception) {}
                    false
                }
            }
            if (stale) {
                try { s.close() } catch (e: Exception) {}
                continue
            }
            try { pool.execute { handle(s, enqueuedAt, gen) } }
            catch (e: RejectedExecutionException) {
                note(s.inetAddress?.hostAddress ?: "?", "busy — connection dropped")
                // R3 helper: leaves BOTH tracking maps and closes.
                untrackRejected(s)
            }
        }
    }

    /** R3 (Muse, Dec 15): a pool-rejected socket leaves BOTH tracking
     *  maps and is closed. The queuedSockets entry used to survive the
     *  rejection until the reaper or stop() drained it — the leak shape
     *  moved to the new map. Extracted so the JVM suite can pin it. */
    internal fun untrackRejected(s: Socket) {
        try { synchronized(activeSockets) { activeSockets.remove(s) } } catch (e: Exception) {}
        try { synchronized(queuedSockets) { queuedSockets.remove(s) } } catch (e: Exception) {}
        try { s.close() } catch (e: Exception) {}
    }

    /** P2-A: interface preference for lanIp — pure so the JVM tests can pin
     *  it. Wi-Fi/Ethernet first; VPN tunnels (tun/tap/ppp) last. */
    internal fun ifaceRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("ap") -> 0
            n.startsWith("tun") || n.startsWith("tap") || n.startsWith("ppp") -> 2
            else -> 1
        }
    }

    /** First non-loopback IPv4 address, for the Settings display line.
     *  P2-A: prefer Wi-Fi/Ethernet — the old "first non-loopback" rule let a
     *  VPN's tun address win, and the Settings line (and the TLS cert SAN)
     *  showed an address nothing on the LAN can reach. */
    fun lanIp(): String {
        return try {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { ifaceRank(it.name) }
                .flatMap { java.util.Collections.list(it.inetAddresses) }
                .filterIsInstance<java.net.Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress ?: "127.0.0.1"
        } catch (e: Exception) { "127.0.0.1" }
    }

    /** Last few requests served, newest first — the Server screen shows these. */
    private val recent = ArrayList<String>()
    fun recent(): List<String> = synchronized(recent) { ArrayList(recent) }
    fun note(what: String, outcome: String) {
        val line = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date()) + "  " + what + "  " + outcome
        synchronized(recent) {
            recent.add(0, line)
            while (recent.size > 8) recent.removeAt(recent.size - 1)
        }
    }

    /** P0-4: per-IP sliding-window limiter — 120 requests per minute, then 429. */
    private val hits = HashMap<String, Pair<Long, Int>>()
    private fun rateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(hits) {
            if (hits.size > 512) hits.clear() // hard memory bound
            val w = hits[ip]
            if (w == null || now - w.first > 60_000) { hits[ip] = now to 1; return false }
            val c = w.second + 1
            hits[ip] = w.first to c
            return c > 120
        }
    }

    /** P1-9: request caps. A trickling client (slowloris) can no longer sit
     *  on a worker thread forever: 100 header lines, 32 KB of header block
     *  and a 60 s total request deadline (headers + body). 60 s comfortably
     *  covers the 1 MB body cap on LAN Wi-Fi; exceeding any cap throws
     *  IllegalStateException, which the caller turns into 431 / 408. */
    private const val MAX_HEADERS = 100
    private const val MAX_HEADER_BYTES = 32_768
    private const val REQUEST_DEADLINE_MS = 60_000L
    /** Muse residual A12: how long a connection may sit in the executor
     *  queue before it is served a 503 instead of racing a dead request. */
    private const val QUEUE_WAIT_MS = 30_000L

    /** Reads one CRLF/LF line straight off the raw stream — no BufferedReader,
     *  so nothing past the header block is ever consumed. P1-9: bounded by
     *  the request deadline (checked per byte — a half-line trickler is
     *  caught too, not just a stalled read). */
    private fun readLineRaw(inp: InputStream, deadline: Long = 0L, sock: Socket? = null): String? {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            if (deadline > 0L && System.currentTimeMillis() > deadline)
                throw IllegalStateException("request deadline exceeded")
            // P1-12: every blocking read is granted only the time LEFT until
            // the request deadline. A fixed 180 s soTimeout let 24 idle
            // (slowloris) connections pin all workers for three minutes.
            grantReadTimeout(sock, deadline)
            val b = inp.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == 10) break
            if (b != 13) out.write(b)
            if (out.size() > 16_384) throw IllegalStateException("header line too large")
        }
        return out.toString("UTF-8")
    }

    /** P1-12: bound the NEXT blocking read on this socket to the time left
     *  until the request deadline (never below 50 ms), so an idle connection
     *  can never out-wait the deadline between data arrivals. */
    private fun grantReadTimeout(sock: Socket?, deadline: Long) {
        if (sock == null || deadline <= 0L) return
        val left = (deadline - System.currentTimeMillis()).coerceAtLeast(50)
        try { sock.soTimeout = left.toInt() } catch (e: Exception) {}
    }

    /** P0-4: the body is bytes on the wire — read exactly Content-Length bytes
     *  and decode UTF-8 once. The old CharArray read truncated Bengali and any
     *  multi-byte text. */
    private fun readBody(inp: InputStream, len: Int, deadline: Long, sock: Socket? = null): String {
        val raw = ByteArray(len)
        var read = 0
        while (read < len) {
            if (System.currentTimeMillis() > deadline)
                throw IllegalStateException("request deadline exceeded")
            grantReadTimeout(sock, deadline)
            val r = inp.read(raw, read, len - read)
            if (r < 0) break
            read += r
        }
        return String(raw, 0, read, Charsets.UTF_8)
    }

    /** P1-7/P1-9: parsed request headers. `auth` carries Authorization
     *  ("Bearer <key>" or the bare key) or, when that header is absent,
     *  x-api-key — Anthropic-shaped clients send x-api-key and every one of
     *  them was 401'd before P1-7. */
    internal class Hdrs(val contentLength: Int, val auth: String, val expectContinue: Boolean,
                        val chunked: Boolean)

    internal fun readHeaders(inp: InputStream, deadline: Long, sock: Socket? = null): Hdrs {
        var contentLength = -1
        var auth = ""
        var xApiKey = ""
        var expectContinue = false
        var chunked = false
        var count = 0
        var bytes = 0
        while (true) {
            if (System.currentTimeMillis() > deadline)
                throw IllegalStateException("request deadline exceeded")
            val h = readLineRaw(inp, deadline, sock) ?: break
            if (h.isEmpty()) break
            count++
            bytes += h.length + 2
            if (count > MAX_HEADERS || bytes > MAX_HEADER_BYTES)
                throw IllegalStateException("headers too large")
            if (h.startsWith("Content-Length:", true))
                contentLength = h.substringAfter(":").trim().toIntOrNull() ?: -1
            if (h.startsWith("Authorization:", true))
                auth = h.substringAfter(":").trim()
            if (h.startsWith("x-api-key:", true) && auth.isBlank())
                xApiKey = h.substringAfter(":").trim()
            if (h.startsWith("Expect:", true) && h.contains("100-continue", true))
                expectContinue = true
            if (h.startsWith("Transfer-Encoding:", true) && h.contains("chunked", true))
                chunked = true
        }
        if (auth.isBlank()) auth = xApiKey
        return Hdrs(contentLength, auth, expectContinue, chunked)
    }

    /** Wishlist item 8: the auth check. Accepts the unified key or any
     *  enabled per-client key, as "Bearer <key>" or the bare key; compares in
     *  constant time. Returns the key's display name for the request log, or
     *  null when nothing matches. */
    /** Wishlist item 8: the auth check. Accepts the unified key or any
     *  enabled per-client key, as "Bearer <key>" or the bare key; compares in
     *  constant time. Returns the key's display name for the request log, or
     *  null when nothing matches. */
    fun matchKey(auth: String): String? = matchKeyId(auth)?.first

    /** Muse residual A14: the same auth check plus the STABLE key identity
     *  ("unified" or the ClientKey id) so a key can be revoked on live
     *  sockets. Null when nothing matches. */
    fun matchKeyId(auth: String): Pair<String, String>? {
        // P2-7: the scheme is case-insensitive per RFC 7235 — a lowercase
        // "bearer" header used to 401.
        val t = auth.trim()
        val raw = if (t.startsWith("Bearer ", ignoreCase = true)) t.substring(7).trim() else t
        if (raw.isEmpty()) return null
        val uk = Store.settings.unifiedKey
        if (uk.isNotEmpty() && MessageDigest.isEqual(raw.toByteArray(), uk.toByteArray()))
            return "unified" to "unified"
        // batch-4 (item 2): walk a LOCKED snapshot — the old try/copy
        // turned a concurrent UI edit into an empty key list (every LAN
        // request then failed auth with no error on the app side).
        val keys = Store.clientKeysSnapshot()
        for (k in keys) {
            if (!k.enabled || k.key.isBlank()) continue
            if (MessageDigest.isEqual(raw.toByteArray(), k.key.toByteArray()))
                return (k.name.ifBlank { k.id }) to k.id
        }
        return null
    }

    /** Muse residual A14 r4 (Dec 15): serialises matchKeyId+record in
     *  handle() against revokeKey's collect — a socket that authenticated
     *  but had not yet recorded its key id was invisible to a concurrent
     *  revoke, then recorded the revoked id and streamed on. Lock order:
     *  authLock > activeSockets, never the reverse. */
    private val authLock = Any()

    /** Muse residual A14: per-key revocation — the sockets a deleted or
     *  disabled client key is still serving are closed, so revoked
     *  credentials stop streaming immediately instead of serving on. */
    fun revokeKey(keyId: String) {
        if (keyId.isBlank()) return
        val targets = synchronized(authLock) {
            synchronized(activeSockets) {
                val t = activeSockets.filterValues { it == keyId }.keys.toList()
                for (sk in t) activeSockets.remove(sk)
                t
            }
        }
        for (sk in targets) try { sk.close() } catch (e: Exception) {}
        if (targets.isNotEmpty())
            note("revoke", "closed " + targets.size + " socket(s) of a revoked key")
    }

    /** Muse residual A12, testable pure: did this connection wait past the
     *  executor-queue cap? enqueuedAt 0 = stamping unavailable (never trips). */
    internal fun queueWaitExceeded(enqueuedAt: Long, now: Long): Boolean =
        enqueuedAt > 0L && now - enqueuedAt > QUEUE_WAIT_MS

    /** Muse residual A12 r2 (Dec 15): the request deadline is anchored to the
     *  ENQUEUE time (0 = no stamp, anchors to now), so a queue wait eats the
     *  connection's own budget instead of stacking on top of a fresh one. */
    internal fun deadlineFor(enqueuedAt: Long): Long =
        (if (enqueuedAt > 0L) enqueuedAt else System.currentTimeMillis()) + REQUEST_DEADLINE_MS

    /** Muse residual A12 r2: the socket read timeout is the time LEFT until
     *  the request deadline, floored at 1 s so a just-expired deadline still
     *  lets the handler answer. */
    internal fun socketTimeoutFor(deadline: Long): Int =
        (deadline - System.currentTimeMillis()).toInt().coerceIn(1000, REQUEST_DEADLINE_MS.toInt())

    /** Muse residual A14 r3 (Dec 15, regression fix): the client-close watcher
     *  used to park on a read that still carried the request-deadline
     *  soTimeout — a stream running past the enqueue-anchored deadline (a
     *  thinking model) fired SocketTimeoutException inside that parked read
     *  and the flag stopped with the client still connected, cutting the
     *  stream mid-flight. Request reading is over once the watcher starts, so
     *  the watch read gets NO timeout; the flag stops only on a real client
     *  close (EOF) or a dead connection, never on a timeout. Internal for the
     *  TestMain77 regression test. */
    internal fun closeWatch(s: Socket, flag: StopFlag) {
        try { s.soTimeout = 0 } catch (e: Exception) {}
        try {
            val inp = s.getInputStream()
            // Muse residual A14 r4 (Dec 15): EOF is NOT "client gone" — a
            // half-close client (shutdownOutput after the request, still
            // reading the answer) EOFs here exactly like a vanished one,
            // and the old code cancelled its upstream immediately. The
            // request is fully read by now, so EOF only means "no more
            // request bytes": return quietly and let the answer stream.
            // A dead connection (RST) or our own stop()/revoke close
            // throws instead — that still stops the flag at once. A
            // FIN-only disappearance is caught at the next delta write.
            while (true) { if (inp.read() == -1) return }
        } catch (e: Exception) { flag.stop() }
    }

    /** Muse residual A14 r4: arm the close watcher. The request-deadline
     *  soTimeout is zeroed SYNCHRONOUSLY on the handler thread before the
     *  watcher thread starts — the old shape left the deadline timeout
     *  (floored at 50 ms by grantReadTimeout) on the socket until the
     *  watcher thread happened to run, so a body finishing near the
     *  deadline plus a slow thread start cut a healthy stream. */
    internal fun armCloseWatch(s: Socket, flag: StopFlag): Thread {
        try { s.soTimeout = 0 } catch (e: Exception) {}
        return Thread { closeWatch(s, flag) }.apply { isDaemon = true; start() }
    }

    /** Muse residual A12 r3 (Dec 15): closes every socket still WAITING in the
     *  executor queue past its enqueue-anchored deadline — a queued connection
     *  used to sit open with no lifetime bound while every worker was busy.
     *  Returns how many were reaped (suite-visible). */
    internal fun sweepQueued(now: Long): Int {
        val expired = synchronized(queuedSockets) {
            val out = ArrayList<Socket>()
            val it = queuedSockets.entries.iterator()
            while (it.hasNext()) {
                val en = it.next()
                if (queueWaitExceeded(en.value, now)) { out.add(en.key); it.remove() }
            }
            out
        }
        for (q in expired) {
            try { synchronized(activeSockets) { activeSockets.remove(q) } } catch (e: Exception) {}
            try { q.close() } catch (e: Exception) {}
        }
        return expired.size
    }

    /** Muse residual A12 r3: the reaper runs for this start generation only —
     *  a stop/restart drops the old one. */
    private fun startQueueReaper() {
        val myGen = startGen
        Thread {
            while (running.get() && startGen == myGen) {
                try { Thread.sleep(2000) } catch (e: Exception) { break }
                try { sweepQueued(System.currentTimeMillis()) } catch (e: Exception) {}
            }
        }.apply { isDaemon = true; name = "lan-queue-reaper"; start() }
    }

    /** P2-7: decode a Transfer-Encoding: chunked request body within
     *  [maxBody]. Some clients (streaming SDKs, curl) send no Content-Length
     *  at all — the old path 411'd them. Throws IllegalStateException on
     *  malformed framing or over-cap bodies so the caller replies 400/413
     *  instead of hanging or closing silently. */
    private fun readChunked(inp: InputStream, deadline: Long, maxBody: Int, sock: Socket? = null): String {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            if (System.currentTimeMillis() > deadline)
                throw IllegalStateException("request deadline exceeded")
            val line = readLineRaw(inp, deadline, sock)
                ?: throw IllegalStateException("truncated chunked body")
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalStateException("bad chunk size")
            if (out.size() + size > maxBody)
                throw IllegalStateException("chunked body too large")
            if (size == 0) {
                while (true) { // trailers, if any, until the blank line
                    val t = readLineRaw(inp, deadline, sock) ?: break
                    if (t.isEmpty()) break
                }
                break
            }
            val buf = ByteArray(size)
            var off = 0
            while (off < size) {
                if (System.currentTimeMillis() > deadline)
                    throw IllegalStateException("request deadline exceeded")
                grantReadTimeout(sock, deadline)
                val n = inp.read(buf, off, size - off)
                if (n < 0) throw IllegalStateException("truncated chunked body")
                off += n
            }
            out.write(buf, 0, size)
            readLineRaw(inp, deadline, sock) // CRLF after each chunk
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun handle(s: Socket, enqueuedAt: Long = 0L, gen: Int = -1) {
        // Muse residual A12 r3: off the queue map the moment a worker picks
        // the socket up — the reaper only owns WAITING sockets.
        try { synchronized(queuedSockets) { queuedSockets.remove(s) } } catch (e: Exception) {}
        // Muse residual A12: a connection that waited in the executor queue
        // past the cap gets a 503 instead of racing through a request that
        // already gave up on it. Pure decision helper below for the suite.
        if (queueWaitExceeded(enqueuedAt, System.currentTimeMillis())) {
            try { note(s.inetAddress?.hostAddress ?: "?", "queue wait exceeded") } catch (e: Exception) {}
            try { reply(s, 503, "{\"error\":{\"message\":\"server busy\"}}") } catch (e: Exception) {}
            // R3 (Muse, Dec 15): this early return bypassed handle()'s
            // finally — the socket stayed tracked in activeSockets and was
            // never closed. Untrack it and close it here.
            try { synchronized(activeSockets) { activeSockets.remove(s) } } catch (e: Exception) {}
            try { s.close() } catch (e: Exception) {}
            return
        }
        // Muse residual A14 r2 (Dec 15): a socket dequeued AFTER stop() used
        // to be served anyway — handle() never re-checked the running flag,
        // so a stopped server answered one last request with a credential
        // the user had just revoked. Refuse quietly (the peer is gone).
        // Muse residual A14 r4: generation check too — a socket queued by
        // a stopped generation must not be served by the restarted one
        // (running alone flips back to true on restart).
        if (!running.get() || (gen >= 0 && gen != startGen)) {
            // Muse residual A14 r3: untrack before the close — the old
            // early return left the socket in activeSockets (a leak the
            // next stop() swept, but a leak all the same).
            try { synchronized(activeSockets) { activeSockets.remove(s) } } catch (e: Exception) {}
            try { s.close() } catch (e: Exception) {}
            return
        }
        // P1-14 (Muse residual A14): registration now happens in acceptLoop,
        // so a socket QUEUED for a worker is tracked too. The key id is
        // recorded once auth resolves (below), so revokeKey() can find it.
        try {
            // P1-12: the socket timeout starts at the request deadline, not a
            // blanket 180 s — each read below re-grants the time LEFT until
            // the deadline, so an idle connection can never out-wait it.
            // Muse residual A12 r2 (Dec 15): the request deadline is
            // anchored to the ENQUEUE time, not to the moment a worker picked
            // the socket up — a 29 s queue wait plus a fresh 60 s budget used
            // to hand one connection up to 89 s of wall time. The soTimeout
            // is the time LEFT until that deadline, so a queued socket
            // carries its own remaining budget from arrival.
            val deadline = deadlineFor(enqueuedAt)
            s.soTimeout = socketTimeoutFor(deadline)
            val ip = s.inetAddress?.hostAddress ?: "?"
            if (rateLimited(ip)) {
                note(ip, "rate limited")
                reply(s, 429, "{\"error\":{\"message\":\"too many requests\"}}")
                return
            }
            // P2-A: one buffered read per 8 KB instead of a syscall per byte.
            val inp = java.io.BufferedInputStream(s.getInputStream(), 8192)
            // (the deadline is minted above, anchored to the enqueue time — A12 r2)
            val first = try { readLineRaw(inp, deadline, s) } catch (e: IllegalStateException) {
                Store.log("lan handle: " + (e.message ?: "deadline"))
                return
            } ?: return
            val parts = first.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            // P1-9: headers capped (count + total bytes) and deadline-bounded.
            val hd = try { readHeaders(inp, deadline, s) } catch (e: IllegalStateException) {
                note(path, "bad headers: " + (e.message ?: ""))
                reply(s, 431, "{\"error\":{\"message\":\"headers too large\"}}")
                return
            }
            // P0-4: body caps — 1 MB for chat completions, 256 KB for Anthropic.
            val maxBody = when {
                path.startsWith("/v1/chat") -> 1_048_576
                path.startsWith("/v1/messages") -> 262_144
                else -> 65_536
            }
            if (hd.contentLength > maxBody) {
                note(path, "body too large")
                reply(s, 413, "{\"error\":{\"message\":\"request body too large\"}}")
                return
            }
            // P2-7: chunked bodies carry no Content-Length — accept them
            // (readChunked) instead of 411; still refuse lengthless
            // non-chunked POSTs.
            if (hd.contentLength <= 0 && method == "POST" && !hd.chunked) {
                note(path, "no content length")
                reply(s, 411, "{\"error\":{\"message\":\"Content-Length required\"}}")
                return
            }
            // P1-9: auth is checked as soon as the headers are parsed, BEFORE
            // the body is read — an unauthenticated request can no longer
            // trickle its body to hold a worker thread. P0-4: /v1 is
            // auth-required, always; a blank key is never a free pass.
            // Wishlist item 8: the unified key or any enabled per-client key
            // works; the request log shows which key served the call.
            val who: String
            val keyId: String
            if (path.startsWith("/v1")) {
                val uk = Store.settings.unifiedKey
                if (uk.isBlank() && Store.clientKeysSnapshot().isEmpty()) {
                    note(path, "no access key")
                    reply(s, 503, "{\"error\":{\"message\":\"server access key not set\"}}")
                    return
                }
                // Muse residual A14 r4: match + record are one atomic step
                // against revokeKey (authLock) — no authenticated-but-
                // unrecorded window for a concurrent revoke to miss.
                val mk = synchronized(authLock) {
                    val m = matchKeyId(hd.auth)
                    if (m != null) {
                        try { synchronized(activeSockets) { activeSockets[s] = m.second } }
                        catch (e: Exception) {}
                    }
                    m
                } ?: run {
                        note(path, "unauthorized")
                        reply(s, 401, "{\"error\":{\"message\":\"invalid api key\"}}")
                        return
                    }
                who = mk.first
                keyId = mk.second
            } else {
                who = matchKey(hd.auth) ?: ""
                keyId = ""
            }
            // Muse residual A12: the body is read only for the two routes
            // that use it — a non-/v1 request used to be able to trickle a
            // whole body at an unauthenticated worker before its 404.
            // 100-Continue rides the same gate.
            val needsBody = path.startsWith("/v1/chat") || path.startsWith("/v1/messages")
            if (needsBody && hd.expectContinue && hd.contentLength in 1..maxBody) {
                s.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
            }
            // P1-9: the body read is bounded by the total request deadline,
            // not just the per-read socket timeout.
            val body = if (needsBody && hd.contentLength > 0) try {
                readBody(inp, hd.contentLength, deadline, s)
            } catch (e: IllegalStateException) {
                note(path, "request deadline exceeded")
                reply(s, 408, "{\"error\":{\"message\":\"request deadline exceeded\"}}")
                return
            } else if (needsBody && hd.chunked) try {
                readChunked(inp, deadline, maxBody, s)
            } catch (e: IllegalStateException) {
                note(path, "bad chunked body: " + (e.message ?: ""))
                if ((e.message ?: "").contains("too large"))
                    reply(s, 413, "{\"error\":{\"message\":\"request body too large\"}}")
                else
                    reply(s, 400, "{\"error\":{\"message\":\"bad chunked body\"}}")
                return
            } else ""
            when {
                method == "GET" && path == "/v1/models" -> { note(path, "ok"); reply(s, 200, modelsJson()) }
                method == "POST" && path == "/v1/chat/completions" -> chat(s, body, who)
                method == "POST" && path == "/v1/messages" -> anthropic(s, body, who)
                method == "GET" && path == "/" ->
                    reply(s, 200, "{\"service\":\"LightChat LAN server\",\"endpoints\":[\"/v1/models\",\"/v1/chat/completions\",\"/v1/messages\"]}")
                else -> reply(s, 404, "{\"error\":{\"message\":\"not found\"}}")
            }
        } catch (e: Exception) {
            Store.log("lan handle: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            try { synchronized(activeSockets) { activeSockets.remove(s) } } catch (e: Exception) {}
            try { s.close() } catch (e: Exception) {}
        }
    }

    /** OpenAI-shaped chat completion. model "providerId/model" pins the chain
     *  start; anything else routes from the default provider. */
    private fun chat(s: Socket, body: String, who: String) {
        val j = try { JSONObject(body) } catch (e: Exception) {
            reply(s, 400, "{\"error\":{\"message\":\"bad json\"}}"); return
        }
        val primary = pickPrimary(j.optString("model"))
            ?: run { reply(s, 500, "{\"error\":{\"message\":\"no provider configured\"}}"); return }
        val model = pickModel(j.optString("model"), primary)
        // P1-13: "" means no servable model (outside the Allowed set, or
        // an empty request with nothing admitted) — refuse with a clean
        // 400 instead of firing an upstream request with an empty id.
        modelRefusal(j.optString("model"), model)?.let { why ->
            reply(s, 400, "{\"error\":{\"message\":\"" + why + "\"}}")
            return
        }
        // P2-7: malformed messages array is a 400, not a closed socket.
        val msgs = openAiMessages(j) ?: run {
            reply(s, 400, "{\"error\":{\"message\":\"malformed messages array\"}}")
            return
        }
        val system = systemOf(j)
        // Muse residual C12: the OpenAI-shaped proxy used to drop the
        // client's sampling params; they now ride through to the upstream.
        val apiParams = ModelParams.apiParamsFromOpenAI(j)
        if (j.optBoolean("stream", false)) {
            val out = s.getOutputStream()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            val id = "chatcmpl-" + UUID.randomUUID().toString().substring(0, 8)
            val flag = StopFlag()
            // Muse residual A14 r2: a client that vanishes mid-stream used to
            // keep burning upstream quota until the NEXT delta's write failed
            // — a long silent thinking stretch streamed to nobody. A watcher
            // parks on the client socket and stops the flag the moment the
            // peer closes; the P1-28 watchdog then cancels the upstream call.
            armCloseWatch(s, flag)
            ChatClient.streamAuto(primary, model, Store.settings.autoFailover, system, msgs, flag,
                apiParams = apiParams,
                onDelta = { d ->
                    val chunk = JSONObject()
                        .put("id", id).put("object", "chat.completion.chunk")
                        .put("choices", JSONArray().put(
                            JSONObject().put("delta", JSONObject().put("content", d))))
                    try { out.write(("data: " + chunk + "\n\n").toByteArray()); out.flush() }
                    catch (e: Exception) { flag.stop() }
                },
                onSwitch = {},
                onDone = { _, _ ->
                    note("/v1/chat/completions", "ok · " + model + " · " + who)
                    try { out.write("data: [DONE]\n\n".toByteArray()); out.flush() } catch (e: Exception) {}
                },
                onError = { m, _ ->
                    note("/v1/chat/completions", "fail · " + m.take(60))
                    try {
                        out.write(("data: " + JSONObject().put("error", m) + "\n\n").toByteArray())
                        out.write("data: [DONE]\n\n".toByteArray()); out.flush()
                    } catch (e: Exception) {}
                })
        } else {
            // Muse residual A14 r3 (Dec 15): the non-streaming path had no
            // close watcher — a vanished client let the upstream request run
            // to completion. The watcher now stops the flag and complete()
            // cancels the upstream call with it.
            val closeFlag = StopFlag()
            armCloseWatch(s, closeFlag)
            val (full, err) = ChatClient.complete(primary, model, system, msgs, apiParams = apiParams, stop = closeFlag)
            if (full.isEmpty()) {
                note("/v1/chat/completions", "fail · " + err.take(60))
                reply(s, 502, "{\"error\":{\"message\":" + JSONObject.quote(err) + "}}")
                return
            }
            note("/v1/chat/completions", "ok · " + model + " · " + who)
            val out = JSONObject()
                .put("id", "chatcmpl-" + UUID.randomUUID().toString().substring(0, 8))
                .put("object", "chat.completion")
                .put("model", j.optString("model"))
                .put("choices", JSONArray().put(JSONObject()
                    .put("message", JSONObject().put("role", "assistant").put("content", full))
                    .put("finish_reason", "stop")))
                .put("usage", JSONObject()
                    .put("prompt_tokens", msgs.sumOf { it.content.length / 4 })
                    .put("completion_tokens", full.length / 4))
            reply(s, 200, out.toString())
        }
    }

    /** Anthropic-shaped message. Wishlist item 8: stream=true gets a real
     *  Anthropic SSE stream (message_start → content_block_delta… →
     *  message_stop) fed straight from the routed provider's stream;
     *  stream=false keeps the full-content response in one shot. */
    private fun anthropic(s: Socket, body: String, who: String) {
        val j = try { JSONObject(body) } catch (e: Exception) {
            reply(s, 400, "{\"type\":\"error\",\"error\":{\"message\":\"bad json\"}}"); return
        }
        val primary = pickPrimary(j.optString("model"))
            ?: run { reply(s, 500, "{\"type\":\"error\",\"error\":{\"message\":\"no provider configured\"}}"); return }
        val model = pickModel(j.optString("model"), primary)
        // P1-13: "" means no servable model (outside the Allowed set, or
        // an empty request with nothing admitted) — refuse with a clean
        // 400 instead of firing an upstream request with an empty id.
        modelRefusal(j.optString("model"), model)?.let { why ->
            reply(s, 400, "{\"error\":{\"message\":\"" + why + "\"}}")
            return
        }
        val msgs = ArrayList<Msg>()
        val ja = j.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until ja.length()) {
            // P2-7: malformed element is a 400, not a closed socket.
            val m = ja.optJSONObject(i) ?: run {
                reply(s, 400, "{\"type\":\"error\",\"error\":{\"message\":\"malformed messages array\"}}")
                return
            }
            msgs.add(Msg(m.optString("role", "user"), textOf(m), 0L))
        }
        // P2-A: Anthropic's "system" is a string or an array of content
        // blocks — optString used to stringify the whole JSON array into
        // the prompt.
        val system = anthropicSystem(j)
        // Muse residual C12: the Anthropic-shaped proxy used to drop the
        // client's temperature / max_tokens / top_p / stop_sequences; they
        // now ride through (stop_sequences remapped to OpenAI's stop).
        val apiParams = ModelParams.apiParamsFromAnthropic(j)
        if (j.optBoolean("stream", false)) {
            val out = s.getOutputStream()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            val id = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
            val flag = StopFlag()
            // Muse residual A14 r2: a client that vanishes mid-stream used to
            // keep burning upstream quota until the NEXT delta's write failed
            // — a long silent thinking stretch streamed to nobody. A watcher
            // parks on the client socket and stops the flag the moment the
            // peer closes; the P1-28 watchdog then cancels the upstream call.
            armCloseWatch(s, flag)
            var chars = 0L
            fun send(event: String, data: JSONObject) {
                try {
                    out.write(("event: " + event + "\ndata: " + data + "\n\n").toByteArray())
                    out.flush()
                } catch (e: Exception) { flag.stop() }
            }
            send("message_start", JSONObject()
                .put("type", "message_start")
                .put("message", JSONObject()
                    .put("id", id).put("type", "message").put("role", "assistant")
                    .put("model", j.optString("model"))
                    .put("content", JSONArray())
                    .put("usage", JSONObject()
                        .put("input_tokens", msgs.sumOf { it.content.length / 4 })
                        .put("output_tokens", 0))))
            send("content_block_start", JSONObject()
                .put("type", "content_block_start").put("index", 0)
                .put("content_block", JSONObject().put("type", "text").put("text", "")))
            ChatClient.streamAuto(primary, model, Store.settings.autoFailover, system, msgs, flag,
                apiParams = apiParams,
                onDelta = { d ->
                    chars += d.length
                    send("content_block_delta", JSONObject()
                        .put("type", "content_block_delta").put("index", 0)
                        .put("delta", JSONObject().put("type", "text_delta").put("text", d)))
                },
                onSwitch = {},
                onDone = { _, _ ->
                    note("/v1/messages", "ok · " + model + " · " + who)
                    send("content_block_stop", JSONObject()
                        .put("type", "content_block_stop").put("index", 0))
                    send("message_delta", JSONObject()
                        .put("type", "message_delta")
                        .put("delta", JSONObject().put("stop_reason", "end_turn"))
                        .put("usage", JSONObject().put("output_tokens", chars / 4)))
                    send("message_stop", JSONObject().put("type", "message_stop"))
                },
                onError = { m, _ ->
                    note("/v1/messages", "fail · " + m.take(60))
                    send("error", JSONObject().put("type", "error")
                        .put("error", JSONObject().put("type", "api_error").put("message", m)))
                    send("message_stop", JSONObject().put("type", "message_stop"))
                })
            return
        }
        // Muse residual A14 r3 (Dec 15): the non-streaming path had no
        // close watcher — a vanished client let the upstream request run
        // to completion. The watcher now stops the flag and complete()
        // cancels the upstream call with it.
        val closeFlag = StopFlag()
        armCloseWatch(s, closeFlag)
        val (full, err) = ChatClient.complete(primary, model, system, msgs, apiParams = apiParams, stop = closeFlag)
        if (full.isEmpty()) {
            note("/v1/messages", "fail · " + err.take(60))
            reply(s, 502, "{\"type\":\"error\",\"error\":{\"message\":" + JSONObject.quote(err) + "}}")
            return
        }
        note("/v1/messages", "ok · " + model + " · " + who)
        val out = JSONObject()
            .put("id", "msg_" + UUID.randomUUID().toString().substring(0, 8))
            .put("type", "message")
            .put("role", "assistant")
            .put("model", j.optString("model"))
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", full)))
            .put("stop_reason", "end_turn")
            .put("usage", JSONObject()
                .put("input_tokens", msgs.sumOf { it.content.length / 4 })
                .put("output_tokens", full.length / 4))
        reply(s, 200, out.toString())
    }

    private fun pickPrimary(model: String): Provider? {
        val slash = model.indexOf('/')
        if (slash > 0) Store.provider(model.substring(0, slash))?.let {
            // P1-13: a LAN pin used to bypass the enabled gate the chat UI
            // honours — a disabled provider kept spending its quota through
            // the LAN API. Pinning a disabled provider is refused.
            if (!it.enabled) return null
            return it
        }
        return Store.defaultProvider()
    }

    /** Muse residual A13 r3 (Dec 15): the refusal decision both routes
     *  share. pickModel returning "" used to be refused only when the
     *  REQUESTED model was non-empty — an empty-model request with no
     *  Allowed-admitted model (or an empty model list) proceeded into
     *  streamAuto with an empty model id and fired an upstream call
     *  instead of a clean 400. Any empty pick now refuses. */
    internal fun modelRefusal(requested: String, picked: String): String? = when {
        picked.isNotEmpty() -> null
        requested.isEmpty() -> "no model available"
        else -> "model not allowed"
    }

    internal fun pickModel(model: String, primary: Provider): String {
        val slash = model.indexOf('/')
        if (slash > 0 && Store.provider(model.substring(0, slash)) != null) {
            val m = model.substring(slash + 1)
            // P1-13: the Allowed set binds a pinned model too.
            if (primary.allowed.isNotEmpty() && m !in primary.allowed) return ""
            return m
        }
        // Muse residual A13: a BARE model id (no "provider/" pin) or an
        // unknown-prefix id fell through WITHOUT the Allowed-set check —
        // only pinned ids were bound. Any requested id clears the set too
        // (an unknown-prefix id is matched as-is against the default
        // provider's set, so "evil/model" cannot smuggle through).
        if (model.isEmpty()) {
            // Muse residual A13 r2 (Dec 15): the EMPTY id still returned the
            // first listed model without consulting the Allowed set. Walk the
            // list and return the first model the set admits.
            return primary.models.firstOrNull { primary.allowed.isEmpty() || it in primary.allowed } ?: ""
        }
        if (primary.allowed.isNotEmpty() && model !in primary.allowed) return ""
        return model
    }

    private fun systemOf(j: JSONObject): String {
        val msgs = j.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i)
            if (m.optString("role") == "system") return textOf(m)
        }
        return Store.settings.systemPrompt
    }

    /** P2-A: the Anthropic "system" field is a string or an array of content
     *  blocks; only text blocks belong in the prompt. Internal so the JVM
     *  tests can pin it. */
    internal fun anthropicSystem(j: JSONObject): String {
        val sys = j.opt("system")
        if (sys is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until sys.length()) {
                val b = sys.optJSONObject(i) ?: continue
                val t = b.optString("text")
                if (t.isNotBlank()) { if (sb.isNotEmpty()) sb.append("\n"); sb.append(t) }
            }
            return sb.toString()
        }
        return j.optString("system", Store.settings.systemPrompt)
    }

    /** null = a non-object element inside "messages" — the caller replies
     *  400 (P2-7: it used to throw past the handler and close the socket
     *  with no HTTP response). */
    private fun openAiMessages(j: JSONObject): List<Msg>? {
        val msgs = ArrayList<Msg>()
        val ja = j.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until ja.length()) {
            val m = ja.optJSONObject(i) ?: return null
            val role = m.optString("role", "user")
            if (role == "system") continue
            msgs.add(Msg(role, textOf(m), 0L))
        }
        return msgs
    }

    /** content is a string or the OpenAI parts array; only text is kept. */
    private fun textOf(m: JSONObject): String {
        val c = m.opt("content") ?: return ""
        // P2-7: JSON null arrived here as JSONObject.NULL and became the
        // literal string "null" — OpenAI semantics: null content is empty.
        if (c === JSONObject.NULL) return ""
        if (c is JSONArray) {
            val sb = StringBuilder()
            for (k in 0 until c.length()) sb.append(c.optJSONObject(k)?.optString("text") ?: "")
            return sb.toString()
        }
        return c.toString()
    }

    private fun modelsJson(): String =
        JSONObject().put("object", "list").put("data", modelsDataFor(Store.providersSnapshot(true))).toString()

    /** Muse residual A13, testable core: the /v1/models data array — enabled
     *  providers only, and when a provider carries an Allowed set only the
     *  models it would actually serve (the list used to offer everything). */
    internal fun modelsDataFor(provs: List<Provider>): JSONArray {
        val data = JSONArray()
        for (p in provs) {
            if (!p.enabled || p.models.isEmpty()) continue
            val allowed = p.allowed
            for (m in p.models.toList()) {  // batch-4 (item 2): the snapshot shares model lists with the live objects
                if (allowed.isNotEmpty() && m !in allowed) continue
                data.put(JSONObject().put("id", p.id + "/" + m)
                    .put("object", "model").put("owned_by", p.name))
            }
        }
        return data
    }

    private fun reply(s: Socket, code: Int, body: String) {
        val b = body.toByteArray()
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${b.size}\r\n" +
            "Connection: close\r\n\r\n"
        s.getOutputStream().write(head.toByteArray() + b)
        s.getOutputStream().flush()
    }
}
