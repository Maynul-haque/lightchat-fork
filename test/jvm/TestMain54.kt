package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** P2 Group B regression tests (network/routing). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // 1. authHeader — the keyless sentinel is no longer "x"; a real key
    //    "x" is sent as Bearer x (it used to be silently dropped).
    run {
        ck("authHeader KEYLESS -> null", ChatClient.authHeader(ChatClient.KEYLESS) == null)
        ck("authHeader blank -> null", ChatClient.authHeader("") == null)
        ck("authHeader real key", ChatClient.authHeader("realkey") == "Bearer realkey")
        ck("authHeader x is a real key", ChatClient.authHeader("x") == "Bearer x")
    }

    // 2. key() — no keys -> KEYLESS; a real "x" key stays "x"
    run {
        val pNoKeys = Provider("pT54a", "NoKey", "https://a.example/v1", "")
        ck("key() no keys -> KEYLESS", ChatClient.key(pNoKeys) == ChatClient.KEYLESS)
        val pX = Provider("pT54b", "XKey", "https://b.example/v1", "x")
        ck("key() real x kept", ChatClient.key(pX) == "x")
    }

    // 3. historyJson — the agent identity's system signature survives a
    //    blank user system prompt (it used to be dropped with it).
    run {
        val codex = AgentKit.byId("codex")
        ck("codex preset has a system signature",
            codex != null && codex.system.isNotBlank())
        if (codex != null && codex.system.isNotBlank()) {
            val arr1 = ChatClient.historyJson("", emptyList(), identity = "codex")
            ck("blank system + agent keeps signature",
                arr1.length() == 1 &&
                arr1.optJSONObject(0)?.optString("role") == "system" &&
                arr1.optJSONObject(0)?.optString("content") == codex.system,
                "got " + if (arr1.length() > 0) arr1.optJSONObject(0).toString() else "empty")
            val arr0 = ChatClient.historyJson("", emptyList())
            ck("blank system, no agent -> no system row", arr0.length() == 0,
                "got " + arr0.length())
            val arr2 = ChatClient.historyJson("S", emptyList(), identity = "codex")
            ck("agent leads user system",
                arr2.length() == 1 &&
                arr2.optJSONObject(0)?.optString("content") == codex.system + "S",
                "got " + if (arr2.length() > 0) arr2.optJSONObject(0).toString() else "empty")
        }
    }

    // 4. nullSafe — org.json renders a JSON null as the literal "null"
    run {
        ck("nullSafe null", ChatClient.nullSafe("null", "fb") == "fb")
        ck("nullSafe blank", ChatClient.nullSafe("  ", "fb") == "fb")
        ck("nullSafe real", ChatClient.nullSafe("real", "fb") == "real")
    }

    // 5. pickKey skips a parked key AND a blank slot; cool() reads
    //    "HTTP 401 — ..." (the code used to be cut as "HTTP 401" and never
    //    matched "401", so the key was never parked and the model was
    //    cooled instead).
    run {
        val p5 = Provider("pT54c", "Multi", "https://e.example/v1", "k0")
        p5.keys.clear(); p5.keys.addAll(listOf("k0", "", "k2"))
        Router.cool(Router.Candidate(p5, "mz"), "HTTP 401 — bad key", 0)
        ck("pickKey skips parked+blank", Router.pickKey(p5) == 2,
            "got " + Router.pickKey(p5))
    }

    // 6. cool() "HTTP 401" parks the KEY, not the model (2 keys, one left)
    run {
        val p6 = Provider("pT54d", "Two", "https://f.example/v1", "a")
        p6.keys.add("b")
        Router.cool(Router.Candidate(p6, "mz"), "HTTP 401 — invalid key", 0)
        ck("HTTP 401 parks the key, not the model",
            !Router.isCool(Router.Candidate(p6, "mz")))
    }

    // 7. isCool counts an all-keys-parked candidate; keyless stays healthy
    run {
        val p7 = Provider("pT54e", "Both", "https://g.example/v1", "a")
        p7.keys.add("b")
        Router.cool(Router.Candidate(p7, "mz"), "HTTP 401 — x", 0)
        Router.cool(Router.Candidate(p7, "mz"), "HTTP 401 — y", 1)
        ck("all keys parked -> cooled", Router.isCool(Router.Candidate(p7, "mz")))
        val p8 = Provider("pT54f", "Keyless", "https://h.example/v1", "")
        p8.keys.clear()   // truly keyless — the constructor seeds one blank row
        ck("keyless provider not auto-cooled", !Router.isCool(Router.Candidate(p8, "mz")))
        // P2-C#26: a provider whose every key row is BLANK is not availability —
        // it can never send, so the router counts it cooled, not healthy.
        val p9 = Provider("pT54g", "BlankKey", "https://i.example/v1", "")
        ck("all-blank key rows -> cooled", Router.isCool(Router.Candidate(p9, "mz")))
    }

    // 8. the API client carries a bounded write timeout (OkHttp's 10 s
    //    default used to kill large uploads)
    run {
        ck("apiClient write timeout 60s",
            ChatClient.apiClient().writeTimeoutMillis == 60000)
    }

    println("TestMain54 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    exitProcess(if (fails > 0) 1 else 0)
}
