package bd.desertfox.lightchat

import java.io.File
import kotlin.system.exitProcess

/** TestMain86 — Fo group-3 round (Dec 15): B60 the recreated-instance Stop
 *  wedge (a Stop press must never set the caller's local running flag),
 *  B69 provider-row liveness (p.enabled alone is not enough — the chain
 *  builder also filters through the Allowed set), B78 doc-supply disclosure
 *  (skipped over-size docs, fair-share cuts and the per-kind extract caps
 *  must all SAY so in the search result). */
fun main() {
    var pass = 0
    var fail = 0
    fun check(name: String, cond: Boolean, note: String = "") {
        if (cond) pass++ else { fail++; println("FAIL " + name + " " + note) }
    }

    // ---- B60: the Stop press raises only the shared stop flag ----
    run {
        ProvidersActivity.testAllRunningGlobal = true
        ProvidersActivity.testAllStop = false
        ProvidersActivity.onTestAllStopPressed()
        check("b60-a stop press raises the shared flag", ProvidersActivity.testAllStop)
        // the owning instance's completion clears its own field + the global
        ProvidersActivity.testAllRunningGlobal = false
        ProvidersActivity.testAllStop = false
        check("b60-b recreated instance can start a fresh run",
            ProvidersActivity.testAllCanStart(localRunning = false))
        check("b60-c a live local run still blocks a second",
            !ProvidersActivity.testAllCanStart(localRunning = true))
        ProvidersActivity.testAllRunningGlobal = true
        check("b60-d the global guard blocks a start",
            !ProvidersActivity.testAllCanStart(localRunning = false))
        ProvidersActivity.testAllRunningGlobal = false
    }

    // ---- B69: provider row liveness honors the Allowed set ----
    run {
        check("b69-a enabled + empty allowed = in chain",
            Router.providerInChain(true, listOf("a", "b"), emptySet()))
        check("b69-b enabled but allowed hides every model = out of chain",
            !Router.providerInChain(true, listOf("a", "b"), setOf("c")))
        check("b69-c allowed keeps one model = in chain",
            Router.providerInChain(true, listOf("a", "b"), setOf("b")))
        check("b69-d disabled = out of chain regardless",
            !Router.providerInChain(false, listOf("a"), emptySet()))
    }

    // ---- B69 round-3: the REAL provider-row build — the exact rows the
    // models screen shows (helper-only coverage was the flagged gap) ----
    run {
        val pOn = Provider("p1", "Prov", "https://api.test/v1", "sk-1",
            mutableListOf("m-a", "m-b"))
        pOn.allowed.add("m-b")
        val pOff = Provider("p2", "Off", "https://api.test/v2", "sk-2",
            mutableListOf("m-x"))
        pOff.enabled = false
        val rows = ModelsActivity.providerRows(listOf(Pair(pOn, "prov"), Pair(pOff, "off")), "")
        val ra = rows.first { it.model == "m-a" }
        val rb = rows.first { it.model == "m-b" }
        val rx = rows.first { it.model == "m-x" }
        check("b69-row-a disallowed model on an enabled provider = not live", !ra.live)
        check("b69-row-b allowed model on an enabled provider = live", rb.live)
        check("b69-row-c disabled provider's model = not live", !rx.live)
        check("b69-row-d row identity kept (provider id, name, keyless)",
            ra.providerId == "p1" && ra.providerName == "Prov" && !ra.keyless)
        val filtered = ModelsActivity.providerRows(listOf(Pair(pOn, "prov")), "m-a")
        check("b69-row-e search filter still applies",
            filtered.size == 1 && filtered[0].model == "m-a")
        val pKeyless = Provider("p3", "Local", "http://127.0.0.1:9", "", mutableListOf("m-l"))
        val rows2 = ModelsActivity.providerRows(listOf(Pair(pKeyless, "local")), "")
        check("b69-row-f keyless row kept and live", rows2.size == 1 && rows2[0].keyless && rows2[0].live)
    }

    // ---- B78: the supply says why a document contributed nothing ----
    run {
        check("b78-a pdf extract cap is 1.5M", ToolKit.extractCapFor("pdf") == 1_500_000)
        check("b78-b docx extract cap is the search cap",
            ToolKit.extractCapFor("docx") == Attachments.SEARCH_DOC_TEXT_CAP)
        // fair-share cut: 2 docs share 4000 -> 2000 each; a.pdf (2x3000) cut
        val r = ToolKit.supplyDocPages(
            listOf(Triple("a.pdf", "pdf", listOf("x".repeat(3000), "x".repeat(3000))),
                   Triple("b.docx", "docx", listOf("y".repeat(1500)))),
            emptyList(), supplyTotal = 4_000)
        check("b78-c fair-share cut is disclosed",
            r.second.any { it.startsWith("a.pdf: supplied ~2k of ~6k chars") },
            "got=" + r.second)
        check("b78-d pages cut at the share",
            r.first.first { it.doc == "a.pdf" }.text.length == 2000 &&
            r.first.none { it.doc == "a.pdf" && it.page == 2 },
            "got=" + r.first.map { it.doc + ":" + it.page + ":" + it.text.length })
        check("b78-e an uncut small doc gets no note",
            !r.second.any { it.startsWith("b.docx:") }, "got=" + r.second)
        // extract-cap note with the RIGHT per-kind number
        val r2 = ToolKit.supplyDocPages(
            listOf(Triple("p.pdf", "pdf", listOf("z".repeat(1_500_001)))), emptyList())
        check("b78-f pdf extract-cap note says ~1500k",
            r2.second.any { it.contains("p.pdf: searched only up to its extract cap (~1500k chars)") },
            "got=" + r2.second)
        val r3 = ToolKit.supplyDocPages(
            listOf(Triple("d.docx", "docx", listOf("w".repeat(600_001)))), emptyList())
        check("b78-g docx extract-cap note says ~600k",
            r3.second.any { it.contains("d.docx: searched only up to its extract cap (~600k chars)") },
            "got=" + r3.second)
        // a pdf below its cap stays silent
        val r5 = ToolKit.supplyDocPages(
            listOf(Triple("q.pdf", "pdf", listOf("v".repeat(1_499_999)))), emptyList())
        check("b78-h pdf under 1.5M gets no note", r5.second.isEmpty(), "got=" + r5.second)
        // skips speak
        val r4 = ToolKit.supplyDocPages(emptyList(),
            listOf("big.pdf" to "file over the 32 MB doc limit"))
        check("b78-i skipped doc is disclosed",
            r4.first.isEmpty() &&
            r4.second.single() == "big.pdf: skipped — file over the 32 MB doc limit",
            "got=" + r4.second)
        // B78 r2 (Muse residual): a fair share that ends INSIDE the last page
        // is disclosed too — the old note fired only when a further page
        // existed, so a truncated last page stayed silent.
        val r6 = ToolKit.supplyDocPages(
            listOf(Triple("m.pdf", "pdf", listOf("x".repeat(60), "y".repeat(80)))),
            emptyList(), supplyTotal = 100)
        check("b78-k partial last page is disclosed",
            r6.second.single().startsWith("m.pdf: supplied ") &&
            r6.first.size == 2 && r6.first[1].text.length == 40,
            "got=" + r6.second + " pages=" + r6.first.map { it.text.length })
        // B78 r2: an exactly-cap doc no longer gets the false "past cap" note
        // (the old >= fired it when nothing lay past the cap).
        val r7 = ToolKit.supplyDocPages(
            listOf(Triple("e.pdf", "pdf", listOf("z".repeat(1_500_000)))), emptyList())
        check("b78-l exactly-cap doc gets no false past-cap note",
            r7.second.isEmpty() && r7.first.single().text.length == 1_500_000,
            "got=" + r7.second)
    }

    // ---- B78: the size rule is the real doc cap ----
    run {
        val tmp = File.createTempFile("b78big", ".pdf")
        try {
            tmp.writeText("0123456789ABCDEF")  // 16 bytes
            val saved = Attachments.MAX_DOC_BYTES
            Attachments.MAX_DOC_BYTES = 10L
            try {
                check("b78-j over-size doc refused with a reason",
                    Attachments.docSkipReason(tmp.absolutePath)?.startsWith("file over the") == true,
                    "got=" + Attachments.docSkipReason(tmp.absolutePath))
            } finally { Attachments.MAX_DOC_BYTES = saved }
            check("b78-k a normal-size doc parses fine",
                Attachments.docSkipReason(tmp.absolutePath) == null)
            val gone = File(tmp.absolutePath + ".gone")
            check("b78-l a missing file says so",
                Attachments.docSkipReason(gone.absolutePath) == "file missing")
        } finally { tmp.delete() }
    }

    println("TestMain86: $pass passed, $fail failed")
    exitProcess(if (fail == 0) 0 else 1)
}
