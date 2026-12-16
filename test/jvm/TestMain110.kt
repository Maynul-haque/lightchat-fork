package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain110 — C30 r4 (Dec 16): the first/outermost status code
 *  wins over a wrapped inner status line in every shape, and the
 *  code-less request-limit / credit-balance / timeout phrasings are
 *  retryable in contextual form only. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        // (a) outermost code wins over the inner status line
        val shapes = listOf(
            "HTTP 401 — upstream HTTP/1.1 500",
            "[401] upstream HTTP/1.1 500",
            "(401) upstream HTTP/1.1 500",
            "401 upstream HTTP/1.1 500",
            "status: 401 upstream HTTP/1.1 500",
            "401 — upstream HTTP/1.1 500",
            "error [401] upstream HTTP/1.1 500",
            "code 401 upstream HTTP/1.1 500"
        )
        for ((i, s) in shapes.withIndex())
            ck("c30r4 outermost wins shape $i",
                Router.statusCode(s) == "401",
                "$s -> ${Router.statusCode(s)}")
        // classification follows the outer code: 401 auth-skip, and
        // cool() parks the key, not the model-busy branch.
        ck("c30r4 outer 401 retryable as auth skip",
            Router.retryable("HTTP 401 — upstream HTTP/1.1 500"))
        // true single-code shapes unchanged
        ck("c30r4 bare status line still classifies",
            Router.statusCode("HTTP/1.1 429 too many requests") == "429")
        ck("c30r4 upstream http-prefixed still classifies",
            Router.statusCode("upstream HTTP 500 — try later") == "500")
        ck("c30r4 anchored code still classifies",
            Router.statusCode("429 — rate limit") == "429")
        ck("c30r4 bracketed code alone classifies",
            Router.statusCode("[503] service unavailable") == "503")
        ck("c30r4 prose number still not a code",
            Router.statusCode("quota resets in 500 s") == null)
        ck("c30r4 code prose still not a code",
            Router.statusCode("error code 500 happened") == null)

        // (b) code-less phrasings, contextual forms
        ck("c30r4 request limit reached retryable",
            Router.retryable("request limit reached"))
        ck("c30r4 credit balance too low retryable",
            Router.retryable("credit balance too low"))
        ck("c30r4 credit balance is too low retryable",
            Router.retryable("Your credit balance is too low to continue"))
        ck("c30r4 bare timeout retryable", Router.retryable("timeout"))
        ck("c30r4 timeout lead retryable",
            Router.retryable("timeout: upstream did not respond"))
        ck("c30r4 connection timeout retryable",
            Router.retryable("connection timeout"))
        ck("c30r4 read timeout retryable",
            Router.retryable("read timeout from provider"))
        // ...without re-broadening to bare words in prose
        ck("c30r4 operation timeout prose not retryable",
            !Router.retryable("operation timeout while idle"))
        ck("c30r4 credit balance shown not retryable",
            !Router.retryable("your credit balance is shown in settings"))
        ck("c30r4 monthly limit prose not retryable",
            !Router.retryable("your monthly limit reached on plan"))
        ck("c30r4 numeric 400 still hard-fails",
            !Router.retryable("400 — bad request parameter"))
        Router.reset()
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    }
    println("TestMain110 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
