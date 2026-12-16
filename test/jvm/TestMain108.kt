package bd.desertfox.lightchat

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/** TestMain108 — C2 r4 (Dec 16): every live-provider writer/reader
 *  takes the provider monitor. Extends the TestMain87 c2 race block:
 *  noteUse vs editor shrink, and Provider.toJson vs edit, must throw
 *  nothing and never observe torn parallel lists. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        Router.reset()
        synchronized(Store.providers) { Store.providers.clear() }
        val live = Provider("c2r4p", "C2R4", "https://x.example", "k1",
            arrayListOf("m1", "m2"))
        live.keys.addAll(listOf("k2", "k3"))
        live.syncKeyUsage()
        synchronized(Store.providers) { Store.providers.add(live) }
        val errors = AtomicInteger(0)
        val stop = AtomicBoolean(false)

        // Editor thread: shrink/grow the parallel key lists under
        // edit{} exactly like the provider editor save.
        val editor = Thread {
            var i = 0
            while (!stop.get() && i < 4000) {
                try {
                    live.edit {
                        if (i % 2 == 0) {
                            keys.clear(); keys.add("k1")
                        } else {
                            keys.clear(); keys.addAll(listOf("k1", "k2", "k3"))
                        }
                        syncKeyUsage()
                        models.clear(); models.addAll(listOf("m1", "m2"))
                    }
                } catch (e: Throwable) { errors.incrementAndGet() }
                i++
            }
            stop.set(true)
        }
        // noteUse thread: bump slot 2 of a chain snapshot — the live
        // row write-through races the shrink above. Before the fix the
        // unlocked bump could index past the cleared lists.
        val noter = Thread {
            while (!stop.get()) {
                try {
                    val snap = Store.providersSnapshot(true)
                        .first { it.id == live.id }
                    Router.noteUse(Router.Candidate(snap, "m1"), 2)
                } catch (e: Throwable) { errors.incrementAndGet() }
            }
        }
        // toJson thread: serialise the live row racing edit{} — before
        // the fix this could CME or persist torn parallel lists.
        val serialiser = Thread {
            while (!stop.get()) {
                try {
                    val j = live.toJson()
                    val nk = j.optJSONArray("keys")?.length() ?: -1
                    val nu = j.optJSONArray("keyUsed")?.length() ?: -1
                    val nd = j.optJSONArray("keyDay")?.length() ?: -1
                    val nl = j.optJSONArray("keyLabels")?.length() ?: -1
                    if (nk != nu || nk != nd || nk != nl || nk < 1)
                        errors.incrementAndGet()
                    val nm = j.optJSONArray("models")?.length() ?: -1
                    if (nm != 2) errors.incrementAndGet()
                } catch (e: Throwable) { errors.incrementAndGet() }
            }
        }
        // resetDay/pickKey thread: cursor + day-reset writes race too.
        val router = Thread {
            while (!stop.get()) {
                try {
                    Router.resetDay()
                    val snap = Store.providersSnapshot(true)
                        .first { it.id == live.id }
                    Router.pickKey(snap)
                } catch (e: Throwable) { errors.incrementAndGet() }
            }
        }
        editor.start(); noter.start(); serialiser.start(); router.start()
        editor.join(60000)
        stop.set(true)
        noter.join(10000); serialiser.join(10000); router.join(10000)
        ck("c2r4 noteUse/toJson/resetDay vs shrink: no throw, no tear",
            errors.get() == 0, "errors=${errors.get()}")
        ck("c2r4 threads finished",
            !editor.isAlive && !noter.isAlive &&
                !serialiser.isAlive && !router.isAlive)

        // Settled state is consistent and usage was counted.
        live.edit {
            keys.clear(); keys.addAll(listOf("k1", "k2", "k3")); syncKeyUsage()
        }
        val settled = live.deepCopy()
        ck("c2r4 settled parallel lists aligned",
            settled.keys.size == 3 && settled.keyUsed.size == 3 &&
                settled.keyDay.size == 3 && settled.keyLabels.size == 3)
        Router.noteUse(Router.Candidate(live.deepCopy(), "m1"), 0)
        ck("c2r4 noteUse counted on the live row", live.dailyUsed > 0,
            "dailyUsed=${live.dailyUsed}")
        synchronized(Store.providers) { Store.providers.remove(live) }
        Router.reset()
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain108 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
