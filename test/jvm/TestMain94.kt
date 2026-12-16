package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Recheck P2/P3 (Muse, Dec 16): (1) reload()/wipe must clear logLines —
 *  load()'s merge used to keep the pre-wipe lines as "during" and the next
 *  save re-persisted them into config.json after Delete everything (and
 *  duplicated the log after a backup restore). (2) flushLogNow() must reset
 *  logScheduled on every exit path — a flush that bailed while the config
 *  load had failed (vault-locked boot) stranded the flag and the log never
 *  persisted again after heal until process restart. Drives the production
 *  reset/merge/rewrite and schedule/flush cores; only the Context-bound
 *  file choice is replaced by a temp config.json (appCtx is null on the
 *  JVM, which is itself one of the early-exit paths under test). */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }
    fun lines(): List<String> = synchronized(Store.logLines) { ArrayList(Store.logLines) }

    // ---- (1) wipe/reload clears the log; merge + save keep it gone ----
    Store.clearLoadFailFlags()
    synchronized(Store.logLines) {
        Store.logLines.clear()
        Store.logLines.add("pre-wipe line one")
        Store.logLines.add("pre-wipe line two")
    }
    Store.chats.add(Conversation("wipe-cid", "t", "pid", "mid", 1L, 2L))
    Store.clearStateForReload()
    ck("reload reset clears logLines", lines().isEmpty())
    ck("reload reset still clears chats", Store.chats.none { it.id == "wipe-cid" })

    // load() then logs its own diagnostics and merges the persisted array
    // (empty after a wipe, the restored log after a restore).
    Store.log("during-load diagnostic")
    Store.mergePersistedLog(JSONArray().put("persisted line"))
    val merged = lines()
    ck("merge keeps persisted then during-load",
        merged.size == 2 && merged[0] == "persisted line" &&
            merged[1].contains("during-load diagnostic"))
    ck("pre-wipe lines do not return via merge",
        merged.none { it.contains("pre-wipe") })

    // save -> restart shape: rewrite the log array inside a config.json
    // and read it back; the pre-wipe lines must stay out of the file.
    val dir = File("/tmp/lc93_" + System.nanoTime()); dir.mkdirs()
    val cfg = File(dir, "config.json")
    cfg.writeText(JSONObject().put("log", JSONArray().put("stale line")).toString())
    Store.rewriteLogNow(cfg)
    val back = JSONObject(cfg.readText()).getJSONArray("log")
    val backLines = (0 until back.length()).map { back.optString(it) }
    ck("saved log round-trips merged lines",
        backLines.size == 2 && backLines[0] == "persisted line")
    ck("saved log has no pre-wipe or stale line",
        backLines.none { it.contains("pre-wipe") || it.contains("stale") })

    // ---- (2) flushLogNow never strands logScheduled ----
    Store.flushLogNow()  // drain the schedule Store.log() armed above
    ck("flush with no ctx resets logScheduled", !Store.logScheduledForTest())

    Store.setConfigLoadFailedForTest(true)  // vault-locked boot
    Store.scheduleLogSave()
    ck("schedule arms logScheduled", Store.logScheduledForTest())
    Store.flushLogNow()  // bails on the failed load; must not strand
    ck("flush while load-failed resets logScheduled", !Store.logScheduledForTest())

    Store.setConfigLoadFailedForTest(false)  // heal
    Store.scheduleLogSave()
    ck("schedule re-arms after heal", Store.logScheduledForTest())
    Store.flushLogNow()
    ck("flush after heal resets logScheduled", !Store.logScheduledForTest())

    // and the log really persists again after heal
    Store.log("post-heal line")
    Store.rewriteLogNow(cfg)
    val back2 = JSONObject(cfg.readText()).getJSONArray("log")
    ck("post-heal log line persists",
        (0 until back2.length()).any { back2.optString(it).contains("post-heal line") })
    Store.flushLogNow()  // drain the schedule from the log() above
    ck("final drain resets logScheduled", !Store.logScheduledForTest())

    println("TestMain94 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
