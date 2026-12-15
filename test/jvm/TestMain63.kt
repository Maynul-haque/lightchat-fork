package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** Muse residual round, part A group 3: stop-aware backoff (A19),
 *  responses-mode combo watchdog (A20), plain-JSON refusal (A22),
 *  tool-args validation (A23), toolNameSet for id/index-less fragments
 *  (A24), clearCool keyCool (A27). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // --- A19: stop-aware backoff ---
    val stopped = AtomicBoolean(true)
    val slept0 = ChatClient.stopAwareBackoff(stopped, 750L)
    // slept==0 IS the contract; wall time on a cold JVM includes class
    // loading, so it is not asserted here (the mid-stop case covers timing).
    ck("a19 stopped backoff returns instantly", slept0 == 0L, "slept=" + slept0)
    val running = AtomicBoolean(false)
    val slept1 = ChatClient.stopAwareBackoff(running, 120L)
    ck("a19 clean backoff sleeps the window", slept1 >= 100L, "slept=" + slept1)
    val stopLate = AtomicBoolean(false)
    Thread { Thread.sleep(80); stopLate.set(true) }.start()
    val t2 = System.currentTimeMillis()
    val slept2 = ChatClient.stopAwareBackoff(stopLate, 5000L)
    val wall2 = System.currentTimeMillis() - t2
    ck("a19 mid-sleep stop ends the backoff",
        slept2 in 50..900 && wall2 < 1500, "slept=" + slept2 + " wall=" + wall2)

    // --- A20: responses-mode combo watchdog ---
    ck("a20 combo chat watchdog 30s",
        ChatClient.comboWatchdogMs(false, true) == ChatClient.COMBO_FIRST_RESPONSE_MS)
    ck("a20 combo responses watchdog 180s", ChatClient.comboWatchdogMs(true, true) == 180000L)
    ck("a20 non-combo no watchdog",
        ChatClient.comboWatchdogMs(true, false) == 0L && ChatClient.comboWatchdogMs(false, false) == 0L)

    // --- A23: tool-args validation ---
    ck("a23 blank args valid", ChatClient.validToolArgs(""))
    ck("a23 empty object valid", ChatClient.validToolArgs("{}"))
    ck("a23 object valid", ChatClient.validToolArgs("{\"q\":\"hi\"}"))
    ck("a23 plain text invalid", !ChatClient.validToolArgs("hello"))
    ck("a23 truncated object invalid", !ChatClient.validToolArgs("{\"q\":"))
    ck("a23 array invalid", !ChatClient.validToolArgs("[1,2]"))

    // --- A24: tool-name set for id/index-less fragments ---
    val tools = JSONArray()
        .put(JSONObject().put("type", "function")
            .put("function", JSONObject().put("name", "web_search")))
        .put(JSONObject().put("type", "function"))
    val names = ChatClient.toolNameSet(tools)
    ck("a24 toolNameSet known names only", names == setOf("web_search"), names.toString())
    ck("a24 toolNameSet null-safe", ChatClient.toolNameSet(null).isEmpty())

    // --- A27: clearCool clears keyCool too ---
    val pa = Provider("pa", "ProvA", "https://a.example/v1", "")
    pa.keys.add("k1"); pa.keys.add("k2")
    val pb = Provider("pb", "ProvB", "https://b.example/v1", "j1")
    val ca = Router.Candidate(pa, "m-a")
    val cb = Router.Candidate(pb, "m-b")
    // park A's key 0 (429 with explicit keyIdx) and B's provider (401)
    Router.cool(ca, "429 — limit reached", 0)
    Router.cool(cb, "401 — invalid key")
    ck("a27 pre: key parked", !Router.keyAvailable(pa) || Router.isCool(cb))
    Router.clearCool(ca)
    ck("a27 clearCool frees parked key",
        Router.keyAvailable(pa), "key still parked after clearCool")
    ck("a27 clearCool keeps other provider cooled", Router.isCool(cb))
    Router.clearCool(cb)
    // A27 r3: the provider park STANDS (clearing it un-cooled every
    // sibling); streamAuto bypasses the picked candidate by identity.
    ck("a27 clearCool keeps provider park (bypassed in streamAuto)", Router.isCool(cb))

    println("TestMain63 TOTAL: " + total + " PASS, " + fails + " FAIL")
    exitProcess(if (fails == 0) 0 else 1)
}
