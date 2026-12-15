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
        ck("c26: all-blank still returns a slot", idx3 >= 0, "$idx3")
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
    } finally {
        CatalogSync.acceptCatalog(null)
    }
    println("TestMain90 TOTAL: $pass PASS, $fail FAIL")
    exitProcess(if (fail > 0) 1 else 0)
}
