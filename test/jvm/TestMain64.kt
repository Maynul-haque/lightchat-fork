package bd.desertfox.lightchat

import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/** Muse residual round, part A group 4: non-streaming Responses parse (A30),
 *  single-message attachment bound (A31), redirect downgrade secrets (A32),
 *  deep provider snapshots (A33), anywhere-code retryable (A34), incomplete
 *  no-text naming (A35), DDG caps/guards (A37). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // --- A34: retryable finds the first bare 3-digit code anywhere ---
    ck("a34 429 after prefix", Router.retryable("Error: 429 too many requests"))
    // Muse residual A34 (Dec 15): a mid-text bare number is prose, not a
    // status — it no longer classifies the message.
    ck("a34 404 mid-text not a code", !Router.retryable("hit 404 at /models"))
    ck("a34 401 anywhere is auth-skip", Router.retryable("server said 401 unauthorized"))
    ck("a34 200 is not retryable", !Router.retryable("200 ok"))
    ck("a34 no digits falls back", !Router.retryable("plain failure"))
    ck("a34 embedded digits ignored", !Router.retryable("model gpt-4-0613 rejected"))

    // --- A32: redirect downgrade strips secrets ---
    val req = Request.Builder().url("https://api.example.com/v1/chat")
        .header("Authorization", "Bearer sk-test").header("X-Custom", "v").build()
    val down = ChatClient.redirectRequest(req, 302, "http://api.example.com/v1/chat")
    ck("a32 https->http drops auth", down?.header("Authorization") == null &&
        down?.header("X-Custom") == null)
    val same = ChatClient.redirectRequest(req, 302, "https://api.example.com/v1/chat2")
    ck("a32 https->https same host keeps auth", same?.header("Authorization") == "Bearer sk-test")
    val cross = ChatClient.redirectRequest(req, 302, "https://evil.example.com/v1/chat")
    ck("a32 cross-host still drops", cross?.header("Authorization") == null)
    val downUrl = down?.url
    ck("a32 downgrade still follows", downUrl != null && downUrl.toString() ==
        "http://api.example.com/v1/chat")

    // --- A33: Provider.deepCopy is independent ---
    val p = Provider("pid", "P", "https://x", "")
    p.keys.add("k1"); p.keyLabels.add("lab"); p.syncKeyUsage()
    p.customHeaders["X-A"] = "b"; p.allowed.add("m"); p.models.add("m")
    p.dailyUsed = 3; p.dailyDay = "2026-12-15"; p.priority = 5
    val c = p.deepCopy()
    ck("a33 deepCopy fields", c.id == "pid" && c.name == "P" && c.keys == p.keys &&
        c.keyUsed == p.keyUsed && c.keyDay == p.keyDay && c.keyLabels == p.keyLabels &&
        c.customHeaders == p.customHeaders && c.allowed == p.allowed &&
        c.dailyUsed == 3 && c.priority == 5)
    c.name = "Z"; c.keys.add("k2"); c.customHeaders.clear()
    ck("a33 copy writes stay local", p.name == "P" && p.keys.size == 2 &&
        p.customHeaders["X-A"] == "b")

    // --- A33: deep snapshot copies ---
    Store.providers.add(p)
    val snap = Store.providersSnapshot(true)
    val snapP = snap.first { it.id == "pid" }
    p.name = "Q"
    ck("a33 deep snapshot frozen", snapP.name == "P")
    ck("a33 shallow snapshot live", Store.providersSnapshot().first { it.id == "pid" }.name == "Q")

    // --- A31: single oversized message bounds its attachment payload ---
    val dir = File("/tmp/t64atts"); dir.mkdirs()
    val atts = ArrayList<Att>()
    for (i in 0..2) {
        val f = File(dir, "a$i.bin")
        if (f.length() != 3_000_000L) {
            val buf = ByteArray(3_000_000)
            f.writeBytes(buf)
        }
        // binary atts with a non-doc extension — buildContent adds a text
        // note only, so the JVM run never touches the extraction / bitmap /
        // b64-cache paths (they need the app context).
        atts.add(Att("a$i", "a$i.bin", "application/octet-stream", f.absolutePath, 3_000_000L, "binary"))
    }
    val big = Msg("user", "hi", 1L, 0, atts)
    val arr = ChatClient.historyJson("sys", listOf(big), null, true, true, "", "no-such-model", false)
    val shape = ChatClient.lastShapes().joinToString(" | ") { it }
    ck("a31 atts bounded head-first", shape.contains("2 attachment(s)"), "shape=" + shape)
    ck("a31 attWeight helper", ChatClient.attWeight(atts[0]) == 3_000_000L * 4 / 3)

    // --- A37: parse caps and guards ---
    val sb60 = StringBuilder()
    for (i in 0 until 60)
        sb60.append("<a class=\"result__a\" href=\"https://e$i.com/x\">T$i</a>")
    val capped = WebSearch.parse(sb60.toString())
    ck("a37 link harvest capped", capped.size == WebSearch.MAX_RESULTS_PUBLIC, "size=" + capped.size)
    val gen = StringBuilder()
    for (i in 0 until 1000) gen.append("<a href=\"https://g$i.com/x\">G$i</a>")
    val genOut = WebSearch.parse(gen.toString())
    ck("a37 generic harvest capped", genOut.size in 1..WebSearch.MAX_RESULTS_PUBLIC, "size=" + genOut.size)
    ck("a37 no anchors -> empty", WebSearch.parse("<div>no links here</div>").isEmpty())

    // --- A30 support: completedText reads a /responses body ---
    val body = JSONObject().put("output", JSONArray()
        .put(JSONObject().put("type", "message").put("content", JSONArray()
            .put(JSONObject().put("type", "output_text").put("text", "hello")))))
    ck("a30 completedText body", ResponsesApi.completedText(body) == "hello")
    val ev = JSONObject().put("type", "response.completed")
        .put("response", body)
    ck("a30 completedText event", ResponsesApi.completedText(ev) == "hello")

    println("TOTAL: $total PASS, $fails FAIL")
    exitProcess(if (fails == 0) 0 else 1)
}
