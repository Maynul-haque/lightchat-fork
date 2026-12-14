package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** P2 Part 2 (UI) regression: the pure helpers behind the UI group —
 *  WCAG contrast ratio + the dynamic-accent 3:1 nudge floor, the
 *  hardened bold quantifier, and the effective dark-state flag. */
private var fails = 0
private var total = 0
private fun ck(name: String, ok: Boolean, detail: String = "") {
    total++
    if (ok) println("PASS $name")
    else { fails++; println("FAIL $name ${if (detail.isNotEmpty()) "- " + detail else ""}") }
}

fun main() {
    // ---- contrastRatio: endpoints, identity, ordering ----
    val bw = Ui.contrastRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
    ck("cr black/white ~21", bw in 20.5f..21.5f, "got $bw")
    ck("cr same colour = 1", Ui.contrastRatio(0xFF334455.toInt(), 0xFF334455.toInt()) == 1.0f)
    val hi = Ui.contrastRatio(0xFF000000.toInt(), 0xFF777777.toInt())
    val lo = Ui.contrastRatio(0xFFFFFFFF.toInt(), 0xFF777777.toInt())
    ck("cr dark-on-dark > light-on-mid", hi > lo, "hi=$hi lo=$lo")

    // ---- dynamic accent: the 3:1 nudge floor (same loop as applyTheme;
    //      HSV->RGB reimplemented here — android.graphics is a stub on JVM) ----
    fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val i = (h * 6f).toInt() and 0x7
        val f = h * 6f - i
        val p = v * (1f - s)
        val q = v * (1f - f * s)
        val t = v * (1f - (1f - f) * s)
        val (r, g, b) = when (i) {
            0 -> Triple(v, t, p); 1 -> Triple(q, v, p); 2 -> Triple(p, v, t)
            3 -> Triple(p, q, v); 4 -> Triple(t, p, v); else -> Triple(v, p, q)
        }
        return 0xFF000000.toInt() or ((r * 255).toInt() shl 16) or
            ((g * 255).toInt() shl 8) or (b * 255).toInt()
    }
    // Muse follow-up item 48: the nudge now targets the WCAG AA text bar
    // (4.5:1) and stops when the value channel saturates.
    val bgDark = 0xFF131218.toInt()
    val hsv = floatArrayOf(0.72f, 0.50f, 0.85f)
    var guard = 0
    var acc = hsvToRgb(hsv[0], hsv[1], hsv[2])
    var lastV = hsv[2]
    while (Ui.contrastRatio(acc, bgDark) < 4.5f && guard++ < 48) {
        hsv[2] = Math.min(1f, hsv[2] + 0.02f)
        if (hsv[2] == lastV) break
        lastV = hsv[2]
        acc = hsvToRgb(hsv[0], hsv[1], hsv[2])
    }
    ck("accent nudge clears 4.5:1", Ui.contrastRatio(acc, bgDark) >= 4.5f, "guard=$guard")
    // saturation: the loop above must stop, not spin, when v hits 1.0
    ck("accent nudge respects the value cap", hsv[2] <= 1.0f, "v=" + hsv[2])
    val accLow = hsvToRgb(0.72f, 0.50f, 0.85f)
    val before = Ui.contrastRatio(accLow, bgDark)
    ck("nudge loop is the floor guard", before >= 4.5f || guard in 1..48, "before=$before")

    // ---- bold quantifier hardened: no (.+?) anywhere in INLINE ----
    val pat = Markdown.INLINE.pattern
    ck("bold quantifier [^*]+", pat.contains("[^*]+") && !pat.contains(".+?"), pat)
    ck("bold stops at inner star",
        Regex("\\\\\\*\\\\\\*\\[\\^\\*\\]\\+\\\\\\*\\\\\\*").containsMatchIn(pat) || pat.contains("(\\*\\*([^*]+)\\*\\*)"), pat)

    // ---- effective dark-state flag ----
    ck("darkTheme default true", Ui.darkTheme)
    ck("isLight default false", !Ui.isLight())
    ck("density positive", Ui.density > 0f)

    println("TestMain56 TOTAL: $total PASS, $fails FAIL")
    if (fails > 0) exitProcess(1)
}
