package bd.desertfox.lightchat

/** Round-1 verification, 6a + P0-1: sibling markdown segments keep their
 *  formatting in the exported .docx (the old depth-on-siblings went plain past
 *  segment 24), pathological nesting stays capped with no crash, and the combo
 *  watchdog cancels the ACTUALLY running call — a disarm cancels nothing. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }
    // build() returns a .docx ZIP; the assertions read word/document.xml out of it.
    fun docXml(b: ByteArray): String {
        var out = ""
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(b)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (e.name == "word/document.xml") out = z.readBytes().toString(Charsets.UTF_8)
                e = z.nextEntry
            }
        }
        return out
    }

    // 6a: 100 sequential **a** segments on one line — every one exports as a
    // bold run (>= 100 <w:b/> markers), no plain-text fallback anywhere.
    run {
        val xml = docXml(DocxWriter.build("t\n" + "**a**".repeat(100)))
        ck("6a: 100 sequential bolds all formatted", Regex("<w:b/>").findAll(xml).count() >= 100)
    }
    // 6a: deep nesting is still capped (P0-5 stays fixed) — no crash, output.
    run {
        val xml = docXml(DocxWriter.build("t\n" + "[".repeat(15000) + "x](http://e)"))
        ck("6a: 15000-deep nesting no crash", xml.isNotEmpty())
    }
    // 6a: mixed siblings (bold, code, link) all keep their own styling.
    run {
        val xml = docXml(DocxWriter.build("t\n" + List(60) { if (it % 3 == 0) "**a**" else if (it % 3 == 1) "`c`" else "[l](http://e)" }.joinToString(" ")))
        ck("6a: mixed 60 siblings formatted", Regex("<w:b/>").findAll(xml).count() >= 20)
    }

    // P0-1: on timeout the watchdog cancels the call the fallback pointed it
    // at (flag.call), not a stale one.
    run {
        val fresp = java.util.concurrent.atomic.AtomicBoolean(false)
        val to = java.util.concurrent.atomic.AtomicBoolean(false)
        val flag = StopFlag()
        val call = okhttp3.OkHttpClient().newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:1/x").build())
        flag.call = call
        // P1-28: the watchdog cancels the callRef's call, never flag.call.
        val callRef = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(call)
        val t = ChatClient.armWatchdog(120, fresp, flag, to, callRef)
        t.join(10_000)
        ck("watchdog cancels the running call", to.get() && call.isCanceled() && !t.isAlive)
    }
    // P1-28: a late watchdog cancels ITS OWN call — flag.call may already
    // point at the NEXT candidate's in-flight call, which must survive.
    run {
        val fresp = java.util.concurrent.atomic.AtomicBoolean(false)
        val to = java.util.concurrent.atomic.AtomicBoolean(false)
        val flag = StopFlag()
        val mine = okhttp3.OkHttpClient().newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:1/x").build())
        val other = okhttp3.OkHttpClient().newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:1/y").build())
        flag.call = other
        val t = ChatClient.armWatchdog(120, fresp, flag, to,
            java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(mine))
        t.join(10_000)
        ck("watchdog cancels only its own call", to.get() && mine.isCanceled() &&
            !other.isCanceled() && !t.isAlive)
    }
    // P0-1: an interrupt (the first-response path) disarms the watchdog and
    // cancels nothing.
    run {
        val fresp = java.util.concurrent.atomic.AtomicBoolean(false)
        val to = java.util.concurrent.atomic.AtomicBoolean(false)
        val flag = StopFlag()
        val call = okhttp3.OkHttpClient().newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:1/x").build())
        flag.call = call
        val t = ChatClient.armWatchdog(2000, fresp, flag, to)
        Thread.sleep(40)
        t.interrupt()
        t.join(10_000)
        ck("disarm cancels nothing", !to.get() && !call.isCanceled() && !t.isAlive)
    }

    println("TestMain35 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
