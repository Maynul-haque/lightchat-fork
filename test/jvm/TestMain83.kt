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

    // ---- A22 r2/r3: refusal phrasing, structural mark, narrowed keywords
    ck("a22.1 can't-help refusal fails over",
        Router.retryable("I can't help with that"))
    ck("a22.2 unable-to-comply refusal fails over",
        Router.retryable("I'm unable to comply with that request"))
    ck("a22.3 disallowed refusal fails over",
        Router.retryable("that request is disallowed"))
    ck("a22.4 curly-apostrophe refusal fails over",
        Router.retryable("I can\u2019t assist with this"))
    ck("a22.5 decline refusal fails over",
        Router.retryable("Sorry, I must decline this request"))
    ck("a22.6 malformed tool arguments fail over",
        Router.retryable("the model returned malformed tool arguments") &&
            Router.retryable("malformed tool arguments"))
    ck("a22.7 marked arbitrary payload fails over",
        Router.retryable(ChatClient.modelFail("weird upstream payload zqx")) &&
            ChatClient.comboOutcome(ChatClient.modelFail("weird upstream payload zqx"),
                timedOut = false, stopped = false) == "next")
    ck("a22.8 mark strips cleanly",
        ChatClient.stripModelFail(ChatClient.modelFail("boom")) == "boom" &&
            ChatClient.stripModelFail("200 — " + ChatClient.modelFail("boom")) == "200 — boom")
    ck("a22.9 bare harmful no longer classifies",
        !Router.retryable("harmful bacteria were found in the sample"))
    ck("a22.10 bare violates no longer classifies",
        !Router.retryable("the driver violates the speed limit daily"))
    ck("a22.11 bare invalid response no longer classifies",
        !Router.retryable("invalid response format in the JSON schema"))
    ck("a22.12 exact internal phrases still classify",
        Router.retryable("Invalid response from provider") &&
            Router.retryable("this violates our content policy") &&
            Router.retryable("I cannot assist with that request"))
    ck("a22.13 policy violation fails over, credit mention or not",
        Router.retryable("request rejected: policy violation") &&
            Router.retryable("policy violation about credit balance"))
    ck("a22.14 bare credit prose still does not classify",
        !Router.retryable("your credit balance is shown in settings"))

    // ---- A24 r2: tool-call accumulation interleavings
    fun a24Names(a: ChatClient.ToolCallAccumulator): List<String> =
        a.accs.values.map { it.name + "|" + it.args.toString() }
    run {
        // Same-tool parallel anon calls: second announcement after
        // complete args splits instead of concatenating args.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", false, 0, "web_search", "{\"q\":\"b\"}")
        ck("a24.1 same-tool parallel anon calls split",
            a24Names(a) == listOf(
                "web_search|{\"q\":\"a\"}", "web_search|{\"q\":\"b\"}"))
    }
    run {
        // Fragmented SECOND name after a complete first call reconstructs.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", false, 0, "web_", "")
        a.feed("", false, 0, "search", "{\"q\":\"b\"}")
        ck("a24.2 fragmented second name reconstructs, no bogus call",
            a24Names(a) == listOf(
                "web_search|{\"q\":\"a\"}", "web_search|{\"q\":\"b\"}"))
    }
    run {
        // Fragmented FIRST name appends; cumulative name replaces prefix.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_", "")
        a.feed("", false, 0, "search", "{\"q\":\"a\"}")
        val b = ChatClient.ToolCallAccumulator(setOf("web_search"))
        b.feed("", false, 0, "web_", "")
        b.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        ck("a24.3 fragmented/cumulative first name reconstructs",
            a24Names(a) == listOf("web_search|{\"q\":\"a\"}") &&
                a24Names(b) == listOf("web_search|{\"q\":\"a\"}"))
    }
    run {
        // Repeated name while args incomplete continues the same call.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("", false, 0, "web_search", "{\"q\":")
        a.feed("", false, 0, "web_search", "\"a\"}")
        ck("a24.4 repeated name mid-args continues",
            a24Names(a) == listOf("web_search|{\"q\":\"a\"}"))
    }
    run {
        // Id without index binds no slot: a later index-only fragment is
        // its own call, not cross-attached to the id call.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("call_1", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("", true, 0, "fetch_url", "{\"u\":\"x\"}")
        ck("a24.5 id-without-index does not capture index fragments",
            a.accs.size == 2 &&
                a.accs["id:call_1"]?.name == "web_search" &&
                a.accs["idx:0"]?.name == "fetch_url")
    }
    run {
        // Index first, then id on the same slot: one call, order kept.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", true, 0, "web_search", "{\"q\":")
        a.feed("", true, 1, "fetch_url", "{\"u\":\"x\"}")
        a.feed("call_9", true, 0, "", "\"a\"}")
        ck("a24.6 index-then-id merges in place",
            a.accs.size == 2 &&
                a.accs.keys.toList() == listOf("id:call_9", "idx:1") &&
                a.accs["id:call_9"]?.args.toString() == "{\"q\":\"a\"}" &&
                a.accs["id:call_9"]?.id == "call_9")
    }
    run {
        // Id+index, then index-only args: routes to the id call. Slot
        // reuse by a later id: index-only args follow the latest id.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search"))
        a.feed("call_1", true, 0, "web_search", "{\"q\":")
        a.feed("", true, 0, "", "\"a\"}")
        a.feed("call_2", true, 0, "web_search", "{\"q\":")
        a.feed("", true, 0, "", "\"b\"}")
        ck("a24.7 index-only args follow slot owner, incl. slot reuse",
            a.accs.size == 2 &&
                a.accs["id:call_1"]?.args.toString() == "{\"q\":\"a\"}" &&
                a.accs["id:call_2"]?.args.toString() == "{\"q\":\"b\"}")
    }
    run {
        // An id call intervenes: a later args-only anon fragment opens a
        // nameless accumulator (dispatch refuses it) instead of
        // stale-attaching to the earlier anon call.
        val a = ChatClient.ToolCallAccumulator(setOf("web_search", "fetch_url"))
        a.feed("", false, 0, "web_search", "{\"q\":\"a\"}")
        a.feed("call_1", true, 0, "fetch_url", "{\"u\":\"x\"}")
        a.feed("", false, 0, "", "{\"q\":\"orphan\"}")
        ck("a24.8 anon pointer resets when an id call intervenes",
            a.accs.size == 3 &&
                a.accs.values.last().name.isEmpty() &&
                a.accs.values.first().args.toString() == "{\"q\":\"a\"}")
    }

    // ---- A27 r3: soonest-key ranking, one-key clearCool, auth-only
    // attempt, sibling parks survive, stale auth marker
    run {
        val now = System.currentTimeMillis()
        Router.reset()
        // Park slot1 quota (15 min), slot2 auth (24 h), slot0 busy (90 s)
        // LAST so no provider park is set: usable when the 90 s park
        // expires, NOT in 24 h (the old max-over-keys ranking).
        val pa = Provider("a27a", "A", "https://x", "k0", mutableListOf("m"), enabled = true)
        pa.keys.add("k1"); pa.keys.add("k2")
        Router.cool(Router.Candidate(pa, "m"), "HTTP 402 — out of credit", keyIdx = 1)
        Router.cool(Router.Candidate(pa, "m"), "HTTP 401 — bad key", keyIdx = 2)
        Router.cool(Router.Candidate(pa, "m"), "429 too many requests", keyIdx = 0)
        val ua = Router.coolUntil(Router.Candidate(pa, "m"))
        ck("a27 soonest key ranks", ua > now && ua < now + 5 * 60_000L, "$ua")
        // A free key means usable now (model park aside): auth park on
        // slot0 + busy overwrite must not rank the candidate 24 h out.
        Router.reset()
        val pa2 = Provider("a27a2", "A2", "https://x", "k0", mutableListOf("m"), enabled = true)
        pa2.keys.add("k1")
        Router.cool(Router.Candidate(pa2, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pa2, "m"), "429 too many requests", keyIdx = 0)
        val ua2 = Router.coolUntil(Router.Candidate(pa2, "m"))
        ck("a27 free key ranks soon, auth park on sibling aside",
            ua2 > now && ua2 < now + 5 * 60_000L, "$ua2")
        // Auth-only: every key auth-parked; clearCool frees exactly one.
        Router.reset()
        val pb = Provider("a27b", "B", "https://x", "k0", mutableListOf("m"), enabled = true)
        pb.keys.add("k1")
        Router.cool(Router.Candidate(pb, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pb, "m"), "HTTP 401 — bad key", keyIdx = 1)
        ck("a27 auth-only cooled", Router.isCool(Router.Candidate(pb, "m")))
        Router.clearCool(Router.Candidate(pb, "m"))
        ck("a27 auth-only one key freed", Router.keyAvailable(pb))
        // Provider park stands by design; streamAuto bypasses the pick.
        ck("a27 auth-only provider park stands",
            Router.coolUntil(Router.Candidate(pb, "m")) > now)
        // Sibling: provider park + sibling model park survive clearCool.
        Router.reset()
        val pc = Provider("a27c", "C", "https://x", "k0", mutableListOf("m1", "m2"), enabled = true)
        Router.cool(Router.Candidate(pc, "m1"), "401 — invalid key")
        Router.cool(Router.Candidate(pc, "m2"), "429 — busy")
        Router.clearCool(Router.Candidate(pc, "m1"))
        ck("a27 sibling still cooled", Router.isCool(Router.Candidate(pc, "m2")))
        // Stale marker, busy re-park: slot0 auth, then busy (90 s);
        // slot1 quota (15 min). clearCool must free slot0 (soonest
        // non-auth) — a stale marker would exclude it and free slot1.
        Router.reset()
        val pd = Provider("a27d", "D", "https://x", "k0", mutableListOf("m"), enabled = true)
        pd.keys.add("k1")
        Router.cool(Router.Candidate(pd, "m"), "HTTP 402 — out of credit", keyIdx = 1)
        Router.cool(Router.Candidate(pd, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pd, "m"), "429 too many requests", keyIdx = 0)
        Router.clearCool(Router.Candidate(pd, "m"))
        ck("a27 stale marker (busy re-park) frees soonest key",
            Router.pickKey(pd) == 0)
        // Stale marker, quota re-park: slot0 auth, then quota; slot1
        // quota parked after, so slot0 expires first and must be freed.
        Router.reset()
        val pe = Provider("a27e", "E", "https://x", "k0", mutableListOf("m"), enabled = true)
        pe.keys.add("k1")
        Router.cool(Router.Candidate(pe, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pe, "m"), "HTTP 402 — out of credit", keyIdx = 0)
        Router.cool(Router.Candidate(pe, "m"), "HTTP 402 — out of credit", keyIdx = 1)
        Router.clearCool(Router.Candidate(pe, "m"))
        ck("a27 stale marker (quota re-park) frees soonest key",
            Router.pickKey(pe) == 0)
        // Success clears the marker/park: auth slot0 + busy slot1,
        // noteUse on slot0 makes the provider available again.
        Router.reset()
        val pf = Provider("a27f", "F", "https://x", "k0", mutableListOf("m"), enabled = true)
        pf.keys.add("k1")
        Router.cool(Router.Candidate(pf, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pf, "m"), "429 too many requests", keyIdx = 1)
        Router.noteUse(Router.Candidate(pf, "m"), 0)
        ck("a27 noteUse clears the serving key's park", Router.keyAvailable(pf))
        // Reset clears markers: auth both slots, reset, quota slot0 +
        // busy slot1 — pickKey's fallback must prefer slot1 (soonest),
        // which a stale auth marker on both slots would prevent.
        Router.reset()
        Router.cool(Router.Candidate(pf, "m"), "HTTP 401 — bad key", keyIdx = 0)
        Router.cool(Router.Candidate(pf, "m"), "HTTP 401 — bad key", keyIdx = 1)
        Router.reset()
        Router.cool(Router.Candidate(pf, "m"), "HTTP 402 — out of credit", keyIdx = 0)
        Router.cool(Router.Candidate(pf, "m"), "429 too many requests", keyIdx = 1)
        ck("a27 reset clears auth markers", Router.pickKey(pf) == 1)
        Router.reset()
    }

    // ---- A31 r2: bare page names resolve in home; images weigh actual
    // bytes; bound applies per message, head-first, lone attachment too;
    // drop note is user-facing
    run {
        val home = java.io.File.createTempFile("a31home", "").apply {
            delete(); mkdirs() }
        try {
            java.io.File(home, "doc.pdf").writeBytes(ByteArray(1000))
            java.io.File(home, "doc_p1.jpg").writeBytes(ByteArray(6000))
            val pdf = Att("a31p", "doc.pdf", "application/pdf", "doc.pdf", 1000, "pdf")
            pdf.pagePaths.add("doc_p1.jpg")
            val wHome = ChatClient.attWeight(pdf, home)
            val wBare = ChatClient.attWeight(pdf)
            ck("a31 page counted via home", wHome > wBare)
            ck("a31 page weight actual", wHome - wBare == 6000L * 4 / 3)
            // two 20 MB images weigh ~53 MB, not the old capped 8 MB
            val big1 = Att("a31i1", "a.jpg", "image/jpeg", "x.jpg", 20_000_000, "image")
            val big2 = Att("a31i2", "b.jpg", "image/jpeg", "y.jpg", 20_000_000, "image")
            ck("a31 image uncapped", ChatClient.attWeight(big1) == 20_000_000L * 4 / 3)
            // lone oversized attachment is bounded (dropped + note), even
            // though the bound no longer depends on the model cap at all
            val lone = Msg("user", "look", 0L, 0, arrayListOf(big1), false)
            val hj1 = ChatClient.historyJson("", listOf(lone)).toString()
            ck("a31 lone dropped note to model", hj1.contains("left out of THIS request"))
            ck("a31 lone drop note to user",
                ChatClient.takeAttDropNote().contains("too large to send"))
            ck("a31 drop note consumed once", ChatClient.takeAttDropNote().isEmpty())
            // head-first: first fits, second overflows, third small is NOT
            // sent ahead of the dropped second (prefix rule)
            val fit = Att("a31f", "f.jpg", "image/jpeg", "f.jpg", 3_000_000, "image")
            val over = Att("a31o", "o.jpg", "image/jpeg", "o.jpg", 4_000_000, "image")
            val small = Att("a31s", "s.jpg", "image/jpeg", "s.jpg", 1000, "image")
            val msg = Msg("user", "pics", 0L, 0, arrayListOf(fit, over, small), false)
            val hj2 = ChatClient.historyJson("", listOf(msg)).toString()
            ck("a31 prefix drops 2 of 3", hj2.contains("2 of 3 attachments were left out"))
            ChatClient.takeAttDropNote()
            // multi-message: bound applies to the older message too
            val older = Msg("user", "old", 0L, 0, arrayListOf(big2), false)
            val newer = Msg("user", "new question", 0L, 0, arrayListOf(), false)
            val hj3 = ChatClient.historyJson("", listOf(older,
                Msg("assistant", "ok", 0L, 0, arrayListOf(), false), newer)).toString()
            ck("a31 older message bounded", hj3.contains("left out of THIS request"))
            ChatClient.takeAttDropNote()
        } finally {
            home.deleteRecursively()
        }
    }

    // ---- A33 r2: primary snapshot, activeCombo copy, cursor write-through
    // (the write-through half pins persistKeyCursor, already in code)
    run {
        Router.reset()
        val live = Provider("a33p", "P", "https://x", "k0",
            mutableListOf("m1", "m2"), enabled = true)
        live.keys.add("k1")
        synchronized(Store.providers) { Store.providers.add(live) }
        val prevActive = Store.settings.activeComboId
        try {
            // candidates() snapshots the primary: later live edits do not
            // leak into the chain candidate
            val cands = Router.candidates(live, "m1", auto = false)
            ck("a33 primary is snapshot", cands[0].p !== live)
            live.models.add("m3")
            ck("a33 snapshot isolated", !cands[0].p.models.contains("m3"))
            live.models.remove("m3")
            // pickAuto returns a snapshot too
            val picked = Router.pickAuto(live)
            ck("a33 pickAuto snapshot", picked == null || picked.first !== live)
            // cursor write-through: park key 0 on the SNAPSHOT, live row moves
            live.keyCursorIdx = 0
            Router.cool(Router.Candidate(cands[0].p, "m1"),
                "429 too many requests", keyIdx = 0)
            ck("a33 cursor written through", live.keyCursorIdx == 1)
            // activeCombo returns a copy: editor mutation after the call
            // does not change the returned chain
            synchronized(Store.settings.comboLock) {
                Store.settings.combos.add(Combo("a33c", "C",
                    arrayListOf(ComboEntry("a33p", "m1"))))
                Store.settings.activeComboId = "a33c"
            }
            val ac = Router.activeCombo()
            synchronized(Store.settings.comboLock) {
                Store.settings.combos.first { it.id == "a33c" }
                    .entries.add(ComboEntry("a33p", "m2"))
            }
            ck("a33 activeCombo is copy", ac != null && ac.entries.size == 1)
            // comboCandidates walks the copy without CME while entries change
            val cc = Router.comboCandidates()
            ck("a33 comboCandidates ok", cc.size == 2)
        } finally {
            synchronized(Store.settings.comboLock) {
                Store.settings.combos.removeAll { it.id == "a33c" }
                Store.settings.activeComboId = prevActive
            }
            synchronized(Store.providers) { Store.providers.remove(live) }
            Router.reset()
        }
    }

    // ---- A34 r2: dead-mark subject, substring id, bare keywords, 400
    // short-circuit, prose status codes
    run {
        Router.reset()
        val p = Provider("a34p", "P", "https://x", "k0",
            mutableListOf("gpt-x", "llama-3"), enabled = true)
        // key is the subject -> NOT dead; auth branch parks instead
        Router.cool(Router.Candidate(p, "gpt-x"),
            "model gpt-x: API key does not exist", keyIdx = 0)
        ck("a34 key-subject not dead", !Router.isDead(Router.Candidate(p, "gpt-x")))
        // substring id -> NOT dead
        Router.cool(Router.Candidate(p, "llama-3"),
            "404 — model llama-3.1-405b does not exist", keyIdx = 0)
        ck("a34 substring id not dead", !Router.isDead(Router.Candidate(p, "llama-3")))
        // real dead shapes still mark
        Router.cool(Router.Candidate(p, "gpt-x"),
            "404 — Model 'gpt-x' does not exist. See available models: GET /v1/models",
            keyIdx = 0)
        ck("a34 real dead marks", Router.isDead(Router.Candidate(p, "gpt-x")))
        synchronized(Store.settings.deadModels) {
            Store.settings.deadModels.remove("a34p")
        }
        // bare keywords in unrelated prose do not retry
        ck("a34 exhaustive not retryable",
            !Router.retryable("400 — exhaustive search unsupported"))
        ck("a34 insufficient context not retryable",
            !Router.retryable("400 — insufficient context length for this request"))
        ck("a34 quota param 400 not retryable",
            !Router.retryable("400 — quota parameter invalid"))
        ck("a34 policy 400 cloudflare not retryable",
            !Router.retryable("400 — request blocked; cloudflare ray id abc, cannot resolve policy"))
        // contextual forms still retry (no numeric code)
        ck("a34 quota exceeded retryable", Router.retryable("quota exceeded for today"))
        ck("a34 exhausted retryable", Router.retryable("daily allowance exhausted"))
        ck("a34 cf wall retryable", Router.retryable("Just a moment... checking your browser"))
        ck("a34 dns retryable", Router.retryable("unable to resolve host api.example.com"))
        ck("a34 moderation 400 still fails over",
            Router.retryable("400 — flagged by the content moderation policy"))
        // prose numbers are not status codes
        ck("a34 anchored prose not code",
            Router.statusCode("500 words exceeds the limit") == null)
        ck("a34 code prose not code",
            Router.statusCode("your code 500 words allowance is used up") == null)
        ck("a34 bare default off",
            Router.statusCode("server said 401 unauthorized") == null)
        ck("a34 anchored real code", Router.statusCode("429 — rate limit") == "429")
        ck("a34 error-prefixed real code",
            Router.statusCode("Error: 429 too many requests") == "429")
        Router.reset()
    }

    // ==== INSERT POINT: later exact-patch items append blocks here ====

    // ---- A35 r2: mergeTail suffix merge + one cut-off note shape
    run {
        ck("a35 tail appended", ChatClient.mergeTail("Hello wor", "Hello world") == "ld")
        ck("a35 held duplication prevented",
            ChatClient.mergeTail("{\"tool\":1}", "{\"tool\":1}").isEmpty())
        ck("a35 blank current takes full",
            ChatClient.mergeTail("", "full text") == "full text")
        ck("a35 divergent payload ignored",
            ChatClient.mergeTail("streamed", "different").isEmpty())
        ck("a35 empty payload no-op", ChatClient.mergeTail("x", "").isEmpty())
        ck("a35 note with reason",
            ChatClient.incompleteNote("max_output_tokens") ==
                "\n\n[the reply was cut off: max_output_tokens]")
        ck("a35 note without reason",
            ChatClient.incompleteNote("") == "\n\n[the reply was cut off]")
    }

    // ==== INSERT POINT: later exact-patch items append blocks here ====

    // ---- A20 r2: Responses header/body/idle budgets, plain chat unchanged
    ck("a20.1 responses client reads on 180s, plain on 60s",
        ChatClient.apiClientFor(true).readTimeoutMillis == 180000 &&
            ChatClient.apiClientFor(false).readTimeoutMillis == 60000)
    ck("a20.2 first-event budget responses-only",
        ChatClient.firstEventTimeoutMs(true) == 180000L &&
            ChatClient.firstEventTimeoutMs(false) == 60000L)
    ck("a20.3 idle after first event is the 600s ceiling for responses",
        ChatClient.idleTimeoutMs(true) == 600000L &&
            ChatClient.idleTimeoutMs(false) == 60000L)
    ck("a20.4 fallback ceiling responses 180s, plain 120s",
        ChatClient.nonStreamTimeoutMs(true) == 180000L &&
            ChatClient.nonStreamTimeoutMs(false) == 120000L)
    ck("a20.5 combo watchdog windows unchanged",
        ChatClient.comboWatchdogMs(true, true) == 180000L &&
            ChatClient.comboWatchdogMs(false, true) == 30000L &&
            ChatClient.comboWatchdogMs(true, false) == 0L)

    // ---- A19 r2: publish cancels when stop/timed-out is standing
    fun a19Call(): okhttp3.Call = okhttp3.OkHttpClient().newCall(
        okhttp3.Request.Builder().url("http://127.0.0.1/").build())
    run {
        val flag = StopFlag()
        val mine = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val c1 = a19Call()
        ck("a19.1 normal publish runs",
            !ChatClient.publishAttemptCall(c1, flag, mine, timedOut) &&
                !c1.isCanceled() && mine.get() === c1 && flag.call === c1)
        timedOut.set(true)
        val c2 = a19Call()
        ck("a19.2 publish after watchdog fired cancels the new call",
            ChatClient.publishAttemptCall(c2, flag, mine, timedOut) &&
                c2.isCanceled() && mine.get() === c2)
    }
    run {
        val flag = StopFlag(); flag.stop()
        val mine = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        val c = a19Call()
        ck("a19.3 publish after stop cancels",
            ChatClient.publishAttemptCall(c, flag, mine, null) && c.isCanceled())
    }
    run {
        // Watchdog fires while the "hop" is unpublished: it cancels the old
        // call and sets timedOut; publishing the hop afterwards must cancel
        // the hop too (the A19 race), not let it run.
        val flag = StopFlag()
        val firstResp = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val mine = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        val old = a19Call()
        ChatClient.publishAttemptCall(old, flag, mine, timedOut)
        ChatClient.armWatchdog(60L, firstResp, flag, timedOut, mine)
        Thread.sleep(250L)
        val hop = a19Call()
        ck("a19.4 watchdog-then-publish cancels both calls",
            timedOut.get() && old.isCanceled() &&
                ChatClient.publishAttemptCall(hop, flag, mine, timedOut) &&
                hop.isCanceled())
    }

    // ---- A14 r4: synchronous watcher disarm; half-close keeps streaming;
    // RST still stops the flag.
    run {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val client = java.net.Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()
        accepted.soTimeout = 150
        val flag = StopFlag()
        LanServer.armCloseWatch(accepted, flag)
        ck("a14r4.1 soTimeout zeroed synchronously at arm time", accepted.soTimeout == 0)
        client.shutdownOutput()  // half-close: done sending, still reading
        Thread.sleep(500)
        ck("a14r4.2 half-close does not stop the flag", !flag.stop.get())
        accepted.getOutputStream().write("hello".toByteArray())
        accepted.getOutputStream().flush()
        val buf = ByteArray(5)
        var got = 0
        client.soTimeout = 2000
        while (got < 5) {
            val n = client.getInputStream().read(buf, got, 5 - got)
            if (n < 0) break
            got += n
        }
        ck("a14r4.3 half-closed client still receives the answer",
            got == 5 && String(buf, Charsets.UTF_8) == "hello")
        try { accepted.close() } catch (e: Exception) {}
        try { client.close() } catch (e: Exception) {}
        server.close()
    }
    run {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val client = java.net.Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()
        val flag = StopFlag()
        LanServer.armCloseWatch(accepted, flag)
        client.setSoLinger(true, 0)
        client.close()  // RST: dead connection
        Thread.sleep(500)
        ck("a14r4.4 RST stops the flag", flag.stop.get())
        try { accepted.close() } catch (e: Exception) {}
        server.close()
    }

    // ---- A7 r4: file-backed snapshot, streamed, delete honesty
    run {
        val d = java.io.File(System.getProperty("java.io.tmpdir"), "lc83-a7-" + System.nanoTime())
        d.mkdirs()
        val live = java.io.File(d, "chats.json")
        val big = "x".repeat(300_000)
        live.writeText(big)
        val snap = Backup.snapshotLiveFile(live)
        ck("a7r4.1 snapshot is a sibling file with the bytes",
            snap != null && snap.parentFile == d && snap.length() == big.length.toLong())
        live.writeText("new")
        ck("a7r4.2 snapshot unaffected by live change", snap!!.readText() == big)
        Backup.restoreLiveFile(live, snap)
        ck("a7r4.3 rollback restores bytes, snapshot consumed",
            live.readText() == big && !snap.exists())
        Backup.restoreLiveFile(live, null)
        ck("a7r4.4 absent-before rollback deletes the live file", !live.exists())
        val dirF = java.io.File(d, "adir"); dirF.mkdirs()
        var threw = false
        try { Backup.snapshotLiveFile(dirF) } catch (e: Exception) { threw = true }
        val leftovers = d.listFiles()?.count { it.name.contains(".pre-restore.") } ?: -1
        ck("a7r4.5 unreadable snapshot throws, no partial left", threw && leftovers == 0)
        dirF.delete(); d.delete()
    }

    // ---- A10 r5: proactive probe recovers a boot-locked config with NO
    // unrelated decrypt first; a still-locked probe changes nothing.
    run {
        class Fake83 : KeyVault.Impl {
            override fun enc(plain: String): String =
                java.util.Base64.getEncoder().encodeToString(
                    plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
            override fun dec(data: String): String =
                String(java.util.Base64.getDecoder().decode(data)
                    .map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
        }
        class Throw83 : KeyVault.Impl {
            override fun enc(plain: String): String { throw IllegalStateException("locked") }
            override fun dec(data: String): String { throw IllegalStateException("locked") }
        }
        val loc0 = Store.configLocator
        try {
            Store.providers.clear(); Store.folders.clear(); Store.memories.clear()
            Store.modelParams.clear(); Store.stats.clear(); Store.events.clear()
            Store.clearLoadFailFlags(); Store.bootLoadDone = true
            Store.settings = Settings("You are a helpful assistant.", "", "")
            KeyVault.forceImpl(Fake83())
            val p = Provider("p1", "TestAI", "https://api.test/v1", "", mutableListOf("m-a"))
            p.keys.clear(); p.keys.add("sk-probe-1")
            val o = org.json.JSONObject()
            o.put("providers", org.json.JSONArray().put(p.toJson()))
            o.put("settings", Settings("Be brief.", "", "").toJson())
            val body = o.toString()
            val d = java.io.File(System.getProperty("java.io.tmpdir"), "lc83-a10-" + System.nanoTime())
            d.mkdirs()
            val f = java.io.File(d, "config.json"); f.writeText(body)
            Store.configLocator = { f }
            // Boot-locked load, exactly as load() drives it.
            KeyVault.forceImpl(Throw83())
            val d0 = KeyVault.decryptFails.get()
            Store.applyConfigJson(org.json.JSONObject(body))
            Store.checkVaultLoad(d0)
            ck("a10r5.1 flag set, keys skipped",
                Store.configLoadFailedNow && Store.providers[0].validKeys().isEmpty())
            ck("a10r5.2 still-locked probe recovers nothing",
                !Store.probeVaultHeal() && Store.configLoadFailedNow && f.readText() == body)
            // Keystore unlocks. NO decrypt call happens before the probe.
            KeyVault.forceImpl(Fake83())
            ck("a10r5.3 probe alone heals", Store.probeVaultHeal())
            ck("a10r5.4 flag cleared, keys back, file untouched",
                !Store.configLoadFailedNow &&
                    Store.providers.size == 1 &&
                    Store.providers[0].validKeys() == listOf("sk-probe-1") &&
                    f.readText() == body)
            ck("a10r5.5 heal latch reset after success", !KeyVault.healPending())
            f.delete(); d.delete()
        } finally {
            Store.configLocator = loc0
            Store.providers.clear(); Store.clearLoadFailFlags()
            KeyVault.onVaultHealed = null
            KeyVault.forceImpl(null)
        }
    }

    // ---- A13 r3: empty pick refuses even when the request was empty
    run {
        val p = Provider("pz", "PZ", "https://z", "k", mutableListOf("a", "b"), enabled = true)
        p.allowed.add("zz")
        ck("a13r3.1 no Allowed match picks empty", LanServer.pickModel("", p) == "")
        ck("a13r3.2 empty request + empty pick = 400 decision",
            LanServer.modelRefusal("", LanServer.pickModel("", p)) == "no model available")
        val pEmpty = Provider("pe", "PE", "https://e", "k", mutableListOf(), enabled = true)
        ck("a13r3.3 empty model list refuses",
            LanServer.modelRefusal("", LanServer.pickModel("", pEmpty)) == "no model available")
        ck("a13r3.4 pinned outside Allowed refuses as not-allowed",
            LanServer.modelRefusal("a", LanServer.pickModel("a", p)) == "model not allowed")
        val pOk = Provider("po", "PO", "https://o", "k", mutableListOf("a"), enabled = true)
        ck("a13r3.5 servable pick passes",
            LanServer.modelRefusal("", LanServer.pickModel("", pOk)) == null)
    }

    // ---- A15 r3: single-file pair round-trip, malformed rejection,
    // rename-failure honesty, tmp cleanup.
    run {
        val d = java.io.File(System.getProperty("java.io.tmpdir"), "lc83-a15-" + System.nanoTime())
        d.mkdirs()
        val pairF = java.io.File(d, "lan.pair")
        val pem = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
        ck("a15r3.1 pair write lands",
            TlsKit.writePairAtomic(pairF, pem, "enc1:xyz") && pairF.exists())
        val parsed = TlsKit.parsePair(pairF.readText())
        ck("a15r3.2 pair round-trips",
            parsed != null && parsed.first.contains("BEGIN CERTIFICATE") && parsed.second == "enc1:xyz")
        ck("a15r3.3 malformed pair rejected",
            TlsKit.parsePair("garbage") == null &&
                TlsKit.parsePair(pem + "\n@@LCKEY@@\n\n") == null)
        // Rename onto a non-empty directory must fail cleanly: false, the
        // directory intact, no .pair.* tmp left behind.
        val dirTarget = java.io.File(d, "blocked"); dirTarget.mkdirs()
        java.io.File(dirTarget, "keep").writeText("k")
        ck("a15r3.4 rename failure reports false, no truncating copy",
            !TlsKit.writePairAtomic(dirTarget, pem, "enc1:xyz") &&
                java.io.File(dirTarget, "keep").readText() == "k")
        val tmps = d.listFiles()?.count { it.name.contains(".pair.") } ?: -1
        ck("a15r3.5 no tmp leaked on success or failure", tmps == 0)
        // Overwrite replaces the whole pair in one rename.
        ck("a15r3.6 pair overwrite replaces both halves",
            TlsKit.writePairAtomic(pairF, pem, "enc1:new") &&
                TlsKit.parsePair(pairF.readText())?.second == "enc1:new")
        pairF.delete()
        java.io.File(dirTarget, "keep").delete(); dirTarget.delete(); d.delete()
    }

    // ---- A17 r4: endpoint identity preserves path case
    ck("a17.1 path case distinct",
        KeyImport.providerUrlKey("https://h.example/V1") !=
            KeyImport.providerUrlKey("https://h.example/v1"))
    ck("a17.2 scheme/host case + trailing slash fold",
        KeyImport.providerUrlKey("HTTPS://H.Example/v1/") == "https://h.example/v1")
    ck("a17.3 default port folds, other port distinct",
        KeyImport.providerUrlKey("https://h.example:443/v1") ==
            KeyImport.providerUrlKey("https://h.example/v1") &&
            KeyImport.providerUrlKey("https://h.example:8443/v1") !=
            KeyImport.providerUrlKey("https://h.example/v1"))
    ck("a17.4 query case preserved",
        KeyImport.providerUrlKey("https://h.example/v1?Key=A") !=
            KeyImport.providerUrlKey("https://h.example/v1?Key=a"))
    ck("a17.5 dialog line cannot be forged",
        dialogLineText("Evil\nhttps://x.example — y\r\nz") ==
            "Evil https://x.example — y z" &&
            dialogLineText("a\u0001b") == "ab")
    // A17 r4: a row-supplied catalog endpoint is vouched for; a path-case
    // variant of it is not. (Groq is FreeCatalog.ENTRIES[0].)
    val sinkA17 = ArrayList<String>()
    val foundA17 = KeyImport.parse(
        "[{\"name\":\"G\",\"apiKey\":\"k1\",\"baseUrl\":\"https://api.groq.com/openai/v1\"}," +
        "{\"name\":\"G2\",\"apiKey\":\"k2\",\"baseUrl\":\"https://api.groq.com/OpenAI/v1\"}," +
        "{\"name\":\"U1\",\"apiKey\":\"k3\",\"baseUrl\":\"https://unknown.example/V1\"}," +
        "{\"name\":\"U2\",\"apiKey\":\"k4\",\"baseUrl\":\"https://unknown.example/v1\"}]",
        sinkA17)
    ck("a17.6 catalog endpoint not flagged, variant + both path cases flagged",
        foundA17.size == 4 && sinkA17 == listOf(
            "https://api.groq.com/OpenAI/v1",
            "https://unknown.example/V1",
            "https://unknown.example/v1"))

    println("TestMain83 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
    exitProcess(0)
}
