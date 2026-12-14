package bd.desertfox.lightchat

/** Phase 2 Group H (documents/attachments/misc): the JVM-testable parts of
 *  P1-31..41. P1-31 zip-bomb cap, P1-32 /N trust, P1-33 page-tree DAG, P1-34
 *  operand clear, P1-36 capped copy, P1-37 exact platform match, P1-38
 *  provider path rule, P1-39 summary budget, P1-40 garbled-text guards,
 *  CharBudgetLru (P1-35). (P1-41's vision gate and the Android-only parts of
 *  P1-35 are code-verified; the JVM stubs cannot exercise them.) */
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.nio.file.Files

fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, cond: Boolean) {
        if (cond) pass++ else { fail++; println("FAIL $name") }
        println((if (cond) "PASS " else "FAIL ") + name)
    }

    // ---------- P1-31: DOCX zip bomb ----------
    fun docx(xml: String): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml"))
            z.write(xml.toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        return bos.toByteArray()
    }
    ck("31a normal DOCX extracts identically",
        DocText.extract("t.docx", docx("<w:p><w:t>Hello world</w:t></w:p>")) == "Hello world")
    // Highly compressible huge document.xml: decompresses far past the cap.
    val bomb = docx("<w:doc><w:t>" + "a".repeat(40 * 1024 * 1024) + "</w:t></w:doc>")
    ck("31b bomb's compressed size is inside the file cap", bomb.size < 32 * 1024 * 1024)
    ck("31c bomb → clean capped failure, no OOM", DocText.extract("t.docx", bomb) == null)
    // Text total is bounded at the caller's cap.
    val longTxt = docx("<w:doc><w:t>" + "b".repeat(300_000) + "</w:t></w:doc>")
    val got31 = DocText.extract("t.docx", longTxt)
    ck("31d text total stops at the caller's cap", got31 != null && got31.length == 100_000)

    // ---------- PDF fixture helpers (same shape as TestMain22) ----------
    val ISO = Charsets.ISO_8859_1
    fun flate(data: String): ByteArray {
        val d = Deflater()
        d.setInput(data.toByteArray(ISO)); d.finish()
        val buf = ByteArray(65536); val n = d.deflate(buf); d.end()
        return buf.copyOf(n)
    }
    fun objText(num: Int, body: String) = "$num 0 obj $body endobj\n"
    fun flateStreamObj(num: Int, extraDict: String, data: String): String {
        val comp = flate(data)
        val sb = StringBuilder("$num 0 obj<</Length ${comp.size}$extraDict>>stream")
        sb.append(String(comp, ISO)); sb.append("endstream endobj\n")
        return sb.toString()
    }

    // ---------- P1-32: ObjStm /N is untrusted ----------
    val fontDict = "<<</Type/Font/Subtype/Type0/BaseFont/Test/Encoding/Identity-H>>"
    val stmHeader = "10 0 ${fontDict.length} "
    // The SAME shape as the valid ObjStm fixture in TestMain22, only /N is
    // absurd: the header cannot possibly hold 500,000,000 pairs.
    val pdfN = buildString {
        append("%PDF-1.4\n")
        append(objText(1, "<</Type/Catalog/Pages 2 0 R>>"))
        append(objText(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>"))
        append(objText(3, "<</Type/Page/Parent 2 0 R/Contents 6 0 R/Resources<</Font<</F1 9 0 R>>>>>>"))
        append(objText(9, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>"))
        append(flateStreamObj(6, "/Filter/FlateDecode", "BT /F1 12 Tf 72 700 Td (Bad N) Tj ET"))
        append(flateStreamObj(20, "/Type/ObjStm/N 500000000/First ${stmHeader.length}/Filter/FlateDecode",
            stmHeader + fontDict))
        append("trailer<</Root 1 0 R>>\n%%EOF")
    }.toByteArray(ISO)
    val pagesN = try {
        val r = DocText.extractPdfPages(pdfN, 100_000)
        ck("32a absurd /N skips the stream without crashing", r != null)
        r
    } catch (e: Throwable) { ck("32a absurd /N skips the stream without crashing", false); null }
    ck("32b the page still extracts", pagesN?.singleOrNull()?.contains("Bad N") == true)
    // A sane /N that still cannot fit its header is skipped too.
    val pdfN2 = pdfN.toString(ISO).replace("N 500000000", "N 9000").toByteArray(ISO)
    try {
        ck("32c oversized-but-plausible /N skipped, no crash",
            DocText.extractPdfPages(pdfN2, 100_000) != null)
    } catch (e: Throwable) { ck("32c oversized-but-plausible /N skipped, no crash", false) }

    // ---------- P1-33: DAG page tree stops revisiting ----------
    val pdfDag = buildString {
        append("%PDF-1.4\n")
        append(objText(1, "<</Type/Catalog/Pages 2 0 R>>"))
        append(objText(2, "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>"))
        append(objText(3, "<</Type/Pages/Kids[5 0 R]/Count 1>>"))
        append(objText(4, "<</Type/Pages/Kids[5 0 R]/Count 1>>"))
        append(objText(5, "<</Type/Page/Parent 2 0 R/Contents 6 0 R/Resources<</Font<</F1 9 0 R>>>>>>"))
        append(objText(9, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>"))
        append(flateStreamObj(6, "/Filter/FlateDecode", "BT /F1 12 Tf 72 700 Td (DAG page) Tj ET"))
        append("trailer<</Root 1 0 R>>\n%%EOF")
    }.toByteArray(ISO)
    val dag = try { DocText.extractPdfPages(pdfDag, 100_000) } catch (e: Throwable) { null }
    ck("33a DAG page emitted exactly once", dag?.size == 1 && dag[0].contains("DAG page"))
    // A normal tree is untouched: two sibling pages, in order.
    val pdfTree = buildString {
        append("%PDF-1.4\n")
        append(objText(1, "<</Type/Catalog/Pages 2 0 R>>"))
        append(objText(2, "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>"))
        append(objText(3, "<</Type/Page/Parent 2 0 R/Contents 6 0 R/Resources<</Font<</F1 9 0 R>>>>>>"))
        append(objText(4, "<</Type/Page/Parent 2 0 R/Contents 7 0 R/Resources<</Font<</F1 9 0 R>>>>>>"))
        append(objText(9, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>"))
        append(flateStreamObj(6, "/Filter/FlateDecode", "BT /F1 12 Tf 72 700 Td (first) Tj ET"))
        append(flateStreamObj(7, "/Filter/FlateDecode", "BT /F1 12 Tf 72 700 Td (second) Tj ET"))
        append("trailer<</Root 1 0 R>>\n%%EOF")
    }.toByteArray(ISO)
    val tree = DocText.extractPdfPages(pdfTree, 100_000)
    ck("33b normal two-page tree intact", tree?.size == 2 && tree[0].contains("first") && tree[1].contains("second"))

    // ---------- P1-34: operand stack cleared per operator ----------
    val pdfOps = buildString {
        append("%PDF-1.4\n")
        append(objText(1, "<</Type/Catalog/Pages 2 0 R>>"))
        append(objText(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>"))
        append(objText(3, "<</Type/Page/Parent 2 0 R/Contents 6 0 R/Resources<</Font<</F1 9 0 R>>>>>>"))
        append(objText(9, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>"))
        // Interleave big unused operands (junk strings and arrays the old
        // code left on the stack) between the real text-showing operators.
        append(flateStreamObj(6, "/Filter/FlateDecode",
            "(AAAA1) (AAAA2) (AAAA3) [1 2 3 4 5 6 7 8 9 10] BT /F1 12 Tf 72 700 Td (Alpha) Tj 0 -20 Td " +
            "(BBBB1) 1 2 3 (BBBB2) Tj (Gamma) Tj ET"))
        append("trailer<</Root 1 0 R>>\n%%EOF")
    }.toByteArray(ISO)
    val ops = DocText.extractPdfPages(pdfOps, 100_000)
    ck("34a operands between operators do not corrupt text",
        ops?.singleOrNull()?.contains("Alpha") == true &&
        ops.singleOrNull()!!.contains("Gamma"))
    // P1-34 is a memory-retention fix: Tj draws its own top string operand
    // (BBBB2 prints by design, under the old code too). What the per-operator
    // clear guarantees is that operands of EARLIER operators never reach a
    // later one: the three junk strings before BT and the BB BB1 below the
    // top of that Tj's stack never print.
    ck("34b earlier operators' junk strings never leak into the text",
        ops?.singleOrNull()?.contains("AAAA") == false &&
        ops.singleOrNull()!!.contains("BBBB1") == false)

    // ---------- P1-36: capped copy ----------
    val sink = ByteArrayOutputStream()
    ck("36a small copy completes", !cappedCopyTo(ByteArrayInputStream("hello".toByteArray()), sink, 100) &&
        sink.toString("UTF-8") == "hello")
    val bigBytes = ByteArray(300) { 'x'.code.toByte() }
    val sink2 = ByteArrayOutputStream()
    ck("36b over-cap copy refused", cappedCopyTo(ByteArrayInputStream(bigBytes), sink2, 200))

    // ---------- P1-37: platform match is exact ----------
    val rows = """
        [{"apiKey":"sk-1","platform":"a"},
         {"apiKey":"sk-2","platform":"ai"},
         {"apiKey":"sk-3","platform":"cerebras"},
         {"apiKey":"sk-4","platform":"Airforce"}]
    """.trimIndent()
    val got = KeyImport.parse(rows)
    ck("37a only the exact matches import", got.size == 2)
    ck("37b 'a' does NOT match Cerebras", got.none { it.keys.contains("sk-1") })
    ck("37c 'ai' does NOT match Airforce", got.none { it.keys.contains("sk-2") })
    ck("37d exact names still import",
        got.any { it.keys.contains("sk-3") && it.baseUrl == "https://api.cerebras.ai/v1" } &&
        got.any { it.keys.contains("sk-4") && it.baseUrl == "https://api.airforce/v1" })

    // ---------- P1-35: CharBudgetLru ----------
    val lru = CharBudgetLru<String>(100) { it.length.toLong() }
    lru["a"] = "x".repeat(40)
    lru["b"] = "y".repeat(40)
    ck("35a under budget keeps both", lru.keys.containsAll(setOf("a", "b")) && lru.costChars == 80L)
    lru["c"] = "z".repeat(40)
    ck("35b over budget evicts oldest first", !lru.containsKey("a") && lru.containsKey("b") && lru.containsKey("c"))
    lru.remove("b")
    ck("35c remove refunds the cost", lru.costChars == 40L)
    val lru2 = CharBudgetLru<String>(50) { it.length.toLong() }
    lru2["k"] = "old-value-long!"
    lru2["k"] = "new"
    ck("35d replace refunds the old entry's cost", lru2.costChars == 3L && lru2["k"] == "new")

    // ---------- P1-38: provider path rule ----------
    val root = Files.createTempDirectory("lc-prov").toFile()
    java.io.File(root, "attachments").mkdirs()
    java.io.File(root, "downloads").mkdirs()
    java.io.File(root, "files_evil").mkdirs()
    java.io.File(java.io.File(root, "attachments"), "a.txt").writeText("att")
    java.io.File(java.io.File(root, "downloads"), "d.txt").writeText("dl")
    java.io.File(java.io.File(root, "files_evil"), "e.txt").writeText("evil")
    java.io.File(root, "evil.txt").writeText("root evil")
    fun refused(f: java.io.File) = f.name == "nonexistent" && f.parentFile == root
    ck("38a attachments read allowed",
        providerFileFor(root, "attachments/a.txt", false).name == "a.txt")
    ck("38b sibling dir refused (the old startsWith hole)",
        refused(providerFileFor(root, "files_evil/e.txt", false)))
    ck("38c root-level file refused", refused(providerFileFor(root, "evil.txt", false)))
    ck("38d traversal refused", refused(providerFileFor(root, "attachments/../../evil.txt", false)))
    ck("38e write outside attachments refused",
        refused(providerFileFor(root, "downloads/d.txt", true)) &&
        refused(providerFileFor(root, "evil.txt", true)))
    ck("38f write inside attachments allowed",
        providerFileFor(root, "attachments/new.jpg", true).name == "new.jpg")
    ck("38g downloads read allowed (named caller: download-and-open)",
        providerFileFor(root, "downloads/d.txt", false).name == "d.txt")
    ck("38h lookalike sibling refused",
        refused(providerFileFor(root, "attachments2/x.txt", false)))

    // ---------- P1-39: summary prompt total budget ----------
    val big = List(600) { i ->
        Msg(if (i % 2 == 0) "user" else "assistant", "turn $i " + "x".repeat(9000), 1000L + i)
    }
    val (prompt, cov) = CompKit.summarizePlan(big, null)
    val middle = CompKit.middleMsgs(big, null)
    ck("39a total prompt stays within the budget", prompt.length <= CompKit.TRANSCRIPT_TOTAL_CAP)
    ck("39b oldest middle turns kept, unfitted newer middle trimmed",
        middle.size > 0 && cov > 0 &&
        prompt.contains(middle.first().content.take(30)) &&
        (cov >= middle.size || !prompt.contains(middle[cov].content.take(30))))
    val small = List(30) { i -> Msg(if (i % 2 == 0) "user" else "assistant", "small turn $i", 2000L + i) }
    val sp = CompKit.summarizePrompt(small, null)
    val sm = CompKit.middleMsgs(small, null)
    ck("39c small transcript keeps every middle turn",
        sm.size == 26 && (0..25).all { sp.contains("small turn $it") } &&
        sp.endsWith("Plain text only, no preamble."))

    // ---------- P1-40: garbled-text guards ----------
    ck("40a one-word page passes", !GarbledText.looksGarbled("hello"))
    val cjk = "这是一个用于测试的中文段落，没有任何空格，用于验证旧规则不会误判中文文本。".repeat(6)
    ck("40b CJK passes", !GarbledText.looksGarbled(cjk))
    ck("40c dense minified code passes",
        !GarbledText.looksGarbled("x=[a,b].map(v=>v*2).filter(v=>v>3).reduce((p,c)=>p+c,0);".repeat(8)))
    val url = ("https://example.com/very/long/path/segment/that/keeps/going/and/has/no/spaces/at/all" +
        "/more/segments/here").repeat(2)
    ck("40d long URL passes", !GarbledText.looksGarbled(url))
    ck("40e garbled (replacement chars) still flagged",
        GarbledText.looksGarbled("the quick brown fox\uFFFD\uFFFD\uFFFD jumps over the lazy dog\uFFFD\uFFFD\uFFFD again and again\uFFFD\uFFFD\uFFFD " +
            "\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD"))
    // A spaced-out Latin blob that is NOT code/URL/DOI is still garbled by
    // the clean-text rule (low letter ratio is not the case here — the run
    // and space rules must catch it: make the runs long and the spaces few).
    ck("40f long no-space Latin blob still flagged",
        GarbledText.looksGarbled("qrstwuvxyz".repeat(40)))

    println("TestMain40 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
