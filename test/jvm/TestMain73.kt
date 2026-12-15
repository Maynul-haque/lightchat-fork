package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/** TestMain73 — Group-R regressions (Muse re-verification Dec 15):
 *  R1 wipe-resurrection (withRestoreQuiesced resave=false) and R2
 *  API-24-safe base64 (java.util.Base64 / readNBytes removal). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean) {
        if (ok) pass++ else { fail++; println("FAIL $name") }
    }

    // ---- R2: hand-rolled B64 must match java.util.Base64 exactly
    val sizes = listOf(0, 1, 2, 3, 4, 5, 57, 9216, 9217, 30000)
    for (sz in sizes) {
        val data = ByteArray(sz) { ((it * 31 + 7) and 0xFF).toByte() }
        val mine = B64.encode(data)
        val ref = java.util.Base64.getEncoder().encodeToString(data)
        ck("b64 encode $sz matches jdk", mine == ref)
        val dec = B64.decode(mine)
        ck("b64 roundtrip $sz", dec != null && dec.contentEquals(data))
    }
    ck("b64 reject bad length", B64.decode("ABC") == null)
    ck("b64 reject bad char", B64.decode("AB@D") == null)
    ck("b64 reject early pad", B64.decode("=AAA") == null)
    ck("b64 reject triple pad", B64.decode("A===") == null)
    ck("b64 reject mid pad", B64.decode("AA=A") == null)
    ck("b64 reject whitespace", B64.decode("AAAA\n") == null)
    ck("b64 empty", B64.decode("") != null && B64.decode("")!!.isEmpty())

    // ---- R2: restore path through B64 (write + corrupt counted, no crash)
    val tmp = File.createTempFile("t73src", ".bin")
    tmp.writeBytes(ByteArray(12345) { ((it * 17 + 3) and 0xFF).toByte() })
    val home = File.createTempFile("t73home", "d")
    home.delete(); home.mkdirs()
    val atts = JSONArray().put(JSONObject().put("p", "a.bin").put("b", B64.encode(tmp.readBytes())))
    val (w, sk) = Backup.restoreAttFiles(JSONObject().put("atts", atts), home)
    ck("restoreAttFiles writes", w == 1 && sk == 0 && File(home, "a.bin").length() == 12345L)
    val bad = JSONArray().put(JSONObject().put("p", "b.bin").put("b", "not@base64!!"))
    val det = ArrayList<String>()
    val (w2, sk2) = Backup.restoreAttFiles(JSONObject().put("atts", bad), home, detail = det)
    ck("restoreAttFiles corrupt counted", w2 == 0 && sk2 == 1 && det.any { it.contains("corrupt base64") })
    tmp.delete(); home.deleteRecursively()

    // ---- R1: resave=false (wipe) must NOT re-schedule the pre-wipe flush
    Store.save()  // flags set + debounced flush scheduled
    val r = Store.withRestoreQuiesced(resave = false) { 42 }
    ck("r1 block value returned", r == 42)
    ck("r1 flags cleared, no flush scheduled",
        !Store.dirtyPending() && !Store.flushScheduledForTest())
    // ---- R1: default restore path still re-saves (A7 behaviour kept)
    Store.withRestoreQuiesced { }
    ck("r1 default resave still schedules", Store.flushScheduledForTest())

    println("TestMain73 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
    exitProcess(0)
}
