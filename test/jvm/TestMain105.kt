package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain105 — A27 r4 (Dec 16): key parks/markers are keyed by slot
 *  index, so a key edit/delete used to hand a freshly entered key the
 *  old slot's 24 h auth park and shift parks onto different keys.
 *  Router.onKeysEdited re-keys parks by key VALUE; forgetProvider drops
 *  a deleted provider's parks. (Residue 1, quota-dead coolUntil, was
 *  fixed by C26 r4 — not retested here beyond the park shapes.) */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun prov(id: String, vararg keys: String): Provider {
        val p = Provider(id, id, "https://x/v1", keys[0], mutableListOf("m"))
        for (i in 1 until keys.size) p.keys.add(keys[i])
        p.syncKeyUsage()
        return p
    }
    try {
        // (1) the residue test: auth-park slot 0, replace the key, the
        // new key is attemptable (and picked first — cursor restarts).
        Router.reset()
        val p1 = prov("a27r4a", "old-bad", "sibling")
        Router.cool(Router.Candidate(p1, "m"), "401 — bad key", 0)
        ck("a27r4 slot0 auth-parked before edit",
            !Router.keyAvailable(prov("a27r4a", "old-bad")))
        Router.onKeysEdited(p1.id, listOf("old-bad", "sibling"),
            listOf("fresh-key", "sibling"))
        val p1n = prov("a27r4a", "fresh-key", "sibling")
        ck("a27r4 replaced key attemptable", Router.keyAvailable(p1n))
        ck("a27r4 replaced key picked first", Router.pickKey(p1n) == 0)

        // (2) unchanged list (name/model-only save) keeps the park.
        Router.reset()
        val p2 = prov("a27r4b", "bad", "good")
        Router.cool(Router.Candidate(p2, "m"), "401 — bad key", 0)
        Router.onKeysEdited(p2.id, listOf("bad", "good"), listOf("bad", "good"))
        ck("a27r4 unchanged save keeps park",
            Router.pickKey(p2, setOf(1)) == 1)

        // (3) deleting slot 0 shifts keys up: slot 1's park follows its
        // own key to slot 0, slot 2's free key stays free at slot 1, and
        // the deleted key's park does not land on either.
        Router.reset()
        val p3 = prov("a27r4c", "del", "parked", "free")
        Router.cool(Router.Candidate(p3, "m"), "401 — bad key", 1)
        Router.onKeysEdited(p3.id, listOf("del", "parked", "free"),
            listOf("parked", "free"))
        val p3n = prov("a27r4c", "parked", "free")
        ck("a27r4 park follows its key after delete",
            Router.pickKey(p3n) == 1)
        // re-adding the deleted key later: its old park is gone.
        Router.onKeysEdited(p3.id, listOf("parked", "free"),
            listOf("parked", "free", "del"))
        val p3r = prov("a27r4c", "parked", "free", "del")
        ck("a27r4 deleted key park dies with it",
            Router.pickKey(p3r, setOf(1)) == 2)

        // (4) reorder: the park moves with its key value.
        Router.reset()
        val p4 = prov("a27r4d", "good", "bad")
        Router.cool(Router.Candidate(p4, "m"), "401 — bad key", 1)
        Router.onKeysEdited(p4.id, listOf("good", "bad"), listOf("bad", "good"))
        val p4n = prov("a27r4d", "bad", "good")
        ck("a27r4 reorder park follows value", Router.pickKey(p4n) == 1)

        // (5) single-key provider: the auth park is provider-level;
        // replacing the only key clears it, the candidate is not cool.
        Router.reset()
        val p5 = prov("a27r4e", "only-bad")
        Router.cool(Router.Candidate(p5, "m"), "401 — bad key", 0)
        ck("a27r4 single-key provider parked",
            Router.isCool(Router.Candidate(p5, "m")))
        Router.onKeysEdited(p5.id, listOf("only-bad"), listOf("only-fresh"))
        val p5n = prov("a27r4e", "only-fresh")
        ck("a27r4 single-key replace unparks provider",
            !Router.isCool(Router.Candidate(p5n, "m")) &&
                Router.keyAvailable(p5n))

        // (6) import shape: a rotated key lands at slot 0, existing keys
        // shift down — their parks shift with them, the new key is free.
        Router.reset()
        val p6 = prov("a27r4f", "bad", "good")
        Router.cool(Router.Candidate(p6, "m"), "401 — bad key", 0)
        Router.onKeysEdited(p6.id, listOf("bad", "good"),
            listOf("rotated", "bad", "good"))
        val p6n = prov("a27r4f", "rotated", "bad", "good")
        ck("a27r4 import new key free and first", Router.pickKey(p6n) == 0)
        // ...and the park is still on "bad": shrink to it alone and it
        // is still parked at its new slot 0.
        Router.onKeysEdited(p6.id, listOf("rotated", "bad", "good"),
            listOf("bad"))
        ck("a27r4 import shift keeps park on its key",
            !Router.keyAvailable(prov("a27r4f", "bad")))

        // (7) forgetProvider: a deleted provider's parks are gone even
        // if a row with the same id comes back (backup restore shape).
        Router.reset()
        val p7 = prov("a27r4g", "bad", "good")
        Router.cool(Router.Candidate(p7, "m"), "401 — bad key", 0)
        Router.forgetProvider(p7.id)
        ck("a27r4 forgetProvider clears parks",
            Router.keyAvailable(p7) && Router.pickKey(p7, setOf(1)) == 0)
        Router.reset()
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain105 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
