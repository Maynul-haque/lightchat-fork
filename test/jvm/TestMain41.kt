package bd.desertfox.lightchat

/** P2-1/P2-2/P2-4 tests: chain dedupe + O(n) rank, exact numeric retryable
 *  codes, provider-level 402 cooldown, and leading-assistant history trim. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }
    fun map(field: String) = run {
        val f = Router.javaClass.getDeclaredField(field); f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        f.get(null) as java.util.concurrent.ConcurrentHashMap<String, Long>
    }

    // ---- P2-1: duplicate models in a provider list dedupe; order kept ----
    Router.reset(); Store.providers.clear()
    val dup = Provider(id = "dup", name = "Dup", baseUrl = "http://d.io/v1",
        apiKey = "k", models = mutableListOf("m1", "m2", "m2", "m3", "m3", "m4"))
    Store.providers.add(dup)
    val cands = Router.candidates(dup, "m1", auto = true)
    val ids = cands.map { it.p.id + "|" + it.model }
    ck("p2-1a no duplicate candidate", ids.size == ids.toSet().size)
    ck("p2-1b every distinct model once",
        cands.map { it.model } == listOf("m1", "m2", "m3", "m4"))
    // distinct case unchanged: plain provider, catalog order preserved
    Router.reset()
    val plain = Provider(id = "pl", name = "Pl", baseUrl = "http://p.io/v1",
        apiKey = "k", models = mutableListOf("a", "b", "c"))
    Store.providers.clear(); Store.providers.add(plain)
    val pc = Router.candidates(plain, "a", auto = true)
    ck("p2-1c distinct order unchanged", pc.map { it.model } == listOf("a", "b", "c"))

    // ---- P2-2a: exact numeric code parsing ----
    ck("p2-2 real 500 retryable", Router.retryable("500 — boom"))
    ck("p2-2 real 503 retryable", Router.retryable("503 — down"))
    ck("p2-2 429 retryable", Router.retryable("429 — busy"))
    ck("p2-2 402 retryable", Router.retryable("402 — out of credit"))
    ck("p2-2 404 retryable", Router.retryable("404 — nope"))
    ck("p2-2 401 retryable", Router.retryable("401 — bad key"))
    ck("p2-2 403 retryable", Router.retryable("403 — forbidden"))
    ck("p2-2 5xx-ish text NOT retryable-by-code", !Router.retryable("5xx-ish text — boom"))
    ck("p2-2 500-ish NOT retryable-by-code", !Router.retryable("500-ish thing — boom"))
    ck("p2-2 keyword path still works", Router.retryable("temporarily overloaded"))

    // ---- P2-2b: single-key 402 cools the whole provider ----
    Router.reset()
    val sk = Provider(id = "sk", name = "Single", baseUrl = "http://s.io/v1",
        apiKey = "k", models = mutableListOf("x1", "x2"))
    Store.providers.clear(); Store.providers.add(sk)
    val csk = Router.Candidate(sk, "x1")
    Router.cool(csk, "402 — daily quota exceeded")
    ck("p2-2 single-key 402 cools provider", map("providerCool").containsKey("sk"))
    ck("p2-2 sibling model of same provider is cooled",
        Router.isCool(Router.Candidate(sk, "x2")))
    ck("p2-2 no model-level cooldown left",
        !map("modelCool").containsKey("sk|x1") && !map("modelCool").containsKey("sk|x2"))

    // ---- P2-2c: multi-key 402 parks the key; provider cools only when all
    // keys are exhausted ----
    Router.reset()
    val mk = Provider(id = "mk", name = "Multi", baseUrl = "http://m.io/v1",
        apiKey = "k1", models = mutableListOf("y1", "y2"))
    mk.keys.add("k2")
    Store.providers.clear(); Store.providers.add(mk)
    Router.cool(Router.Candidate(mk, "y1"), "402 — daily quota exceeded", keyIdx = 0)
    ck("p2-2 multi-key 402 parks only the key", !map("providerCool").containsKey("mk"))
    ck("p2-2 first key cooled", map("keyCool").containsKey("2:mk|k1"))
    Router.cool(Router.Candidate(mk, "y1"), "402 — daily quota exceeded", keyIdx = 1)
    ck("p2-2 all keys exhausted cools provider", map("providerCool").containsKey("mk"))
    Router.reset()

    // ---- P2-4: trim never leaves a leading assistant ----
    fun roleOf(i: Int): String =
        if (i == 2) "assistant" else if (i % 2 == 0) "assistant" else "user"
    val long = (0 until 22).map { i ->
        Msg(if (i < 2) "user" else roleOf(i), "m$i", System.currentTimeMillis() + i)
    }
    val arr = ChatClient.historyJson("", long)
    ck("p2-4 trimmed history starts with user", arr.optJSONObject(0)?.optString("role") == "user")
    val short = listOf(Msg("user", "q", 1L), Msg("assistant", "r", 2L), Msg("user", "q2", 3L))
    val arr2 = ChatClient.historyJson("", short)
    ck("p2-4 normal history unchanged",
        arr2.length() == 3 && arr2.optJSONObject(0)?.optString("role") == "user")

    println("TestMain41 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
