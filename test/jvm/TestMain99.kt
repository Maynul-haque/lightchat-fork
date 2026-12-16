package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain99 — Muse residual A22 r3 (Dec 16): unmarked moderation
 *  wordings fail over instead of hard-failing on the numeric-4xx
 *  short-circuit; a plain 400 parameter error still does not retry, and
 *  bare harmful/violates stay unclassified (A22 r2 rule). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    ck("a22r3.1 flagged request fails over",
        Router.retryable("400 — Your request was flagged by our system"))
    // P2-9: bare content_filter without blocking context no longer
    // classifies (parameter errors matched it); finish_reason form does.
    ck("a22r3.2 bare content_filter code does not fail over",
        !Router.retryable("400 — content_filter") &&
            Router.retryable("finish_reason: content_filter"))
    ck("a22r3.3 safety filters wording fails over",
        Router.retryable("400 — blocked by our safety filters"))
    ck("a22r3.4 content-filter / safety-filter spellings fail over",
        Router.retryable("400 — content-filter triggered") &&
            Router.retryable("403 — safety filter blocked this prompt") &&
            Router.retryable("your prompt has been flagged"))
    // The refusal exemption still runs BEFORE the 4xx short-circuit, and
    // only for moderation shapes: a plain parameter 400 must not retry.
    ck("a22r3.5 plain 400 parameter error does not retry",
        !Router.retryable("400 — invalid parameter: temperature must be a number") &&
            !Router.retryable("400 — unknown field: max_tokenz"))
    ck("a22r3.6 bare harmful/violates still do not classify",
        !Router.retryable("the driver violates the speed limit daily") &&
            !Router.retryable("harmful chemicals are discussed in chapter 4"))
    ck("a22r3.7 older refusal shapes still classify",
        Router.retryable("400 — I cannot help with that request") &&
            Router.retryable("request rejected: policy violation"))

    println("TestMain99 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
