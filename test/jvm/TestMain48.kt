package bd.desertfox.lightchat

// TestMain48 (v1.5.2): bubble text readability - the light-theme P1 fix.
// The owner's v1.5.1 screenshot showed white text on the light mint sender
// bubble (0xFFCDE8DE). The fix picks the sender-bubble text colour from the
// bubble background's relative luminance (readableTextOn, Models.kt), so the
// text is dark ink on every light bubble and white on every dark one. The
// crash fix (tool-call card LayoutParams added before the layoutParams cast)
// is Android-view code: covered by code review + the null-cast audit, not by
// a JVM test. Pure JVM here.

fun lum48(c: Int): Double {
    fun lin(ch: Int): Double {
        val s = (ch and 0xFF) / 255.0
        return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * lin(c shr 16) + 0.7152 * lin(c shr 8) + 0.0722 * lin(c)
}

fun ratio48(a: Int, b: Int): Double {
    val x = Math.max(lum48(a), lum48(b)); val y = Math.min(lum48(a), lum48(b))
    return (x + 0.05) / (y + 0.05)
}

fun main() {
    var pass = 0; var fail = 0
    fun ok(n: String, c: Boolean) { if (c) { pass++; println("ok $n") } else { fail++; println("FAIL $n") } }
    val INK = 0xFF10231C.toInt()
    val WHITE = 0xFFFFFFFF.toInt()
    // t1-t4: every dark BUBBLE_MINE gets white, every light one gets dark ink
    ok("t1 dark 0xFF1E3A34 -> white", readableTextOn(0xFF1E3A34.toInt()) == WHITE)
    ok("t2 dark old palette 0xFF1C3B33 -> white", readableTextOn(0xFF1C3B33.toInt()) == WHITE)
    ok("t3 light mint 0xFFCDE8DE -> ink", readableTextOn(0xFFCDE8DE.toInt()) == INK)
    ok("t4 light mint v1.4.x 0xFFB0DBD0 -> ink", readableTextOn(0xFFB0DBD0.toInt()) == INK)
    // t5-t7: WCAG contrast of the chosen pairs, both themes
    ok("t5 ink vs mint >= 4.5", ratio48(INK, 0xFFCDE8DE.toInt()) >= 4.5)
    ok("t6 ink vs old mint >= 4.5", ratio48(INK, 0xFFB0DBD0.toInt()) >= 4.5)
    ok("t7 white vs dark bubble >= 4.5", ratio48(WHITE, 0xFF1E3A34.toInt()) >= 4.5)
    // t8-t9: assistant bubbles and the material-light sender blend stay readable
    ok("t8 assistant light bubbles -> ink", readableTextOn(0xFFECE6F0.toInt()) == INK && readableTextOn(0xFFF3EDF7.toInt()) == INK)
    ok("t9 material-light sender blend -> ink", readableTextOn(0xFFD9F4EA.toInt()) == INK)
    // t10: threshold sanity on a mid-light grey
    ok("t10 mid-light grey -> ink", readableTextOn(0xFFB5B5B5.toInt()) == INK)
    println("TestMain48 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
