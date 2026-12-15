package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

/** Muse deep re-verification round, part A group 1: store retry/backoff
 *  (A1), atomic backup file pair (A4), validate caps/types/dups (A6),
 *  restore rollback helpers (A7), vault init retry (A10). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // --- A1: flush retry decision ---
    ck("a1 serialise-null-only retries",
        Store.flushRetryWanted(null, "{\"x\":1}", false, false, true, true, false, false))
    ck("a1 cfgLoadFailed null does NOT retry",
        !Store.flushRetryWanted(null, "{\"x\":1}", false, false, true, true, true, false))
    ck("a1 chatsLoadFailed null does NOT retry",
        !Store.flushRetryWanted("{\"x\":1}", null, false, false, true, true, false, true))
    ck("a1 write failure retries",
        Store.flushRetryWanted("{}", "{}", true, false, true, true, false, false))
    ck("a1 chats write failure retries",
        Store.flushRetryWanted("{}", "{}", false, true, true, true, false, false))
    ck("a1 clean pair does not retry",
        !Store.flushRetryWanted("{}", "{}", false, false, false, false, false, false))

    // --- A4: atomic backup snapshot ---
    val d = Files.createTempDirectory("t61").toFile()
    val cfgF = File(d, "config.json")
    val chatsF = File(d, "chats.json")
    cfgF.writeText("{\"providers\":[]}")
    chatsF.writeText("[{\"id\":\"c1\"}]")
    val snap = Store.backupSnapshot(cfgF, chatsF)
    ck("a4 snapshot pair", snap != null && snap.first == "{\"providers\":[]}" &&
        snap.second == "[{\"id\":\"c1\"}]", snap?.toString() ?: "null")
    chatsF.delete()
    ck("a4 missing chats file refuses", Store.backupSnapshot(cfgF, chatsF) == null)

    // --- A6: validate caps / types / dups ---
    fun baseCfg(): JSONObject = JSONObject()
        .put("providers", JSONArray().put(JSONObject().put("id", "p1")))
    fun baseBackup(): JSONObject = JSONObject()
        .put("app", "LightChat")
        .put("config", baseCfg())
        .put("chats", JSONArray())
    ck("a6 minimal valid passes", Backup.validateBackup(baseBackup().toString()) == null,
        Backup.validateBackup(baseBackup().toString()) ?: "ok")
    val wrongSettings = baseBackup()
    wrongSettings.getJSONObject("config").put("settings", JSONArray())
    ck("a6 settings array refused", Backup.validateBackup(wrongSettings.toString())?.contains("settings") == true)
    val wrongStats = baseBackup()
    wrongStats.getJSONObject("config").put("stats", "boom")
    ck("a6 stats string refused", Backup.validateBackup(wrongStats.toString())?.contains("stats") == true)
    val bigEvents = baseBackup()
    val ev = JSONArray(); for (i in 0 until 2001) ev.put(JSONObject())
    bigEvents.getJSONObject("config").put("events", ev)
    ck("a6 events cap refused", Backup.validateBackup(bigEvents.toString())?.contains("events") == true)
    val okEvents = baseBackup()
    val ev2 = JSONArray(); for (i in 0 until 2000) ev2.put(JSONObject())
    okEvents.getJSONObject("config").put("events", ev2)
    ck("a6 events at cap passes", Backup.validateBackup(okEvents.toString()) == null)
    val dupFolder = baseBackup()
    dupFolder.getJSONObject("config").put("folders", JSONArray()
        .put(JSONObject().put("id", "f1").put("name", "a"))
        .put(JSONObject().put("id", "f1").put("name", "b")))
    ck("a6 duplicate folder id refused",
        Backup.validateBackup(dupFolder.toString())?.contains("folders") == true)
    val dupMem = baseBackup()
    dupMem.getJSONObject("config").put("memories", JSONArray()
        .put(JSONObject().put("id", "m1").put("text", "a"))
        .put(JSONObject().put("id", "m1").put("text", "b")))
    ck("a6 duplicate memory id refused",
        Backup.validateBackup(dupMem.toString())?.contains("memories") == true)
    val bigMsgs = baseBackup()
    val ms = JSONArray(); for (i in 0 until 10_001) ms.put(JSONObject())
    bigMsgs.getJSONArray("chats").put(JSONObject().put("id", "c1").put("messages", ms))
    ck("a6 per-chat message cap refused",
        Backup.validateBackup(bigMsgs.toString())?.contains("messages") == true)
    val wrongFolders = baseBackup()
    wrongFolders.getJSONObject("config").put("folders", "nope")
    ck("a6 folders wrong type refused",
        Backup.validateBackup(wrongFolders.toString())?.contains("folders") == true)

    // --- A7: rollback helpers round-trip ---
    val f1 = File(d, "live.json")
    f1.writeText("v1")
    val pre = Backup.snapshotLiveFile(f1)
    ck("a7 snapshot bytes", pre != null && pre!!.readText() == "v1")
    f1.writeText("v2-broken-restore")
    Backup.restoreLiveFile(f1, pre)
    ck("a7 restore puts bytes back", f1.readText() == "v1")
    val f2 = File(d, "absent.json")
    Backup.restoreLiveFile(f2, null)
    ck("a7 null snapshot deletes", !f2.exists())

    // --- A10: vault init retries, bounded ---
    KeyVault.forceImpl(null)
    val a0 = KeyVault.initAttempts
    val r1 = KeyVault.encryptRes("k")
    ck("a10 failed init retries on encrypt", KeyVault.initAttempts > a0 && r1 !is VaultRes.Ok,
        "attempts=" + (KeyVault.initAttempts - a0))
    val a1 = KeyVault.initAttempts
    KeyVault.encryptRes("k2")
    ck("a10 retry cadence bounded", KeyVault.initAttempts == a1,
        "attempts moved " + (a1 - KeyVault.initAttempts))

    println("T61 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    exitProcess(if (fails == 0) 0 else 1)
}
