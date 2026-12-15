package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** Muse residual group-5: items 55/72/76/77/79 + the ModelsActivity row flags.
 *  55 cumulative drain budget, 72 denied calls count + gate shape, 76 bare-404
 *  staleness, 77 LAN host check, 79 timeout cancel hook, 69 provider row live. */

private var t65pass = 0
private var t65fail = 0
private fun ck(c: Boolean, m: String) {
    if (c) t65pass++ else { t65fail++; println("FAIL " + m) }
}

fun main() {
    // ---- item 77: isLanHost — prefix matches must not pass
    ck(ToolKit.isLanHost("192.168.1.5"), "lan 192.168.1.5")
    ck(!ToolKit.isLanHost("192.168.evil.com"), "NOT lan 192.168.evil.com")
    ck(ToolKit.isLanHost("10.0.0.1"), "lan 10.0.0.1")
    ck(ToolKit.isLanHost("172.16.5.1"), "lan 172.16.5.1")
    ck(ToolKit.isLanHost("172.31.255.1"), "lan 172.31.255.1")
    ck(!ToolKit.isLanHost("172.32.0.1"), "NOT lan 172.32.0.1")
    ck(ToolKit.isLanHost("localhost"), "lan localhost")
    ck(ToolKit.isLanHost("127.0.0.1"), "lan 127.0.0.1")
    ck(!ToolKit.isLanHost("example.com"), "NOT lan example.com")
    ck(!ToolKit.isLanHost("999.1.1.1"), "NOT lan 999.1.1.1")
    ck(!ToolKit.isLanHost("10.0.0"), "NOT lan 3-part")

    // ---- item 76: stale404 — bare 404 never retries, header echo blocks
    ck(McpKit.stale404(404, "HTTP 404: session expired", "", "s1"), "404 + session body -> stale")
    ck(!McpKit.stale404(404, "HTTP 404: not found", "", "s1"), "bare 404 -> NOT stale")
    ck(!McpKit.stale404(404, "HTTP 404: session expired", "s1", "s1"), "header echoes session -> NOT stale")
    ck(!McpKit.stale404(500, "session gone", "", "s1"), "non-404 -> NOT stale")

    // ---- item 72: a DENIED call counts toward the round cap
    var gateAsked = 0
    val gate = ToolKit.ApprovalGate { _, _ -> gateAsked++; false }
    val calls = JSONArray()
    repeat(12) {
        calls.put(JSONObject().put("function", JSONObject()
            .put("name", "save_memory")
            .put("arguments", """{"fact":"m"}""")))
    }
    val ctx = ToolKit.ToolCtx(saveMemory = { false })
    val (results, _) = ToolKit.runCalls(calls, HashMap(), ctx, gate)
    ck(gateAsked == ToolKit.MAX_CALLS_PER_ROUND,
        "denied calls count: gate asked " + gateAsked + " times")
    ck(results.size == 12, "results stay aligned with calls")
    ck(results[11].contains("skipped"), "past-cap call skipped, not gated")

    // ---- item 79: a timed-out tool call fires its cancel hook
    var cancelled = false
    val out = ToolKit.withTimeout(100, onCancel = { cancelled = true }) {
        Thread.sleep(600); "late"
    }
    ck(out.contains("timed out"), "withTimeout reports the timeout")
    ck(cancelled, "onCancel fired for the orphan")

    // ---- item 55: the cumulative drain budget fails extraction cleanly
    val bos = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(bos).use { z ->
        z.putNextEntry(java.util.zip.ZipEntry("zz.bin"))
        z.write(ByteArray(4096)); z.closeEntry()
        z.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
        z.write("<w:document><w:body><w:p><w:r><w:t>hello drain</w:t></w:r></w:p></w:body></w:document>"
            .toByteArray()); z.closeEntry()
    }
    val bytes = bos.toByteArray()
    DocText.DRAIN_TOTAL_CAP_BYTES = 1024
    val over = DocText.extract("t.docx", bytes)
    DocText.DRAIN_TOTAL_CAP_BYTES = 128L * 1024 * 1024
    ck(over == null, "cumulative drain over budget fails cleanly")
    val ok = DocText.extract("t.docx", bytes)
    ck(ok != null && ok!!.contains("hello drain"), "normal docx still extracts")

    // ---- item 78: the search cap clears the chat cap
    ck(Attachments.SEARCH_DOC_TEXT_CAP > Attachments.TEXT_CAP,
        "search doc cap above the chat-context cap")

    println("TestMain65 TOTAL: " + t65pass + " PASS, " + t65fail + " FAIL")
    if (t65fail > 0) exitProcess(1)
}
