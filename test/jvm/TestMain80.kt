package bd.desertfox.lightchat

import java.io.File

/** Muse residual Part C round 2, second batch (Dec 15): C30 cool/retryable
 *  agreement (no bare-prose classification), C36 capAt title budget +
 *  schemeless host-only lowercase, C5 backup resilience (unreadable file is
 *  a named skip, same-size stale file no longer wins on restore). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // ---- C30 r2: one extractor, cool() and retryable() agree ----
    ck("statusCode: leading 401 wins over the later 500",
        Router.statusCode("401 — upstream HTTP 500") == "401",
        Router.statusCode("401 — upstream HTTP 500") ?: "null")
    ck("statusCode: HTTP-prefixed 401 wins over the later 500",
        Router.statusCode("HTTP 401 — upstream HTTP 500") == "401")
    ck("statusCode: Error: 429 still classifies (anchored form)",
        Router.statusCode("Error: 429 too many requests") == "429")
    ck("statusCode: bare prose number is not a status code",
        Router.statusCode("quota resets in 500 s", allowBare = false) == null)
    ck("statusCode: status-line form", Router.statusCode("HTTP/1.1 503 Service Unavailable") == "503")
    // the agreement, behaviourally: the 401 text parks the KEY (auth), the
    // 500 text does not — with all keys tried, the fallback skips only the
    // parked one and takes the soonest non-parked key.
    val p3 = Provider("c30", "C30", "https://t.example/v1", "k", mutableListOf("m"))
    p3.keys.addAll(listOf("k1", "k2"))   // ctor already seeded slot 0
    val c3 = Router.Candidate(p3, "m")
    Router.cool(c3, "401 — upstream HTTP 500", keyIdx = 0)
    Router.cool(c3, "HTTP 500 — internal error", keyIdx = 1)
    Router.cool(c3, "HTTP 500 — internal error", keyIdx = 2)
    ck("cool: 401-text parks the key, 500-text does not",
        Router.pickKey(p3, tried = setOf(0, 1, 2)) == 1,
        "picked=" + Router.pickKey(p3, tried = setOf(0, 1, 2)))

    // ---- C36 r2: capAt title budget + schemeless lowercase ----
    val one = WebSearch.capAt(listOf(WebResult("t".repeat(200), "s".repeat(600), "https://e.com/x")), 1, 300)
    ck("capAt: first row fits the cap incl. the title",
        one.size == 1 && one[0].title.length + one[0].snippet.length + one[0].url.length + 8 <= 300,
        "len=" + (one.firstOrNull()?.let { it.title.length + it.snippet.length + it.url.length + 8 } ?: -1))
    val three = listOf(
        WebResult("a".repeat(100), "b".repeat(30), "https://e.com/1"),
        WebResult("c".repeat(100), "d".repeat(30), "https://e.com/2"),
        WebResult("e".repeat(100), "f".repeat(30), "https://e.com/3"))
    val capped = WebSearch.capAt(three, 10, 400)
    var tot = 0
    for (r in capped) tot += r.title.length + r.snippet.length + r.url.length + 8
    ck("capAt: multi-row total stays under the cap", capped.size >= 1 && tot <= 400,
        "rows=" + capped.size + " tot=" + tot)
    ck("normUrl: schemeless host lowercases, path case kept",
        WebSearch.normUrl("Example.COM/Path/X?q=1") == "example.com/Path/X?q=1",
        WebSearch.normUrl("Example.COM/Path/X?q=1"))
    ck("normUrl: scheme+host still lowercased", WebSearch.normUrl("http://Example.com/Path/X") == "example.com/Path/X")

    // ---- C5 r2: backup collect resilience + same-size stale restore ----
    val home = File("/tmp/lc-t80-atts").apply { deleteRecursively(); mkdirs() }
    File(home, "bad.bin").mkdirs()                       // unreadable as a file
    File(home, "good.bin").writeBytes("GOODCONTENT!".toByteArray())
    val chats = org.json.JSONArray(
        """[{"messages":[{"atts":[{"path":"bad.bin"},{"path":"good.bin"}]}]}]""")
    val det = ArrayList<String>()
    val (atts, skipped) = Backup.collectAtts(chats, home, detail = det)
    ck("collect: unreadable file is a named skip, the rest still export",
        atts.length() == 1 && skipped == 1 && det.any { it.contains("skip unreadable: bad.bin") },
        "atts=" + atts.length() + " skipped=" + skipped + " det=" + det)
    val good = atts.optJSONObject(0)
    ck("collect: good file rides in the backup",
        good?.optString("p") == "good.bin" && good?.optString("b")?.isNotEmpty() == true)

    val enc = java.util.Base64.getEncoder().encodeToString("NEWCONTENT12".toByteArray())
    val rj = org.json.JSONObject("""{"atts":[{"p":"a.bin","b":"$enc"}]}""")
    File(home, "a.bin").writeBytes("OLDCONTENT12".toByteArray())   // same length, stale bytes
    var det2: MutableList<String> = ArrayList()
    val (w1, s1) = Backup.restoreAttFiles(rj, home, detail = det2)
    ck("restore: same-size stale file is replaced",
        w1 == 1 && s1 == 0 && File(home, "a.bin").readBytes().toString(Charsets.UTF_8) == "NEWCONTENT12",
        "w=" + w1 + " s=" + s1)
    File(home, "a.bin").delete()
    val (w2, _) = Backup.restoreAttFiles(rj, home, detail = det2)
    ck("restore: missing target is written",
        w2 == 1 && File(home, "a.bin").readBytes().toString(Charsets.UTF_8) == "NEWCONTENT12")
    home.deleteRecursively()

    println("TestMain80 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    if (fails > 0) kotlin.system.exitProcess(1)
}
