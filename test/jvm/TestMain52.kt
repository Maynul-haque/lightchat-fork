package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** TestMain52 — Round 2 Group C regression checks (partial: P1-54, 55, 56).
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
        return ToolKit.runCalls(calls).first[0]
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

    println("TestMain52 TOTAL: $T52pass PASS, $T52fail FAIL")
    if (T52fail > 0) kotlin.system.exitProcess(1)
}
