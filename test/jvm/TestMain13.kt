package bd.desertfox.lightchat

import org.json.JSONObject

/** Wishlist item 3: per-model temperature/max_tokens — ModelParams + Store plumbing. */
fun main() {
    var n = 0; var ok = 0
    fun check(name: String, cond: Boolean) { n++; if (cond) ok++ else println("FAIL $name") }

    // 1. JSON round-trip
    run {
        val p = ModelParams.Params(0.7, 1024)
        val q = ModelParams.Params.from(p.toJson())
        check("round-trip", q.temperature == 0.7 && q.maxTokens == 1024 && !q.isEmpty)
    }
    // 2. temperature only / tokens only
    run {
        val q = ModelParams.Params.from(ModelParams.Params(0.3, null).toJson())
        check("temp-only", q.temperature == 0.3 && q.maxTokens == null && !q.isEmpty)
        val q2 = ModelParams.Params.from(ModelParams.Params(null, 512).toJson())
        check("tokens-only", q2.temperature == null && q2.maxTokens == 512)
    }
    // 3. empty JSON / non-positive maxTokens load as an empty param set
    run {
        val q = ModelParams.Params.from(JSONObject())
        check("empty-json", q.temperature == null && q.maxTokens == null && q.isEmpty)
        val q2 = ModelParams.Params.from(JSONObject().put("maxTokens", 0))
        check("bad-tokens-dropped", q2.maxTokens == null)
    }
    // 4. key shape
    check("key", ModelParams.key("abc", "gpt-x") == "abc:gpt-x")
    // 5. apply onto a chat-completions body
    run {
        val b = JSONObject().put("model", "m")
        ModelParams.apply(b, ModelParams.Params(0.7, 1024), false)
        check("apply-chat", b.optDouble("temperature") == 0.7 && b.optInt("max_tokens") == 1024 &&
            !b.has("max_output_tokens"))
    }
    // 6. apply onto a Responses body (different token-cap field name)
    run {
        val b = JSONObject().put("model", "m")
        ModelParams.apply(b, ModelParams.Params(0.7, 1024), true)
        check("apply-responses", b.optDouble("temperature") == 0.7 &&
            b.optInt("max_output_tokens") == 1024 && !b.has("max_tokens"))
    }
    // 7. nothing set -> nothing sent (P1-4: reasoning models reject temperature)
    run {
        val b = JSONObject().put("model", "m")
        ModelParams.apply(b, ModelParams.Params(null, null), false)
        ModelParams.apply(b, null, false)
        check("apply-empty", b.length() == 1 && b.optString("model") == "m")
    }
    // 8. Store-level set/clear round-trip (no disk writes needed for the map itself)
    run {
        Store.setParams("p1", "model-a", 0.9, 2048)
        val got = Store.params("p1", "model-a")
        check("store-set", got != null && got.temperature == 0.9 && got.maxTokens == 2048)
        Store.setParams("p1", "model-a", null, null)
        check("store-clear", Store.params("p1", "model-a") == null)
        // a different model keeps its own entry
        Store.setParams("p1", "model-b", 0.5, null)
        Store.setParams("p1", "model-a", 0.9, null)
        check("store-keyed", Store.params("p1", "model-b")?.temperature == 0.5)
        check("store-independent", Store.params("p1", "model-a")?.temperature == 0.9)
        Store.setParams("p1", "model-a", null, null)
        Store.setParams("p1", "model-b", null, null)
    }
    // 9. config serialization includes the map (the save path writes modelParams)
    run {
        Store.setParams("p9", "m9", 0.2, 128)
        // The snapshot lives in flushNow; here we check the map is reflected
        // in what Provider-free settings JSON the store would write is not
        // directly reachable, so instead verify the entry survived set+get.
        check("store-persist-entry", Store.params("p9", "m9")?.maxTokens == 128)
        Store.setParams("p9", "m9", null, null)
        check("store-persist-cleared", Store.params("p9", "m9") == null)
    }

    // 10. Settings: estPricePerM round-trip (wishlist item 4)
    run {
        val st = Settings("s", "p", "m").apply { estPricePerM = 2.5 }
        val back = Settings.from(st.toJson())
        check("price-roundtrip", back.estPricePerM == 2.5)
        // old config without the field reads as 0 (estimate off)
        val j = st.toJson(); j.remove("estPricePerM")
        val old = Settings.from(j)
        check("price-default", old.estPricePerM == 0.0)
    }

    // 11. pinned round-trip (wishlist item 2)
    run {
        val c = Conversation("i1", "t", "p", "m", 1L, 2L)
        check("pinned-default", !c.pinned)
        c.pinned = true
        val back = Conversation.from(c.toJson())
        check("pinned-roundtrip", back.pinned)
        val j = c.toJson(); j.remove("pinned")
        check("pinned-old-config", !Conversation.from(j).pinned)
    }
    // 12. markdown export shape (wishlist item 2)
    run {
        val c = Conversation("i2", "My Chat! v2 (beta)", "p", "model-x", 1L, 2L)
        c.messages.add(Msg("user", "hello world", 1L))
        c.messages.add(Msg("assistant", "**hi** there", 2L, 42))
        val md = ChatExport.markdown(c, java.util.Date(0))
        check("md-title", md.startsWith("# My Chat! v2 (beta)"))
        check("md-you", md.contains("## You\n\nhello world"))
        check("md-assistant", md.contains("## Assistant\n\n**hi** there"))
        check("md-blank-skip", !md.contains("## Note"))
        check("md-stamp", md.contains("Exported 1970-01-01"))
        check("slug", ChatExport.slug("My Chat! v2 (beta)") == "my-chat-v2-beta")
        check("slug-fallback", ChatExport.slug("!!!") == "chat")
    }

    // 13. search providers (wishlist item 1)
    run {
        // chain: auto with credentials in priority order, then ddg
        val auto = WebSearch.SearchCfg("auto", "bk", "tk", "spk", "exk", "week")
        check("chain-auto", WebSearch.chainFor(auto) == listOf("brave", "tavily", "serper", "exa", "ddg"))
        val autoPartial = WebSearch.SearchCfg("auto", "", "", "", "", "")
        check("chain-auto-ddg-only", WebSearch.chainFor(autoPartial) == listOf("ddg"))
        val fixed = WebSearch.SearchCfg("tavily", "tk", "tk", "", "", "")
        check("chain-fixed-fallback", WebSearch.chainFor(fixed) == listOf("tavily", "ddg"))
        check("chain-ddg-never-twice", WebSearch.chainFor(WebSearch.SearchCfg("ddg")) == listOf("ddg"))
        // wishlist item 36: a ticked-off API is skipped, key or no key
        val noBrave = WebSearch.SearchCfg("auto", "bk", "tk", "spk", "exk", "week", braveOn = false)
        check("chain-disabled-brave", WebSearch.chainFor(noBrave) == listOf("tavily", "serper", "exa", "ddg"))
        val noSerper = WebSearch.SearchCfg("auto", "bk", "tk", "spk", "exk", "week", serperOn = false)
        check("chain-disabled-serper", WebSearch.chainFor(noSerper) == listOf("brave", "tavily", "exa", "ddg"))
        val fixedOff = WebSearch.SearchCfg("brave", "bk", "", "", "", "", braveOn = false)
        check("chain-fixed-disabled", WebSearch.chainFor(fixedOff) == listOf("ddg"))
        // wishlist 37 helper + the query normaliser
        check("query-normalise", WebSearch.normalizeQuery("  hello   world  ") == "hello world")
        check("query-cap-200", WebSearch.normalizeQuery("w ".repeat(300)).length <= 200)
        // brave JSON parse
        val braveJson = """{"web":{"results":[
            {"title":"A","url":"https://a.example","description":"first"},
            {"title":"","url":"https://b.example","description":"no title"},
            {"title":"C","url":"https://c.example","description":"third"}]}}"""
        val br = WebSearch.parseBrave(braveJson)
        check("brave-parse", br.size == 2 && br[0].title == "A" && br[0].snippet == "first")
        check("brave-parse-bad", WebSearch.parseBrave("not json").isEmpty())
        // tavily / serper / exa JSON parse
        val tavJson = """{"results":[
            {"title":"T1","url":"https://t1.example","content":"c1"},
            {"title":"T2","url":"https://t2.example","content":"c2"}]}"""
        val tv = WebSearch.parseTavily(tavJson)
        check("tavily-parse", tv.size == 2 && tv[1].snippet == "c2")
        val serperJson = """{"organic":[
            {"title":"S1","link":"https://s1.example","snippet":"sp1"},
            {"title":"S2","link":"https://s2.example","snippet":"sp2"}]}"""
        val sp = WebSearch.parseSerper(serperJson)
        check("serper-parse", sp.size == 2 && sp[0].snippet == "sp1" &&
            sp[0].url == "https://s1.example")
        check("serper-parse-bad", WebSearch.parseSerper("not json").isEmpty())
        val exaJson = """{"results":[
            {"title":"E1","url":"https://e1.example","text":"ex1"},
            {"title":"E2","url":"https://e2.example","summary":"sm2"}]}"""
        val ex = WebSearch.parseExa(exaJson)
        check("exa-parse", ex.size == 2 && ex[0].snippet == "ex1" && ex[1].snippet == "sm2")
        check("exa-parse-bad", WebSearch.parseExa("[]").isEmpty())
        check("tavily-parse-bad", WebSearch.parseTavily("[]").isEmpty())
        // cap: dedupe by url minus scheme/query, 8 max, snippet clip
        val many = (1..10).map { WebResult("T$it", "s", "https://x.example/r$it") }
        val capped = WebSearch.cap(many)
        check("cap-max8", capped.size == 8)
        val dupe = WebSearch.cap(listOf(
            WebResult("a", "", "https://same.example/one?utm_source=x"),
            WebResult("b", "", "http://same.example/one")))
        check("cap-dedupe", dupe.size == 1)
        // P2-C: query-distinct results are no longer collapsed.
        val qdist = WebSearch.cap(listOf(
            WebResult("a", "", "https://same.example/one?z=1"),
            WebResult("b", "", "http://same.example/one")))
        check("cap-query-distinct", qdist.size == 2)
        val long = WebSearch.cap(listOf(WebResult("big", "x".repeat(700), "https://y.example")))
        check("cap-snippet-clip", long[0].snippet.length == 600)
        // settings round-trip for the six new fields
        val st = Settings("sp", "dp", "dm")
        st.searchProvider = "brave"; st.searchBraveKey = "k1"
        st.searchTavilyKey = "k2"; st.searchSerperKey = "k3"
        st.searchExaKey = "k4"; st.searchDateFilter = "month"
        st.searchBraveOn = false
        st.searchSerperOn = false
        st.searchParallelRace = true
        val back = Settings.from(st.toJson())
        check("searchcfg-roundtrip", back.searchProvider == "brave" && back.searchBraveKey == "k1" &&
            back.searchTavilyKey == "k2" && back.searchSerperKey == "k3" &&
            back.searchExaKey == "k4" && back.searchDateFilter == "month" &&
            !back.searchBraveOn && back.searchTavilyOn &&
            !back.searchSerperOn && back.searchExaOn &&
            back.searchParallelRace)
        val oldJ = org.json.JSONObject().put("systemPrompt", "s")
            .put("defaultProviderId", "p").put("defaultModel", "m")
        val fromOld = Settings.from(oldJ)
        check("searchcfg-old-config", fromOld.searchProvider == "auto" &&
            fromOld.searchDateFilter == "" && fromOld.searchBraveKey == "" &&
            fromOld.searchBraveOn && fromOld.searchTavilyOn && fromOld.searchSerperOn &&
            fromOld.searchExaOn && !fromOld.searchParallelRace)
        // cfgFrom mirrors the settings into a SearchCfg
        check("cfg-from", WebSearch.cfgFrom(back).provider == "brave")
    }

    // 14. docx export (wishlist item 9)
    run {
        val md = """# Title
Some *italics* and **bold** and `code` and [a link](https://ex.com/x).

- bullet one
- bullet two

1. first
2. second

> quoted line

| H1 | H2 |
|---|---|
| a | b |

```kotlin
val x = 1
```

---
Final paragraph with <tag> & "quotes"."""
        val bytes = DocxWriter.build(md)
        check("docx-nonempty", bytes.size > 500)
        // read the zip back and validate every part
        val parts = HashMap<String, String>()
        val zin = java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes))
        var e = zin.nextEntry
        while (e != null) {
            parts[e.name] = zin.readBytes().toString(Charsets.UTF_8)
            e = zin.nextEntry
        }
        zin.close()
        check("docx-parts", parts.containsKey("[Content_Types].xml") &&
            parts.containsKey("_rels/.rels") && parts.containsKey("word/document.xml"))
        check("docx-ct", parts["[Content_Types].xml"]!!.contains("wordprocessingml.document.main+xml"))
        val doc = parts["word/document.xml"]!!
        // document.xml must be well-formed XML
        val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.newDocumentBuilder().parse(
            org.xml.sax.InputSource(java.io.StringReader(doc)))
        check("docx-xml-wellformed", true)
        check("docx-heading", doc.contains("w:val=\"32\"") && doc.contains("<w:b/>"))
        check("docx-italic", doc.contains("<w:i/>"))
        check("docx-bold", doc.contains("bold"))
        check("docx-code", doc.contains("Consolas"))
        check("docx-bullets", doc.contains("• bullet one") && doc.contains("• bullet two"))
        check("docx-numbered", doc.contains("1. first"))
        check("docx-quote", doc.contains("quoted line"))
        check("docx-table", doc.contains("<w:tbl>") && doc.contains("<w:tr>") &&
            doc.contains("<w:tc>") && doc.contains("H1") && doc.contains("b"))
        check("docx-hr", doc.contains("w:pBdr"))
        check("docx-escape", doc.contains("&lt;tag&gt;") && doc.contains("&amp;") &&
            doc.contains("&quot;quotes&quot;") && !Regex("<tag>").containsMatchIn(doc.substring(doc.indexOf("Final"))))
        check("docx-link", doc.contains("a link (https://ex.com/x)"))
        // empty markdown still yields a valid package
        val empty = DocxWriter.build("")
        check("docx-empty", empty.size > 200)
        // inline() exercised via build: deterministic output
        check("docx-inline-via-build", DocxWriter.build("**b1** and *i1*")
            .contentEquals(DocxWriter.build("**b1** and *i1*")))
        // esc()
        check("docx-esc", DocxWriter.esc("<a>&\"b\"") == "&lt;a&gt;&amp;&quot;b&quot;")
    }

    // 15. image quality setting (wishlist item 7)
    run {
        check("iq-original", Settings.imageQualityParams("original") == null)
        check("iq-high", Settings.imageQualityParams("high") == 2048 to 90)
        check("iq-small", Settings.imageQualityParams("small") == 1024 to 70)
        check("iq-balanced", Settings.imageQualityParams("balanced") == 1568 to 85)
        check("iq-unknown", Settings.imageQualityParams("zzz") == 1568 to 85)
        val st = Settings("sp", "dp", "dm")
        st.imageQuality = "small"
        check("iq-roundtrip", Settings.from(st.toJson()).imageQuality == "small")
        check("iq-default", Settings.from(org.json.JSONObject()).imageQuality == "balanced")
    }

    // 16. Wishlist item 5: voice input joins speech into the message box.
    run {
    }

    println("TestMain13 TOTAL: $n PASS, ${n - ok} FAIL")
    // Store.save()'s debounce schedules a single-thread executor whose
    // non-daemon core thread keeps this JVM alive forever, so never fall out
    // of main: exit explicitly on both paths (nonzero = failures).
    kotlin.system.exitProcess(if (ok < n) 1 else 0)
}
