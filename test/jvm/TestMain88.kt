package bd.desertfox.lightchat

import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** TestMain88 — group-5 (Dec 15): C5 r3 backup residuals (unreadable file
 *  must not keep its budget charge; empty restore entries are counted
 *  skips; a failed rename falls back to a stream copy before the entry is
 *  called skipped) and C30 r3 status classification (the code a message
 *  STARTS with outranks a status line that only appears later in the
 *  wrapped body; retryable keywords narrowed of the bare "resolve" form
 *  and broadened with "internal server error"). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // ---- C5 r3 (1): an unreadable file releases its budget charge, so the
    // files AFTER it are collected instead of mislabelled over-budget.
    // unr.bin is a symlink to a directory: it exists, has the directory's
    // nonzero size (charged against the budget), and its read always fails
    // on Linux — the same catch path a permission-denied file takes.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88a").toFile()
        java.nio.file.Files.createDirectory(File(home, "sub").toPath())
        java.nio.file.Files.createSymbolicLink(
            File(home, "unr.bin").toPath(), File(home, "sub").toPath())
        File(home, "a.bin").writeBytes(ByteArray(100))
        val att = fun(p: String): JSONObject = JSONObject().put("path", p)
        val chats = JSONArray().put(JSONObject().put("messages", JSONArray().put(
            JSONObject().put("atts", JSONArray().put(att("unr.bin")).put(att("a.bin"))))))
        val det = ArrayList<String>()
        val (out, skipped) = Backup.collectAtts(chats, home, budget = 4150, detail = det)
        val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
        ck("c5: unreadable counted and named",
            det.contains("skip unreadable: unr.bin"), "det=$det")
        ck("c5: later file collected, not mislabelled over-budget",
            paths.contains("a.bin"), "paths=$paths")
        ck("c5: exactly one skip", skipped == 1, "skipped=$skipped")
        home.deleteRecursively()
    }

    // ---- C5 r3 (2): an empty restore entry is a counted, named skip
    // instead of a silent hole in the restore summary.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88b").toFile()
        val b = java.util.Base64.getEncoder().encodeToString("HI".toByteArray())
        val j = JSONObject().put("atts", JSONArray()
            .put(JSONObject().put("p", "").put("b", b))
            .put(JSONObject().put("p", "e.bin").put("b", ""))
            .put(JSONObject().put("p", "good.bin").put("b", b)))
        val det = ArrayList<String>()
        val (n, skipped) = Backup.restoreAttFiles(j, home, detail = det)
        ck("c5: empty entries counted", n == 1 && skipped == 2,
            "n=$n skipped=$skipped det=$det")
        ck("c5: empty entries named",
            det.contains("restore skip empty entry: #0") &&
                det.contains("restore skip empty entry: e.bin"), "det=$det")
        ck("c5: the real entry still restores",
            File(home, "good.bin").exists() && File(home, "good.bin").readText() == "HI")
        home.deleteRecursively()
    }

    // ---- C5 r3 (3): a failed rename falls back to a stream copy before the
    // entry is counted skipped. The target is an existing non-empty
    // directory, so rename fails AND the copy fails (cannot write a
    // directory) — the entry lands in the NEW fallback path's skip bucket.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88c").toFile()
        val clash = File(home, "x.bin")
        clash.mkdirs()
        File(clash, "keep.txt").writeText("K")
        val b = java.util.Base64.getEncoder().encodeToString("DATA".toByteArray())
        val j = JSONObject().put("atts", JSONArray()
            .put(JSONObject().put("p", "x.bin").put("b", b)))
        val det = ArrayList<String>()
        val (n, skipped) = Backup.restoreAttFiles(j, home, detail = det)
        ck("c5: rename+copy failure counted", n == 0 && skipped == 1,
            "n=$n skipped=$skipped det=$det")
        ck("c5: fallback path named in detail",
            det.contains("restore rename+copy failed: x.bin"), "det=$det")
        ck("c5: no tmp left behind, target untouched",
            !File(home, "x.bin.rest").exists() && !File(home, "x.bin.rest2").exists() &&
                File(clash, "keep.txt").readText() == "K")
        home.deleteRecursively()
    }

    // ---- C5 r4 (4): a non-object restore entry is a counted, named skip
    // instead of a silent hole in the restore summary.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88d").toFile()
        val b = java.util.Base64.getEncoder().encodeToString("HI".toByteArray())
        val j = JSONObject().put("atts", JSONArray()
            .put("not-an-object")
            .put(JSONObject().put("p", "good.bin").put("b", b)))
        val det = ArrayList<String>()
        val (n, skipped) = Backup.restoreAttFiles(j, home, detail = det)
        ck("c5 r4: non-object entry counted", n == 1 && skipped == 1,
            "n=$n skipped=$skipped det=$det")
        ck("c5 r4: non-object entry named",
            det.contains("restore skip non-object entry: #0"), "det=$det")
        home.deleteRecursively()
    }

    // ---- C5 r4 (5): an unreadable file must not keep its budget charge in
    // a way that lets files PAST the budget slip into the backup — the old
    // main-side !isFile refund drove `used` negative, so a 5,000-byte file
    // beyond a 4,150-byte budget was collected because the ledger said
    // -4,096. The unreadable skip is refunded from what WAS charged; the
    // budget ledger never goes backwards.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88e").toFile()
        java.nio.file.Files.createDirectory(File(home, "sub").toPath())
        java.nio.file.Files.createSymbolicLink(
            File(home, "unr.bin").toPath(), File(home, "sub").toPath())
        File(home, "a.bin").writeBytes(ByteArray(100))
        File(home, "big.bin").writeBytes(ByteArray(5000))
        val att = fun(p: String): JSONObject = JSONObject().put("path", p)
        val chats = JSONArray().put(JSONObject().put("messages", JSONArray().put(
            JSONObject().put("atts", JSONArray()
                .put(att("unr.bin")).put(att("a.bin")).put(att("big.bin"))))))
        val det = ArrayList<String>()
        val (out, skipped) = Backup.collectAtts(chats, home, budget = 4150, detail = det)
        val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
        ck("c5 r4: unreadable refunded, ledger not negative",
            det.contains("skip unreadable: unr.bin"), "det=$det")
        ck("c5 r4: small file after the skip still collected", paths.contains("a.bin"), "paths=$paths")
        ck("c5 r4: file past the budget NOT collected via a negative ledger",
            !paths.contains("big.bin"), "paths=$paths")
        ck("c5 r4: two skips (unreadable + over)", skipped == 2, "skipped=$skipped")
        ck("c5 r4: over-budget label math excludes the unreadable skip",
            Backup.overBudgetSkips(skipped, det.count { it.startsWith("skip missing") },
                det.count { it.startsWith("skip hostile path") },
                det.count { it.startsWith("skip unreadable") }) == 1, "skipped=$skipped")
        home.deleteRecursively()
    }

    // ---- C30 r3 (1): the code the message starts with wins — "401 —
    // upstream HTTP/1.1 500" is a 401 (auth park), not a hijacked 500.
    ck("c30: leading code beats wrapped status line",
        Router.statusCode("401 — upstream HTTP/1.1 500", allowBare = false) == "401")
    ck("c30: parking path agrees (allowBare=true)",
        Router.statusCode("401 — upstream HTTP/1.1 500", allowBare = true) == "401")

    // ---- C30 r3 (2): the structured forms still classify as before
    ck("c30: bare status line reads",
        Router.statusCode("HTTP/1.1 429", allowBare = false) == "429")
    ck("c30: error-prefixed leading code reads",
        Router.statusCode("Error: 429 too many requests", allowBare = false) == "429")
    ck("c30: status line when no leading code",
        Router.statusCode("upstream HTTP/1.1 500 — boom", allowBare = false) == "500")
    ck("c30: prose number is not a status",
        Router.statusCode("quota resets in 500 s", allowBare = false) == null)

    // ---- C30 r3 (3): retryable keyword narrowing and broadening
    ck("c30: internal server error retries", Router.retryable("Internal Server Error"))
    ck("c30: bare resolve no longer retries", !Router.retryable("cannot resolve your request"))
    ck("c30: dns failure still retries",
        Router.retryable("unable to resolve host api.example.com"))
    ck("c30: numeric 5xx still retries", Router.retryable("HTTP/1.1 500 — oops"))


    // ---- G1 r4: the residue's own shape — collectAtts runs on a REAL
    // Conversation.toJson() round-trip (chats serialise under "messages"),
    // never on a hand-written fixture, and a directory at a referenced
    // path stays a named unreadable skip (charged, read fails, refunded)
    // through that same production shape.
    run {
        val home = java.nio.file.Files.createTempDirectory("t88g1").toFile()
        try {
            File(home, "g1.txt").writeBytes(ByteArray(500))
            val conv = Conversation("g1c", "G1 round-trip", "p", "m", 1L, 2L)
            val m = Msg("user", "hi", 3L)
            m.atts.add(Att("a1", "g1.txt", "text/plain", "g1.txt", 500, "file"))
            conv.messages.add(m)
            val chats = JSONArray().put(conv.toJson())
            ck("g1: real toJson serialises under messages, never msgs",
                chats.getJSONObject(0).has("messages") &&
                    !chats.getJSONObject(0).has("msgs"))
            val det = ArrayList<String>()
            val (out, skipped) = Backup.collectAtts(chats, home, detail = det)
            ck("g1: real round-trip collects the att",
                out.length() == 1 && skipped == 0,
                "n=" + out.length() + " skipped=" + skipped + " det=" + det)
            ck("g1: collected entry carries the bare path",
                out.getJSONObject(0).optString("p") == "g1.txt")

            File(home, "sub").mkdirs()
            File(home, "a.bin").writeBytes(ByteArray(100))
            val conv2 = Conversation("g1d", "G1 dir", "p", "m", 4L, 5L)
            val m2 = Msg("user", "again", 6L)
            m2.atts.add(Att("a2", "sub", "application/octet-stream", "sub", 999, "file"))
            m2.atts.add(Att("a3", "a.bin", "application/octet-stream", "a.bin", 100, "file"))
            conv2.messages.add(m2)
            val chats2 = JSONArray().put(conv2.toJson())
            val det2 = ArrayList<String>()
            val (out2, skipped2) = Backup.collectAtts(chats2, home, budget = 4150, detail = det2)
            val paths2 = (0 until out2.length()).map { out2.getJSONObject(it).optString("p") }
            ck("g1: directory at path skips as unreadable, not over budget",
                det2.contains("skip unreadable: sub") &&
                    !det2.contains("skip over budget: sub"), "det=" + det2)
            ck("g1: unreadable refunded, later file still collected",
                paths2.contains("a.bin"), "paths=" + paths2)
            ck("g1: over-budget label math excludes the unreadable skip",
                Backup.overBudgetSkips(skipped2,
                    det2.count { it.startsWith("skip missing") },
                    det2.count { it.startsWith("skip hostile path") },
                    det2.count { it.startsWith("skip unreadable") }) == 0,
                "skipped=" + skipped2)
        } finally {
            home.deleteRecursively()
        }
    }

    // ---- G1/C5 r5 (1): the export warning names unreadable skips. The
    // old inline parts list omitted the bucket, so an unreadable-only
    // export warned "left out ()" with an empty reason.
    run {
        ck("g1 r5: unreadable-only warning names the reason",
            Backup.exportSkipParts(1, 0, 0, 1) ==
                listOf("1 unreadable on this device"),
            "parts=" + Backup.exportSkipParts(1, 0, 0, 1))
        ck("g1 r5: every bucket named, over-budget is the remainder",
            Backup.exportSkipParts(10, 2, 3, 4) == listOf(
                "2 missing on this device",
                "3 with an unusable path",
                "4 unreadable on this device",
                "1 over the 8 MB file budget"),
            "parts=" + Backup.exportSkipParts(10, 2, 3, 4))
        ck("g1 r5: over-budget-only warning unchanged",
            Backup.exportSkipParts(2, 0, 0, 0) ==
                listOf("2 over the 8 MB file budget"))
    }

    // ---- G1/C5 r5 (2): a directory at a referenced path near a full
    // budget is classified unreadable, not over-budget. big.bin (4,000 B)
    // is collected first, leaving 150 B of the 4,150 B budget — far less
    // than a directory's length, so the old order (budget check before any
    // read attempt) labelled the directory "skip over budget".
    run {
        val home = java.nio.file.Files.createTempDirectory("t88g1r5").toFile()
        try {
            File(home, "big.bin").writeBytes(ByteArray(4000))
            File(home, "sub").mkdirs()
            val conv = Conversation("g1r5", "G1 r5", "p", "m", 1L, 2L)
            val m = Msg("user", "hi", 3L)
            m.atts.add(Att("a1", "big.bin", "application/octet-stream", "big.bin", 4000, "file"))
            m.atts.add(Att("a2", "sub", "application/octet-stream", "sub", 999, "file"))
            conv.messages.add(m)
            val det = ArrayList<String>()
            val (out, skipped) = Backup.collectAtts(
                JSONArray().put(conv.toJson()), home, budget = 4150, detail = det)
            val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
            ck("g1 r5: near-budget directory is unreadable, not over budget",
                det.contains("skip unreadable: sub") &&
                    !det.contains("skip over budget: sub"), "det=" + det)
            ck("g1 r5: readable file before it still collected",
                paths.contains("big.bin") && skipped == 1,
                "paths=" + paths + " skipped=" + skipped)
            ck("g1 r5: warning parts for this export name unreadable only",
                Backup.exportSkipParts(skipped,
                    det.count { it.startsWith("skip missing") },
                    det.count { it.startsWith("skip hostile path") },
                    det.count { it.startsWith("skip unreadable") }) ==
                    listOf("1 unreadable on this device"), "det=" + det)
        } finally {
            home.deleteRecursively()
        }
    }

    println("TestMain88 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
