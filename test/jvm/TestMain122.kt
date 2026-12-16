package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import kotlin.system.exitProcess

/** TestMain122 — full recheck part 3 P2-13,14,15,16,19 (search/SSRF/
 *  MCP-cancel/snapshot/budget, Dec 16). Socket e2e is CI-must-confirm
 *  if the sandbox blocks loopback TCP. */
fun main() {
    var pass = 0
    var fail = 0
    fun ck(name: String, ok: Boolean, note: String = "") {
        if (ok) pass++ else { fail++; println("FAIL $name $note") }
    }
    try {
        // P2-13: search_documents with a huge distinct-token query
        // completes fast and still finds the distinctive term.
        run {
            val page = "lorem ipsum ".repeat(4000) + "zebraunicorn " +
                "dolor sit amet ".repeat(4000)
            val ctx = ToolKit.ToolCtx(docPages = {
                listOf(ToolKit.ToolCtx.DocPage("doc", 1, page))
            })
            val q = (1..5000).joinToString(" ") { "token$it" } + " zebraunicorn"
            val t0 = System.currentTimeMillis()
            val calls = JSONArray().put(JSONObject().put("id", "c1")
                .put("type", "function").put("function", JSONObject()
                    .put("name", "search_documents")
                    .put("arguments", JSONObject().put("query", q).toString())))
            val (results, _) = ToolKit.runCalls(calls, HashMap(), ctx,
                ToolKit.ApprovalGate { _, _ -> true })
            val ms = System.currentTimeMillis() - t0
            ck("p2.13 huge-token query bounded", ms < 10000, "ms=$ms")
            ck("p2.13b distinctive term still found",
                results.firstOrNull()?.contains("zebraunicorn") == true,
                results.firstOrNull()?.take(120) ?: "none")
        }

        // P2-14: special-use ranges refused; public still allowed.
        run {
            fun priv(ip: String) = ToolKit.isPrivateInet(InetAddress.getByName(ip))
            ck("p2.14 benchmarking 198.18/15 refused",
                priv("198.18.0.1") && priv("198.19.255.1"))
            ck("p2.14b 192.0.0.0/24 refused", priv("192.0.0.9"))
            ck("p2.14c documentation nets refused",
                priv("192.0.2.1") && priv("198.51.100.1") && priv("203.0.113.1"))
            ck("p2.14d v6 doc/teredo/nat64-local refused",
                priv("2001:db8::1") && priv("2001::1") && priv("64:ff9b:1::1"))
            ck("p2.14e public still allowed",
                !priv("8.8.8.8") && !priv("2001:4860:4860::8888") &&
                    !priv("198.20.0.1"))
            // pinned DNS refuses a mismatched host outright
            val dns = ToolKit.pinnedDns("example.com",
                listOf(InetAddress.getByName("8.8.8.8")))
            ck("p2.14f pinned host served",
                dns.lookup("EXAMPLE.com").size == 1)
            var refused = false
            try { dns.lookup("127.0.0.1") }
            catch (e: java.net.UnknownHostException) { refused = true }
            ck("p2.14g mismatched host refused, no system fallback", refused)
            // hopGate refuses literal private/special hosts (no DNS needed)
            ck("p2.14h hopGate refuses 127.0.0.1",
                ToolKit.hopGate("http://127.0.0.1/x").error != null)
            ck("p2.14i hopGate refuses numeric-ip loopback form",
                ToolKit.hopGate("http://2130706433/x").error != null,
                ToolKit.hopGate("http://2130706433/x").error ?: "allowed")
            ck("p2.14j hopGate refuses benchmarking literal",
                ToolKit.hopGate("http://198.18.0.5/x").error != null)
        }

        // P2-15/16: MCP snapshot reads + disconnect cancels live calls.
        run {
            val srv = McpServer("p215", "S", "https://example.com/mcp",
                true, "Authorization", "secret")
            Store.editMcpServers { it.add(srv) }
            try {
                ck("p2.16 server() snapshot read",
                    McpKit.server("p215")?.name == "S")
                // a tracked live call is cancelled by disconnect
                val client = okhttp3.OkHttpClient()
                val call = client.newCall(okhttp3.Request.Builder()
                    .url("https://example.com/mcp").build())
                McpKit.trackLive("p215", call)
                McpKit.disconnect("p215")
                ck("p2.15 disconnect cancels tracked live call", call.isCanceled())
                // prune with the server turned off does not throw/CME
                Store.editMcpServers { srv.enabled = false }
                McpKit.prune()
                ck("p2.16b prune over snapshot ok", McpKit.status("p215") == "idle")
            } finally {
                Store.editMcpServers { it.removeAll { s -> s.id == "p215" } }
            }
        }

        // P2-19: wall-clock remaining + cancelled-token checks.
        run {
            ck("p2.19 remainingMs",
                ChatClient.remainingMs(10000, 4000) == 6000L &&
                    ChatClient.remainingMs(10000, 15000) == 0L)
            val token = 987654321L
            ck("p2.19b token not cancelled before cancel",
                !WebSearch.isCancelled(token))
            WebSearch.cancelRace(token)
            ck("p2.19c token cancelled after cancelRace",
                WebSearch.isCancelled(token))
        }
    } catch (e: Throwable) {
        fail++
        println("FAIL exception ${e.javaClass.name}: ${e.message}")
        e.printStackTrace()
    }
    println("TestMain122: $pass passed, $fail failed")
    if (fail > 0) exitProcess(1)
}
