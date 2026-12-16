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

    /** One timestamped line. Never throws. Credential-shaped strings are
     *  masked before anything reaches disk (P2-A). */
    fun log(tag: String, msg: String) {
        val line = ts() + " " + tag + " " + redact(msg)
        io.execute { writeLineNow(line) }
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
        try {
            val ctx = appCtx ?: return
            File(ctx.filesDir, FILE).delete()
        } catch (e: Exception) {
        }
    }

    /** Owner bug (Dec 14): the Logs screen's Clear used to leave errors.log
     *  (PROVIDER ERROR BODIES) alive. Wipe it together with the rest. */
    fun clearErrors() {
        try {
            val ctx = appCtx ?: return
            File(ctx.filesDir, ERR_FILE).delete()
        } catch (e: Exception) {
        }
    }

    // v1.4.6 item 73: the last 20 provider error bodies, one line each.
    private const val ERR_FILE = "errors.log"
    private const val ERR_MAX = 20
    private val errLock = Any()

    /** C17 r3: configured secrets beyond provider keys, snapshotted the same
     *  defensive way redact() walks provider keys — a UI edit mid-iteration
     *  must never throw and skip the whole redaction. */
    internal fun extraSecrets(): List<String> {
        val out = ArrayList<String>()
        try {
            val s = Store.settings
            for (k in listOf(s.unifiedKey, s.searchBraveKey, s.searchTavilyKey,
                    s.searchSerperKey, s.searchExaKey))
                if (k.length >= 4) out.add(k)
            for (ck in s.clientKeys.toList()) if (ck.key.length >= 4) out.add(ck.key)
            for (m in s.mcpServers.toList()) if (m.headerValue.length >= 4) out.add(m.headerValue)
        } catch (e: Exception) {
        }
        try {
            for (p in Store.providersSnapshot(true))
                for (v in p.customHeaders.values.toList()) if (v.length >= 4) out.add(v)
        } catch (e: Exception) {
        }
        return out
    }

    /** P2-31: anything that looks like a credential is masked before an
     *  error body reaches errors.log — sk- style keys, Bearer tokens, and
     *  any configured key substring. Status/provider/model stay for debug. */
    internal fun redact(s: String): String {
        var r = s.replace(Regex("sk-[A-Za-z0-9_\\-]{8,}"), "sk-[redacted]")
        // Muse residual C17 r2 (Dec 15): lowercase "bearer ..." leaked (the
        // pattern was case-sensitive).
        r = r.replace(Regex("(?i)bearer\\s+[A-Za-z0-9._\\-+/=]{8,}"), "Bearer [redacted]")
        // P2-A: the x-api-key header (Anthropic-style) leaked its value.
        r = r.replace(Regex("(?i)x-api-key\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{8,}"), "x-api-key: [redacted]")
        // P2-C#17: query- and body-style leaks — key=..., api_key=..., token=...
        r = r.replace(Regex("(?i)api[_-]?key\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{8,}"), "api_key=[redacted]")
        r = r.replace(Regex("(?i)(access[_-]?token|auth[_-]?token|refresh[_-]?token)\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{8,}"), "token=[redacted]")
        // Muse residual C17 r2 (Dec 15): bare key= / token= (no api prefix),
        // password= and a JSON-quoted bare "key"/"password" still leaked.
        r = r.replace(Regex("(?i)\\bkey\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{12,}"), "key=[redacted]")
        r = r.replace(Regex("(?i)\\btoken\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{12,}"), "token=[redacted]")
        // C17 r3: the value class was \S — it swallowed the rest of the
        // line (& next query param, quotes, trailing prose). Stop the value
        // at structural characters instead.
        r = r.replace(Regex("(?i)\\bpassword\\s*[:=]\\s*\"?[^&?;<>()\\[\\]{},\\s\"']{6,}\"?"), "password=[redacted]")
        r = r.replace(Regex("(?i)\"(key|password)\"\\s*:\\s*\"[^\"]{6,}\""), "\"$1\": \"[redacted]\"")
        // P2-C#17: quoted-JSON bodies, Basic auth, JWTs and Google keys all
        // slipped past the header-style patterns.
        r = r.replace(Regex("(?i)\"(api[_-]?key|apikey|secret|client[_-]?secret|token|access[_-]?token|refresh[_-]?token|subscription[_-]?key)\"\\s*:\\s*\"[^\"]{6,}\""), "\"$1\": \"[redacted]\"")
        // C17 r4: the same credential keys in SINGLE-quoted bodies (a
        // YAML-style or hand-built JSON line) leaked their values.
        r = r.replace(Regex("(?i)'(api[_-]?key|apikey|secret|client[_-]?secret|token|access[_-]?token|refresh[_-]?token|subscription[_-]?key)'\\s*:\\s*'[^']{6,}'"), "'$1': '[redacted]'")
        r = r.replace(Regex("(?i)basic\\s+[A-Za-z0-9+/=]{16,}"), "Basic [redacted]")
        r = r.replace(Regex("eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}"), "[redacted-jwt]")
        r = r.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[redacted]")
        r = r.replace(Regex("(?i)x-subscription-token\\s*[:=]\\s*[A-Za-z0-9._\\-+/=]{8,}"), "x-subscription-token: [redacted]")
        // C17 r3 (Dec 15): bare secret= / client_secret= assignments and
        // single-quoted credential values leaked their values, the value
        // classes missed base64url '+'/'/'/'=', and short JWTs (two
        // segments, or short parts) slipped past the 3x8+ pattern.
        r = r.replace(Regex("(?i)\\b((?:client[_-]?)?secret)\\s*[:=]\\s*\"?[^&?;<>()\\[\\]{},\\s\"\']{6,}\"?"), "$1=[redacted]")
        r = r.replace(Regex("(?i)\\b(key|token|secret|password|api[_-]?key|client[_-]?secret)\\s*[:=]\\s*'[^']{6,}'"), "$1=[redacted]")
        r = r.replace(Regex("eyJ[A-Za-z0-9_\\-+/=]{2,}(?:\\.[A-Za-z0-9_\\-+/=]{2,}){1,3}"), "[redacted-jwt]")
        // P2-A: redact used to iterate the LIVE provider list — a UI edit
        // mid-iteration threw and the WHOLE redaction was skipped, leaking
        // every key in the line. Walk the snapshot instead.
        try {
            for (p in Store.providersSnapshot(true)) for (k in p.validKeys())
                if (k.length >= 4) r = r.replace(k, "[redacted]")
        } catch (e: Exception) {
        }
        // C17 r3: configured secrets beyond provider keys — the search
        // provider keys, the LAN unified key, per-client LAN keys, provider
        // custom-header values and (fork) MCP auth header values — masked
        // like provider keys whenever a trace line carries them.
        for (k in extraSecrets()) r = r.replace(k, "[redacted]")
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
        io.execute {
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
