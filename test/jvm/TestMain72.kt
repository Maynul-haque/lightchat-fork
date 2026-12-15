package bd.desertfox.lightchat

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** P2-D regression tests: D22 hopGate uppercase scheme, D25 docx parts
 *  after document.xml still read, D31 tailRead bounded file reads. */
object TestMain72 {
    var total = 0
    var fails = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        total++
        if (ok) println("  ok   $name") else { fails++; println("  FAIL $name  $note") }
    }

    private fun docx(vararg entries: Pair<String, String>): ByteArray {
        val b = ByteArrayOutputStream()
        val z = ZipOutputStream(b)
        for ((name, xml) in entries) {
            z.putNextEntry(ZipEntry(name))
            z.write(xml.toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        z.close()
        return b.toByteArray()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // 1. D22: uppercase scheme is accepted, non-http(s) still refused
        run {
            val up = ToolKit.hopGate("HTTP://127.0.0.1:9/x")
            ck("hopGate accepts HTTP://", up.error?.startsWith("error: only http") != true,
                "error=" + up.error)
            val ups = ToolKit.hopGate("HTTPS://127.0.0.1:9/x")
            ck("hopGate accepts HTTPS://", ups.error?.startsWith("error: only http") != true,
                "error=" + ups.error)
            val bad = ToolKit.hopGate("ftp://127.0.0.1:9/x")
            ck("hopGate still refuses ftp://", bad.error?.startsWith("error: only http") == true,
                "error=" + bad.error)
        }

        // 2. D25: docx header/footer parts AFTER document.xml are still read
        run {
            val bytes = docx(
                "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>BodyText</w:t></w:r></w:p></w:body></w:document>",
                "word/header1.xml" to "<w:hdr><w:p><w:r><w:t>HeaderText</w:t></w:r></w:p></w:hdr>",
                "word/footer1.xml" to "<w:ftr><w:p><w:r><w:t>FooterText</w:t></w:r></w:p></w:ftr>")
            val out = DocText.extract("t.docx", bytes, 100_000)
            ck("docx body text present", out?.contains("BodyText") == true, "out=$out")
            ck("docx header after document.xml read", out?.contains("HeaderText") == true, "out=$out")
            ck("docx footer after document.xml read", out?.contains("FooterText") == true, "out=$out")
        }

        // 3. D31: Store.tailRead reads only the tail, whole file when smaller
        run {
            val f = File.createTempFile("t72", ".log")
            f.writeText("0123456789")
            ck("tailRead keeps the tail", Store.tailRead(f, 4) == "6789",
                "got=" + Store.tailRead(f, 4))
            ck("tailRead whole file when small", Store.tailRead(f, 100) == "0123456789")
            val e = File.createTempFile("t72e", ".log")
            e.writeText("")
            ck("tailRead empty file", Store.tailRead(e, 10) == "")
            f.delete(); e.delete()
        }

        println("TestMain72 TOTAL: " + total + " PASS " + (total - fails) + " FAIL " + fails)
        if (fails > 0) kotlin.system.exitProcess(1)
    }
}
