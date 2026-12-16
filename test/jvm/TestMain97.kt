package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain97 — Muse residual A17 r5 (Dec 16): dialogLineText strips
 *  Unicode bidi controls so a crafted provider name cannot visually
 *  reorder/forge the endpoint line in the unknown-endpoints dialog.
 *  ZWJ/ZWNJ (Bengali/emoji) survive. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // The residue shape: U+202E RIGHT-TO-LEFT OVERRIDE in the name.
    ck("a17r5.1 U+202E override stripped",
        dialogLineText("Evil\u202Ehttps://good.example") == "Evilhttps://good.example",
        dialogLineText("Evil\u202Ehttps://good.example"))
    // Every embedding/override/isolate control in both ranges.
    val allBidi = "\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"
    ck("a17r5.2 U+202A-202E + U+2066-2069 all stripped",
        dialogLineText("a" + allBidi + "b") == "ab",
        dialogLineText("a" + allBidi + "b"))
    // Other invisible format marks: LRM/RLM/ALM, word joiner, BOM.
    ck("a17r5.3 LRM/RLM/ALM/WJ/BOM stripped",
        dialogLineText("a\u200E\u200F\u061C\u2060\uFEFFb") == "ab")
    // The pre-existing behaviour is unchanged.
    ck("a17r5.4 line breaks still collapse, C0 still drops",
        dialogLineText("Evil\nhttps://x.example — y\r\nz") ==
            "Evil https://x.example — y z" &&
            dialogLineText("a\u0001b") == "ab")
    // ZWNJ/ZWJ are load-bearing in Bengali text and cannot reorder a line.
    ck("a17r5.5 ZWNJ/ZWJ preserved",
        dialogLineText("ক\u200Cখ\u200Dগ") == "ক\u200Cখ\u200Dগ")
    // A normal name/URL line is untouched.
    ck("a17r5.6 plain line untouched",
        dialogLineText("Groq — https://api.groq.com/openai/v1") ==
            "Groq — https://api.groq.com/openai/v1")

    println("TestMain97 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
