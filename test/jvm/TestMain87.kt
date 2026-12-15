package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import kotlin.system.exitProcess

/** TestMain87 — own-half group-4 (Dec 15): C2 provider-edit lock,
 *  C11 bounded lock-free bind window, C12 LAN param validation. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // ---- C2: writers hold the deepCopy monitor; deepCopy never sees a torn list ----
    run {
        val p = Provider("c2p", "C2", "https://x.example", "k1", arrayListOf("m1"))
        p.edit {
            models.clear(); models.addAll(listOf("m1", "m2"))
            keys.clear(); keys.addAll(listOf("k1", "k2"))
            syncKeyUsage()
        }
        val snap = p.deepCopy()
        ck("c2 edit lands under the provider lock",
            snap.models.size == 2 && snap.keys.size == 2 &&
            snap.keyUsed.size == 2 && snap.keyDay.size == 2 && snap.keyLabels.size == 2,
            "m=${snap.models.size} k=${snap.keys.size} u=${snap.keyUsed.size}")
        // The exact residual: an UNLOCKED clear/addAll racing deepCopy() threw
        // ConcurrentModificationException and could hand a half-built list to
        // a live chat. A concurrent writer against a deepCopy loop must come
        // back clean and every read consistent.
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val w1 = Thread {
            var i = 0
            while (!stop.get() && i < 3000) {
                try {
                    p.edit {
                        models.clear(); models.addAll(listOf("a$i", "b$i"))
                        keys.clear(); keys.addAll(listOf("k1", "k2"))
                        syncKeyUsage()
                    }
                } catch (e: Exception) { errors.incrementAndGet() }
                i++
            }
            stop.set(true)
        }
        val w2 = Thread {
            while (!stop.get()) {
                try {
                    val c = p.deepCopy()
                    // with the shared lock every read sees a complete 2-model set
                    if (c.models.size != 2) errors.incrementAndGet()
                    if (c.keys.size != c.keyUsed.size) errors.incrementAndGet()
                } catch (e: Exception) { errors.incrementAndGet() }
            }
        }
        w1.start(); w2.start()
        w1.join(30000); w2.join(5000)
        stop.set(true)
        w1.join(2000); w2.join(2000)
        ck("c2 concurrent edit vs deepCopy throws nothing, reads consistent",
            errors.get() == 0, "errors=${errors.get()}")
    }

    // ---- C11: the shared bounded bind retry ----
    run {
        var binds = 0
        val s1 = LanServer.bindWithRetries(20, 1L, { false }) {
            binds++; if (binds < 3) throw java.net.BindException("busy") else ServerSocket(0)
        }
        ck("c11 bind retries until success", s1 != null && binds == 3, "binds=$binds")
        s1?.close()
        binds = 0
        val s2 = LanServer.bindWithRetries(20, 1L, { false }) {
            binds++; throw java.net.BindException("busy forever")
        }
        ck("c11 window exhausted after the full attempt count", s2 == null && binds == 20, "binds=$binds")
        binds = 0
        var staleChecks = 0
        val s3 = LanServer.bindWithRetries(20, 1L, { staleChecks++; true }) {
            binds++; throw IllegalStateException("bind must never run once stale")
        }
        ck("c11 stale before the first attempt means no bind",
            s3 == null && staleChecks == 1 && binds == 0, "checks=$staleChecks binds=$binds")
        var midChecks = 0
        val s5 = LanServer.bindWithRetries(20, 1L, { midChecks++; midChecks >= 3 }) {
            binds++; throw java.net.BindException("busy mid-window")
        }
        ck("c11 mid-window stale ends before the third bind",
            s5 == null && binds == 2 && midChecks == 3, "binds=$binds checks=$midChecks")
        binds = 0
        val s4 = LanServer.bindWithRetries(3, 3L, { false }) {
            binds++; throw java.net.BindException("x")
        }
        // every attempt re-binds; the last failure logs instead of sleeping
        ck("c11 every attempt in the window re-binds", s4 == null && binds == 3, "binds=$binds")
    }

    // ---- C12: LAN sampling params validated, top_k never forwarded ----
    run {
        val j = JSONObject("{\"temperature\":0.7,\"max_tokens\":512,\"top_p\":0.9,\"top_k\":40,\"stop\":\"END\"}")
        val a = ModelParams.apiParamsFromOpenAI(j)
        ck("c12 openai valid params kept", a != null && a!!.optDouble("temperature") == 0.7 &&
            a.optInt("max_tokens") == 512 && a.optDouble("top_p") == 0.9 && a.optString("stop") == "END")
        ck("c12 openai top_k never forwarded", a != null && a!!.has("top_k") == false)
        val bad = JSONObject("{\"temperature\":3.5,\"max_tokens\":0,\"top_p\":1.5,\"stop\":42}")
        val b = ModelParams.apiParamsFromOpenAI(bad)
        ck("c12 openai invalid values dropped", b == null, "b=$b")
        val nonnum = JSONObject("{\"temperature\":\"NaN\"}")
        val c = ModelParams.apiParamsFromOpenAI(nonnum)
        ck("c12 openai non-numeric temperature dropped", c == null, "c=$c")
        val an = JSONObject("{\"temperature\":1.0,\"max_tokens\":256,\"top_k\":5,\"stop_sequences\":[\"a\",\"b\"]}")
        val d = ModelParams.apiParamsFromAnthropic(an)
        ck("c12 anthropic params kept, stop remapped, top_k dropped",
            d != null && d!!.optDouble("temperature") == 1.0 && d.optInt("max_tokens") == 256 &&
            !d.has("top_k") && d.optJSONArray("stop")?.length() == 2)
        val badA = JSONObject("{\"temperature\":9,\"max_tokens\":-3,\"top_p\":2,\"stop\":7}")
        val e = ModelParams.apiParamsFromAnthropic(badA)
        ck("c12 anthropic invalid values dropped", e == null, "e=$e")
        val body = JSONObject()
        if (a != null) ModelParams.applyApiParams(body, a, responses = false)
        ck("c12 apply puts valid params", body.optDouble("temperature") == 0.7 && body.optInt("max_tokens") == 512)
        ck("c12 apply never adds top_k", body.has("top_k") == false)
        val dirty = JSONObject().put("top_k", 40).put("temperature", 0.5)
        val body2 = JSONObject()
        ModelParams.applyApiParams(body2, dirty, responses = false)
        ck("c12 apply drops top_k from a hand-built set",
            body2.has("top_k") == false && body2.optDouble("temperature") == 0.5)
        val bodyR = JSONObject()
        if (a != null) ModelParams.applyApiParams(bodyR, a, responses = true)
        ck("c12 responses maps token cap, drops stop",
            bodyR.optInt("max_output_tokens") == 512 && bodyR.has("max_tokens") == false && bodyR.has("stop") == false)
    }

    println("TestMain87 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
    exitProcess(0)
}
