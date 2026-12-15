package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain74 — Group A Router/ChatClient regressions (Muse re-verification
 *  Dec 15): A34/C30 one shared status-code extractor (cool() and retryable()
 *  agree; prose numbers are not codes), A34 de-bared keywords + subject-bound
 *  dead-mark, A22 refusal fail-over, A27 key parks count in coolUntil and
 *  clearCool keeps AUTH parks. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean) {
        if (ok) pass++ else { fail++; println("FAIL $name") }
    }

    // ---- A34/C30: one shared extractor
    ck("s1", Router.statusCode("HTTP/1.1 429 too many requests") == "429")
    ck("s2", Router.statusCode("401 — upstream HTTP 500 busy") == "401")
    ck("s3", Router.statusCode("Error: 429 too many requests") == "429")
    ck("s4", Router.statusCode("upstream HTTP 500 — try later") == "500")
    ck("s5", Router.statusCode("your quota resets in 500 seconds", allowBare = false) == null)
    ck("s6", Router.statusCode("error at char 404 in request", allowBare = false) == null)
    // A34 r2: prose numbers are not codes; bare-anywhere defaults off
    ck("s8", Router.statusCode("server said 401 unauthorized") == null)
    ck("s7", Router.statusCode("error code 500 happened") == null)
    ck("s7b", Router.statusCode("error code: 500 — internal") == "500")

    // ---- A34: bare limit/credit/timeout no longer retry policy-400 prose
    ck("r1", !Router.retryable("your monthly limit reached on plan"))
    // A22 r3 (Dec 16) SUPERSEDES r2's old expectation: "policy violation"
    // is a refusal on this provider/account and a credit-balance failure
    // is a billing failure on this account — in a multi-provider router
    // BOTH are failover-worthy (another candidate/key may serve; cf. 402
    // and "insufficient credit" already retryable, r5). r2's A34 purpose
    // — bare "credit" must not classify prose — is preserved by r2b.
    ck("r2", Router.retryable("policy violation about credit balance"))
    ck("r2b", !Router.retryable("your credit balance is shown in settings"))
    ck("r3", !Router.retryable("operation timeout while idle"))
    ck("r4", Router.retryable("rate limit exceeded"))
    ck("r5", Router.retryable("insufficient credit"))
    ck("r6", Router.retryable("gateway timeout from the provider"))
    ck("r7", Router.retryable("request timed out upstream"))
    ck("r8", Router.retryable("HTTP 503 — overloaded"))
    ck("r9", Router.retryable("invalid response from provider"))

    // ---- A22: a refusal is a model-level failure -> fail over
    ck("f1", Router.retryable("I cannot assist with that request"))
    ck("f2", Router.retryable("this violates our content policy"))
    ck("f3", ChatClient.comboOutcome("I refuse to comply",
        timedOut = false, stopped = false) == "next")

    // ---- A27: key parks count in coolUntil; clearCool keeps AUTH parks
    val now = System.currentTimeMillis()
    Router.reset()
    val p1 = Provider("pv1", "P1", "https://x", "k", mutableListOf("m"), enabled = true)
    p1.keys.add("key-a"); p1.keys.add("key-b")
    Router.cool(Router.Candidate(p1, "m"), "HTTP 401 — bad key", keyIdx = 2)
    Router.cool(Router.Candidate(p1, "m"), "429 too many requests", keyIdx = 1)
    ck("k1", Router.coolUntil(Router.Candidate(p1, "m")) > now)
    Router.clearCool(Router.Candidate(p1, "m"))
    // A27 r3: key 0 was never parked, so the candidate is usable NOW even
    // though key 2's auth park stands — coolUntil ranks by the soonest
    // usable key, not the latest park, and clearCool frees nothing when a
    // key is already free.
    ck("k2", Router.coolUntil(Router.Candidate(p1, "m")) == 0L)
    // cursor 2: key 2 is auth-skipped, key 1 is free again -> pick key 0
    ck("k3", Router.pickKey(p1, null) == 0)

    Router.reset()
    val p2 = Provider("pv2", "P2", "https://x", "k", mutableListOf("m"), enabled = true)
    val p3 = Provider("pv3", "P3", "https://x", "k", mutableListOf("m"), enabled = true)
    Router.cool(Router.Candidate(p2, "m"), "429 too many requests", keyIdx = 0)
    Router.cool(Router.Candidate(p3, "m"), "HTTP 402 — out of credit", keyIdx = 0)
    val u2 = Router.coolUntil(Router.Candidate(p2, "m"))
    ck("k4", u2 > now) // a key park alone makes the candidate parked
    ck("k5", u2 < Router.coolUntil(Router.Candidate(p3, "m"))) // scoped to its own keys

    println("TestMain74 TOTAL: $pass PASS, $fail FAIL")
    exitProcess(if (fail > 0) 1 else 0)
}
