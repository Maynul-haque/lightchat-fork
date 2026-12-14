package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** P2 Part 3 (models/docs/activities) regression: the mixed error/note
 *  retry tail, distinct-term RAG scoring, the arithmetic-italic guard and
 *  the escaped-pipe table cells in DocxWriter, and the export's note skip
 *  + attachment/thinking carry. */
private var fails = 0
private var total = 0
private fun ck(name: String, ok: Boolean, detail: String = "") {
    total++
    if (ok) println("PASS $name")
    else { fails++; println("FAIL $name ${if (detail.isNotEmpty()) "- " + detail else ""}") }
}

fun main() {
    // ---- trimForRetryTail: mixed tail in any order ----
    fun msgs(vararg roles: Pair<String, String>): MutableList<Msg> =
        roles.map { Msg(it.first, it.second, 1L) }.toMutableList()

    // tail = [error, note, error] over two users — the old one-loop-per-role
    // order stopped at the first role change and left the first error alive.
    val m1 = msgs("user" to "hi", "user" to "again", "error" to "e1", "note" to "n1", "error" to "e2")
    val r1 = trimForRetryTail(m1)
    ck("tail mixed error/note/error cleared", r1 && m1.size == 2 &&
        m1[0].role == "user" && m1[1].role == "user", "size=${m1.size}")

    // tail = [note, partial assistant] — a note no longer shields the fragment.
    val m2 = msgs("user" to "hi", "assistant" to "done", "note" to "searching", "assistant" to "par")
    m2[3].partial = true
    val r2 = trimForRetryTail(m2)
    ck("tail note+partial cleared", r2 && m2.size == 2 && m2[0].role == "user" && m2[1].role == "assistant")

    // complete assistant stays
    val m3 = msgs("user" to "hi", "assistant" to "done")
    ck("complete assistant kept", !trimForRetryTail(m3) && m3.size == 2)

    // empty safe
    val m4 = mutableListOf<Msg>()
    ck("empty safe", !trimForRetryTail(m4) && m4.isEmpty())

    // ---- RagKit: a repeated term scores once per chunk ----
    val chunks = listOf(
        "The doctor said rest and fluids. Call back if fever returns.",
        "Banking hours are nine to five. Call the branch to book.")
    // question repeats "call" twice — the old code let it count twice, which
    // could carry the bank chunk over the medical one on a bare tie.
    val got = RagKit.retrieve("call the doctor, call now", chunks, 1)
    ck("rag distinct terms pick medical chunk",
        got.size == 1 && got[0].contains("doctor"), "got=${got.joinToString("|").take(60)}")

    // ---- DocxWriter: 2*3*4 is not italics; escaped pipes survive ----
    // build() returns the .docx zip — unzip and read document.xml.
    val docx = DocxWriter.build("Math: 2*3*4 = 24\n\n| a\\|b | c |\n| --- | --- |\n| one | two |")
    var xml = ""
    java.util.zip.ZipInputStream(docx.inputStream()).use { z ->
        var e = z.nextEntry
        while (e != null) {
            if (e.name == "word/document.xml") { xml = z.readBytes().toString(Charsets.UTF_8); break }
            e = z.nextEntry
        }
    }
    ck("docx has document.xml", xml.isNotEmpty())
    ck("ital no arithmetic split", xml.contains("2*3*4 = 24") &&
        !xml.contains("<w:i/>"), "ital present=${xml.contains("<w:i/>")}")
    ck("cell escaped pipe literal", xml.contains("a|b"), "no a|b")
    ck("cells intact", xml.contains("one") && xml.contains("two"))

    // ---- ChatExport: notes/errors skipped, attachments + thinking carried ----
    val c = Conversation("i1", "t", "p", "m", 1L, 2L)
    c.messages.add(Msg("user", "hi", 1L))
    c.messages.add(Msg("note", "searching…", 2L))
    c.messages.add(Msg("error", "boom", 3L))
    val a = Msg("assistant", "answer", 4L)
    a.thinking = "why\nline2"
    a.atts.add(Att("a1", "report.pdf", "application/pdf", "att/report.pdf", 10L, "pdf"))
    c.messages.add(a)
    val md = ChatExport.markdown(c, java.util.Date(1000L))
    ck("export skips note+error", !md.contains("boom") && !md.contains("searching"))
    ck("export keeps answer", md.contains("answer"))
    ck("export lists attachment", md.contains("report.pdf"))
    ck("export carries thinking", md.contains("> why") && md.contains("> line2"))

    println("TestMain57 TOTAL: $total PASS, $fails FAIL")
    exitProcess(if (fails > 0) 1 else 0)
}
