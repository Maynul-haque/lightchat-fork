package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** C5-big backup refactor regression tests (cluster-2c):
 *  pagePaths collected + pruned, no silent skips on export,
 *  stale same-name restore replaces, chunked base64 encode. */
object TestMain71 {
    var total = 0
    var fails = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        total++
        if (ok) println("  ok   $name") else { fails++; println("  FAIL $name  $note") }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // 1. collectAtts gathers pagePaths refs alongside the att path
        run {
            val home = java.nio.file.Files.createTempDirectory("t71a").toFile()
            File(home, "doc.pdf").writeBytes(ByteArray(10))
            File(home, "doc-p1.png").writeBytes(ByteArray(20))
            File(home, "doc-p2.png").writeBytes(ByteArray(30))
            val chats = JSONArray().put(JSONObject().put("messages", JSONArray().put(
                JSONObject().put("atts", JSONArray().put(
                    JSONObject().put("path", "doc.pdf")
                        .put("pages", JSONArray().put("doc-p1.png").put("doc-p2.png")))))))
            val (out, skipped) = Backup.collectAtts(chats, home)
            val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
            ck("collect carries page image files",
                paths.containsAll(listOf("doc.pdf", "doc-p1.png", "doc-p2.png")) &&
                    out.length() == 3, "paths=$paths")
            ck("pages collect has no skips", skipped == 0, "skipped=$skipped")
            home.deleteRecursively()
        }

        // 2. chunked encode equals whole-file encode across a chunk boundary
        run {
            val home = java.nio.file.Files.createTempDirectory("t71b").toFile()
            // 20000 bytes = chunks 9216 + 9216 + 1568 (mid-stream + tail)
            val raw = ByteArray(20000) { (it % 251).toByte() }
            File(home, "big.bin").writeBytes(raw)
            val chats = JSONArray().put(JSONObject().put("messages", JSONArray().put(
                JSONObject().put("atts", JSONArray().put(JSONObject().put("path", "big.bin"))))))
            val (out, _) = Backup.collectAtts(chats, home)
            val b = out.getJSONObject(0).optString("b")
            ck("chunked encode matches whole-file base64",
                b == java.util.Base64.getEncoder().encodeToString(raw), "len=${b.length}")
            ck("chunked payload decodes back byte-exact",
                java.util.Base64.getDecoder().decode(b).contentEquals(raw))
            home.deleteRecursively()
        }

        // 3. export skip detail: missing named in the detail list
        run {
            val home = java.nio.file.Files.createTempDirectory("t71c").toFile()
            File(home, "here.png").writeBytes(ByteArray(5))
            val chats = JSONArray().put(JSONObject().put("messages", JSONArray().put(
                JSONObject().put("atts", JSONArray().put(
                    JSONObject().put("path", "here.png"))
                        .put(JSONObject().put("path", "gone.png"))))))
            val det = ArrayList<String>()
            Backup.collectAtts(chats, home, detail = det)
            ck("missing skip is named in the detail",
                det.any { it.contains("gone.png") && it.contains("missing") }, "det=$det")
            home.deleteRecursively()
        }

        // 4. restore replaces a stale same-name file of a different size
        run {
            val home = java.nio.file.Files.createTempDirectory("t71d").toFile()
            File(home, "stale.png").writeText("SHORT")          // 5 bytes
            val payload = java.util.Base64.getEncoder().encodeToString(
                "MUCH LONGER CONTENT".toByteArray())            // 20 bytes
            val j = JSONObject().put("atts", JSONArray()
                .put(JSONObject().put("p", "stale.png").put("b", payload)))
            val (n, sk) = Backup.restoreAttFiles(j, home)
            ck("stale same-name file is replaced",
                n == 1 && File(home, "stale.png").readText() == "MUCH LONGER CONTENT",
                "n=$n sk=$sk")
            ck("replacement is not a skip", sk == 0, "sk=$sk")
            // equal size stays untouched
            home.deleteRecursively()
            val home2 = java.nio.file.Files.createTempDirectory("t71e").toFile()
            File(home2, "same.png").writeText("HELLO")
            val p2 = java.util.Base64.getEncoder().encodeToString("HELLO".toByteArray())
            val (n2, sk2) = Backup.restoreAttFiles(
                JSONObject().put("atts", JSONArray().put(
                    JSONObject().put("p", "same.png").put("b", p2))), home2)
            // Muse residual C5 r2 (Dec 15): the equal-size early-continue is
            // gone — the backup's bytes are written every time (content
            // identical here, so the file text is unchanged; the rewrite is
            // the point: a same-size STALE file can no longer win).
            ck("equal-size existing file is rewritten from the backup",
                n2 == 1 && sk2 == 0 && File(home2, "same.png").readText() == "HELLO",
                "n2=$n2 sk2=$sk2")
            home2.deleteRecursively()
        }

        // 5. pruneMissingAtts drops stale page refs, keeps the att itself
        run {
            val home = java.nio.file.Files.createTempDirectory("t71f").toFile()
            File(home, "doc.pdf").writeBytes(byteArrayOf(1))
            File(home, "pg-ok.png").writeBytes(byteArrayOf(2))
            val a = Att("a1", "doc.pdf", "application/pdf", "doc.pdf", 1, "pdf")
            a.pagePaths.add("pg-ok.png")
            a.pagePaths.add("pg-gone.png")
            val conv = Conversation("c1", "T", "p", "m", 0L, 0L, mutableListOf(), "", false)
            conv.messages.add(Msg("user", "hi", 0L, 0, mutableListOf(a)))
            val dropped = Backup.pruneMissingAtts(listOf(conv), home)
            ck("prune drops the stale page ref only",
                dropped == 1 && a.pagePaths == mutableListOf("pg-ok.png") &&
                    conv.messages[0].atts.size == 1,
                "dropped=$dropped pages=" + a.pagePaths)
            home.deleteRecursively()
        }

        println("TestMain71 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
        if (fails > 0) kotlin.system.exitProcess(1)
    }
}
