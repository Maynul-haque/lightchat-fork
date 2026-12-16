package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain114 — R2-A routing P1-1..P1-3 (full recheck, Dec 16):
 *  P1-1 key parks/credit identify the key by VALUE, so an in-flight
 *  attempt finishing after a mid-flight key edit/delete cannot park or
 *  credit a different key, and onKeysEdited cannot lose a concurrent
 *  cool(); P1-2 the combo first-response window is per combo entry,
 *  shared across its key attempts, not multiplied per key; P1-3 the
 *  provider editor merges against its dialog-open snapshot, so keys
 *  imported (or a toggle flipped) while it was open survive the save. */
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
    fun register(p: Provider): Provider {
        synchronized(Store.providers) { Store.providers.add(p) }
        return p
    }
    fun editKeys(p: Provider, vararg keys: String) {
        val old = synchronized(p) { ArrayList(p.keys) }
        p.edit {
            this.keys.clear(); this.keys.addAll(keys.toList()); syncKeyUsage()
        }
        Router.onKeysEdited(p.id, old, keys.toList())
    }
    fun fresh() {
        Router.reset()
        synchronized(Store.providers) { Store.providers.clear() }
    }
    try {
        // ---- P1-1: mid-flight replace, then the old attempt fails 401.
        // The fresh key in the old slot must stay attemptable; the park
        // belongs to the old key's value.
        fresh()
        run {
            val live = register(prov("r2a1", "old-bad", "sibling"))
            val cand = Router.Candidate(live.deepCopy(), "m")
            editKeys(live, "fresh-key", "sibling")
            Router.cool(cand, "401 — bad key", 0)
            ck("r2a.1 fresh replacement not parked by old 401",
                Router.pickKey(live) == 0)
            ck("r2a.2 provider not parked by old 401",
                !Router.isCool(Router.Candidate(live.deepCopy(), "m")))
            ck("r2a.3 park still belongs to the old key value",
                !Router.keyAvailable(prov("r2a1", "old-bad")))
        }

        // ---- P1-1: mid-flight quota failure after a replace, same shape.
        fresh()
        run {
            val live = register(prov("r2a2", "old-bad", "sibling"))
            val cand = Router.Candidate(live.deepCopy(), "m")
            editKeys(live, "fresh-key", "sibling")
            Router.cool(cand, "402 — daily quota exhausted", 0)
            ck("r2a.4 fresh replacement not quota-parked",
                Router.pickKey(live) == 0 &&
                    !Router.isCool(Router.Candidate(live.deepCopy(), "m")))
        }

        // ---- P1-1: mid-flight reorder, then a busy failure and a success
        // on the moved key: park, park-clear and the usage counter all
        // follow the key value to its new slot.
        fresh()
        run {
            val live = register(prov("r2a3", "key-a", "key-b"))
            val cand = Router.Candidate(live.deepCopy(), "m")
            editKeys(live, "key-b", "key-a")
            Router.cool(cand, "429 — rate limit", 0) // key-a, now slot 1
            ck("r2a.5 busy park follows reordered key",
                Router.pickKey(live) == 0)
            Router.noteUse(cand, 0) // key-a served
            ck("r2a.6 success clears the moved key's park",
                Router.pickKey(live, setOf(0)) == 1)
            ck("r2a.7 usage charged to the moved key, not its old slot",
                live.keyUsed[1] == 1 && live.keyUsed[0] == 0,
                live.keyUsed.toString())
        }

        // ---- P1-1: success on a replaced key must not clear the fresh
        // key's own park or charge its counter.
        fresh()
        run {
            val live = register(prov("r2a4", "old-key", "other"))
            val cand = Router.Candidate(live.deepCopy(), "m")
            editKeys(live, "fresh-key", "other")
            Router.cool(Router.Candidate(live.deepCopy(), "m"), "401 — bad key", 0)
            Router.noteUse(cand, 0) // old-key served, after the replace
            ck("r2a.8 fresh key park survives old key success",
                Router.pickKey(live) == 1)
            ck("r2a.9 fresh key counter not charged by old key success",
                live.keyUsed[0] == 0 && live.keyUsed[1] == 0,
                live.keyUsed.toString())
        }

        // ---- P1-1: delete mid-flight; the failure landing afterwards
        // recreates no park for the deleted id, and a restored row
        // reusing the id inherits nothing.
        fresh()
        run {
            val live = register(prov("r2a5", "bad", "good"))
            val cand = Router.Candidate(live.deepCopy(), "m")
            synchronized(Store.providers) { Store.providers.remove(live) }
            Router.forgetProvider(live.id)
            Router.cool(cand, "401 — bad key", 0)
            val restored = register(prov("r2a5", "fresh-key", "good"))
            ck("r2a.10 restored row inherits no auth park",
                Router.keyAvailable(restored) && Router.pickKey(restored) == 0 &&
                    !Router.isCool(Router.Candidate(restored.deepCopy(), "m")))
            // Same for a model-level park recreated after a delete.
            val live2 = register(prov("r2a5b", "k1", "k2"))
            val cand2 = Router.Candidate(live2.deepCopy(), "m")
            synchronized(Store.providers) { Store.providers.remove(live2) }
            Router.forgetProvider(live2.id)
            Router.cool(cand2, "500 — internal server error", 0)
            val restored2 = register(prov("r2a5b", "k1", "k2"))
            ck("r2a.11 restored row inherits no model park",
                !Router.isCool(Router.Candidate(restored2.deepCopy(), "m")))
        }

        // ---- P1-1: onKeysEdited racing cool() never loses the park of a
        // key that stays in the list, in either order.
        run {
            var lost = 0
            for (round in 0 until 50) {
                fresh()
                val live = register(prov("r2a6", "key-a", "key-b"))
                val cand = Router.Candidate(live.deepCopy(), "m")
                val t1 = Thread { editKeys(live, "key-a", "key-c") }
                val t2 = Thread { Router.cool(cand, "401 — bad key", 0) }
                if (round % 2 == 0) { t1.start(); t2.start() }
                else { t2.start(); t1.start() }
                t1.join(); t2.join()
                // key-a stayed in the list: its park must stand.
                if (Router.keyAvailable(prov("r2a6", "key-a"))) lost++
            }
            ck("r2a.12 concurrent cool park never lost by onKeysEdited",
                lost == 0, "lost=$lost/50")
        }

        // ---- P1-1: duplicate slots hold the same credential, so one
        // park covers both; the distinct key stays attemptable.
        fresh()
        run {
            val live = register(prov("r2a7", "dup", "dup", "other"))
            Router.cool(Router.Candidate(live.deepCopy(), "m"), "401 — bad key", 0)
            ck("r2a.13 duplicate key value shares its park",
                Router.pickKey(live) == 2)
        }

        // ---- P1-2: the combo window is shared across an entry's keys.
        run {
            ck("r2a.14 remaining window at start",
                ChatClient.comboWatchdogRemainingMs(30_000, 0) == 30_000L)
            ck("r2a.15 remaining window after a fast key failure",
                ChatClient.comboWatchdogRemainingMs(30_000, 12_000) == 18_000L)
            ck("r2a.16 window spent exactly by a silent key",
                ChatClient.comboWatchdogRemainingMs(30_000, 30_000) == 0L)
            ck("r2a.17 window never negative past the deadline",
                ChatClient.comboWatchdogRemainingMs(30_000, 45_000) == 0L)
            ck("r2a.18 no watchdog off-combo stays no watchdog",
                ChatClient.comboWatchdogRemainingMs(
                    ChatClient.comboWatchdogMs(false, false), 5_000) == 0L)
            ck("r2a.19 responses window is shared the same way",
                ChatClient.comboWatchdogRemainingMs(
                    ChatClient.comboWatchdogMs(true, true), 30_000) == 150_000L)
            // Entry simulation, mirroring streamAuto's break: K silent
            // keys cost one window in total, not K windows.
            var elapsed = 0L
            var attempts = 0
            while (attempts < 5) {
                val left = ChatClient.comboWatchdogRemainingMs(30_000, elapsed)
                if (attempts > 0 && left <= 0L) break
                attempts++
                elapsed += left // this key stays silent for its whole share
            }
            ck("r2a.20 five silent keys cost one entry window",
                attempts == 1 && elapsed == 30_000L,
                "attempts=$attempts elapsed=$elapsed")
        }

        // ---- P1-3: editor merge against the dialog-open snapshot.
        run {
            val merged = mergeEditorKeys(
                listOf("old", "keep"),
                listOf("keep" to "mine"),
                listOf("imported" to "rotated", "old" to null, "keep" to "mine"))
            ck("r2a.21 imported key survives an unrelated editor save",
                merged == listOf("keep" to "mine", "imported" to "rotated"),
                merged.toString())
            val typed = mergeEditorKeys(
                listOf("old"),
                listOf("typed" to null),
                listOf("imported" to "rotated", "old" to null))
            ck("r2a.22 typed key and imported key both survive",
                typed == listOf("typed" to null, "imported" to "rotated"),
                typed.toString())
            val cleared = mergeEditorKeys(
                listOf("old"), emptyList(),
                listOf("imported" to null, "old" to null))
            ck("r2a.23 clearing the fields keeps only the imported key",
                cleared == listOf("imported" to null), cleared.toString())
            val plain = mergeEditorKeys(
                listOf("old"), listOf("new" to null), listOf("old" to null))
            ck("r2a.24 no concurrent change: edited list stands",
                plain == listOf("new" to null), plain.toString())
            val blank = mergeEditorKeys(
                listOf("old"), listOf("" to null), listOf("old" to null))
            ck("r2a.25 blank placeholder only when nothing remains",
                blank == listOf("" to null), blank.toString())
            ck("r2a.26 untouched enabled toggle keeps live value",
                !mergeEditorField(true, true, false))
            ck("r2a.27 changed enabled toggle wins over live",
                mergeEditorField(true, false, true) == false)
            ck("r2a.28 untouched model list keeps live value",
                mergeEditorField(listOf("a"), listOf("a"), listOf("a", "b")) ==
                    listOf("a", "b"))
            ck("r2a.29 changed headers win over live",
                mergeEditorField(mapOf("X" to "1"), mapOf("X" to "2"),
                    mapOf("X" to "3")) == mapOf("X" to "2"))
        }
        fresh()
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain114 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
