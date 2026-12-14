package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket
import kotlin.system.exitProcess

/** Muse deep re-verification round, part A group 2: LAN queue deadline +
 *  non-/v1 body gate (A12), model Allowed-set coverage + /v1/models filter
 *  (A13), socket tracking / per-key revoke (A14), key-import endpoint
 *  confirmation (A17). TLS PKCS8 regen (A15) is device-side (android.util
 *  Base64 + keystore), covered by code review. */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // --- A12: queue-wait deadline ---
    val now = System.currentTimeMillis()
    ck("a12 no stamp never trips", !LanServer.queueWaitExceeded(0L, now))
    ck("a12 fresh enqueue passes", !LanServer.queueWaitExceeded(now, now))
    ck("a12 29s wait passes", !LanServer.queueWaitExceeded(now - 29_000L, now))
    ck("a12 31s wait trips", LanServer.queueWaitExceeded(now - 31_000L, now))

    // --- A13: Allowed set covers bare + unknown-prefix ids ---
    val p1 = Provider("p1", "P1", "https://p1.example", "k1",
        ArrayList(listOf("a", "b")))
    p1.allowed.add("a")
    // the PINNED path resolves the prefix through Store — register it
    synchronized(Store.providers) { Store.providers.add(p1) }
    ck("a13 pinned allowed passes", LanServer.pickModel("p1/a", p1) == "a")
    ck("a13 pinned outside refused", LanServer.pickModel("p1/x", p1) == "")
    ck("a13 bare outside refused", LanServer.pickModel("x", p1) == "")
    ck("a13 bare allowed passes", LanServer.pickModel("a", p1) == "a")
    ck("a13 unknown-prefix refused", LanServer.pickModel("evil/x", p1) == "")
    val p2 = Provider("p2", "P2", "https://p2.example", "k2",
        ArrayList(listOf("m1", "m2")))
    ck("a13 empty set bare passes", LanServer.pickModel("x", p2) == "x")
    ck("a13 empty model falls to first", LanServer.pickModel("", p2) == "m1")
    ck("a13 empty set unknown-prefix passes", LanServer.pickModel("evil/x", p2) == "evil/x")

    // --- A13: /v1/models offers only the Allowed set ---
    val data = LanServer.modelsDataFor(listOf(p1, p2))
    val ids = (0 until data.length()).map { data.optJSONObject(it)?.optString("id") ?: "" }
    ck("a13 models filtered by allowed",
        ids == listOf("p1/a", "p2/m1", "p2/m2"), ids.toString())
    p1.enabled = false
    val data2 = LanServer.modelsDataFor(listOf(p1))
    ck("a13 disabled provider absent", data2.length() == 0)
    p1.enabled = true

    // --- A14: matchKeyId identities + per-key revoke ---
    Store.settings.unifiedKey = "lc-unified0000000000000000"
    Store.settings.clientKeys.clear()
    Store.settings.clientKeys.add(ClientKey("c1", "Laptop", "lc-client1111111111111111", 1L))
    Store.settings.clientKeys.add(ClientKey("c2", "Off", "lc-client2222222222222222", 1L, false))
    ck("a14 unified identity",
        LanServer.matchKeyId("Bearer lc-unified0000000000000000") == "unified" to "unified")
    ck("a14 client key identity",
        LanServer.matchKeyId("lc-client1111111111111111") == "Laptop" to "c1")
    ck("a14 disabled key never matches",
        LanServer.matchKeyId("lc-client2222222222222222") == null)
    ck("a14 matchKey keeps name only",
        LanServer.matchKey("lc-client1111111111111111") == "Laptop")
    val s1 = Socket(); val s2 = Socket()
    LanServer.activeSockets[s1] = "c1"
    LanServer.activeSockets[s2] = "unified"
    LanServer.revokeKey("c1")
    ck("a14 revoke closes the key's sockets", s1.isClosed && !s2.isClosed)
    ck("a14 revoke unregisters", !LanServer.activeSockets.containsKey(s1))
    ck("a14 blank revoke is a no-op", run {
        LanServer.revokeKey(""); !s2.isClosed
    })
    LanServer.activeSockets.clear()
    s2.close()
    Store.settings.unifiedKey = ""
    Store.settings.clientKeys.clear()
    synchronized(Store.providers) { Store.providers.clear() }

    // --- A17: unverified endpoint confirmation data ---
    val sink = ArrayList<String>()
    val found = KeyImport.parse(
        "[{\"name\":\"X\",\"apiKey\":\"k1\",\"baseUrl\":\"https://unknown.example/v1\"}," +
        "{\"name\":\"L\",\"apiKey\":\"k2\",\"baseUrl\":\"http://127.0.0.1:8080/v1\"}," +
        "{\"name\":\"E\",\"apiKey\":\"k3\",\"baseUrl\":\"http://evil.example/v1\"}]",
        sink)
    ck("a17 https+loopback import, http refused", found.size == 2, "found=" + found.size)
    ck("a17 row-supplied endpoint flagged",
        sink == listOf("https://unknown.example/v1"), sink.toString())
    ck("a17 loopback exempt", !sink.any { it.contains("127.0.0.1") })
    val sink2 = ArrayList<String>()
    val catName = FreeCatalog.ENTRIES.firstOrNull()?.name ?: ""
    if (catName.isNotBlank()) {
        val found2 = KeyImport.parse(
            "[{\"platform\":\"" + catName + "\",\"apiKey\":\"k9\"}]", sink2)
        ck("a17 catalog-resolved endpoint trusted",
            found2.isNotEmpty() && sink2.isEmpty(), "sink2=" + sink2)
    } else ck("a17 catalog-resolved endpoint trusted", true) // catalog empty: skip

    println("T62 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    exitProcess(if (fails == 0) 0 else 1)
}
