package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/** TestMain83 — Muse exact-patch round (Dec 15): G1 collectAtts
 *  production shape, R1 wipe split-save, R3 rejection untrack,
 *  B50 asked-page count. Later items append at the marked insert point. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // ---- G1: production chats shape ("messages") collects attachments
    run {
        val home = java.nio.file.Files.createTempDirectory("t83g1").toFile()
        File(home, "a.png").writeBytes(ByteArray(10))
        File(home, "doc.pdf").writeBytes(ByteArray(10))
        File(home, "doc_p1.jpg").writeBytes(ByteArray(10))
        File(home, "bad.bin").mkdirs()   // unreadable as a file
        val chats = JSONArray(
            """[{"id":"c1","messages":[{"role":"user","content":"x","ts":1,"atts":[
                {"path":"a.png"},{"path":"doc.pdf","pages":["doc_p1.jpg"]},
                {"path":"bad.bin"},{"path":"gone.png"}]}]}]""")
        val det = ArrayList<String>()
        val (out, skipped) = Backup.collectAtts(chats, home, detail = det)
        val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
        ck("g1 production shape collects att + page files",
            paths.containsAll(listOf("a.png", "doc.pdf", "doc_p1.jpg")) && out.length() == 3,
            "paths=$paths")
        ck("g1 unreadable + missing counted, rest still export",
            skipped == 2 && det.any { it.contains("skip unreadable: bad.bin") },
            "skipped=$skipped det=$det")
        home.deleteRecursively()
    }

    // ---- R1: save during wipe-quiesce schedules nothing after release;
    // a save after release schedules again (fresh state may flush)
    run {
        Store.withRestoreQuiesced(resave = false) { Store.save() }
        ck("r1 save inside wipe-quiesce leaves no flush, no dirty",
            !Store.flushScheduledForTest() && !Store.dirtyPending())
        Store.save()
        ck("r1 save after wipe release schedules normally",
            Store.flushScheduledForTest())
        // restore path still re-saves (resave=true behaviour kept)
        Store.withRestoreQuiesced { }
        ck("r1 restore resave still schedules", Store.flushScheduledForTest())
    }

    // ---- R3: rejected socket leaves both maps and is closed
    run {
        val s = java.net.Socket()
        synchronized(LanServer.activeSockets) { LanServer.activeSockets[s] = "" }
        synchronized(LanServer.queuedSockets) { LanServer.queuedSockets[s] = 1L }
        LanServer.untrackRejected(s)
        val inActive = synchronized(LanServer.activeSockets) { LanServer.activeSockets.containsKey(s) }
        val inQueued = synchronized(LanServer.queuedSockets) { LanServer.queuedSockets.containsKey(s) }
        ck("r3 rejection untracks active + queued and closes",
            !inActive && !inQueued && s.isClosed)
    }

    // ---- B50: asked-page count filters out-of-range, caps the null case
    ck("b50 asked filters invalid + dup pages",
        Attachments.askedPageCount(listOf(1, 2, 99, 2, 0, -1), 10) == 2)
    ck("b50 asked null caps at MAX_PAGES",
        Attachments.askedPageCount(null, 20) == PdfPages.MAX_PAGES)
    ck("b50 asked null under cap is total",
        Attachments.askedPageCount(null, 5) == 5)
    ck("b50 asked all-invalid is zero",
        Attachments.askedPageCount(listOf(99), 10) == 0)

    // ==== INSERT POINT: later exact-patch items append blocks here ====

    println("TestMain83 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
    exitProcess(0)
}
