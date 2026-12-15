package bd.desertfox.lightchat

/** Muse deep re-verification round, group-6 cluster-2b: the dynamic accent
 *  now settles against the LIGHTEST surface family member (SURFACE/BUBBLE,
 *  not just BG) and its text ink must itself clear 4.5:1 (C48); "Sync
 *  already running" no longer trips the cold-start backoff and the send
 *  button's accent pill are device-side (Context/UI), covered by code
 *  review. */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // --- hsvToColor sanity (pure helper behind settleAccent) ---
    ck("hsv white", Ui.hsvToColor(0f, 0f, 1f) == 0xFFFFFFFF.toInt())
    ck("hsv red", Ui.hsvToColor(0f, 1f, 1f) == 0xFFFF0000.toInt())
    ck("hsv green", Ui.hsvToColor(120f, 1f, 1f) == 0xFF00FF00.toInt())
    ck("hsv black", Ui.hsvToColor(200f, 1f, 0f) == 0xFF000000.toInt())

    // --- C48: settleAccent holds 4.5:1 against every surface + its ink ---
    val darkSurfaces = intArrayOf(0xFF131218.toInt(), 0xFF1D1B20.toInt(),
        0xFF26232B.toInt(), 0xFF26232E.toInt())
    val lightSurfaces = intArrayOf(0xFFFDFBFF.toInt(), 0xFFFFFFFF.toInt(),
        0xFFECE6F0.toInt(), 0xFFF3EDF7.toInt())
    val darkTxt = 0xFF101418.toInt()
    val whiteTxt = 0xFFFFFFFF.toInt()
    var darkSurfFails = 0; var lightSurfFails = 0
    var inkFails = 0; var poleFails = 0
    for (hue in 0..330 step 30) for (sat in floatArrayOf(0.25f, 0.5f, 0.6f))
        for (v in floatArrayOf(0.4f, 0.72f, 0.9f)) {
            val hd = floatArrayOf(hue.toFloat(), sat, v)
            val accD = Ui.settleAccent(hd, true)
            for (s in darkSurfaces) if (Ui.contrastRatio(accD[0], s) < 4.5f) darkSurfFails++
            if (Ui.contrastRatio(accD[0], accD[1]) < 4.5f) inkFails++
            if (accD[1] != darkTxt && accD[1] != whiteTxt) poleFails++
            val hl = floatArrayOf(hue.toFloat(), sat, v)
            val accL = Ui.settleAccent(hl, false)
            for (s in lightSurfaces) if (Ui.contrastRatio(accL[0], s) < 4.5f) lightSurfFails++
            if (Ui.contrastRatio(accL[0], accL[1]) < 4.5f) inkFails++
            if (accL[1] != darkTxt && accL[1] != whiteTxt) poleFails++
        }
    ck("c48 dark: accent clears every dark surface (216 combos)", darkSurfFails == 0,
        "fails=$darkSurfFails")
    ck("c48 light: accent clears every light surface (216 combos)", lightSurfFails == 0,
        "fails=$lightSurfFails")
    ck("c48 text ink clears 4.5 vs accent (both themes)", inkFails == 0, "fails=$inkFails")
    ck("c48 text ink is one of the two poles", poleFails == 0, "fails=$poleFails")

    println("TestMain68 TOTAL: $total PASS ${total - fails} FAIL $fails")
    if (fails > 0) kotlin.system.exitProcess(1)
}
