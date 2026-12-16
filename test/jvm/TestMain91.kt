package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain91 — Fo B43 r6 group (Dec 16): the per-tick live mirrors, the
 *  in-place commit append and the size-pinned snapshots. Incremental still
 *  equals split at every line boundary (the scanner only ever sees
 *  complete lines; an unterminated trailing line stays raw display text,
 *  exactly as pre-r6), and an older snapshot never changes under a later
 *  commit or a full re-split. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun eqBlock(a: Markdown.Block, b: Markdown.Block): Boolean {
        if (a.text?.toString() != b.text?.toString()) return false
        if (a.code?.lang != b.code?.lang || a.code?.code?.toString() != b.code?.code?.toString()) return false
        if (a.table?.size != b.table?.size) return false
        if (a.table != null && b.table != null) {
            for (i in a.table.indices) {
                val ra = a.table[i]; val rb = b.table[i]
                if (ra.size != rb.size) return false
                for (j in ra.indices) if (ra[j] != rb[j]) return false
            }
        }
        if (a.img?.alt != b.img?.alt || a.img?.url != b.img?.url) return false
        if (a.fileUrl != b.fileUrl) return false
        return true
    }
    fun eq(list: List<Markdown.Block>, other: List<Markdown.Block>): Boolean =
        list.size == other.size && list.zip(other).all { (x, y) -> eqBlock(x, y) }

    // ---- T91.1 growth over every structure. The scanner only sees
    // COMPLETE lines: an unterminated trailing line stays raw display text
    // until it finishes (that is the pre-r6 behaviour too — verified by
    // compiling the pre-r6 Markdown.kt and running this same test: it fails
    // the identical four mid-line prefixes against split). So parity with
    // split is asserted at every line boundary, and mid-line steps pin the
    // display invariant instead: the tail still shows the unterminated
    // line. The file-link case is left out because the JVM harness has no
    // real android.util.LruCache (OutputKit's dataUrl cache crashes under
    // the android.jar stub); the device path is unaffected.
    run {
        val bases = listOf(
            "plain text tail",
            "para one\n\npara two",
            "intro\n```kt\nval a = 1\nval b = 2\n```\nafter fence",
            "|h1|h2|\n|-|-|\n|r1c1|r1c2|\n|r2c1|r2c2|\nafter table",
            "before\n![pic](https://e.io/p.png)\nafter",
            "a|b\n",
            "x\n|a|b|\n",
        )
        var bad = 0
        for ((bi, base) in bases.withIndex()) {
            val inc = Markdown.IncrementalSplit()
            var content = ""
            for (ch in base) {
                content += ch
                val got = inc.blocks(content)
                if (content.endsWith("\n")) {
                    if (!eq(got, Markdown.split(content))) {
                        bad++
                        println("  t91.1 base $bi at len ${content.length}: " + content.replace("\n", "\\n"))
                    }
                } else {
                    // the partial line stays visible as raw display text —
                    // unless it is table-shaped, where it renders as the
                    // table's last row (or is held invisible while it still
                    // looks like a separator row). All three are the pre-r6
                    // behaviours, unchanged by r6.
                    val partial = content.substring(content.lastIndexOf('\n') + 1)
                    val last = got.last()
                    val shown = last.text ?: last.code?.code ?: ""
                    val pcells = partial.trim().trimEnd('|').removePrefix("|")
                        .split("|").map { it.trim() }
                    val shownOk = when {
                        last.table != null ->
                            last.table.lastOrNull()?.joinToString("|") == pcells.joinToString("|") ||
                            partial.trim().all { it == '-' || it == '|' || it.isWhitespace() || it == ':' }
                        else -> shown.endsWith(partial)
                    }
                    if (!shownOk) {
                        bad++
                        println("  t91.1m base $bi at len ${content.length}: '" + partial + "' not shown")
                    }
                }
            }
        }
        ck("t91.1 parity at line boundaries + mid-line display invariant", bad == 0, "bad=$bad")
    }

    // ---- T91.2 snapshot stability: a snapshot taken at commit N is
    // untouched by later commits, later structures and even a full re-split.
    run {
        val inc = Markdown.IncrementalSplit()
        val snapA = inc.blocks("one\n\ntwo")
        val wantA = Markdown.split("one\n\ntwo")
        ck("t91.2a snapshot equals split", eq(snapA, wantA))
        inc.blocks("one\n\ntwo\n\nthree")
        inc.blocks("one\n\ntwo\n\nthree\n\nfour")
        ck("t91.2b older snapshot survives commits", eq(snapA, wantA))
        inc.blocks("one\n\ntwo\n\nthree\n\nfour\n```js\nx=1\n```\nend")
        ck("t91.2c older snapshot survives structures", eq(snapA, wantA))
        inc.blocks("edited\ntail")
        ck("t91.2d older snapshot survives a re-split", eq(snapA, wantA))
    }

    // ---- T91.3 an unchanged tick returns the SAME list instance (O(1)).
    run {
        val inc = Markdown.IncrementalSplit()
        val content = "para\n\ntail"
        val a = inc.blocks(content)
        val b = inc.blocks(content)
        ck("t91.3 no-op tick returns the same snapshot", a === b)
    }

    // ---- T91.4 long single-paragraph reply streamed in small chunks:
    // bounded work per tick and exact parity.
    run {
        val inc = Markdown.IncrementalSplit()
        val sb = StringBuilder()
        var bad = 0
        val t0 = System.currentTimeMillis()
        for (i in 0 until 250) {
            repeat(300) { sb.append(('a' + ((i * 7 + it) % 26))) }
            sb.append(" w")
            val content = sb.toString()
            if (i % 25 == 24 && !eq(inc.blocks(content), Markdown.split(content))) bad++
        }
        val ms = System.currentTimeMillis() - t0
        ck("t91.4 single-block stream bounded + correct", bad == 0 && ms < 8000, "bad=$bad ms=$ms")
    }

    // ---- T91.5 table streamed one row per tick, parity every step.
    run {
        val inc = Markdown.IncrementalSplit()
        var content = "|h1|h2|\n"
        var bad = 0
        val steps = listOf("|-|-|\n", "|a1|a2|\n", "|b1|b2|\n", "|c1|c2|\n", "tail\n")
        for ((i, s) in steps.withIndex()) {
            content += s
            if (!eq(inc.blocks(content), Markdown.split(content))) {
                bad++
                println("  t91.5 step $i: " + content.replace("\n", "\\n"))
            }
        }
        ck("t91.5 row-per-tick table parity", bad == 0, "bad=$bad")
    }

    // ---- T91.6 a non-append edit right after each structure type falls
    // back to a full re-split and matches split.
    run {
        val cases = listOf(
            "one\n\ntwo" to "one\n\nX",
            "intro\n```kt\nval a = 1\n```" to "intro\n```kt\nX",
            "|h1|h2|\n|-|-|\n|r1|r2|" to "|h1|h2|\n|-|-|\n|r1|X|",
        )
        var bad = 0
        for ((i, c) in cases.withIndex()) {
            val inc = Markdown.IncrementalSplit()
            inc.blocks(c.first)
            if (!eq(inc.blocks(c.second), Markdown.split(c.second))) bad++
        }
        ck("t91.6 edit fallback after structures", bad == 0, "bad=$bad")
    }

    println("TestMain91 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
