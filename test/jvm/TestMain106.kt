package bd.desertfox.lightchat

import org.json.JSONArray
import java.io.File
import kotlin.system.exitProcess

/** TestMain106 — A31 r4 (Dec 16): buildContent drops reach the user,
 *  the attachment bound is aggregate per request (not per message),
 *  and buildContent is head-first prefix in attachment order. Drives
 *  the production buildContent/historyJson through the homeDir test
 *  seam with real files — the cap and the production home path were
 *  untested before. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun imgParts(arr: JSONArray): List<String> {
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") == "image_url")
                out.add(o.optJSONObject("image_url")?.optString("url") ?: "")
        }
        return out
    }
    val home = File.createTempFile("a31r4home", "").apply { delete(); mkdirs() }
    try {
        Attachments.homeOverride = home
        ChatClient.takeAttDropNote()

        // (1) attachment ORDER: a PDF's page rides at the PDF's own
        // position, before a later image — not after every image.
        File(home, "doc.pdf").writeBytes("not a real pdf".toByteArray())
        File(home, "doc_p1.jpg").writeBytes(ByteArray(300) { 'P'.code.toByte() })
        File(home, "pic.jpg").writeBytes(ByteArray(300) { 'I'.code.toByte() })
        val pdf = Att("a31r4pdf", "doc.pdf", "application/pdf", "doc.pdf", 14, "pdf")
        pdf.pagePaths.add("doc_p1.jpg")
        val pic = Att("a31r4pic", "pic.jpg", "image/jpeg", "pic.jpg", 300, "image")
        val arr1 = Attachments.buildContent(
            Msg("user", "look", 0L, 0, arrayListOf(pdf, pic), false))
        val parts1 = imgParts(arr1)
        val pageB64 = java.util.Base64.getEncoder()
            .encodeToString(ByteArray(300) { 'P'.code.toByte() })
        val picB64 = java.util.Base64.getEncoder()
            .encodeToString(ByteArray(300) { 'I'.code.toByte() })
        ck("a31r4 page before later image (attachment order)",
            parts1.size == 2 && parts1[0].endsWith(pageB64) &&
                parts1[1].endsWith(picB64), "parts=${parts1.size}")
        ck("a31r4 no drop, no user notice", ChatClient.takeAttDropNote().isEmpty())

        // (2) head-first PREFIX in buildContent: 5 MB fits, 2 MB would
        // overflow the 8 MB b64 budget, the small third image must NOT
        // jump ahead of the dropped second. Both drops reach the user.
        File(home, "big1.jpg").writeBytes(ByteArray(5_000_000))
        File(home, "big2.jpg").writeBytes(ByteArray(2_000_000))
        File(home, "small.jpg").writeBytes(ByteArray(100))
        val m2 = Msg("user", "pics", 0L, 0, arrayListOf(
            Att("a31r4b1", "big1.jpg", "image/jpeg", "big1.jpg", 5_000_000, "image"),
            Att("a31r4b2", "big2.jpg", "image/jpeg", "big2.jpg", 2_000_000, "image"),
            Att("a31r4sm", "small.jpg", "image/jpeg", "small.jpg", 100, "image")), false)
        val arr2 = Attachments.buildContent(m2)
        ck("a31r4 prefix sends only the first image",
            imgParts(arr2).size == 1, "parts=${imgParts(arr2).size}")
        ck("a31r4 model note names the drop",
            arr2.toString().contains("2 image(s)/page(s) were left out"))
        val note2 = ChatClient.takeAttDropNote()
        ck("a31r4 buildContent drop reaches the user",
            note2.startsWith("2 attachment(s) were too large"), note2)
        ck("a31r4 user notice consumed once",
            ChatClient.takeAttDropNote().isEmpty())

        // (3) aggregate per-request bound: three messages each carrying
        // a 3 MB image (4 MB wire) — per-message each fits, together
        // they are 12 MB. Newest two send, the oldest gives way, and
        // the drop is user-surfaced.
        // A large catalog window, so the char cap does not trim the
        // history first — the aggregate bound is what must bite (the
        // residue shape: ~24 MB on the wire under a large cap).
        CatalogSync.acceptCatalog(CatalogCore.Catalog(
            "v-test", System.currentTimeMillis(), 1, 1, listOf(
                CatalogCore.Entry("P", "Platform", "big-x", 10_000_000L,
                    true, true))))
        fun imgMsg(id: String, text: String) = Msg("user", text, 0L, 0,
            arrayListOf(Att(id, "$id.jpg", "image/jpeg", "$id.jpg",
                3_000_000, "image")), false)
        val hj = ChatClient.historyJson("", listOf(
            imgMsg("a31r4old", "oldest"),
            Msg("assistant", "ok", 0L, 0, arrayListOf(), false),
            imgMsg("a31r4mid", "middle"),
            Msg("assistant", "ok", 0L, 0, arrayListOf(), false),
            imgMsg("a31r4new", "newest")), modelId = "big-x").toString()
        val shapes = ChatClient.lastShapes().joinToString(" | ")
        ck("a31r4 aggregate drops the oldest image",
            hj.contains("left out of THIS request") &&
                shapes.contains("0 image part(s)"), shapes)
        ck("a31r4 aggregate keeps newest images",
            shapes.split("1 image part(s)").size - 1 == 2, shapes)
        val note3 = ChatClient.takeAttDropNote()
        ck("a31r4 aggregate drop reaches the user",
            note3.startsWith("1 attachment(s) were too large"), note3)

        // (4) a single message under the aggregate bound is untouched.
        val hj4 = ChatClient.historyJson("", listOf(
            imgMsg("a31r4one", "only")), modelId = "big-x").toString()
        ck("a31r4 single message untouched",
            !hj4.contains("left out of THIS request") &&
                ChatClient.takeAttDropNote().isEmpty())
    } catch (e: Throwable) {
        e.printStackTrace()
        fail++
    } finally {
        CatalogSync.acceptCatalog(null)
        Attachments.homeOverride = null
        ChatClient.takeAttDropNote()
        home.deleteRecursively()
    }
    println("TestMain106 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
