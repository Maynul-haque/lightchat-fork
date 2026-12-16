package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain90 — group-7 (Dec 15): C26 r3 key-cursor persistence writes
 *  through the chain's deep-copy snapshots to the live row and saves; an
 *  all-blank key list no longer persists a bogus cursor advance; a persisted
 *  cursor past the key list resets (and the reset persists); Router.reset()
 *  saves; the all-cooled last-resort ranking now ends at the EARLIEST future
 *  key expiry (time cool and auth park alike — a key that is usable right
 *  now does not extend the wait) and prefers a candidate whose keys can
 *  actually attempt; C41 r3 CatalogSync's legacy suffix fallback no longer
 *  binds a different known platform's entry ("openai:gpt-x" must not return
 *  anthropic's "openai") while the legacy form keeps working. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    try {
        Router.reset()

        // ---- C26 r3 (1): the pick path persists through the deep copy.
        val p1 = Provider("t90a", "T90A", "https://x/v1", "k1")
        p1.keys.addAll(listOf("k2", "k3"))
        Store.providers.add(p1)
        val copy1 = Store.providersSnapshot(true).first { it.id == "t90a" }
        val idx1 = Router.pickKey(copy1)
        ck("c26: pick returns first slot", idx1 == 0, "$idx1")
        ck("c26: pick persists to live row", p1.keyCursorIdx == 0, "${p1.keyCursorIdx}")

        // ---- C26 r3 (2): the fallback path persists through the copy too.
        Router.cool(Router.Candidate(copy1, "m"), "401 bad key", 0)
        val idx2 = Router.pickKey(copy1)
        ck("c26: parked key skipped", idx2 == 1, "$idx2")
        ck("c26: fallback persists to live row", p1.keyCursorIdx == 1, "${p1.keyCursorIdx}")

        // ---- C26 r3 (3): all-blank advances nothing persisted.
        val p2 = Provider("t90b", "T90B", "https://x/v1", "", ArrayList())
        p2.keys.addAll(listOf("", ""))
        Store.providers.add(p2)
        val copy2 = Store.providersSnapshot(true).first { it.id == "t90b" }
        val idx3 = Router.pickKey(copy2)
        // C26 r4: all-blank now reports -1 — the caller skips the send
        // instead of going out with no Authorization.
        ck("c26 r4: all-blank reports -1, no keyless send", idx3 == -1, "$idx3")
        ck("c26: all-blank persists nothing", p2.keyCursorIdx == -1, "${p2.keyCursorIdx}")

        // ---- C26 r3 (4): Router.reset() zeroes the rows (C26 r2) and the
        // zero is what a fresh pick starts from.
        Router.reset()
        ck("c26: reset zeroes the row", p1.keyCursorIdx == 0, "${p1.keyCursorIdx}")
        val copy1b = Store.providersSnapshot(true).first { it.id == "t90a" }
        val idx4 = Router.pickKey(copy1b)
        ck("c26: reset restarts the walk", idx4 == 0, "$idx4")

        // ---- C26 r3 (5): a persisted cursor past the key list resets —
        // and the reset lands on the live row, not just the copy.
        p1.keyCursorIdx = 9
        val copy1c = Store.providersSnapshot(true).first { it.id == "t90a" }
        val idx5 = Router.pickKey(copy1c)
        ck("c26: stale cursor coerced", idx5 == 0, "$idx5")
        ck("c26: stale reset persisted", p1.keyCursorIdx == 0, "${p1.keyCursorIdx}")

        // ---- C26 r3 (6) as superseded by A27 r3: coolUntil ends at the
        // earliest usable moment. Key 1 here is FREE, so the candidate is
        // usable when the 90 s model park expires — the auth park on
        // key 0 (whose keyCool the 429 overwrote) must not rank it 24 h
        // out. The per-key auth expiry still counts for key 0 itself
        // (max of time-cool and auth park); it just no longer poisons
        // the whole candidate while a sibling key is free.
        val p4 = Provider("t90d", "T90D", "https://x/v1", "k1")
        p4.keys.addAll(listOf("k2"))
        Store.providers.add(p4)
        val copy4 = Store.providersSnapshot(true).first { it.id == "t90d" }
        val c4 = Router.Candidate(copy4, "m4")
        Router.cool(c4, "401 bad key", 0)          // key 0 auth-parked (24 h)
        Router.cool(c4, "rate limit 429", 0)       // 90 s time-cool OVERWRITES keyCool
        val u4 = Router.coolUntil(c4)
        ck("c26/a27 free sibling key ranks soon, not auth-window late",
            u4 > System.currentTimeMillis() + 30_000L &&
            u4 < System.currentTimeMillis() + 120_000L, "$u4")
        val p4b = Provider("t90g", "T90G", "https://x/v1", "k1")
        Store.providers.add(p4b)
        val c4b = Router.Candidate(
            Store.providersSnapshot(true).first { it.id == "t90g" }, "m4b")
        Router.cool(c4b, "rate limit 429", -1)     // model-level park only
        val u4b = Router.coolUntil(c4b)
        ck("c26: model park still counts",
            u4b > System.currentTimeMillis() + 30_000L &&
            u4b < System.currentTimeMillis() + 120_000L, "$u4b")

        // ---- C26 r3 (7): the all-cooled last resort prefers a candidate
        // whose keys can actually attempt over a sooner-expiring one whose
        // every key is parked.
        val pC = Provider("t90c", "T90C", "https://x/v1", "k1")
        pC.keys.addAll(listOf("k2"))
        Store.providers.add(pC)
        val cC = Router.Candidate(Store.providersSnapshot(true).first { it.id == "t90c" }, "mc")
        Router.cool(cC, "rate limit 429", 0)
        Router.cool(cC, "rate limit 429", 1)       // every key parked ~90 s
        val pE = Provider("t90e", "T90E", "https://x/v1", "k1")
        pE.keys.addAll(listOf("k2"))
        Store.providers.add(pE)
        val cE = Router.Candidate(Store.providersSnapshot(true).first { it.id == "t90e" }, "me")
        Thread.sleep(5)
        Router.cool(cE, "rate limit 429", -1)      // model park only — keys usable
        ck("c26: last resort prefers usable keys", Router.lastResortPick(listOf(cC, cE)) == cE)
        ck("c26: last resort falls back to soonest",
            Router.lastResortPick(listOf(cC)) == cC)
        ck("c26: last resort empty pool", Router.lastResortPick(emptyList()) == null)

        // ---- C26 r3 (8): auth parks ARE part of the wait.
        val pF = Provider("t90f", "T90F", "https://x/v1", "k1")
        pF.keys.addAll(listOf("k2"))
        Store.providers.add(pF)
        val cF = Router.Candidate(Store.providersSnapshot(true).first { it.id == "t90f" }, "mf")
        Router.cool(cF, "401 bad key", 0)
        Router.cool(cF, "401 bad key", 1)
        ck("c26: auth park holds the wait",
            Router.coolUntil(cF) > System.currentTimeMillis() + 3_600_000L)

        // ---- C26 r4 (9): an auth-parked key is not pickable and a provider
        // whose every key is auth-parked is not availability.
        Router.reset()
        val pH = Provider("t90h", "T90H", "https://x/v1", "k1")
        pH.keys.addAll(listOf("k2", "k3"))
        Store.providers.add(pH)
        val copyH = Store.providersSnapshot(true).first { it.id == "t90h" }
        val cH = Router.Candidate(copyH, "mh")
        Router.cool(cH, "401 bad key", 0)   // key 0 auth-parked, key 1 free
        ck("c26 r4: pick walks past the auth-parked key", Router.pickKey(copyH) == 1, "")
        Router.cool(Router.Candidate(
            Store.providersSnapshot(true).first { it.id == "t90h" }, "mh"),
            "401 bad key", 1)               // key 1 parked too
        // the ctor seeds keys[0] with apiKey, so the list is k1,k2,k3 —
        // park the third slot too before calling the provider unavailable.
        Router.cool(Router.Candidate(
            Store.providersSnapshot(true).first { it.id == "t90h" }, "mh"),
            "401 bad key", 2)
        val pHsnap = Store.providersSnapshot(true).first { it.id == "t90h" }
        ck("c26 r4: all-parked provider is not available",
            Router.keyAvailable(pHsnap) == false,
            "avail=" + Router.keyAvailable(pHsnap))

        // ---- C26 r4 (10): persistKeyCursor writes through to a DIVERGED
        // live row even when the copy already holds the value.
        Router.reset()
        val pI = Provider("t90i", "T90I", "https://x/v1", "k1")
        pI.keys.addAll(listOf("k2", "k3"))
        Store.providers.add(pI)
        val liveI = Store.providers.first { it.id == "t90i" }
        val copyI = Store.providersSnapshot(true).first { it.id == "t90i" }
        liveI.keyCursorIdx = 1              // diverge the live row
        Router.pickKey(copyI)               // copy already at 0 — the old early return skipped the write-through
        ck("c26 r4: diverged live row written through",
            liveI.keyCursorIdx == 0, "${liveI.keyCursorIdx}")

        // ---- C26 r4 (11): a quota-dead key waits for the UTC rollover,
        // not to 0 — it cannot win the last-resort race and burn the one
        // attempt on a guaranteed 429; a quota-alive sibling keeps the
        // candidate usable.
        Router.reset()
        val pJ = Provider("t90j", "T90J", "https://x/v1", "k1")
        pJ.dailyLimit = 1
        Store.providers.add(pJ)
        val copyJ = Store.providersSnapshot(true).first { it.id == "t90j" }
        val cJ = Router.Candidate(copyJ, "mj")
        Router.noteUse(cJ, 0)               // key 0's quota spent for today
        val uJ = Router.coolUntil(cJ)
        ck("c26 r4: quota-dead key waits for the UTC rollover",
            uJ > System.currentTimeMillis() + 60_000L, "$uJ")
        pJ.keys.add("k3")                   // a sibling key WITH quota left
        val copyJb = Store.providersSnapshot(true).first { it.id == "t90j" }
        ck("c26 r4: quota-alive sibling keeps it usable",
            Router.coolUntil(Router.Candidate(copyJb, "mj")) == 0L, "")

        // ---- C41 r3: the legacy suffix fallback no longer binds a
        // different known platform's entry.
        CatalogSync.acceptCatalog(CatalogCore.Catalog("t90", 0L, 3, 3, listOf(
            CatalogCore.Entry("anthropic", "Anthropic", "openai", 200_000L, false, false),
            CatalogCore.Entry("openai", "OpenAI", "gpt-y", 8_000L, false, false),
            CatalogCore.Entry("misc", "Misc", "other", 4_000L, false, false))))
        ck("c41: wrong-platform legacy bind gone",
            CatalogSync.contextWindowOf("openai:gpt-x") == 0L,
            "${CatalogSync.contextWindowOf("openai:gpt-x")}")
        ck("c41: legacy form kept (left side not a platform)",
            CatalogSync.contextWindowOf("other:zzz") == 4_000L,
            "${CatalogSync.contextWindowOf("other:zzz")}")
        ck("c41: platform:model match kept",
            CatalogSync.contextWindowOf("openai:gpt-y") == 8_000L,
            "${CatalogSync.contextWindowOf("openai:gpt-y")}")
        ck("c41: bare model match kept",
            CatalogSync.contextWindowOf("gpt-y") == 8_000L,
            "${CatalogSync.contextWindowOf("gpt-y")}")

        // ---- A37 r4 (round-3 residue): the bounded harvest windows no
        // longer reject legit long content (long attributes, long tags,
        // long titles), and the wall-clock budget is ONE for the whole
        // parse() (checked before each find(), never reset per pass).
        val longAttr = "<a data-junk=\"" + "x".repeat(600) +
            "\" class=\"result__a\" href=\"https://example.com/one\">Title One</a>"
        val rA1 = WebSearch.parse(longAttr)
        ck("a37 r4: long attr window keeps the anchor",
            rA1.size == 1 && rA1[0].url == "https://example.com/one" &&
            rA1[0].title == "Title One", "${rA1.size}")
        val longTitle = "<a class=\"result__a\" href=\"https://example.com/two\">" +
            "T".repeat(500) + "</a>"
        val rA2 = WebSearch.parse(longTitle)
        ck("a37 r4: long title no longer kills the result",
            rA2.size == 1 && rA2[0].title.length == 500, "${rA2.size}/${rA2.map { it.title.length }}")
        val longTagTitle = "<a class=\"result__a\" href=\"https://example.com/three\">Before <span class=\"" +
            "z".repeat(300) + "\">x</span> After</a>"
        val rA3 = WebSearch.parse(longTagTitle)
        ck("a37 r4: >200-char tag stripped from title",
            rA3.size == 1 && rA3[0].title == "Before x After", "${rA3.map { it.title }}")
        // Hostile-shape page: the class marker present but every anchor
        // non-matching, so pass 1 scans and falls through — the generic
        // fallback must still land within the ONE shared budget and stay
        // fast (linear per attempt, deadline-bounded overall).
        val hostile = StringBuilder("result__a ")
        for (i in 0 until 4000) hostile.append("<a data-x=\"").append(i).append("\">dud</a> ")
        hostile.append("<a href=\"https://example.com/fall\">Fallback</a>")
        val tH = System.currentTimeMillis()
        val rH = WebSearch.parse(hostile.toString())
        val msH = System.currentTimeMillis() - tH
        ck("a37 r4: hostile page still lands the generic hit",
            rH.size == 1 && rH[0].url == "https://example.com/fall", "${rH.size}")
        ck("a37 r4: hostile page stays fast", msH < 5000, "${msH}ms")
    } finally {
        CatalogSync.acceptCatalog(null)
    }
    println("TestMain90 TOTAL: $pass PASS, $fail FAIL")
    exitProcess(if (fail > 0) 1 else 0)
}
