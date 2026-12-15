package bd.desertfox.lightchat

/** Muse re-verification Group A3 (Dec 15): P1-23 non-streaming tool-call
 *  validation, P1-32 redirect port isolation, P1-31 PDF page-image weight,
 *  P1-33 deepCopy keyCursor + lock, P1-36 structured query flatten. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL " + name) } }
    // 23: validTcs gates non-streaming tool_calls
    val good = org.json.JSONArray("[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{\\\"query\\\":\\\"x\\\"}\"}}]")
    ck("23a valid accepted", ChatClient.validTcs(good))
    val badArgs = org.json.JSONArray("[{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{\\\"query\\\":\"}}]")
    ck("23b malformed args refused", !ChatClient.validTcs(badArgs))
    val noFn = org.json.JSONArray("[{\"id\":\"c3\"}]")
    ck("23c missing function refused", !ChatClient.validTcs(noFn))
    val blankName = org.json.JSONArray("[{\"function\":{\"name\":\"\",\"arguments\":\"{}\"}}]")
    ck("23d blank name refused", !ChatClient.validTcs(blankName))
    val notObj = org.json.JSONArray("[\"plain\"]")
    ck("23e non-object entry refused", !ChatClient.validTcs(notObj))
    // 32: redirect port isolation
    val prev = okhttp3.Request.Builder().url("https://api.example.com:8443/v1/chat")
        .header("Authorization", "Bearer sk-test").header("X-Api-Key", "k1").build()
    val rSame = ChatClient.redirectRequest(prev, 302, "https://api.example.com:8443/v2/chat")!!
    ck("32a same host+port keeps auth", rSame.header("Authorization") == "Bearer sk-test")
    val rPort = ChatClient.redirectRequest(prev, 302, "https://api.example.com:9443/v1/chat")!!
    ck("32b other port drops auth", rPort.header("Authorization") == null && rPort.header("X-Api-Key") == null)
    val rDown = ChatClient.redirectRequest(prev, 302, "http://api.example.com:8443/v1/chat")!!
    ck("32c https->http drops too", rDown.header("Authorization") == null)
    // 31b: attWeight counts rendered PDF page images (each under the 3 MB cap)
    val f1 = java.io.File.createTempFile("att", ".pdf"); f1.writeBytes(ByteArray(1000))
    val f2 = java.io.File.createTempFile("pgx", ".png"); f2.writeBytes(ByteArray(5000))
    val plain = ChatClient.attWeight(Att("a2", "g.pdf", "application/pdf", f1.absolutePath, 1000, "pdf"))
    val withPages = Att("a1", "f.pdf", "application/pdf", f1.absolutePath, 1000, "pdf")
    withPages.pagePaths.add(f2.absolutePath)
    ck("31a page image counted", ChatClient.attWeight(withPages) > plain)
    ck("31b plain pdf unchanged", ChatClient.attWeight(Att("a3", "g.pdf", "application/pdf", f1.absolutePath, 1000, "pdf")) == plain)
    // 36: structured query args flatten instead of raw JSON interpolation
    ck("36a object flattened", ToolKit.flattenQuery(org.json.JSONObject("{\"q\":\"cats\"}")) == "cats")
    ck("36b array flattened", ToolKit.flattenQuery(org.json.JSONArray("[\"a\",\"b\"]")) == "a b")
    ck("36c string passthrough", ToolKit.flattenQuery("  x  ") == "x")
    ck("36d null is empty", ToolKit.flattenQuery(null) == "")
    // 33: deepCopy keeps keyCursorIdx and copies under the lock
    val p = Provider("p1", "N", "https://x", "enc1:a", ArrayList(listOf("m1")), true,
        HashSet(listOf("m1")), LinkedHashMap<String, String>(), "", 0)
    p.keyCursorIdx = 2
    p.keys.add("k1")
    val expKeys = p.keys.toList()
    val c = p.deepCopy()
    ck("33a keyCursorIdx copied", c.keyCursorIdx == 2)
    ck("33d keys copied", c.keys == expKeys)
    c.models.add("m2"); c.allowed.add("m2")
    ck("33b copy isolated", !p.models.contains("m2") && !p.allowed.contains("m2"))
    ck("33c headers copied", c.customHeaders.isEmpty() == p.customHeaders.isEmpty())
    println("TestMain76 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
