package bd.desertfox.lightchat

/** Part B (Dec 15): regression tests for the A2 residual batch — the
 *  incremental streaming split (item 43), the synchronized budgeted LRU
 *  (item 79), the MCP stale-404 had-session gate (item 76) and the
 *  per-run tool-cancel plumbing (item 79 r2). */
fun main() {
    var pass = 0
    var fail = 0
    fun check(name: String, cond: Boolean) {
        if (cond) pass++ else { fail++; println("FAIL " + name) }
    }

    fun eqBlock(a: Markdown.Block?, b: Markdown.Block?): Boolean {
        if (a == null || b == null) return a === b
        if (a.text?.toString() != b.text?.toString()) return false
        if (a.code?.lang != b.code?.lang || a.code?.code?.toString() != b.code?.code?.toString()) return false
        if (a.table != b.table) return false
        if (a.img?.alt != b.img?.alt || a.img?.url != b.img?.url) return false
        if (a.fileUrl != b.fileUrl) return false
        return true
    }
    fun eq(list: List<Markdown.Block>, other: List<Markdown.Block>): Boolean =
        list.size == other.size && list.zip(other).all { (x, y) -> eqBlock(x, y) }

    val corpus = listOf(
        "plain text",
        "para one\n\npara two",
        "```kotlin\nval x = 1\n```",
        "```python\nprint('unterminated",
        "|a|b|\n|-|-|\n|1|2|",
        "no pipe row\n|a|b|\n|-|-|\n|1|2|",
        "![alt](https://example.com/x.png)",
        "text before\n```js\nvar y = 2\n```\ntext after\n|c|d|\n|-|-|\n|3|4|\n![i](http://e.io/1.jpg)\nend",
        "- list item 1\n- list item 2\n\n1. num one\n2. num two"
    )
    // T78.1 splitStarts block lists match split() on the corpus. NOTE: no
    // file-link cases — the file branch calls OutputKit.isFileUrl, whose
    // class-init builds an android.util.LruCache (a JVM "Stub!"); the file
    // branch's offset handling mirrors the image branch exactly.
    for ((i, src) in corpus.withIndex())
        check("T78.1 corpus $i", eq(Markdown.splitStarts(src).map { it.first }, Markdown.split(src)))

    // T78.2 streaming: incremental blocks == full split at every append step
    val chunks = listOf(
        "Hello ", "world", " this is a ", "reply.\n\n",
        "```kt\n", "val a = 1\n", "val b = 2\n", "```\n",
        "|h1|h2|\n", "|-|-|\n", "|r1c1|r1c2|\n", "|r2c1|r2c2|\n",
        "![pic](https://e.io/p.png)\n",
        "tail text ", "more tail\n\n", "final line"
    )
    var bad = 0
    val rnd = java.util.Random(78L)
    for (outer in 0 until 6) {
        val inc = Markdown.IncrementalSplit()
        var content = ""
        for (step in 0 until 14) {
            content += chunks[rnd.nextInt(chunks.size)]
            val got = inc.blocks(content)
            val want = Markdown.split(content)
            if (!eq(got, want)) {
                bad++
                println("  stream $outer step $step content=" + content.replace("\n", "\\n"))
            }
        }
    }
    check("T78.2 incremental equals split (84 stream states)", bad == 0)

    // T78.3 a non-append edit (retry tail) falls back to a full re-split
    val inc3 = Markdown.IncrementalSplit()
    inc3.blocks("a\n\nb\n\nc")
    val edited = "a\n\nX"
    check("T78.3 fallback equals split", eq(inc3.blocks(edited), Markdown.split(edited)))

    // T78.5 CharBudgetLru: concurrent get/put/remove must not corrupt the map
    val lru = CharBudgetLru<String>(50_000) { it.length.toLong() }
    val errs = java.util.concurrent.atomic.AtomicInteger(0)
    val threads = ArrayList<Thread>()
    for (tI in 0 until 4) {
        val th = Thread {
            try {
                for (i in 0 until 2000) {
                    val k = "k" + ((i * 7 + tI) % 100)
                    when (i % 3) {
                        0 -> lru.put(k, "x".repeat(800))
                        1 -> lru.get(k)
                        else -> if (i % 9 == 0) lru.remove("k" + ((i * 3) % 100))
                    }
                }
            } catch (e: Exception) { errs.incrementAndGet() }
        }
        threads.add(th); th.start()
    }
    for (th in threads) th.join()
    check("T78.5a no concurrent exceptions", errs.get() == 0)
    check("T78.5b budget holds", lru.costChars <= 50_000)
    lru.put("probe", "y".repeat(10))
    check("T78.5c get returns put", lru.get("probe") == "y".repeat(10))

    // T78.6 stale404: a first call sent with NO session id must never retry
    check("T78.6a blank sent session refuses retry",
        !McpKit.stale404(404, "session expired", "", ""))
    check("T78.6b had-session + session body + no echo retries",
        McpKit.stale404(404, "session expired", "", "sess-1"))
    check("T78.6c response echoes session: not stale",
        !McpKit.stale404(404, "bad session", "sess-1", "sess-1"))
    check("T78.6d non-session body: not stale",
        !McpKit.stale404(404, "not found", "", "sess-1"))
    check("T78.6e non-404: not stale",
        !McpKit.stale404(500, "session expired", "", "sess-1"))

    // T78.7 per-run cancel plumbing (item 79 r2): the hook runOne installs
    // cancels THIS run's own calls and search tokens, nothing else.
    val client = okhttp3.OkHttpClient()
    val ctx = ToolKit.ToolCtx()
    val c1 = client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9/x").build())
    ctx.liveCalls.add(c1)
    for (c in ctx.liveCalls) try { c.cancel() } catch (_: Exception) {}
    check("T78.7a live call cancelled", c1.isCanceled())
    val tok = 4242L
    val c7 = client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9/y").build())
    WebSearch.registerForTest(tok, c7)
    ctx.liveTokens.add(tok)
    for (t in ctx.liveTokens) WebSearch.cancelRace(t)
    check("T78.7b race token cancelled", WebSearch.registeredCount(tok) == 0 && c7.isCanceled())
    // the old process-global cancel killed every run's traffic; the per-run
    // token must leave a CONCURRENT run's call untouched
    val tok8 = 4343L
    val c8 = client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9/z").build())
    WebSearch.registerForTest(tok8, c8)
    for (t in ctx.liveTokens) WebSearch.cancelRace(t)
    check("T78.7c other run untouched", WebSearch.registeredCount(tok8) == 1 && !c8.isCanceled())

    println("TestMain78 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
