package bd.desertfox.lightchat

import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** TestMain85 — Fo group-2 round (Dec 15): B43 the rewritten streaming
 *  scanner (one-line table hold, O(1) snapshots, settle paths, non-append
 *  fallback), B51 attachment memory (exact-size reads, chunked b64 invariants,
 *  streamed image import behind the same cap), B55 docx drain accounting
 *  (captured header parts now count into the cumulative drain budget). */
fun main() {
    var pass = 0
    var fail = 0
    fun check(name: String, cond: Boolean, note: String = "") {
        if (cond) pass++ else { fail++; println("FAIL " + name + " " + note) }
    }
    fun eqBlock(a: Markdown.Block?, b: Markdown.Block?): Boolean {
        if (a == null || b == null) return a === b
        if (a.text?.toString() != b.text?.toString()) return false
        if (a.code?.lang != b.code?.lang || a.code?.code?.toString() != b.code?.code?.toString()) return false
        if (a.table != b.table) return false
        if (a.img?.alt != b.img?.alt || a.img?.url != b.img?.url) return false
        if (a.fileUrl != b.fileUrl) return false
        return true
    }
    fun eq(list: List<Markdown.Block>, other: List<Markdown.Block>): Boolean =
        list.size == other.size && list.zip(other).all { (x, y) -> eqBlock(x, y) }

    // ---- B43-a: adversarial table/fence/mix streams; incremental == split
    // at EVERY step (the rewritten scanner's hold/settle paths must land
    // exactly where splitStarts' one-line lookahead does).
    run {
        val streams = listOf(
            // table resolves only when a data row arrives
            listOf("|h1|h2|\n", "|-|-|\n", "|r1|r2|\n", "tail\n"),
            // header held across an append boundary (no trailing newline yet)
            listOf("before\n", "|a|b|", "\n|-|-|\n", "|1|2|\n", "after\n"),
            // loose separator (missing leading/trailing pipes)
            listOf("x\n", "a|b\n", "---|---\n", "p|q\n", "z\n"),
            // rejected table falls back to text
            listOf("a|b\n", "notasep\n", "more\n"),
            // header, then a fence opens: held line settles into the text block
            listOf("t1|t2\n", "```js\n", "var a = 1\n", "```\n", "end\n"),
            // image line closes a held line
            listOf("k|l\n", "![i](https://e.io/i.png)\n", "done\n"),
            // two held lines in a row
            listOf("a|b\n", "c|d\n", "e|f\n"),
            // unclosed fence with a table before it
            listOf("|h1|h2|\n", "|-|-|\n", "```py\n", "x = 1\n"),
            // text, table, text, table
            listOf("p1\n", "|a|b|\n", "|-|-|\n", "|1|2|\n", "p2\n", "|c|d|\n", "|-|-|\n", "|3|4|\n")
        )
        var bad = 0
        for ((si, chunks) in streams.withIndex()) {
            val inc = Markdown.IncrementalSplit()
            var content = ""
            for (step in chunks.indices) {
                content += chunks[step]
                val got = inc.blocks(content)
                val want = Markdown.split(content)
                if (!eq(got, want)) { bad++; println("  b43-a stream $si step $step: " + content.replace("\n", "\\n")) }
            }
        }
        check("b43-a adversarial streams equal split (" + streams.size + " x steps)", bad == 0, "bad=$bad")
    }

    // ---- B43-b: bounded work — a long reply streamed in many small chunks
    // must finish in bounded time (the old tail-rescan was O(n^2)) and the
    // final block list must still equal split().
    run {
        val inc = Markdown.IncrementalSplit()
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        var mism = 0
        for (i in 0 until 400) {
            sb.append("para line ").append(i).append(" ").append("word ".repeat(550)).append("\n\n")
            val content = sb.toString()
            if (i % 25 == 24 && !eq(inc.blocks(content), Markdown.split(content))) mism++
        }
        val last = sb.toString()
        val okFinal = eq(inc.blocks(last), Markdown.split(last))
        val ms = System.currentTimeMillis() - t0
        check("b43-b 1.1MB stream bounded + correct", ms < 15000 && mism == 0 && okFinal, "ms=$ms mism=$mism")
        // repeated no-op calls are O(1) snapshot reads
        val t1 = System.currentTimeMillis()
        repeat(200) { inc.blocks(last) }
        val ms1 = System.currentTimeMillis() - t1
        check("b43-c no-op repaints cheap", ms1 < 2000, "ms=$ms1")
    }

    // ---- B43-d: non-append edit (retry tail) over table content
    run {
        val inc = Markdown.IncrementalSplit()
        inc.blocks("|h1|h2|\n|-|-|\n|r1|r2|\nlong tail text\n")
        val edited = "|h1|h2|\n|-|-|\n|r1|r2|\nX"
        check("b43-d table edit fallback", eq(inc.blocks(edited), Markdown.split(edited)))
    }

    // ---- B51-a: readFileExact is exact-size and null-safe
    run {
        val f = File.createTempFile("b51", ".bin")
        val raw = ByteArray(100_000) { (it * 31 + 7).toByte() }
        f.writeBytes(raw)
        check("b51-a exact read round-trip", Attachments.readFileExact(f)?.contentEquals(raw) == true)
        val e = File.createTempFile("b51e", ".bin")
        e.writeBytes(ByteArray(0))
        check("b51-a empty file empty array", Attachments.readFileExact(e)?.size == 0)
        check("b51-a missing file null", Attachments.readFileExact(File("/tmp/b51-nope-$$.bin")) == null)
        f.delete(); e.delete()
    }

    // ---- B51-b: the chunked B64 encode equals the whole-input encode at
    // the 9216-byte boundary (padding only on the final chunk), and the
    // exact-size buffer formula never under-sizes.
    run {
        val rnd = java.util.Random(85L)
        var bad = 0
        for (extra in intArrayOf(0, 1, 2, 9215, 9216, 9217, 18432, 18433)) {
            val n = 2 * 9216 + extra
            val data = ByteArray(n); rnd.nextBytes(data)
            val whole = B64.encode(data)
            var sb = StringBuilder()
            var off = 0
            while (off < n) {
                val len = minOf(9216, n - off)
                val chunk = data.copyOfRange(off, off + len)
                sb.append(B64.encode(chunk))
                off += len
            }
            if (whole != sb.toString()) bad++
            // buffer formula: ((len+2)/3*4)+16 >= encoded length
            val fit = ((n.toLong() + 2L) / 3L * 4L).toInt() + 16 >= whole.length
            if (!fit) bad++
        }
        check("b51-b chunked b64 == whole + buffer fits", bad == 0, "bad=$bad")
    }

    // ---- B51-c: the pre-encode gate refuses by file size BEFORE any
    // encode — an image whose base64 would overflow the remaining 8 MB
    // wire budget is dropped without reading or encoding it, and a file
    // that exactly fits is never refused.
    run {
        // 5,000,000 bytes -> 6,666,668 b64 chars, fits
        check("b51-c mid file fits", !Attachments.b64OverBudget(5_000_000L, 0L))
        // 6,000,000 bytes -> exactly 8,000,000 b64 chars, NOT over
        check("b51-c exactly-8MB fits", !Attachments.b64OverBudget(6_000_000L, 0L))
        // one byte more -> 8,000,004 chars, over
        check("b51-c one-byte-over gated", Attachments.b64OverBudget(6_000_001L, 0L))
        // remaining budget respected: 7 MB used + 2 MB file -> 9.67 MB, over
        check("b51-c remaining budget respected", Attachments.b64OverBudget(2_000_000L, 7_000_000L))
        // 7 MB used + a file that still fits
        check("b51-c remaining budget fits", !Attachments.b64OverBudget(700_000L, 7_000_000L))
        // a missing/unstatable file (len 0) is never gated — the encode
        // path keeps reporting it as before
        check("b51-c zero-len never gated", !Attachments.b64OverBudget(0L, 0L))
        // the length formula matches the encoder's output exactly at the
        // chunk boundary too (padding only on the tail)
        check("b51-c formula matches encoder", Attachments.b64LenFor(9217L) == 12292L &&
            Attachments.b64LenFor(9216L) == 12288L && Attachments.b64LenFor(1L) == 4L)
    }

    // ---- B51-d: the DOCX streaming twin parses the same text as the
    // array path — a DOCX on disk is read through the zip stream without
    // materializing the file's own bytes, caps identical.
    run {
        val bos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bos).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
            z.write(("<w:document><w:body><w:p><w:r><w:t>stream twin hello</w:t></w:r></w:p>" +
                "</w:body></w:document>").toByteArray())
            z.closeEntry()
        }
        val f = File.createTempFile("b51d", ".docx")
        f.writeBytes(bos.toByteArray())
        val viaArr = DocText.extract("t.docx", bos.toByteArray(), 500_000)
        val viaStream = java.io.FileInputStream(f).use { DocText.extractDocxStream(it, 500_000) }
        check("b51-d docx stream == array", viaArr != null && viaArr == viaStream &&
            viaArr!!.contains("stream twin hello"))
        // a second streamed entry with a big drain still caps identically
        val f2 = File.createTempFile("b51d2", ".docx")
        val bos2 = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bos2).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
            z.write(ByteArray(2_000_000))  // zip-bomb-shaped body
            z.closeEntry()
        }
        f2.writeBytes(bos2.toByteArray())
        val cappedArr = DocText.extract("t2.docx", bos2.toByteArray(), 500_000)
        val cappedStream = java.io.FileInputStream(f2).use { DocText.extractDocxStream(it, 500_000) }
        check("b51-d stream caps like array", cappedArr == cappedStream)
        f.delete(); f2.delete()
    }

    // ---- B55: captured header/footer parts count into the cumulative drain
    // budget — the first 512 KB of each captured part used to sit outside
    // the accounting, so a docx with many large header parts burned
    // unbounded decompression CPU before the drain loop ever saw them.
    run {
        val saved = DocText.DRAIN_TOTAL_CAP_BYTES
        try {
            fun docx(headerLen: Int): ByteArray {
                val bos = ByteArrayOutputStream()
                ZipOutputStream(bos).use { z ->
                    z.putNextEntry(ZipEntry("[Content_Types].xml"))
                    z.write(("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                        "<Default Extension=\"xml\" ContentType=\"application/xml\"/></Types>").toByteArray())
                    z.closeEntry()
                    z.putNextEntry(ZipEntry("word/document.xml"))
                    z.write(("<w:document xmlns:w=\"w\"><w:body><w:p><w:r><w:t>body text</w:t></w:r></w:p></w:body></w:document>").toByteArray())
                    z.closeEntry()
                    z.putNextEntry(ZipEntry("word/header1.xml"))
                    z.write(("<w:hdr xmlns:w=\"w\"><w:p><w:r><w:t>" + "a".repeat(headerLen) + "</w:t></w:r></w:p></w:hdr>").toByteArray())
                    z.closeEntry()
                }
                return bos.toByteArray()
            }
            val zip = docx(512 * 1024)
            DocText.DRAIN_TOTAL_CAP_BYTES = 200_000L
            val capped = DocText.extract("b55.docx", zip, 4_000_000)
            check("b55-a capture read counts into drain budget", capped == null,
                "got=" + (capped?.length ?: -1))
            DocText.DRAIN_TOTAL_CAP_BYTES = saved
            val open = DocText.extract("b55.docx", zip, 4_000_000)
            check("b55-b same docx extracts under the normal budget", open != null && open!!.contains("body text"),
                "got=" + (open?.take(40) ?: "null"))
            val small = DocText.extract("b55c.docx", docx(64), 4_000_000)
            check("b55-c small docx still extracts", small != null && small!!.contains("body text"),
                "got=" + (small?.take(40) ?: "null"))
        } finally {
            DocText.DRAIN_TOTAL_CAP_BYTES = saved
        }
    }

    println("TestMain85: $pass passed, $fail failed")
    exitProcess(if (fail == 0) 0 else 1)
}
