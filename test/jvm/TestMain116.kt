package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain116 — R2-C (full recheck, Dec 16): process death mid-stream
 *  must not persist a partial placeholder as a completed reply
 *  (markInterruptedTail: fragment + error/Retry on load, queued turn
 *  cleared, live notes relabelled, nothing deleted), and provider-list
 *  readers take a snapshot a concurrent import cannot tear
 *  (Store.providersSnapshot). The incrementalRender separator fix and the
 *  non-reuse bubble clear are Android-view-only (SpannableStringBuilder /
 *  LinearLayout) and have no JVM surface. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun user(t: String, queued: Boolean = false): Msg =
        Msg("user", t, 1L).also { it.queued = queued }
    fun asst(t: String, partial: Boolean = false): Msg =
        Msg("assistant", t, 2L).also { it.partial = partial }
    fun note(t: String, partial: Boolean = false): Msg =
        Msg("note", t, 3L).also { it.partial = partial }
    fun roles(ms: List<Msg>): String = ms.joinToString(",") { it.role }

    // 1. Death mid-stream: partial fragment at the tail gains an
    // error/Retry row; the fragment itself is kept, not deleted.
    run {
        val ms = arrayListOf(user("q"), asst("half an ans", partial = true))
        ck("r2c.1 interrupted tail converts", markInterruptedTail(ms, 9L))
        ck("r2c.2 error row appended", roles(ms) == "user,assistant,error", roles(ms))
        ck("r2c.3 fragment kept verbatim", ms[1].content == "half an ans" && ms[1].partial)
        markInterruptedTail(ms, 10L)
        ck("r2c.4 no duplicate error", ms.count { it.role == "error" } == 1, roles(ms))
        trimForRetryTail(ms)
        ck("r2c.5 retry trims to user turn", roles(ms) == "user", roles(ms))
    }

    // 2. Queued user turn that WAS sent (fragment exists) clears its
    // queued flag so flushOutbox cannot append a second reply; a partial
    // fragment that is no longer the tail is left exactly as it was.
    run {
        val ms = arrayListOf(user("q1", queued = true), asst("frag", partial = true),
            user("q2", queued = true))
        ck("r2c.6 mid-history partial untouched", !markInterruptedTail(ms, 9L) &&
            ms[0].queued && ms[2].queued && roles(ms) == "user,assistant,user", roles(ms))
        val ms2 = arrayListOf(user("q1", queued = true), asst("frag", partial = true))
        markInterruptedTail(ms2, 9L)
        ck("r2c.7 sent queued turn cleared", !ms2[0].queued)
    }

    // 3. Thinking-only placeholder (blank content, thinking carried)
    // persists marked and converts the same way.
    run {
        val think = asst("", partial = true).also { it.thinking = "reasoning…" }
        val c = Conversation("c1", "t", "p", "m", 1L, 1L,
            arrayListOf(user("q"), think))
        val back = Conversation.from(c.toJson())
        ck("r2c.8 thinking-only partial round-trips",
            back.messages.size == 2 && back.messages[1].partial &&
                back.messages[1].thinking == "reasoning…",
            back.messages.size.toString())
        ck("r2c.9 thinking-only tail converts",
            markInterruptedTail(back.messages, 9L) &&
                roles(back.messages) == "user,assistant,error", roles(back.messages))
    }

    // 4. A fully blank placeholder is still never persisted (no data,
    // no phantom row) — only its queued user turn survives to flush.
    run {
        val c = Conversation("c2", "t", "p", "m", 1L, 1L,
            arrayListOf(user("q", queued = true), asst("", partial = true)))
        val back = Conversation.from(c.toJson())
        ck("r2c.10 blank placeholder not persisted",
            back.messages.size == 1 && back.messages[0].queued,
            back.messages.size.toString())
        ck("r2c.11 queued-only tail not converted",
            !markInterruptedTail(back.messages, 9L) && back.messages[0].queued)
    }

    // 5. Live notes: a tool/search note left partial is relabelled
    // interrupted (never a permanent "running…" row); with no reply
    // after it the turn still gets its error/Retry.
    run {
        val ms = arrayListOf(user("q", queued = true),
            note("🛠 tools running…", partial = true))
        ck("r2c.12 live note converts", markInterruptedTail(ms, 9L))
        ck("r2c.13 live note relabelled",
            ms[1].content == "🛠 tools running — interrupted" && !ms[1].partial,
            ms[1].content)
        ck("r2c.14 note-only tail gets error + queued cleared",
            roles(ms) == "user,note,error" && !ms[0].queued, roles(ms))
        val ms2 = arrayListOf(user("q"), note("🔍 Searching the web…", partial = true),
            asst("frag", partial = true))
        markInterruptedTail(ms2, 9L)
        ck("r2c.15 note + fragment, one error",
            roles(ms2) == "user,note,assistant,error" &&
                ms2[1].content.endsWith("interrupted"), roles(ms2))
        val ms3 = arrayListOf(user("q"), note("🛠 2 tools used"), asst("done"))
        ck("r2c.16 finished tail untouched",
            !markInterruptedTail(ms3, 9L) && roles(ms3) == "user,note,assistant")
        val ms4 = arrayListOf(user("q"), note("🛠 tools running…", partial = true),
            asst("done"))
        ck("r2c.17 stale note relabelled, no error",
            markInterruptedTail(ms4, 9L) && roles(ms4) == "user,note,assistant" &&
                ms4[1].content.endsWith("interrupted"), roles(ms4))
    }

    // 6. Completed / empty shapes never convert.
    run {
        ck("r2c.18 empty safe", !markInterruptedTail(ArrayList(), 9L))
        val ms = arrayListOf(user("q"), asst("complete"))
        ck("r2c.19 complete reply untouched",
            !markInterruptedTail(ms, 9L) && roles(ms) == "user,assistant")
    }

    // 7. Store.providersSnapshot: a copy the writer cannot tear. The
    // writer mutates under synchronized(Store.providers) exactly like
    // the import merge; snapshot readers iterate freely — no CME, no
    // torn sizes. (Providers/Routing readers all take this snapshot.)
    run {
        synchronized(Store.providers) {
            Store.providers.clear()
            for (i in 0 until 20)
                Store.providers.add(Provider("p$i", "P$i", "https://x$i.test/v1", ""))
        }
        val snap = Store.providersSnapshot()
        synchronized(Store.providers) { Store.providers.removeAt(0); Store.providers.add(
            Provider("px", "PX", "https://x.test/v1", "")) }
        ck("r2c.20 snapshot is a copy", snap.size == 20 && snap[0].id == "p0" &&
            Store.providers.size == 20 && Store.providers[0].id == "p1")
        var torn = false
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val writer = Thread {
            var n = 0
            while (!stop.get()) {
                synchronized(Store.providers) {
                    if (Store.providers.size > 10)
                        Store.providers.removeAt(Store.providers.size - 1)
                    else Store.providers.add(
                        Provider("w" + (n++), "W", "https://w.test/v1", ""))
                }
            }
        }
        writer.start()
        try {
            repeat(2_000) {
                val s2 = Store.providersSnapshot()
                var seen = 0
                for (p in s2) { if (p.id.isEmpty()) torn = true; seen++ }
                if (seen != s2.size) torn = true
            }
        } catch (e: Exception) { torn = true }
        stop.set(true); writer.join()
        ck("r2c.21 snapshot survives concurrent import-shaped writer", !torn)
        synchronized(Store.providers) { Store.providers.clear() }
    }

    println("TestMain116 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
