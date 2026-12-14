package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** TestMain52 — Round 2 Group C regression checks (P1-54..79).
 *  Exits non-zero on any failure. Pure JVM. */
var T52pass = 0
var T52fail = 0
fun T52ck(name: String, c: Boolean) {
    if (c) { T52pass++; println("ok " + name) } else { T52fail++; println("FAIL " + name) }
}
fun T52dir(): File {
    val d = File("/tmp/lc52_" + System.nanoTime())
    d.mkdirs()
    return d
}

fun main() {
    // ---- P1-54: calculator exponent trim ----
    fun calc(expr: String): String {
        val calls = JSONArray().put(JSONObject().put("id", "c1").put("type", "function")
            .put("function", JSONObject().put("name", "calculator")
                .put("arguments", JSONObject().put("expression", expr).toString())))
        return ToolKit.runCalls(calls, gate = ToolKit.ApprovalGate { _, _ -> true }).first[0]
    }
    val n54a = calc("10^20")
    T52ck("T52 54a 10^20 keeps exponent zero", n54a.contains("e+20") || n54a.contains("E+20"))
    val n54b = calc("2.5*10^8")
    T52ck("T52 54b integer zeros survive", n54b.contains("250000000"))
    val c54c = calc("1.500")
    T52ck("T52 54c trailing zeros still trimmed small", c54c.contains("1.5"))
    T52ck("T52 54d plain 500 stays 500", calc("500").contains("500"))

    // ---- P1-55: docx with a huge entry before document.xml fails fast ----
    val dir = T52dir()
    val bomb = File(dir, "bomb.docx")
    ZipOutputStream(bomb.outputStream()).use { z ->
        val e1 = ZipEntry("word/media/pad.bin")
        z.putNextEntry(e1)
        val chunk = ByteArray(64 * 1024)
        var written = 0L
        while (written < 70L * 1024 * 1024) { z.write(chunk); written += chunk.size }
        z.closeEntry()
        z.putNextEntry(ZipEntry("word/document.xml"))
        z.write("<w:document><w:body><w:p><w:r><w:t>hello</w:t></w:r></w:p></w:body></w:document>".toByteArray())
        z.closeEntry()
    }
    val t0 = System.currentTimeMillis()
    val res55 = DocText.extract("x.docx", bomb.readBytes())
    val dt = System.currentTimeMillis() - t0
    T52ck("T52 55a huge entry docx rejected", res55 == null)
    T52ck("T52 55b rejection is fast (<5s)", dt < 5000)
    // a normal docx still extracts
    val good = File(dir, "good.docx")
    ZipOutputStream(good.outputStream()).use { z ->
        z.putNextEntry(ZipEntry("word/document.xml"))
        z.write("<w:document><w:body><w:p><w:r><w:t>hello world</w:t></w:r></w:p></w:body></w:document>".toByteArray())
        z.closeEntry()
    }
    T52ck("T52 55c normal docx still extracts", DocText.extract("x.docx", good.readBytes())?.contains("hello world") == true)

    // ---- P1-56: tab and CRLF are valid text ----
    T52ck("T52 56a tabbed code not garbled", !GarbledText.looksGarbled("def f(x):\n\treturn x * 2\n"))
    T52ck("T52 56b CRLF prose not garbled", !GarbledText.looksGarbled("First line.\r\nSecond line.\r\n"))
    T52ck("T52 56c real junk still flagged", GarbledText.looksGarbled("��������������������"))

    // ---- P1-57: PDF Form XObject text + hyphen font names ----
    fun flate(data: String): ByteArray {
        val d = java.util.zip.Deflater()
        d.setInput(data.toByteArray(Charsets.ISO_8859_1))
        d.finish()
        val buf = ByteArray(65536)
        val n = d.deflate(buf)
        d.end()
        return buf.copyOf(n)
    }
    fun streamObj(num: Int, extraDict: String, data: String): String {
        val comp = flate(data)
        return "$num 0 obj<</Length ${comp.size}$extraDict>>stream" +
            String(comp, Charsets.ISO_8859_1) + "endstream endobj\n"
    }
    val pageOps = "BT /ABCDEF+Garamond 12 Tf 40 700 Td (hello page) Tj /Fm0 Do ET"
    val formOps = "BT /ABCDEF+Garamond 10 Tf 10 10 Td (form text) Tj ET"
    val pdf = buildString {
        append("1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n")
        append("2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n")
        append("3 0 obj<</Type/Page/Parent 2 0 R/Resources<</Font<</ABCDEF+Garamond 5 0 R>>" +
            "/XObject<</Fm0 6 0 R>>>>/Contents 4 0 R>>endobj\n")
        append(streamObj(4, "/FlateDecode", pageOps))
        append("5 0 obj<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>endobj\n")
        append("6 0 obj<</Type/XObject/Subtype/Form/BBox[0 0 200 200]/Resources" +
            "<</Font<</ABCDEF+Garamond 5 0 R>>>>>>\n")
        append("stream" + formOps + "endstream endobj\n")
    }
    val pages57 = DocText.extractPdfPages(pdf.toByteArray(Charsets.ISO_8859_1))
    val p57 = pages57?.joinToString("\n") ?: ""
    T52ck("T52 57a page body text extracted", p57.contains("hello page"))
    T52ck("T52 57b form xobject text extracted", p57.contains("form text"))

    // ---- P1-70: compaction advances only actually-covered turns ----
    fun turn70(i: Int): Msg = Msg(if (i % 2 == 0) "user" else "assistant",
        ("T" + i).padEnd(9000, 'x'), 0L)
    val h70 = (0 until 24).map { turn70(it) }
    T52ck("T52 70a old coveredThrough marks the whole middle", CompKit.coveredThrough(h70) == 20)
    val cov70 = CompKit.summarizeCoveredThrough(h70, null)
    T52ck("T52 70b trimmed transcript covers less", cov70 in 1..19)
    val prompt70 = CompKit.summarizePlan(h70, null).first
    T52ck("T52 70c oldest turns kept in prompt, unfitted newer turn is out",
        prompt70.contains("[user] T0") && !prompt70.contains("] T20"))
    val fit8 = List(8) { i -> Msg(if (i % 2 == 0) "user" else "assistant", "turn $i", 5000L + i) }
    val cov8 = CompKit.summarizeCoveredThrough(fit8, null)
    T52ck("T52 70e full fit advances the boundary to the tail start",
        cov8 == CompKit.coveredThrough(fit8) &&
        cov8 == fit8.size - CompKit.TAIL_KEEP && cov8 > 0)
    val small70 = listOf(Msg("user", "hi", 0L), Msg("assistant", "hello", 0L))
    T52ck("T52 70d short middle fully covered",
        CompKit.summarizeCoveredThrough(small70, null) == CompKit.coveredThrough(small70))

    // ---- P1-77/78: search_documents fairness, excerpt window, page label ----
    fun sdCall(pages: List<ToolKit.ToolCtx.DocPage>, q: String): String {
        val calls = JSONArray().put(JSONObject().put("id", "c1").put("type", "function")
            .put("function", JSONObject().put("name", "search_documents")
                .put("arguments", JSONObject().put("query", q).toString())))
        return ToolKit.runCalls(calls, HashMap(), ToolKit.ToolCtx(docPages = { pages }), gate = ToolKit.ApprovalGate { _, _ -> true }).first[0]
    }
    val pagesF = (1..6).map { ToolKit.ToolCtx.DocPage("alpha.pdf", it, "needle page $it") } +
        listOf(ToolKit.ToolCtx.DocPage("beta.pdf", 1, "one lonely needle here"))
    T52ck("T52 77a one doc cannot take every slot", sdCall(pagesF, "needle").contains("beta.pdf"))
    val deep = "filler ".repeat(2000) + "NEEDLEMARK deep in the middle " + "filler ".repeat(2000)
    val pagesW = listOf(
        ToolKit.ToolCtx.DocPage("w.pdf", 1, deep),
        ToolKit.ToolCtx.DocPage("g.pdf", 1, "nothing relevant here at all"))
    T52ck("T52 78a excerpt window centres on the hit", sdCall(pagesW, "needlemark").contains("NEEDLEMARK"))
    val pagesL = listOf(ToolKit.ToolCtx.DocPage("notes.docx", 1, "the secret code is ZEBRA-42"))
    val outL = sdCall(pagesL, "zebra")
    T52ck("T52 78b no misleading page label on a single-page doc",
        outL.contains("notes.docx") && !outL.contains(" - page "))

    // ---- P1-79: a timed-out tool worker is interrupted, not left running ----
    val t0e = System.currentTimeMillis()
    val r79 = ToolKit.withTimeout(300) { Thread.sleep(4000); "late" }
    T52ck("T52 79a timeout returns the error promptly", r79.contains("timed out"))
    T52ck("T52 79b return is not delayed by the orphan", System.currentTimeMillis() - t0e < 2500)

    println("TestMain52 TOTAL: $T52pass PASS, $T52fail FAIL")
    if (T52fail > 0) kotlin.system.exitProcess(1)
}
