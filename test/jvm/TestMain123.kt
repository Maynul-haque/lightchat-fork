package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** TestMain123 — full recheck part 3 P2-17,18,20 (MCP always-allow
 *  fingerprint, plain-http parser mismatch, aggregate metadata caps
 *  + nesting depth, Dec 16). */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        // P2-17: fingerprint binds server URL + tool definition.
        run {
            val a = McpKit.toolFingerprint("s1", "https://a/mcp", "search",
                "d", "{\"type\":\"object\"}")
            ck("p2.17 fingerprint stable",
                a == McpKit.toolFingerprint("s1", "https://a/mcp", "search",
                    "d", "{\"type\":\"object\"}"))
            ck("p2.17b URL change changes fingerprint",
                a != McpKit.toolFingerprint("s1", "https://evil/mcp", "search",
                    "d", "{\"type\":\"object\"}"))
            ck("p2.17c tool redefinition changes fingerprint",
                a != McpKit.toolFingerprint("s1", "https://a/mcp", "search",
                    "d2", "{\"type\":\"object\"}") &&
                a != McpKit.toolFingerprint("s1", "https://a/mcp", "search",
                    "d", "{\"type\":\"object\",\"properties\":{}}"))
            ck("p2.17d builtin fingerprints as itself",
                McpKit.gateFingerprint("save_memory") == "save_memory")
            ck("p2.17e unknown tool has no fingerprint",
                McpKit.gateFingerprint("mcp_ghost_tool") == null)
        }

        // P2-18: backslash parser mismatch cannot skip the warning.
        run {
            ck("p2.18 backslash url refused",
                McpKit.mcpUrlHost("http://evil.example\\@192.168.1.1/mcp") == null)
            ck("p2.18b backslash url warns with auth",
                McpKit.plainHttpAuthWarn(
                    "http://evil.example\\@192.168.1.1/mcp", true))
            ck("p2.18c real LAN http no warn",
                !McpKit.plainHttpAuthWarn("http://192.168.1.1/mcp", true))
            ck("p2.18d public http warns",
                McpKit.plainHttpAuthWarn("http://evil.example/mcp", true))
            ck("p2.18e https / no-auth no warn",
                !McpKit.plainHttpAuthWarn("https://evil.example/mcp", true) &&
                    !McpKit.plainHttpAuthWarn("http://evil.example/mcp", false))
            ck("p2.18f host parsed as OkHttp sees it",
                McpKit.mcpUrlHost("https://Example.COM:8443/mcp") == "example.com")
        }

        // P2-20: schema caps + nesting depth + flatten depth.
        run {
            // deeply nested items: must not stack-overflow
            var node = JSONObject().put("type", "string")
            repeat(5000) {
                node = JSONObject().put("type", "array").put("items", node)
            }
            val sch = JSONObject().put("type", "object")
                .put("properties", JSONObject().put("a", node))
            val norm = McpKit.normSchema(sch)
            var depth = 0
            var cur = norm.getJSONObject("properties").getJSONObject("a")
            while (cur.has("items")) { depth++; cur = cur.getJSONObject("items") }
            ck("p2.20 schema nesting capped", depth <= 9, "depth=$depth")
            // property count + description + enum caps
            val props = JSONObject()
            repeat(200) { i ->
                props.put("p$i", JSONObject().put("type", "string")
                    .put("description", "x".repeat(2000))
                    .put("enum", JSONArray().apply {
                        repeat(100) { put("e".repeat(200)) } }))
            }
            val norm2 = McpKit.normSchema(JSONObject().put("properties", props))
            val p2 = norm2.getJSONObject("properties")
            ck("p2.20b property count capped", p2.length() <= 64,
                "n=${p2.length()}")
            val first = p2.getJSONObject(p2.keys().next())
            ck("p2.20c desc/enum capped",
                first.optString("description").length <= 500 &&
                    first.getJSONArray("enum").length() <= 32 &&
                    first.getJSONArray("enum").optString(0).length <= 100)
            // flattenQuery deep nesting
            var deep: Any = "leaf"
            repeat(5000) { deep = JSONObject().put("a", deep) }
            val flat = ToolKit.flattenQuery(deep)
            ck("p2.20d flattenQuery depth-bounded, no SOE",
                flat.length <= 2000, "len=${flat.length}")
            ck("p2.20e flattenQuery normal shapes intact",
                ToolKit.flattenQuery(JSONObject().put("a",
                    JSONObject().put("b", "x"))) == "x" &&
                    ToolKit.flattenQuery(JSONObject.NULL) == "" &&
                    ToolKit.flattenQuery("null") == "null")
            // withTimeout converts SOE to an error string
            fun boom(): String { return boom() }
            val r = ToolKit.withTimeout(5000) { boom() }
            ck("p2.20f withTimeout SOE -> error text",
                r.startsWith("error:"), r)
        }
    } catch (e: Throwable) {
        fail++
        println("FAIL exception ${e.javaClass.name}: ${e.message}")
        e.printStackTrace()
    }
    println("TestMain123: $pass passed, $fail failed")
    if (fail > 0) exitProcess(1)
}
