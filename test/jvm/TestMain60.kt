package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/** Batch-4 group 3: incremental memory extraction (StreamState), the
 *  attachment files carried inside a backup (collect + restore). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // 1. StreamState: snapshot after EVERY tick of a chunked stream must be
    //    byte-for-byte what a fresh full extract(rawSoFar, seenCopy) gives,
    //    with the same fresh-marker set and the same resulting seen state.
    val fixtures = listOf(
        "plain text no markers at all",
        "hello [[memory: keep me]] bye",
        "start [[mem",                    // trailing partial marker stays hidden
        "a [[memory: one]] and [[memory: two]] on one line",
        "before\n```py\n[[memory: incode]]\n```\n[[memory: after fence]]\n",
        "line\n\n\nempty lines [[memory: e]]",
        "[[memory: split-across-chunks]] tail",
        "trailing newline\n",
        "no space [[memory:no-space]] tight")
    for ((fi, fx) in fixtures.withIndex()) {
        val seen = HashSet<String>()
        val st = MemKit.StreamState(seen)
        var raw = ""
        var i = 0
        var allEqual = true
        var detail = ""
        while (i < fx.length) {
            val chunk = fx.substring(i, minOf(fx.length, i + 1 + (i % 5)))
            i += chunk.length
            raw += chunk
            st.append(chunk)
            val seenCopy = HashSet(seen)
            val (vis, freshS) = st.snapshot()
            val (visFull, freshFull) = MemKit.extract(raw, seenCopy, final = false)
            // StreamState discovers a complete line's marker during append
            // (inside this tick), extract discovers it during its own call —
            // so the per-call fresh lists can differ in WHICH call first saw
            // a marker. The invariant that must hold every tick: the visible
            // text is identical, and the total set of markers discovered by
            // the end of the tick is identical.
            val discS = HashSet(seen); discS.addAll(freshS)
            if (vis != visFull || discS != seenCopy || seen != discS) {
                allEqual = false
                detail = "tick=$i raw=«$raw» got=«$vis» want=«$visFull» " +
                    "fresh=$freshS/$freshFull seen=$seen discS=$discS"
                break
            }
        }
        ck("stream tick $fi matches full extract", allEqual, detail)
    }
    // reset: a fresh attempt starts clean
    run {
        val seen = HashSet<String>()
        val st = MemKit.StreamState(seen)
        st.append("old [[memory: a]]")
        st.snapshot()
        st.reset()
        st.append("new [[memory: b]]")
        val (vis, fresh) = st.snapshot()
        ck("reset starts clean", vis == "new " && fresh == listOf("b") &&
            seen.containsAll(setOf("a", "b")), "vis=«$vis» fresh=$fresh seen=$seen")
    }
    // a marker completing later on the same partial line is not lost
    run {
        val seen = HashSet<String>()
        val st = MemKit.StreamState(seen)
        st.append("x [[memory: late")
        st.snapshot()
        st.append("]] done\n")
        val (vis, fresh) = st.snapshot()
        ck("marker completes in the tail", vis == "x  done\n" && fresh == listOf("late"),
            "vis=«$vis» fresh=$fresh")
    }

    // 2. collectAtts: budget, missing files, hostile paths
    run {
        val home = java.nio.file.Files.createTempDirectory("t60att").toFile()
        File(home, "small.png").writeBytes(ByteArray(100))
        File(home, "big.png").writeBytes(ByteArray(500))
        val att = fun(p: String): JSONObject = JSONObject().put("path", p)
        val msgs = JSONArray().put(JSONObject().put("atts",
            JSONArray().put(att("small.png")).put(att("big.png")).put(att("gone.png"))
                .put(att("../evil")).put(att("a/b"))))
        val chats = JSONArray().put(JSONObject().put("messages", msgs))
        val (out, skipped) = Backup.collectAtts(chats, home, budget = 300)
        val paths = (0 until out.length()).map { out.getJSONObject(it).optString("p") }
        ck("collect takes in-budget existing files", paths == listOf("small.png"), "$paths")
        // C5: a missing file is now COUNTED, never silently ignored
        ck("collect counts budget + hostile + missing skips",
            skipped == 4, "skipped=$skipped")  // big over budget, ../evil, a/b, gone.png
        ck("collect encodes the payload",
            out.getJSONObject(0).optString("b") ==
                java.util.Base64.getEncoder().encodeToString(ByteArray(100)))
        home.deleteRecursively()
    }

    // 3. restoreAttFiles: writes, skips hostile; Muse residual C5 r2
    // (Dec 15): an existing file is REPLACED with the backup's bytes now —
    // a same-size stale file used to win the old early-continue.
    run {
        val home = java.nio.file.Files.createTempDirectory("t60att2").toFile()
        File(home, "existing.png").writeText("LOCAL")
        val payload = java.util.Base64.getEncoder().encodeToString("HELLO".toByteArray())
        val atts = JSONArray()
            .put(JSONObject().put("p", "new.png").put("b", payload))
            .put(JSONObject().put("p", "existing.png").put("b", payload))
            .put(JSONObject().put("p", "../bad").put("b", payload))
            .put(JSONObject().put("p", "broken.b64").put("b", "!!!not base64"))
        val j = JSONObject().put("atts", atts)
        val (n, sk) = Backup.restoreAttFiles(j, home)
        ck("restore writes the new file", n == 2 && File(home, "new.png").readText() == "HELLO",
            "n=$n")
        // Muse residual C5 r2 (Dec 15): the local copy no longer wins — the
        // backup's bytes are written even when the lengths match.
        ck("restore replaces the existing file with the backup bytes",
            File(home, "existing.png").readText() == "HELLO")
        ck("restore wrote no traversal file",
            !File(home.parentFile, "bad").exists() && !File(home, "bad").exists())
        // Muse regression (group-5): hostile + corrupt entries are COUNTED,
        // not silently dropped.
        ck("restore counts hostile + corrupt as skipped", sk == 2, "sk=$sk")
        // Muse regression (group-5): an entry over the restore budget is
        // skipped WITHOUT decoding it, and the skip is counted. A FRESH dir
        // (new.png exists in home, an existing target is left untouched, not
        // counted skipped) — there all three writable entries (new.png,
        // existing.png over budget, corrupt broken.b64) skip, plus the
        // hostile ../bad: 4 skipped, 0 written.
        val home2 = java.nio.file.Files.createTempDirectory("t60att3").toFile()
        val (n2, sk2) = Backup.restoreAttFiles(j, home2, budget = 2)
        ck("restore skips over-budget entries and counts them",
            n2 == 0 && sk2 == 4, "n2=$n2 sk2=$sk2")
        home2.deleteRecursively()
        home.deleteRecursively()
    }

    println("TestMain60 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    exitProcess(if (fails > 0) 1 else 0)
}
