package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** TestMain92 — Fo E r6 group (Dec 16, fork-only Deep Research residue):
 *  flattenQuery recurses into nested JSON instead of stringifying it, and
 *  the save snapshot keeps Conversation.lastServedKey. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }

    // ---- E-1: nested objects and arrays flatten to their VALUES, not
    // their JSON toString.
    run {
        val q = JSONObject().put("topic", "x").put("n", 2)
        ck("e1 nested object -> values", ToolKit.flattenQuery(q) == "x 2",
            "'" + ToolKit.flattenQuery(q) + "'")
        val deep = JSONObject().put("a", JSONObject().put("b", "c"))
        ck("e1 deep nested -> value", ToolKit.flattenQuery(deep) == "c",
            "'" + ToolKit.flattenQuery(deep) + "'")
        val arr = JSONArray().put("a").put("b")
        ck("e1 array -> values", ToolKit.flattenQuery(arr) == "a b",
            "'" + ToolKit.flattenQuery(arr) + "'")
        val mixed = JSONObject().put("q", "covid").put("opts",
            JSONObject().put("lang", "bn"))
        ck("e1 mixed shape -> values", ToolKit.flattenQuery(mixed) == "covid bn",
            "'" + ToolKit.flattenQuery(mixed) + "'")
        val nums = JSONArray().put(1).put(2)
        ck("e1 numeric array -> values", ToolKit.flattenQuery(nums) == "1 2",
            "'" + ToolKit.flattenQuery(nums) + "'")
        ck("e1 string unchanged", ToolKit.flattenQuery("  hello ") == "hello")
        ck("e1 null -> empty", ToolKit.flattenQuery(null) == "")
    }

    // ---- E-5: the save snapshot keeps the last-reply picker's exact key.
    run {
        val c = Conversation("c1", "T", "prov", "model", 1L, 2L,
            mutableListOf(), "", false)
        c.lastServedKey = "prov|model"
        c.lastServedModel = "model"
        val snap = Store.snapshotConversation(c)
        ck("e5 snapshot keeps lastServedKey", snap.lastServedKey == "prov|model",
            "'" + snap.lastServedKey + "'")
        ck("e5 snapshot keeps lastServedModel", snap.lastServedModel == "model")
    }

    println("TestMain92 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) exitProcess(1)
}
