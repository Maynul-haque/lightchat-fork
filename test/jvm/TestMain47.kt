package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** v1.5.1 data-loss recovery: the save -> restart -> load round-trip through
 *  the REAL save-side serialization (snapshotConversation + toJson, exactly
 *  what flushNow writes) and the REAL load-side parse (applyConfigJson /
 *  applyChatsJson, exactly what load() runs), plus the .bak recovery paths:
 *  corrupt live -> .bak, empty live + empty sibling + richer .bak -> .bak,
 *  missing live -> .bak, corrupt live with no .bak -> load-failed (never
 *  overwritten), and the never-rotate-a-richer-.bak guard. */
object T47 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String) {
        if (c) { pass++; println("ok " + name) } else { fail++; println("FAIL " + name) }
    }
    fun dir(): File {
        val d = File("/tmp/lc47_" + System.nanoTime())
        d.mkdirs()
        return d
    }
    fun reset() {
        Store.providers.clear(); Store.chats.clear(); Store.folders.clear()
        Store.memories.clear(); Store.modelParams.clear(); Store.stats.clear()
        Store.events.clear()
        Store.settings = Settings("You are a helpful assistant.", "", "")
    }
    /** Serialize exactly as Store.flushNow does. */
    fun configText(): String {
        val cj = JSONObject()
        cj.put("providers", JSONArray(Store.providers.map { it.toJson() }))
        cj.put("folders", JSONArray(Store.folders.map { it.toJson() }))
        cj.put("memories", JSONArray(Store.memories.map { it.toJson() }))
        cj.put("settings", Store.settings.toJson())
        val mp = JSONObject()
        for ((k, v) in Store.modelParams) mp.put(k, v.toJson())
        cj.put("modelParams", mp)
        val sj = JSONObject()
        for ((k, v) in Store.stats) sj.put(k, v.toJson())
        cj.put("stats", sj)
        cj.put("seeded", true)
        return cj.toString()
    }
    fun chatsText(): String =
        JSONArray(Store.chats.map { Store.snapshotConversation(it).toJson() }).toString()

    fun buildState() {
        val p = Provider("p1", "TestAI", "https://api.test/v1", "sk-real-123",
            mutableListOf("m-a", "m-b"))
        p.keys.addAll(listOf("keyA", "keyB"))
        p.priority = 3
        Store.providers.add(p)
        Store.folders.add(Folder("f1", "Work"))
        Store.memories.add(MemKit.Entry("mem1", "user likes terse replies", 5L, 6L))
        Store.stats["p1"] = Stats()
        Store.settings = Settings("Be brief.", "p1", "m-a")
        val c1 = Conversation("c1", "first", "p1", "m-a", 100L, 200L, ArrayList(), "f1", true)
        val u = Msg("user", "hello there", 101L, 0)
        val a = Msg("assistant", "the reply body", 102L, 42)
        a.thinking = "secret reasoning text"
        a.queued = false
        val a2 = Msg("assistant", "partial fragment", 103L, 3)
        a2.partial = true
        a2.thinking = "more reasoning"
        a2.toolCalls = "[{\"name\":\"calculator\",\"args\":{\"expr\":\"1+1\"}}]"
        c1.messages.addAll(listOf(u, a, a2))
        val c2 = Conversation("c2", "second", "p1", "m-b", 300L, 400L)
        c2.messages.add(Msg("user", "second chat", 301L, 0))
        c2.compSummary = "summary so far"
        c2.compThrough = 1
        // P1 round-3 (Muse): a THIRD chat carrying the production tool-card
        // shape — the card is a Msg("note") row created the way MainActivity
        // creates it (placeholder content while the round runs, inserted
        // above the reply, finalized with the round label + per-call
        // outcomes), plus a finished search note. Both used to vanish on
        // save (Conversation.toJson wrote only user/assistant).
        val c3 = Conversation("c3", "tool round", "p1", "m-a", 500L, 600L)
        val u3 = Msg("user", "search and tools", 501L, 0)
        val card = Msg("note", "\uD83D\uDEE0 tools running\u2026", 502L)
        card.collapsed = false
        val sn = Msg("note", "\uD83D\uDD0D Searched the web \u2014 3 results", 503L)
        val a3 = Msg("assistant", "the answer", 504L, 30)
        // Insert order matches production: card above the reply row.
        c3.messages.addAll(listOf(u3, card, sn, a3))
        // Finalize exactly like the post-round block (MainActivity 2119).
        card.content = "\uD83D\uDEE0 2 tools used \u00B7 6 s"
        card.toolCalls = JSONArray()
            .put(JSONObject().put("n", "calculator").put("a", "{}").put("ok", true).put("r", "2"))
            .put(JSONObject().put("n", "clock").put("a", "{}").put("ok", false).put("r", "denied"))
            .toString()
        Store.chats.add(c3)
        Store.chats.add(c1)
        Store.chats.add(c2)
    }
}

fun main() {
    val t = T47

    // ---- T1: save -> restart -> load round-trip, realistic data ----
    t.reset(); t.buildState()
    val d1 = t.dir()
    File(d1, "config.json").writeText(t.configText())
    File(d1, "chats.json").writeText(t.chatsText())
    t.reset()
    val sk1 = Store.applyConfigJson(JSONObject(File(d1, "config.json").readText()))
    val sk2 = Store.applyChatsJson(JSONArray(File(d1, "chats.json").readText()))
    t.ok(sk1 == 0 && sk2 == 0, "T1 no skipped entries")
    val p1 = Store.providers.firstOrNull()
    t.ok(Store.providers.size == 1 && p1 != null, "T1 provider count")
    if (p1 != null) {
        t.ok(p1.name == "TestAI" && p1.baseUrl == "https://api.test/v1", "T1 provider name/url")
        t.ok(p1.apiKey == "sk-real-123", "T1 provider apiKey")
        t.ok(p1.models == listOf("m-a", "m-b"), "T1 provider models")
        t.ok(p1.keys == listOf("sk-real-123", "keyA", "keyB"), "T1 provider keys (apiKey is keys[0] by design)")
        t.ok(p1.priority == 3, "T1 provider priority")
    }
    t.ok(Store.settings.systemPrompt == "Be brief." && Store.settings.defaultProviderId == "p1"
        && Store.settings.defaultModel == "m-a", "T1 settings")
    t.ok(Store.folders.size == 1 && Store.folders[0].name == "Work", "T1 folder")
    t.ok(Store.memories.size == 1 && Store.memories[0].text == "user likes terse replies", "T1 memory")
    t.ok(Store.stats.containsKey("p1"), "T1 stats key")
    t.ok(Store.chats.size == 3, "T1 chat count")
    // P1 round-3: the flushed chats.json (the REAL flush shape) carries the
    // note rows.
    t.ok(File(d1, "chats.json").readText().contains("\uD83D\uDEE0 2 tools used"), "T1 c3 card in flushed chats.json")
    val c3 = Store.chats.firstOrNull { it.id == "c3" }
    t.ok(c3 != null, "T1 c3 present")
    if (c3 != null) {
        t.ok(c3.messages.size == 4, "T1 c3 msg count (card + search note persist)")
        t.ok(c3.messages[0].role == "user" && c3.messages[0].content == "search and tools", "T1 c3 user intact")
        t.ok(c3.messages[1].role == "note" && c3.messages[1].content == "\uD83D\uDEE0 2 tools used \u00B7 6 s", "T1 c3 tool card persisted")
        t.ok(c3.messages[2].role == "note" && c3.messages[2].content == "\uD83D\uDD0D Searched the web \u2014 3 results", "T1 c3 search note persisted")
        t.ok(c3.messages[1].collapsed, "T1 c3 reloaded card loads collapsed (default)")
        t.ok(c3.messages[1].toolCalls.contains("\"n\":\"calculator\"") &&
            c3.messages[1].toolCalls.contains("denied"), "T1 c3 toolCalls round-trip")
        t.ok(c3.messages[3].role == "assistant" && c3.messages[3].content == "the answer" &&
            c3.messages[3].tokens == 30, "T1 c3 reply intact after card")
    }
    val c1 = Store.chats.firstOrNull { it.id == "c1" }
    if (c1 != null) {
        t.ok(c1.title == "first" && c1.providerId == "p1" && c1.modelId == "m-a"
            && c1.folderId == "f1" && c1.pinned, "T1 c1 meta")
        // R2 P1-8: partial tail reloads with an appended error/Retry row.
        t.ok(c1.messages.size == 4, "T1 c1 msg count")
        t.ok(c1.messages[0].role == "user" && c1.messages[0].content == "hello there", "T1 c1 user msg")
        t.ok(c1.messages[1].content == "the reply body" && c1.messages[1].tokens == 42
            && c1.messages[1].thinking == "secret reasoning text", "T1 c1 thinking+tokens")
        t.ok(c1.messages[2].partial && c1.messages[2].content == "partial fragment", "T1 c1 partial flag")
        t.ok(c1.messages[3].role == "error", "T1 c1 interrupted error row appended")
        t.ok(c1.messages[2].toolCalls.contains("calculator"), "T1 c1 toolCalls persisted")
    } else t.ok(false, "T1 c1 present")
    val c2 = Store.chats.firstOrNull { it.id == "c2" }
    t.ok(c2 != null && c2.compSummary == "summary so far" && c2.compThrough == 1
        && c2.messages[0].content == "second chat", "T1 c2 compaction+msg")

    // ---- T2: corrupt live + rich .bak -> recovered from .bak ----
    t.reset(); t.buildState()
    val d2 = t.dir()
    val richCfg = t.configText()
    val richChats = t.chatsText()
    File(d2, "config.json").writeText("{\"providers\":[{corrupt")
    File(d2, "config.json.bak").writeText(richCfg)
    val pick2 = Store.loadText(File(d2, "config.json"), false)
    t.ok(pick2.recovered && pick2.liveCorrupt && pick2.text == richCfg, "T2 corrupt->bak recovered")
    t.reset()
    Store.applyConfigJson(JSONObject(pick2.text!!))
    t.ok(Store.providers.size == 1 && Store.providers[0].name == "TestAI", "T2 data restored")

    // ---- T3: empty live + richer .bak + empty sibling -> recovered (both files) ----
    t.reset(); t.buildState()
    val d3 = t.dir()
    File(d3, "config.json").writeText("{\"providers\":[],\"folders\":[],\"memories\":[],\"settings\":{},\"seeded\":true}")
    File(d3, "config.json.bak").writeText(richCfg)
    File(d3, "chats.json").writeText("[]")
    File(d3, "chats.json.bak").writeText(richChats)
    val pc3 = Store.loadText(File(d3, "config.json"), true)
    val ph3 = Store.loadText(File(d3, "chats.json"), true)
    t.ok(pc3.recovered && !pc3.liveCorrupt && pc3.text == richCfg, "T3 config recovered from bak")
    t.ok(ph3.recovered && !ph3.liveCorrupt && ph3.text == richChats, "T3 chats recovered from bak")

    // ---- T4: empty live + richer .bak + NON-empty sibling -> live trusted (no resurrection) ----
    t.reset(); t.buildState()
    val d4 = t.dir()
    File(d4, "config.json").writeText("{\"providers\":[],\"folders\":[],\"memories\":[],\"settings\":{},\"seeded\":true}")
    File(d4, "config.json.bak").writeText(richCfg)
    File(d4, "chats.json").writeText(richChats)
    val pc4 = Store.loadText(File(d4, "config.json"), false)
    t.ok(!pc4.recovered && pc4.text!!.startsWith("{\"providers\":[]"), "T4 sibling rich -> live trusted")

    // ---- T5: live missing + rich .bak -> recovered ----
    t.reset(); t.buildState()
    val d5 = t.dir()
    File(d5, "config.json.bak").writeText(richCfg)
    val pc5 = Store.loadText(File(d5, "config.json"), false)
    t.ok(pc5.recovered && !pc5.liveCorrupt && pc5.text == richCfg, "T5 missing live -> bak recovered")

    // ---- T6: corrupt live + no .bak -> null (load-failed keeps the file) ----
    val d6 = t.dir()
    File(d6, "config.json").writeText("not json at all")
    val pc6 = Store.loadText(File(d6, "config.json"), false)
    t.ok(pc6.text == null && !pc6.recovered, "T6 corrupt + no bak -> load-failed")

    // ---- T7: never rotate a .bak holding more data than the live file ----
    val d7 = t.dir()
    val live = File(d7, "config.json")
    val bak = File(d7, "config.json.bak")
    live.writeText("{\"providers\":[]}")
    bak.writeText(richCfg)
    Store.backupFile(live)
    t.ok(bak.readText() == richCfg, "T7 rich bak not rotated away by small live")
    val d7b = t.dir()
    val live2 = File(d7b, "config.json")
    val bak2 = File(d7b, "config.json.bak")
    live2.writeText(richCfg)
    bak2.writeText("{\"providers\":[]}")
    Store.backupFile(live2)
    t.ok(bak2.readText() == richCfg, "T7 normal rotation still happens")

    // ---- T8: wipe safety: no files at all -> nothing recovered, nothing invented ----
    val d8 = t.dir()
    val pc8 = Store.loadText(File(d8, "config.json"), true)
    t.ok(pc8.text == null && !pc8.recovered, "T8 fresh/wiped dir -> no recovery")

    // ---- T9: atomicWrite writes the FULL content (the v1.4.8 bug re-opened
    // the tmp with a truncating FileOutputStream after writing, so every save
    // renamed an EMPTY file over config.json / chats.json) ----
    val d9 = t.dir()
    val f9 = File(d9, "config.json")
    Store.atomicWrite(f9, richCfg)
    t.ok(f9.length() == richCfg.toByteArray(Charsets.UTF_8).size.toLong() &&
        f9.readText() == richCfg, "T9 atomicWrite config full content, no truncation")
    val f10 = File(d9, "chats.json")
    Store.atomicWrite(f10, richChats)
    t.ok(f10.length() == richChats.toByteArray(Charsets.UTF_8).size.toLong() &&
        f10.readText() == richChats, "T9b atomicWrite chats full content, no truncation")
    // and a save over an existing file replaces it, never appends or empties
    Store.atomicWrite(f10, "[]")
    t.ok(f10.readText() == "[]" && f10.length() == 2L, "T9c atomicWrite replaces cleanly")

    println("TestMain47 TOTAL: ${t.pass} PASS, ${t.fail} FAIL")
    if (t.fail > 0) kotlin.system.exitProcess(1)
}
