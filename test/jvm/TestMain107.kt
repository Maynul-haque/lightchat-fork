package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain107 — A34 r4 (Dec 16): a parameter/endpoint subject never
 *  dead-marks the model, and a comma/dot/hyphen directly followed by a
 *  digit is a prose number, not a status-code separator. True-dead and
 *  true-status shapes stay correct. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        val p = Provider("a34r4p", "P", "https://x/v1", "k0",
            mutableListOf("gpt-x"), enabled = true)
        fun notDead(name: String, msg: String) {
            Router.reset()
            synchronized(Store.settings.deadModels) {
                Store.settings.deadModels.remove(p.id) }
            Router.cool(Router.Candidate(p, "gpt-x"), msg, 0)
            ck(name, !Router.isDead(Router.Candidate(p, "gpt-x")), msg)
        }
        fun dead(name: String, msg: String) {
            Router.reset()
            synchronized(Store.settings.deadModels) {
                Store.settings.deadModels.remove(p.id) }
            Router.cool(Router.Candidate(p, "gpt-x"), msg, 0)
            ck(name, Router.isDead(Router.Candidate(p, "gpt-x")), msg)
            synchronized(Store.settings.deadModels) {
                Store.settings.deadModels.remove(p.id) }
        }
        // parameter / endpoint subjects: NOT dead
        notDead("a34r4 invalid model parameter not dead",
            "400 — invalid model parameter: temperature")
        notDead("a34r4 unknown model parameter not dead",
            "400 — unknown model parameter: top_p")
        notDead("a34r4 endpoint not found not dead",
            "404 — endpoint not found for model gpt-x")
        notDead("a34r4 route not found not dead",
            "404 — route not found for model gpt-x")
        notDead("a34r4 parameter not found not dead",
            "400 — parameter not found for model gpt-x")
        // true model subjects: still dead
        dead("a34r4 invalid model still dead", "400 — invalid model")
        dead("a34r4 unknown model still dead", "404 — unknown model")
        dead("a34r4 model id does not exist still dead",
            "404 — Model 'gpt-x' does not exist")
        dead("a34r4 not found for model still dead",
            "404 — not found for model gpt-x")
        dead("a34r4 invalid model id still dead",
            "400 — invalid model id: gpt-x")

        // prose numbers are not status codes
        ck("a34r4 500,000 tokens not a code",
            Router.statusCode("500,000 tokens exceeds the limit") == null,
            Router.statusCode("500,000 tokens exceeds the limit") ?: "null")
        ck("a34r4 400.5 not a code",
            Router.statusCode("400.5 tokens per second is the cap") == null)
        ck("a34r4 code 500,000 words not a code",
            Router.statusCode("your code 500,000 words allowance") == null)
        ck("a34r4 code 400.5 not a code",
            Router.statusCode("error code 400.5 happened") == null)
        ck("a34r4 range 500-600 not a code",
            Router.statusCode("500-600 tokens per reply") == null)
        // true status shapes keep working
        ck("a34r4 anchored code with comma separator",
            Router.statusCode("500, internal error") == "500")
        ck("a34r4 anchored code with dot separator",
            Router.statusCode("500. Internal error") == "500")
        ck("a34r4 code-prefixed with comma separator",
            Router.statusCode("code: 500, internal error") == "500")
        ck("a34r4 anchored dash code",
            Router.statusCode("429 — rate limit") == "429")
        ck("a34r4 status line",
            Router.statusCode("HTTP/1.1 503 Service Unavailable") == "503")
        ck("a34r4 prose quantity not retryable by code",
            !Router.retryable("500,000 tokens exceeds the limit"))
        Router.reset()
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain107 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
