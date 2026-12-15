package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Round 2 Group B regressions (review Dec 14 2026). Data-loss class:
 *  key labels/usage must stay aligned when blank/dup keys drop (P1-46),
 *  a blank assistant row with thinking is data (P1-47), the tool-call
 *  cap keeps results 1:1 (P1-53), the failure classifier no longer
 *  dead-lists models on unrelated errors or parks providers on a bare
 *  Cloudflare mention (P1-34), and the history budget counts
 *  attachments (P1-31). */
var T51pass = 0
var T51fail = 0
fun T51ck(name: String, c: Boolean) {
    if (c) { T51pass++; println("ok " + name) } else { T51fail++; println("FAIL " + name) }
}
fun T51dir(): File {
    val d = File("/tmp/lc51_" + System.nanoTime())
    d.mkdirs()
    return d
}

fun main() {
    Store.providers.clear(); Store.chats.clear(); Store.folders.clear()
    Store.memories.clear(); Store.modelParams.clear(); Store.stats.clear()
    Store.events.clear(); Store.clearLoadFailFlags()
    Store.logLines.clear()
    Store.settings = Settings("You are a helpful assistant.", "", "")

    // ---- P1-46: labels/usage aligned to the FILTERED key list ----
    run {
        val k2 = KeyVault.encrypt("key-two")
        val k3 = KeyVault.encrypt("key-three")
        val j = JSONObject()
            .put("id", "p46").put("name", "P46").put("baseUrl", "https://x/v1")
            .put("enabled", true)
            .put("keys", JSONArray().put("").put(k2).put(k3))
            .put("keyUsed", JSONArray().put(7).put(0).put(9))
            .put("keyDay", JSONArray().put("d0").put("d1").put("d2"))
            .put("keyLabels", JSONArray().put(JSONObject.NULL).put("L2").put("L3"))
        val p = Provider.from(j)
        T51ck("T51 46a keys compacted to 2", p.keys.size == 2)
        T51ck("T51 46b labels aligned", p.keyLabels.size == 2 &&
            p.keyLabels[0] == "L2" && p.keyLabels[1] == "L3")
        T51ck("T51 46c usage aligned", p.keyUsed.size == 2 &&
            p.keyUsed[0] == 0 && p.keyUsed[1] == 9)
        T51ck("T51 46d day aligned", p.keyDay.size == 2 &&
            p.keyDay[0] == "d1" && p.keyDay[1] == "d2")
        // legacy single-key provider: label list seeded to the key count
        val j2 = JSONObject()
            .put("id", "p46b").put("name", "P46B").put("baseUrl", "https://x/v1")
            .put("apiKey", KeyVault.encrypt("legacy"))
            .put("enabled", true)
        val p2 = Provider.from(j2)
        T51ck("T51 46e legacy label list seeded", p2.keyLabels.size == 1 &&
            p2.keyUsed.size == 1 && p2.keyDay.size == 1)
    }

    // ---- P1-47: a blank assistant row with thinking is data ----
    run {
        val c = Conversation("c47", "t", "", "m", 1L, 1L)
        val m = Msg("assistant", "", 2L)
        m.thinking = "step 1, step 2"
        c.messages.add(m)
        val j = c.toJson()
        val arr = j.optJSONArray("messages")
        T51ck("T51 47a thinking-only row persisted", arr != null && arr.length() == 1)
        val c2 = Conversation.from(j)
        T51ck("T51 47b round-trip keeps thinking",
            c2.messages.size == 1 && c2.messages[0].thinking == "step 1, step 2")
        // a fully empty assistant placeholder is still skipped
        val c3 = Conversation("c47b", "t", "", "m", 1L, 1L)
        c3.messages.add(Msg("assistant", "", 3L))
        T51ck("T51 47c empty placeholder still skipped",
            c3.toJson().optJSONArray("messages")?.length() == 0)
    }

    // ---- P1-53: the per-round tool-call cap keeps results 1:1 ----
    run {
        val calls = JSONArray()
        for (i in 0 until 100) {
            calls.put(JSONObject().put("id", "c" + i).put("type", "function")
                .put("function", JSONObject().put("name", "get_datetime")
                    .put("arguments", "{}")))
        }
        val r = ToolKit.runCalls(calls, gate = ToolKit.ApprovalGate { _, _ -> true })
        T51ck("T51 53a results aligned 1:1", r.first.size == 100)
        val skipped = r.first.count { it.contains("skipped") }
        T51ck("T51 53b at most 8 executed", skipped == 92)
        T51ck("T51 53c first 8 executed", r.first.take(8).none { it.contains("skipped") })
    }

    // ---- P1-34: the classifier no longer misfires ----
    run {
        // Muse residual A22 (Dec 15) supersedes the old expectation: a refusal
        // is a MODEL-level failure and fails over to the next candidate.
        T51ck("T51 34a moderation 400 fails over (A22 Dec 15)",
            Router.retryable("400 — this request was flagged by the content moderation policy"))
        T51ck("T51 34b 408 retryable", Router.retryable("408 — request timeout"))
        T51ck("T51 34c 425 retryable", Router.retryable("425 — too early"))
        T51ck("T51 34d rate limit retryable", Router.retryable("429 — rate limit exceeded"))
        T51ck("T51 34e bare 'rate' not retryable",
            !Router.retryable("400 — generated content was rated moderate"))
        Router.reset()
        val p = Provider.from(JSONObject()
            .put("id", "p34").put("name", "P34").put("baseUrl", "https://x/v1")
            .put("apiKey", KeyVault.encrypt("k")).put("enabled", true))
        val cand = Router.Candidate(p, "m1")
        Router.cool(cand, "gateway error via cloudflare edge", -1)
        // A bare Cloudflare mention parks only THIS model briefly — it must
        // not park the PROVIDER (the old code did, for 24 h).
        val cand2 = Router.Candidate(p, "m2")
        T51ck("T51 34f bare cloudflare mention does not park the provider",
            !Router.isCool(cand2))
        Router.cool(cand, "403 — Just a moment...", -1)
        T51ck("T51 34g real bot wall still parks", Router.isCool(cand))
        Router.reset()
        Router.cool(cand, "the API key does not exist", -1)
        T51ck("T51 34h key error does not dead-list the model", !Router.isDead(cand))
        Router.reset()
    }

    // ---- P1-31: the history budget counts attachment payload ----
    run {
        val d = T51dir()
        val big = File(d, "big.bin")
        val buf = ByteArray(2_400_000)
        big.writeBytes(buf)
        val att = Att("a1", "big.bin", "application/octet-stream", big.name,
            big.length(), "binary")
        val h1 = ArrayList<Msg>()
        h1.add(Msg("user", "small", 1L))
        h1.add(Msg("assistant", "ok", 2L))
        val heavy = Msg("user", "look", 3L)
        heavy.atts.add(att)
        h1.add(heavy)
        val arr1 = ChatClient.historyJson("sys", h1, null, true, true, "", "m")
        val h2 = ArrayList<Msg>()
        h2.add(Msg("user", "small", 1L))
        h2.add(Msg("assistant", "ok", 2L))
        val arr2 = ChatClient.historyJson("sys", h2, null, true, true, "", "m")
        T51ck("T51 31a attachment weight trims history", arr1.length() < arr2.length())
        d.deleteRecursively()
    }

    println("TestMain51 TOTAL: $T51pass PASS, $T51fail FAIL")
    if (T51fail > 0) kotlin.system.exitProcess(1)
}
