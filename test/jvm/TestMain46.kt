package bd.desertfox.lightchat

/** Phase B (f): a multi-hundred-page PDF through the real parser — parse
 *  time, heap behaviour, chunked retrieval finding a page deep in the
 *  document, and the page cap. Pure JVM, no Android. */
import java.util.zip.Deflater

fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }
    val ISO = Charsets.ISO_8859_1

    fun flate(s: String): ByteArray {
        val d = Deflater(); d.setInput(s.toByteArray(ISO)); d.finish()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
        d.end(); return out.toByteArray()
    }

    fun buildPdf(nPages: Int, markerPage: Int, filler: Int = 8): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(ISO))
        fun obj(num: Int, dict: String) = w("$num 0 obj\n$dict\nendobj\n")
        fun streamObj(num: Int, body: String) {
            val c = flate(body)
            w("$num 0 obj\n<</Length ${c.size}/Filter/FlateDecode>>\nstream\n")
            out.write(c)
            w("\nendstream\nendobj\n")
        }
        val fillerText = ("filler alpha beta gamma delta epsilon zeta eta theta " +
            "iota kappa lambda mu nu words here ").repeat(filler)
        // object layout: 1 catalog, 2 pages, 3 font, 4..3+n content streams,
        // 4+n..3+2n page dicts.
        w("%PDF-1.4\n")
        obj(1, "<</Type/Catalog/Pages 2 0 R>>")
        val kids = (0 until nPages).joinToString("") { "${4 + nPages + it} 0 R " }
        obj(2, "<</Type/Pages/Kids[$kids]/Count $nPages>>")
        obj(3, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>")
        for (i in 0 until nPages) {
            val marker = if (i + 1 == markerPage) " zebra unicorn token " else ""
            streamObj(4 + i, "BT /F1 12 Tf 72 720 Td (Page ${i + 1}:$marker$fillerText) Tj ET")
        }
        for (i in 0 until nPages) {
            obj(4 + nPages + i, "<</Type/Page/Parent 2 0 R/Contents ${4 + i} 0 R/" +
                "Resources<</Font<</F1 3 0 R>>>>>>")
        }
        w("trailer<</Root 1 0 R>>\n%%EOF")
        return out.toByteArray()
    }

    val N = 400
    val MARK = 350
    val bytes = buildPdf(N, MARK)
    println("pdf big: ${bytes.size} bytes, $N pages")
    System.gc(); Thread.sleep(80)
    val base = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    val t0 = System.currentTimeMillis()
    val pages = DocPdf.pages(bytes, 4_000_000)
    val elapsed = System.currentTimeMillis() - t0
    ck("parsed", pages != null)
    if (pages == null) { println("TestMain46 TOTAL: $pass PASS, $fail FAIL"); return }
    ck("page count", pages.size == N)
    ck("marker deep page", pages[MARK - 1].contains("zebra unicorn token"))
    ck("marker only on its page",
        pages.withIndex().none { it.index != MARK - 1 && it.value.contains("zebra unicorn") })
    System.gc(); Thread.sleep(80)
    val after = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    val growthMb = (after - base) / (1024.0 * 1024.0)
    println("pdf big: parse ${elapsed} ms, heap delta +${"%.1f".format(growthMb)} MB, " +
        "${pages.sumOf { it.length }} chars text")
    ck("heap growth bounded (64 MB)", growthMb < 64.0)
    ck("parse bounded (15 s)", elapsed < 15_000)

    // chunked, on-demand retrieval: a question matching only the deep page
    val whole = pages.filter { it.isNotBlank() }.joinToString("\n")
    ck("long doc enters RAG path", whole.length > RagKit.WHOLE_TEXT_MAX)
    val q = "what does the zebra unicorn token say"
    val sel = RagKit.selectPages(q, pages, N, false)
    ck("selectPages finds the marker page", sel != null && sel.contains(MARK))
    val ctx = RagKit.contextFor(q, whole, "big.pdf", false)
    ck("rag excerpt carries the marker", ctx != null && ctx.contains("zebra unicorn token"))

    // page cap: a 3100-page doc stops at DocPdf.MAX_PAGES instead of dying
    val over = DocPdf.pages(buildPdf(3100, 2000, filler = 1), 8_000_000)
    ck("over-cap doc still parses", over != null && over.size in 1..3000)
    println("pdf cap: ${over?.size} pages of 3100")

    println("TestMain46 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
