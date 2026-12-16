package bd.desertfox.lightchat

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tiny crash-proof trace log (v0.5.1 hotfix).
 *
 *  Appends short timestamped lines to debug.log in the app's files dir and
 *  flushes on every write (appendText opens, writes and closes), so the log
 *  survives a crash and the next launch can show what the app was doing.
 *
 *  Privacy: only event names, counts, durations and error messages are
 *  logged — never API keys, request bodies, message content or header values.
 *  v1.4.6 item 73: provider ERROR bodies (first ~500 chars, whitespace
 *  flattened) go to a separate errors.log ring via errorBody() — still no
 *  keys and no message content, only provider error text.
 *
 *  The file is capped at ~200 KB (oldest half is dropped when it grows past
 *  the cap) so it never grows without bound. */
object TraceLog {
    private const val FILE = "debug.log"
    private const val CRASH_FILE = "crash.log"
    private const val MAX_BYTES = 200L * 1024
    // P2-31: crash.log is capped like debug.log — it used to grow without
    // bound.
    private const val CRASH_MAX = 100L * 1024
    private const val READ_CAP = 12000
    private var appCtx: Context? = null
    private val lock = Any()
    private var handlerInstalled = false

    fun init(c: Context) {
        if (appCtx == null) appCtx = c.applicationContext
    }

    private fun ts(): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())

    // P2-A: the writer runs on its own single thread — the old log()
    // opened, wrote and closed the file (and at 200 KB read the WHOLE file
    // to trim it) on every caller's thread, UI and network threads
    // included. Crash-path lines still write synchronously (writeLineNow).
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "lc-tracelog").apply { isDaemon = true }
    }

    /** P2 part2 #22: clear-generation gate. log()/errorBody() enqueue
     *  on the io thread while clear()/clearErrors() deleted directly —
     *  a write queued before Clear executed after the deletion and
     *  recreated the file with pre-clear entries. Each enqueue stamps
     *  the current generation; clear bumps it, and a stale-stamped
     *  write is dropped. Pure, so the JVM suite pins it. */
    internal class ClearGate {
        @Volatile private var gen = 0
        fun stamp(): Int = gen
        fun clear() { synchronized(this) { gen++ } }
        fun alive(stamp: Int): Boolean = stamp == gen
    }
    private val logGate = ClearGate()
    private val errGate = ClearGate()

    /** One timestamped line. Never throws. Credential-shaped strings are
     *  masked before anything reaches disk (P2-A). */
    fun log(tag: String, msg: String) {
        val line = ts() + " " + tag + " " + redact(msg)
        val g = logGate.stamp()
        io.execute { if (logGate.alive(g)) writeLineNow(line) }
    }

    private fun writeLineNow(line: String) {
        synchronized(lock) {
            try {
                val ctx = appCtx ?: return
                val f = File(ctx.filesDir, FILE)
                if (f.exists() && f.length() > MAX_BYTES) {
                    val t = f.readText()
                    f.writeText(t.substring((t.length / 2).coerceAtLeast(0)))
                }
                f.appendText(line + "\n")
            } catch (e: Exception) {
            }
        }
    }

    /** Last ~12 KB of the trace, for the Logs screen. Never throws. */
    fun readTail(): String {
        return try {
            val ctx = appCtx ?: return ""
            val f = File(ctx.filesDir, FILE)
            if (!f.exists()) return ""
            // P2-31: read from EOF backwards instead of loading the whole
            // file into RAM.
            val len = f.length()
            if (len <= READ_CAP) return f.readText()
            val start = (len - READ_CAP).toInt()
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(start.toLong())
                val bytes = ByteArray(READ_CAP)
                var off = 0
                while (off < READ_CAP) {
                    val n = raf.read(bytes, off, READ_CAP - off)
                    if (n < 0) break
                    off += n
                }
                var s = String(bytes, 0, off, Charsets.UTF_8)
                // drop the partial first line
                val nl = s.indexOf('\n')
                if (nl >= 0) s = s.substring(nl + 1)
                s
            }
        } catch (e: Exception) {
            ""
        }
    }

    fun clear() {
        // P2 part2 #22: bump first — queued pre-clear writes drop.
        logGate.clear()
        try {
            val ctx = appCtx ?: return
            synchronized(lock) { File(ctx.filesDir, FILE).delete() }
        } catch (e: Exception) {
        }
    }

    /** Owner bug (Dec 14): the Logs screen's Clear used to leave errors.log
     *  (PROVIDER ERROR BODIES) alive. Wipe it together with the rest. */
    fun clearErrors() {
        errGate.clear()
        try {
            val ctx = appCtx ?: return
            synchronized(errLock) { File(ctx.filesDir, ERR_FILE).delete() }
        } catch (e: Exception) {
        }
    }

    // v1.4.6 item 73: the last 20 provider error bodies, one line each.
    private const val ERR_FILE = "errors.log"
    private const val ERR_MAX = 20
    private val errLock = Any()

    /** C17 r5: one configured header value contributes itself AND its
     *  whitespace-separated parts (a stored "Bearer <token>" must mask the
     *  bare token too, not only the exact whole string). */
    private fun addHeaderValue(out: ArrayList<String>, v: String) {
        if (v.isNotBlank()) out.add(v)
        for (part in v.split(Regex("\\s+"))) if (part.length >= 4) out.add(part)
    }

    /** C17 r3/r5: configured secrets beyond provider keys, snapshotted
     *  under the store lock (clientKeys/mcpServers via Store's snapshot
     *  accessors; custom headers ride the deep provider snapshot, copied
     *  under each provider's monitor) — a UI edit mid-iteration must
     *  never throw CME and drop the remaining sources. Short secrets
     *  (<4 chars) are included too; maskConfigured bounds them to token
     *  matches so a 2-char key does not shred every log line. */
    internal fun extraSecrets(): List<String> {
        val out = ArrayList<String>()
        try {
            val s = Store.settings
            for (k in listOf(s.unifiedKey, s.searchBraveKey, s.searchTavilyKey,
                    s.searchSerperKey, s.searchExaKey))
                if (k.isNotBlank()) out.add(k)
            for (ck in Store.clientKeysSnapshot()) if (ck.key.isNotBlank()) out.add(ck.key)
            for (m in Store.mcpServersSnapshot()) addHeaderValue(out, m.headerValue)
        } catch (e: Exception) {
        }
        try {
            for (p in Store.providersSnapshot(true))
                for (v in p.customHeaders.values.toList()) addHeaderValue(out, v)
        } catch (e: Exception) {
        }
        return out
    }

    /** C17 r5: mask one configured secret. Long secrets mask as plain
     *  substrings; short ones (<4) only as standalone tokens, so they are
     *  covered without redacting every word that contains them. */
    private fun maskConfigured(r: String, secret: String): String {
        if (secret.isBlank()) return r
        return if (secret.length >= 4) r.replace(secret, "[redacted]")
        else r.replace(
            Regex("(?<![A-Za-z0-9])" + Regex.escape(secret) + "(?![A-Za-z0-9])"),
            "[redacted]")
    }

    /** P2-31: anything that looks like a credential is masked before an
     *  error body reaches errors.log — sk- style keys, Bearer <redacted>, and
     *  any configured key substring. Status/provider/model stay for debug.
     *
     *  C17 r5: no length floors left. Assignment values mask from 1 char
     *  (a structural char before 6 chars used to fail the whole match
     *  and leak the value), quoted values mask at any length, a JWT
     *  masks with a short head, 1-char segments and any segment count,
     *  and a bare non-Bearer Authorization header masks like Bearer.
     *  The unquoted value class stops at structural characters and must
     *  END on a non-dot, so "password=<redacted>." keeps its sentence
     *  period and "password=<redacted>, user=bob" keeps the next field. */
    internal fun redact(s: String): String {
        var r = s
        // R1-B P1-8: credential shapes the older patterns missed.
        // URL userinfo: https://user:<password>@host/ never reaches disk.
        r = r.replace(Regex("(?i)\\b((?:https?|ftp)://)[^/\\s:@]+:[^/\\s@]+@"),
            "$1[redacted]@")
        // Cookie / Set-Cookie: the whole pair chain, so a second pair
        // after ';' cannot leak either.
        r = r.replace(Regex(
            "(?i)\\b(cookie|set-cookie)\\s*:\\s*[^\\s]+(?:\\s*;\\s*[^\\s;]+)*"),
            "$1: [redacted]")
        // Quoted header values: Authorization: "<v>" (the unquoted header
        // pattern below excludes quote chars, so it never matched these).
        val hdr = "(?i)\\b(authorization|x-api-key|api[-_]?key|apikey|x-auth-token|auth-token|" +
            "x-subscription-token|ocp-apim-subscription-key)\\s*[:=]\\s*" +
            "(?:(?:bearer|basic|token|digest|hmac)\\s+)?"
        r = r.replace(Regex(hdr + "\"(?:\\\\.|[^\"\\\\])*\""), "$1: [redacted]")
        r = r.replace(Regex(hdr + "'(?:\\\\.|[^'\\\\])*'"), "$1: [redacted]")
        // Presigned / credential query parameters (X-Amz-Signature & co).
        r = r.replace(Regex(
            "(?i)([?&](?:x-amz-signature|x-goog-signature|signature|sig|access[_-]?token|" +
            "api[_-]?key|apikey|token|key|password|secret|auth|credential)=)[^&\\s\"'<>]+"),
            "$1[redacted]")
        // Bare well-known token shapes (unconfigured, echoed upstream).
        r = r.replace(Regex("\\bgh[pousr]_[A-Za-z0-9_]{20,}"), "[redacted]")
        r = r.replace(Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}"), "[redacted]")
        r = r.replace(Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), "[redacted]")
        r = r.replace(Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}"), "[redacted]")
        r = r.replace(Regex("\\bsk-[A-Za-z0-9_\\-]{1,}"), "sk-[redacted]")
        // Header-shaped leaks, any scheme or none: Authorization: <v>,
        // Authorization: Token <v>, x-api-key: <v>, api-key=<v>, ...
        r = r.replace(Regex(
            "(?i)\\b(authorization|x-api-key|api[-_]?key|apikey|x-auth-token|auth-token|" +
            "x-subscription-token|ocp-apim-subscription-key)\\s*[:=]\\s*" +
            "(?:(?:bearer|basic|token|digest|hmac)\\s+)?[^\\s,;\"']+"),
            "$1: [redacted]")
        r = r.replace(Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~\\-+/=]{1,}"), "Bearer [redacted]")
        r = r.replace(Regex("(?i)\\bbasic\\s+[A-Za-z0-9+/=]{1,}"), "Basic [redacted]")
        // Quoted JSON/YAML bodies, double- or single-quoted, any length.
        r = r.replace(Regex(
            "(?i)\"(api[_-]?key|apikey|secret|client[_-]?secret|token|access[_-]?token|" +
            "refresh[_-]?token|subscription[_-]?key|key|password|auth|credential|credentials|private[_-]?key|session|cookie)\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])*\""),
            "\"$1\": \"[redacted]\"")
        r = r.replace(Regex(
            "(?i)'(api[_-]?key|apikey|secret|client[_-]?secret|token|access[_-]?token|" +
            "refresh[_-]?token|subscription[_-]?key|key|password|auth|credential|credentials|private[_-]?key|session|cookie)'\\s*:\\s*'(?:\\\\.|[^'\\\\])*'"),
            "'$1': '[redacted]'")
        // Assignments: quoted value first, then unquoted. The key set is
        // credential-shaped only — bare key/token included, from 1 char.
        val assign = "(?i)\\b((?:client[_-]?)?secret|api[_-]?key|apikey|access[_-]?token|" +
            "refresh[_-]?token|auth[_-]?token|subscription[_-]?key|password|key|token|auth|credential|credentials|private[_-]?key|session|cookie)\\s*[:=]\\s*"
        r = r.replace(Regex(assign + "\"(?:\\\\.|[^\"\\\\])*\""), "$1=[redacted]")
        r = r.replace(Regex(assign + "'(?:\\\\.|[^'\\\\])*'"), "$1=[redacted]")
        r = r.replace(Regex(assign + "[^\\s,;&?<>\\[\\]{}\"']*[^\\s,;&?<>\\[\\]{}\"'.]"),
            "$1=[redacted]")
        // JWT/JWE: eyJ head of any length, any segment count/lengths.
        r = r.replace(Regex("eyJ[A-Za-z0-9_\\-+/=]*(?:\\.[A-Za-z0-9_\\-+/=]*)+"), "[redacted-jwt]")
        r = r.replace(Regex("AIza[0-9A-Za-z_\\-]{4,}"), "[redacted]")
        // Configured secrets: provider keys, then everything else the
        // user configured (search keys, LAN keys, header values).
        try {
            for (p in Store.providersSnapshot(true)) for (k in p.validKeys())
                r = maskConfigured(r, k)
        } catch (e: Exception) {
        }
        for (k in extraSecrets()) r = maskConfigured(r, k)
        return r
    }

    /** Record a provider error body (first ~500 chars, whitespace flattened).
     *  Provider error text only — never API keys or message content. */
    fun errorBody(code: Int, provider: String, model: String, body: String) {
        if (body.isBlank()) return
        val line = ts() + " | HTTP " + code + " | " + provider + " / " + model + " | " +
            redact(body.replace(Regex("\\s+"), " ").trim()).take(500)
        // batch-4 (item 16): the read-modify-write used to run on the
        // caller's thread (network threads, the UI thread included) — hand
        // it to the single writer thread like every other trace line.
        val g = errGate.stamp()
        io.execute {
            if (!errGate.alive(g)) return@execute
            synchronized(errLock) {
                try {
                    val ctx = appCtx ?: return@execute
                    val f = File(ctx.filesDir, ERR_FILE)
                    val lines = ArrayList<String>()
                    if (f.exists()) for (l in f.readText().lines()) if (l.isNotBlank()) lines.add(l)
                    lines.add(line)
                    while (lines.size > ERR_MAX) lines.removeAt(0)
                    f.writeText(lines.joinToString("\n") + "\n")
                } catch (e: Exception) {
                }
            }
        }
    }

    /** The error-body ring, for the Logs screen. Never throws. */
    fun readErrors(): String {
        return try {
            val ctx = appCtx ?: return ""
            val f = File(ctx.filesDir, ERR_FILE)
            if (!f.exists()) "" else Store.tailRead(f, 32_000)
        } catch (e: Exception) {
            ""
        }
    }

    /** Install the crash handler. Idempotent: safe to call from every
     *  Activity. MUST be called first in MainActivity.onCreate, before
     *  Store.load, so a crash during load is recorded — in v0.5.0 the
     *  handler was only installed at the end of Store.load(), so a crash
     *  during load left no crash.log at all.
     *
     *  The stacktrace is written to debug.log (and crash.log, as before),
     *  then the previous handler runs so the system crash dialog still shows. */
    fun installCrashHandler() {
        synchronized(lock) {
            if (handlerInstalled) return
            handlerInstalled = true
        }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val trace = Log.getStackTraceString(e)
                // P2-A: the crash path writes synchronously — the async
                // writer can be killed with the process before it flushes.
                // P2-C#16: the crash first line carried the raw exception
                // message — a message quoting a request body leaked keys.
                writeLineNow(ts() + " CRASH thread=" + t.name + " " +
                    e.javaClass.simpleName + ": " + redact(e.message ?: ""))
                // Full stacktrace, on its own lines, flushed immediately.
                synchronized(lock) {
                    try {
                        val ctx = appCtx
                        if (ctx != null) {
                            File(ctx.filesDir, FILE).appendText(redact(trace) + "\n")  // batch-4 (item 16): the raw stacktrace could carry a key
                            val cf = File(ctx.filesDir, CRASH_FILE)
                            if (cf.exists() && cf.length() > CRASH_MAX) {
                                val t = cf.readText()
                                cf.writeText(t.substring(t.length / 2))
                            }
                            // P2-C#16: crash.log appended the RAW trace —
                            // redact it like the trace file gets.
                            cf.appendText("\n==== " + ts() + " ====\n" + redact(trace))
                        }
                    } catch (ignored: Exception) {
                    }
                }
            } catch (ignored: Exception) {
            }
            prev?.uncaughtException(t, e)
        }
    }
}
