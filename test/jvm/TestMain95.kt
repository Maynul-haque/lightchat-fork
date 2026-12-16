package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** TestMain95 — exact-patch group 1 (Dec 16): B43 append
 *  fingerprint / LiveText, B51 docx wrapper parity + PDF mmap +
 *  buildContent pre-encode gate, C17 masking floors / JWT / bare
 *  Authorization / short configured secrets. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }



    // ---- B43: append fingerprint, final verify, LiveText snapshot.
    run {
        val inc = Markdown.IncrementalSplit()
        val head = "intro line\n"
        val body = "x".repeat(5000)
        val a = head + body + "\ntail A"
        val b1 = inc.blocks(a)
        ck("b43 first split tail", b1.last().text.toString().endsWith("tail A"))
        val snapText = b1.last().text!!
        val snapStr = snapText.toString()
        val grown = a + " more"
        val b2 = inc.blocks(grown)
        ck("b43 growth tail", b2.last().text.toString().endsWith("tail A more"))
        ck("b43 LiveText snapshot pinned", snapText.toString() == snapStr &&
            snapText.length == snapStr.length)
        // P2 part2 #12: equals is LiveText-to-LiveText only now (the old
        // String equality was asymmetric); hashCode stays String-equal.
        ck("b43 LiveText hash/equals",
            snapText.hashCode() == snapStr.hashCode() && snapText.toString() == snapStr)
        // Non-append edit: same head/tail windows, different middle,
        // slightly longer — windows alone would miss it; final must not.
        val edited = head + "y".repeat(5000) + "\ntail A more!"
        val b3 = inc.blocks(edited, final = true)
        ck("b43 final verify catches middle edit",
            b3.last().text.toString().contains("yyyy") &&
                !b3.last().text.toString().contains("xxxx"),
            b3.last().text.toString().take(80))
        // Equal-length non-append edit resplits.
        val inc2 = Markdown.IncrementalSplit()
        inc2.blocks("alpha beta gamma")
        val rb = inc2.blocks("alpha BETA gamma")
        ck("b43 equal-length edit resplits",
            rb.last().text.toString() == "alpha BETA gamma",
            rb.last().text.toString())
        // Fence tail is a LiveText too.
        val inc3 = Markdown.IncrementalSplit()
        val fb = inc3.blocks("```kt\nval a = 1\nval b = 2")
        ck("b43 fence live text", fb.last().code?.code.toString() == "val a = 1\nval b = 2",
            fb.last().code?.code.toString())
    }

    // ---- B51: docx stream wrapper parity (trim / empty-null / cap),
    // PDF mmap parity, buildContent oversized image refused pre-encode.
    run {
        fun docx(bodyXml: String, headerXml: String? = null): ByteArray {
            val bos = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bos).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
                z.write(bodyXml.toByteArray(Charsets.UTF_8)); z.closeEntry()
                if (headerXml != null) {
                    z.putNextEntry(java.util.zip.ZipEntry("word/header1.xml"))
                    z.write(headerXml.toByteArray(Charsets.UTF_8)); z.closeEntry()
                }
            }
            return bos.toByteArray()
        }
        val empty = docx("<w:p><w:t>   </w:t></w:p>")
        ck("b51 empty docx stream null",
            java.io.ByteArrayInputStream(empty).use { DocText.extractDocxStream(it, 1000) } == null)
        ck("b51 empty docx array null", DocText.extract("t.docx", empty, 1000) == null)
        val huge = docx("<w:p><w:t>" + "a".repeat(5000) + "</w:t></w:p>")
        val capped = java.io.ByteArrayInputStream(huge).use {
            DocText.extractDocxStream(it, 100) }
        ck("b51 stream hard cap", capped != null && capped.length == 100,
            "len=" + capped?.length)
        val withHeader = docx(
            "<w:p><w:t>" + "b".repeat(90) + "</w:t></w:p>",
            "<w:p><w:t>" + "h".repeat(90) + "</w:t></w:p>")
        val tailCapped = java.io.ByteArrayInputStream(withHeader).use {
            DocText.extractDocxStream(it, 100) }
        ck("b51 header tail within cap",
            tailCapped != null && tailCapped.length <= 100,
            "len=" + tailCapped?.length)
        ck("b51 stream == array",
            tailCapped == DocText.extract("t.docx", withHeader, 100))

        // Minimal one-page PDF: mmap parse == array parse.
        val content = "BT /F1 12 Tf 72 700 Td (Mmap page) Tj ET"
        val pdf = ("%PDF-1.4\n" +
            "1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n" +
            "2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj\n" +
            "3 0 obj <</Type/Page/Parent 2 0 R/Contents 6 0 R" +
            "/Resources<</Font<</F1 9 0 R>>>>>> endobj\n" +
            "9 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica" +
            "/Encoding/WinAnsiEncoding>> endobj\n" +
            "6 0 obj<</Length " + content.length + ">>stream\n" + content +
            "\nendstream endobj\n" +
            "trailer<</Root 1 0 R>>\n%%EOF").toByteArray(Charsets.ISO_8859_1)
        val pf = File.createTempFile("t93pdf", ".pdf")
        pf.writeBytes(pdf)
        val viaArr = DocText.extractPdfPages(pdf, 100_000)
        val viaMap = DocText.extractPdfPagesFile(pf, 100_000)
        ck("b51 pdf mmap == array",
            viaArr != null && viaArr == viaMap && viaMap[0].contains("Mmap page"),
            "arr=$viaArr map=$viaMap")
        ck("b51 pdf file text", DocText.extractPdfFile(pf, 100_000)
            ?.contains("Mmap page") == true)
        pf.delete()

        // buildContent: oversized image refused BEFORE encode.
        val home = java.nio.file.Files.createTempDirectory("t93b51").toFile()
        Attachments.homeOverride = home
        try {
            val big = File(home, "big.jpg")
            java.io.RandomAccessFile(big, "rw").use { it.setLength(7_000_000L) }
            val small = File(home, "small.jpg")
            small.writeBytes(ByteArray(300) { 7 })
            val before = Attachments.b64EncodeCount
            val mBig = Msg("user", "hi", 1L, 0,
                mutableListOf(Att("big", "big.jpg", "image/jpeg", "big.jpg", 7_000_000L, "image")))
            val arrBig = Attachments.buildContent(mBig)
            val bigStr = arrBig.toString()
            ck("b51 oversized refused pre-encode",
                Attachments.b64EncodeCount == before &&
                    !bigStr.contains("image_url") && bigStr.contains("left out"),
                "count=" + Attachments.b64EncodeCount + " before=" + before)
            val mSmall = Msg("user", "hi", 1L, 0,
                mutableListOf(Att("small", "small.jpg", "image/jpeg", "small.jpg", 300L, "image")))
            val arrSmall = Attachments.buildContent(mSmall)
            ck("b51 small image still sends",
                Attachments.b64EncodeCount == before + 1 &&
                    arrSmall.toString().contains("image_url"))
        } finally {
            Attachments.homeOverride = null
            home.deleteRecursively()
        }
    }

    // ---- C17: floors, structural chars, JWT shapes, bare Authorization,
    // short configured secrets, header-value parts.
    run {
        fun no(name: String, line: String, secret: String) {
            val r = TraceLog.redact(line)
            ck(name, !r.contains(secret), r)
        }
        no("c17 short secret=", "cfg secret=" + "abc12" + " end", "abc12")
        no("c17 structural before 6", "cfg secret=" + "ab" + "&x=1", "ab&")
        no("c17 short password", "login password=" + "pw1" + " end", "pw1")
        val dot = TraceLog.redact("login password=" + "abc123" + ". Next")
        ck("c17 password dot-suffix kept",
            !dot.contains("abc123") && dot.contains("[redacted]. Next"), dot)
        val comma = TraceLog.redact("form password=" + "abc12" + ", user=bob")
        ck("c17 password comma stops",
            !comma.contains("abc12") && comma.contains("user=bob"), comma)
        no("c17 short quoted json", "body \"password\": \"abc\" end", "\"abc\"")
        no("c17 short single-quoted", "body 'secret':'xy' end", "'xy'")
        no("c17 jwt 1-char segment", "auth eyJaa.b.c end", "eyJaa")
        no("c17 jwt 5 segments", "auth eyJaa.bb.cc.dd.ee end", "eyJaa")
        no("c17 jwt short head", "auth eyJx.yy end", "eyJx")
        no("c17 bare authorization", "hdr Authorization: abc123def456 end", "abc123def456")
        no("c17 authorization token scheme", "hdr Authorization: Token abc123def456 end", "abc123def456")
        no("c17 short bearer", "auth Bearer abc12 end", "abc12")
        no("c17 short api_key assign", "q api_key=" + "k9" + " end", "k9")
        val savedExa = Store.settings.searchExaKey
        try {
            Store.settings.searchExaKey = "z9"
            val r = TraceLog.redact("cfg z9 in line, az9b stays")
            ck("c17 short configured secret token-masked",
                !r.contains(" z9 ") && r.contains("az9b"), r)
            Store.providers.add(Provider("t93", "T93", "https://x/v1", "", ArrayList())
                .apply { customHeaders["Authorization"] = "Bearer HDRTOKEN123456" })
            no("c17 header value part masked", "sent HDRTOKEN123456 now", "HDRTOKEN123456")
        } finally {
            Store.settings.searchExaKey = savedExa
            Store.providers.clear()
        }
    }

    println("TestMain95 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
