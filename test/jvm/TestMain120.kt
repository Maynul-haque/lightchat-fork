package bd.desertfox.lightchat

import kotlin.system.exitProcess

/** TestMain120 — P2 part2 group 3 (Dec 16): main/settings/server UI
 *  state. Pure surfaces: #29 orphan attachments + derived title,
 *  #28 capped draft, #33 HTTPS row label. #23 (sidebar refresh on
 *  open), #25 (Settings import recreate + subtitles), #26 (pending
 *  folder), #27 (close-animation strip), #28 (saved-state wiring),
 *  #29 (edit/regen dialogs), #31 (picker guards) and #32 (queued
 *  flush pre-check) are Android-view-bound — compile + code-read. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    fun att(id: String) = Att(id, id + ".png", "image/png", "/tmp/" + id, 10L, "image")
    fun msg(role: String, text: String, vararg atts: Att): Msg =
        Msg(role, text, 1L).also { it.atts.addAll(atts) }

    // #29: orphan attachments of a truncate, edited message excluded.
    run {
        val m0 = msg("user", "first", att("a0"))
        val m1 = msg("assistant", "reply", att("a1"))
        val m2 = msg("user", "second", att("a2"), att("a3"))
        val ms = listOf(m0, m1, m2)
        ck("p2.29 regen orphans from idx",
            EditKit.orphanAtts(ms, 1).map { it.id } == listOf("a1", "a2", "a3"),
            EditKit.orphanAtts(ms, 1).map { it.id }.joinToString())
        ck("p2.29 edit orphans keep edited atts",
            EditKit.orphanAtts(ms, 0, keep = m0).map { it.id } ==
                listOf("a1", "a2", "a3"))
        ck("p2.29 no orphans at tail",
            EditKit.orphanAtts(ms, 3).isEmpty())
    }

    // #29: derived title matches the onSend rule.
    ck("p2.29 title from text",
        EditKit.derivedTitle("  hello there  ", null) == "hello there")
    ck("p2.29 title capped at 40",
        EditKit.derivedTitle("x".repeat(60), null).length == 40)
    ck("p2.29 attachment-only title from file name",
        EditKit.derivedTitle("", "photo.png") == "photo.png")
    ck("p2.29 blank title falls back",
        EditKit.derivedTitle("   ", null) == "Chat")

    // #28: Bundle draft is capped, short drafts untouched.
    ck("p2.28 short draft untouched", cappedDraft("hi") == "hi")
    ck("p2.28 long draft capped",
        cappedDraft("y".repeat(150_000)).length == 100_000)
    ck("p2.28 custom cap", cappedDraft("abcdef", 3) == "abc")

    // #33: HTTPS row labels the setting, pending note mid-run.
    ck("p2.33 stopped on", httpsRowLabel(true, false, false) == "On")
    ck("p2.33 stopped off", httpsRowLabel(false, false, false) == "Off")
    ck("p2.33 running matching on",
        httpsRowLabel(true, true, true) == "On")
    ck("p2.33 running pending on",
        httpsRowLabel(true, true, false) == "On (applies on restart)")
    ck("p2.33 running pending off",
        httpsRowLabel(false, true, true) == "Off (applies on restart)")

    println("TestMain120: $pass passed, $fail failed")
    if (fail > 0) exitProcess(1)
}
