package bd.desertfox.lightchat

/** P2-6..13 Group J checks: DocxWriter esc control chars, the private-IP
 *  classifier ranges, ResponsesApi assistant parts + response.incomplete,
 *  WebSearch snippet binding + cleanUrl ampersands + cache-key chain
 *  fingerprint (code-inspected), and LanServer socket edges (lowercase
 *  bearer, chunked body, malformed messages array, null content). */
object TestMain42 {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        if (ok) { pass++; println("PASS " + name) }
        else { fail++; println("FAIL " + name + "  [" + detail + "]") }
    }

    fun v4(vararg b: Int) =
        java.net.Inet4Address.getByAddress(b.map { it.toByte() }.toByteArray())
    fun v6(vararg b: Int) =
        java.net.Inet6Address.getByAddress(b.map { it.toByte() }.toByteArray())

    /** Raw socket POST — full control over headers (chunked, bearer case). */
    fun rawPost(path: String, json: String, chunked: Boolean,
                auth: String = "Bearer lc-suite42"): Pair<Int, String> {
        val s = java.net.Socket("127.0.0.1", 8942)
        s.soTimeout = 10_000
        val os = s.getOutputStream()
        val head = StringBuilder("POST " + path + " HTTP/1.1\r\nHost: x\r\nAuthorization: " + auth + "\r\n")
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (chunked) {
            head.append("Transfer-Encoding: chunked\r\n\r\n")
            os.write(head.toString().toByteArray())
            val half = bytes.size / 2
            os.write((Integer.toHexString(half) + "\r\n").toByteArray())
            os.write(bytes, 0, half); os.write("\r\n".toByteArray())
            os.write((Integer.toHexString(bytes.size - half) + "\r\n").toByteArray())
            os.write(bytes, half, bytes.size - half); os.write("\r\n".toByteArray())
            os.write("0\r\n\r\n".toByteArray())
        } else {
            head.append("Content-Length: " + bytes.size + "\r\n\r\n")
            os.write(head.toString().toByteArray())
            os.write(bytes)
        }
        os.flush()
        val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
        s.close()
        val code = text.substringAfter(" ").substringBefore(" ").toIntOrNull() ?: 0
        return code to text
    }

    @JvmStatic fun main(args: Array<String>) {
        // ---- P2-6: esc strips XML-invalid controls, keeps tab/LF/CR
        ck("p2-6 control chars stripped",
            DocxWriter.esc("a\u0001b\u0007c") == "abc", DocxWriter.esc("a\u0001b\u0007c"))
        ck("p2-6 tab newline cr kept",
            DocxWriter.esc("a\tb\nc\rd") == "a\tb\nc\rd")
        ck("p2-6 fffe/ffff stripped",
            DocxWriter.esc("x\uFFFey\uFFFFz") == "xyz")
        ck("p2-6 normal escaping unchanged",
            DocxWriter.esc("a<b>&\"c") == "a&lt;b&gt;&amp;&quot;c",
            DocxWriter.esc("a<b>&\"c"))

        // ---- P2-8: classifier address table
        ck("p2-8 multicast private", ToolKit.isPrivateInet(v4(224, 0, 0, 1)))
        ck("p2-8 reserved private", ToolKit.isPrivateInet(v4(240, 0, 0, 1)))
        ck("p2-8 broadcast private", ToolKit.isPrivateInet(v4(255, 255, 255, 255)))
        ck("p2-8 public v4 not flagged", !ToolKit.isPrivateInet(v4(8, 8, 8, 8)))
        ck("p2-8 rfc1918 still flagged", ToolKit.isPrivateInet(v4(10, 1, 2, 3)))
        ck("p2-8 cgnat still flagged", ToolKit.isPrivateInet(v4(100, 64, 0, 1)))
        ck("p2-8 mapped private v4",
            ToolKit.isPrivateInet(v6(0,0,0,0,0,0,0,0,0,0,0xff,0xff,10,0,0,5)))
        ck("p2-8 mapped public v4",
            !ToolKit.isPrivateInet(v6(0,0,0,0,0,0,0,0,0,0,0xff,0xff,8,8,8,8)))
        ck("p2-8 ff-fe lookalike not mapped",
            !ToolKit.isPrivateInet(v6(0,0,0,0,0,0,0,0,0,0,0xff,0xfe,10,0,0,5)))
        ck("p2-8 nat64 embedded private",
            ToolKit.isPrivateInet(v6(0,0x64,0xff,0x9b,0,0,0,0,0,0,0,0,192,168,1,5)))
        ck("p2-8 nat64 embedded public",
            !ToolKit.isPrivateInet(v6(0,0x64,0xff,0x9b,0,0,0,0,0,0,0,0,8,8,8,8)))
        ck("p2-8 6to4 embedded private",
            ToolKit.isPrivateInet(v6(0x20,0x02,10,0,0,1,0,0,0,0,0,0,0,0,0,1)))
        ck("p2-8 6to4 embedded public",
            !ToolKit.isPrivateInet(v6(0x20,0x02,8,8,8,8,0,0,0,0,0,0,0,0,0,1)))
        ck("p2-8 ula still flagged", ToolKit.isPrivateInet(v6(0xfc,0,0,0,0,0,0,1,0,0,0,0,0,0,0,1)))
        ck("p2-8 v6 linklocal still flagged",
            ToolKit.isPrivateInet(v6(0xfe,0x80,0,0,0,0,0,1,0,0,0,0,0,0,0,1)))
        ck("p2-8 v6 multicast still flagged",
            ToolKit.isPrivateInet(v6(0xff,2,0,0,0,0,0,0,0,0,0,0,0,0,0,1)))
        // P2-14: 2001:db8::/32 documentation space is refused.
        ck("p2-8 documentation v6 flagged",
            ToolKit.isPrivateInet(v6(0x20,0x01,0x0d,0xb8,0,0,0,0,0,0,0,0,0,0,0,1)))
        ck("p2-8 public v6 not flagged",
            !ToolKit.isPrivateInet(v6(0x20,0x01,0x48,0x60,0x48,0x60,0,0,0,0,0,0,0,0,0x88,0x88)))

        // ---- P2-9: assistant parts -> output_text; incomplete is a failure
        val msgs = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "assistant")
                .put("content", org.json.JSONArray().put(
                    org.json.JSONObject().put("type", "text").put("text", "hi"))))
            .put(org.json.JSONObject().put("role", "user").put("content", "hello"))
        val body = ResponsesApi.buildBody("m", msgs)
        val blk0 = body.getJSONArray("input").getJSONObject(0)
            .getJSONArray("content").getJSONObject(0)
        val blk1 = body.getJSONArray("input").getJSONObject(1)
            .getJSONArray("content").getJSONObject(0)
        ck("p2-9 assistant parts emit output_text",
            blk0.optString("type") == "output_text", blk0.toString())
        ck("p2-9 user parts still input_text", blk1.optString("type") == "input_text")
        val inc = org.json.JSONObject("{\"type\":\"response.incomplete\"," +
            "\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}")
        ck("p2-9 incomplete counts as failure",
            ResponsesApi.failMsg(inc)?.contains("max_output_tokens") == true,
            ResponsesApi.failMsg(inc) ?: "null")
        ck("p2-9 completed still success", ResponsesApi.failMsg(
            org.json.JSONObject("{\"type\":\"response.completed\"}")) == null)

        // ---- P2-10: snippet binding + &amp; unescape
        val html = "<a class=\"result__a\" href=\"https://a.example/1\">One</a>" +
            "<a class=\"result__a\" href=\"https://b.example/2\">Two</a>" +
            "<a class=\"result__snippet\">Second snippet</a>"
        val rs = WebSearch.parse(html)
        ck("p2-10 two results parsed", rs.size == 2, rs.size.toString())
        ck("p2-10 missing snippet stays empty", rs[0].snippet == "", rs[0].snippet)
        ck("p2-10 snippet bound to its own result",
            rs[1].snippet == "Second snippet", rs[1].snippet)
        ck("p2-10 amp unescaped",
            WebSearch.cleanUrl("https://x.example/a?b=1&amp;c=2") == "https://x.example/a?b=1&c=2",
            WebSearch.cleanUrl("https://x.example/a?b=1&amp;c=2"))

        // ---- P2-7: textOf null content / openAiMessages malformed (reflection)
        val tm = LanServer.javaClass.getDeclaredMethod("textOf", org.json.JSONObject::class.java)
        tm.isAccessible = true
        val nul = org.json.JSONObject("{\"role\":\"user\",\"content\":null}")
        val nulOut = tm.invoke(LanServer, nul) as String
        ck("p2-7 null content not literal null", nulOut == "", nulOut)
        val strOut = tm.invoke(LanServer,
            org.json.JSONObject("{\"role\":\"user\",\"content\":\"hi\"}")) as String
        ck("p2-7 string content unchanged", strOut == "hi", strOut)
        val om = LanServer.javaClass.getDeclaredMethod("openAiMessages", org.json.JSONObject::class.java)
        om.isAccessible = true
        ck("p2-7 openAiMessages null on malformed",
            om.invoke(LanServer, org.json.JSONObject("{\"messages\":[\"x\"]}")) == null)
        val okMsgs = om.invoke(LanServer, org.json.JSONObject(
            "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")) as List<*>
        ck("p2-7 openAiMessages still parses good", okMsgs.size == 1, okMsgs.size.toString())

        // ---- P2-7: socket E2E — lowercase bearer, chunked body, malformed 400
        Store.providers.clear(); Store.stats.clear()
        val good = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk",
            mutableListOf("g1"))
        Store.providers.add(good)
        Store.settings.unifiedKey = "lc-suite42"
        Store.settings.defaultProviderId = "good"
        LanServer.port = 8942
        LanServer.start()
        Thread.sleep(300)
        val (cA, _) = rawPost("/v1/chat/completions",
            "{\"model\":\"good/g1\",\"messages\":[\"notanobject\"]}", false)
        ck("p2-7 malformed messages element is 400", cA == 400, "code=$cA")
        val (cB, bB) = rawPost("/v1/chat/completions",
            "{\"model\":\"good/g1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}",
            false, auth = "bearer lc-suite42")
        ck("p2-7 lowercase bearer accepted",
            cB == 200 && bB.contains("\"content\":\"hel\"") && bB.contains("\"content\":\"lo\"") &&
                bB.contains("[DONE]"), "code=$cB body=${bB.take(200)}")
        val (cC, bC) = rawPost("/v1/chat/completions",
            "{\"model\":\"good/g1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}",
            true)
        ck("p2-7 chunked body accepted",
            cC == 200 && bC.contains("\"content\":\"hel\"") && bC.contains("[DONE]"),
            "code=$cC body=${bC.take(200)}")
        LanServer.stop()
        Store.settings.unifiedKey = ""

        println("TestMain42 TOTAL: " + pass + " PASS, " + fail + " FAIL")
        if (fail > 0) kotlin.system.exitProcess(1)
    }
}
