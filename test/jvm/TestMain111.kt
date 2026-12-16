package bd.desertfox.lightchat

import java.io.File
import kotlin.system.exitProcess

/** TestMain111 — full-recheck Group R1-A (Dec 16), data-loss items:
 *  (6) edit/regenerate/retry must validate the resend target BEFORE
 *  truncating (EditKit.resolveTarget is the one resolution startStream
 *  and the pre-checks share) and must never cut a queued unsent message
 *  (EditKit.queuedInRange); (7) a compaction summary is invalidated when
 *  a mutation touches the turns it covers
 *  (CompKit.invalidateIfCoveredChanged). Plus a P1-1 pin: the fork loadText guard already refuses an empty .bak over a corrupt live file. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun resetStore() {
        Store.providers.clear()
        Store.settings = Settings("You are a helpful assistant.", "", "")
    }
    fun conv(model: String, msgs: List<Msg>): Conversation {
        val c = Conversation("c111", "t", "p1", model, 1L, 2L, ArrayList(msgs))
        return c
    }
    try {
        // ---- item 6: resolveTarget errors, conversation untouched ----
        resetStore()
        val u1 = Msg("user", "first", 1L); val a1 = Msg("assistant", "reply", 2L)
        val cNoProv = conv("m-a", listOf(u1, a1))
        val e1 = EditKit.resolveTarget(cNoProv)
        ck("r1a no provider errors", e1.third?.contains("Add a provider") == true, "${e1.third}")
        ck("r1a no provider leaves messages intact",
            cNoProv.messages.size == 2 && cNoProv.messages[1] === a1)

        resetStore()
        Store.providers.add(Provider("p1", "TestAI", "https://api.test/v1", "",
            mutableListOf("m-a")))
        val e2 = EditKit.resolveTarget(conv("m-a", listOf(u1)))
        ck("r1a blank key errors", e2.third?.contains("API key") == true, "${e2.third}")

        resetStore()
        Store.providers.add(Provider("p1", "Local", "http://127.0.0.1:8790/v1", "",
            mutableListOf("m-a")))
        val e3 = EditKit.resolveTarget(conv("m-a", listOf(u1)))
        ck("r1a local blank key ok", e3.third == null && e3.second == "m-a", "${e3.third}")

        resetStore()
        Store.providers.add(Provider("p1", "TestAI", "https://api.test/v1", "sk-x",
            mutableListOf("m-a")))
        val e4 = EditKit.resolveTarget(conv("", listOf(u1)))
        ck("r1a blank model errors", e4.third?.contains("Select a model") == true, "${e4.third}")
        val e5 = EditKit.resolveTarget(conv("m-a", listOf(u1)))
        ck("r1a valid target resolves", e5.third == null && e5.first?.id == "p1" && e5.second == "m-a")

        val e6 = EditKit.resolveTarget(conv(Router.COMBO, listOf(u1)))
        ck("r1a empty combo errors", e6.third?.contains("combo is empty") == true, "${e6.third}")

        resetStore()
        Store.providers.add(Provider("p1", "TestAI", "https://api.test/v1", "sk-x",
            mutableListOf()))
        val e7 = EditKit.resolveTarget(conv(Router.AUTO, listOf(u1)))
        ck("r1a auto without models errors", e7.third?.contains("Auto needs") == true, "${e7.third}")

        // ---- item 6: queued unsent messages block a truncate ----
        val q = Msg("user", "queued text", 3L); q.queued = true
        val msgs = arrayListOf(Msg("user", "a", 1L), Msg("assistant", "b", 2L), q)
        ck("r1a queued in range blocks", EditKit.queuedInRange(msgs, 1))
        ck("r1a queued before range ignored", !EditKit.queuedInRange(msgs, 3))
        ck("r1a edited queued message excepted", !EditKit.queuedInRange(msgs, 2, except = q))
        val qa = Msg("assistant", "x", 4L); qa.queued = true
        ck("r1a queued assistant ignored",
            !EditKit.queuedInRange(arrayListOf(Msg("user", "a", 1L), qa), 0))

        // ---- item 7: compaction invalidation ----
        fun longConv(): Conversation {
            val ms = ArrayList<Msg>()
            for (i in 0 until 8) ms.add(Msg(if (i % 2 == 0) "user" else "assistant", "turn $i", i.toLong()))
            val c = conv("m-a", ms)
            c.compSummary = "summary of turns 0-3"; c.compThrough = 4; c.compRetryAt = 999L
            return c
        }
        // mutation after the covered prefix: summary kept
        var c = longConv(); var before = CompKit.chatOnly(c.messages)
        c.messages.removeAt(7)
        ck("r1a delete after covered keeps summary",
            !CompKit.invalidateIfCoveredChanged(c, before) && c.compThrough == 4)
        // delete a covered turn: summary cleared
        c = longConv(); before = CompKit.chatOnly(c.messages)
        c.messages.removeAt(1)
        ck("r1a delete covered clears summary",
            CompKit.invalidateIfCoveredChanged(c, before) &&
                c.compSummary.isEmpty() && c.compThrough == -1 && c.compRetryAt == 0L)
        // edit a covered turn (replace in place): cleared
        c = longConv(); before = CompKit.chatOnly(c.messages)
        c.messages[0] = Msg("user", "edited first turn", 10L)
        ck("r1a edit covered clears summary", CompKit.invalidateIfCoveredChanged(c, before))
        // truncate from after the covered prefix (regenerate tail): kept
        c = longConv(); before = CompKit.chatOnly(c.messages)
        while (c.messages.size > 6) c.messages.removeAt(6)
        ck("r1a truncate after covered keeps summary",
            !CompKit.invalidateIfCoveredChanged(c, before) && c.compSummary.isNotEmpty())
        // truncate into the covered prefix: cleared
        c = longConv(); before = CompKit.chatOnly(c.messages)
        while (c.messages.size > 2) c.messages.removeAt(2)
        ck("r1a truncate into covered clears summary",
            CompKit.invalidateIfCoveredChanged(c, before) && c.compThrough == -1)
        // no summary: no-op
        c = longConv(); c.compSummary = ""; c.compThrough = -1
        before = CompKit.chatOnly(c.messages); c.messages.removeAt(0)
        ck("r1a no summary no-op", !CompKit.invalidateIfCoveredChanged(c, before))
        // note rows do not shift the covered prefix
        c = longConv(); c.messages.add(1, Msg("note", "searched", 5L))
        before = CompKit.chatOnly(c.messages); c.messages.removeAt(8)
        ck("r1a note row keeps summary", !CompKit.invalidateIfCoveredChanged(c, before))


        // ---- P1-1 pin (fork already guarded): corrupt live + empty .bak ----
        fun dir111(): File {
            val d = File("/tmp/lc111_" + System.nanoTime()); d.mkdirs(); return d
        }
        val richCfg = "{\"providers\":[{\"id\":\"p1\",\"name\":\"TestAI\"," +
            "\"baseUrl\":\"https://api.test/v1\",\"apiKey\":\"sk-real\",\"models\":[\"m-a\"]}]," +
            "\"folders\":[],\"memories\":[],\"settings\":{},\"seeded\":true}"
        var d = dir111()
        File(d, "config.json").writeText("{\"providers\":[{corrupt")
        File(d, "config.json.bak").writeText("{\"providers\":[]}")
        var pick = Store.loadText(File(d, "config.json"), true)
        ck("r1a corrupt config + empty bak not recovered",
            pick.text == null && pick.liveCorrupt && !pick.recovered)
        d = dir111()
        File(d, "chats.json").writeText("[{corrupt")
        File(d, "chats.json.bak").writeText("[]")
        pick = Store.loadText(File(d, "chats.json"), true)
        ck("r1a corrupt chats + empty bak not recovered",
            pick.text == null && pick.liveCorrupt && !pick.recovered)
        d = dir111()
        File(d, "config.json").writeText("not json")
        File(d, "config.json.bak").writeText(richCfg)
        pick = Store.loadText(File(d, "config.json"), true)
        ck("r1a corrupt config + rich bak recovers", pick.recovered && pick.text == richCfg)

    } catch (e: Throwable) {
        fail++; println("FAIL r1a exception " + e)
        e.printStackTrace()
    }
    println("TestMain111 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
