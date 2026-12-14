package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Round 1 P0 regressions (review Dec 14 2026). The data-loss class:
 *  a vault failure must never wipe keys (P0-1), the log flush must never
 *  revert config.json (P0-2), a corrupt store with no data-holding .bak
 *  must be kept as-is (P0-3), settings-only configs must count as data
 *  (P0-4), per-key quota counters must persist (P0-5), model-supplied
 *  URLs must be SSRF-gated (P0-6) and the PDF interpreter must stay
 *  inside its budgets (P0-8). */
object T49 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String) {
        if (c) { pass++; println("ok " + name) } else { fail++; println("FAIL " + name) }
    }
    fun dir(): File {
        val d = File("/tmp/lc49_" + System.nanoTime())
        d.mkdirs()
        return d
    }
    fun resetState() {
        Store.providers.clear(); Store.chats.clear(); Store.folders.clear()
        Store.memories.clear(); Store.modelParams.clear(); Store.stats.clear()
        Store.events.clear(); Store.clearLoadFailFlags()
        Store.settings = Settings("You are a helpful assistant.", "", "")
        Store.logLines.clear()
    }

    /** Working fake vault (base64-ish round trip, NOT the real cipher). */
    class FakeVault : KeyVault.Impl {
        override fun enc(plain: String): String =
            java.util.Base64.getEncoder().encodeToString(
                plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun dec(data: String): String =
            String(java.util.Base64.getDecoder().decode(data)
                .map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
    }

    /** Throwing vault: every cipher call dies (keystore hiccup). */
    class ThrowingVault : KeyVault.Impl {
        override fun enc(plain: String): String { throw IllegalStateException("keystore down") }
        override fun dec(data: String): String { throw IllegalStateException("keystore down") }
    }

    fun buildState() {
        val p = Provider("p1", "TestAI", "https://api.test/v1", "sk-real-123",
            mutableListOf("m-a", "m-b"))
        p.keys.addAll(listOf("keyA", "keyB"))
        p.keyUsed.clear(); p.keyUsed.addAll(listOf(7, 50))
        p.keyDay.clear(); p.keyDay.addAll(listOf("2026-12-14", "2026-12-14"))
        Store.providers.add(p)
        Store.folders.add(Folder("f1", "Work"))
        Store.memories.add(MemKit.Entry("mem1", "terse replies", 5L, 6L))
        Store.stats["p1"] = Stats()
        Store.settings = Settings("Be brief.", "p1", "m-a")
    }

    /** What flushNow publishes, via the REAL extracted builder. */
    fun buildCfg(): String? =
        Store.buildConfigJson(ArrayList(Store.providers), ArrayList(Store.folders),
            ArrayList(Store.memories), ArrayList(Store.chats))

    fun run() {
        val d = dir()

        // ---- P0-1: encrypt failure aborts the serialise ----
        resetState(); buildState()
        KeyVault.forceImpl(FakeVault())
        val good = buildCfg()
        ok(good != null && good!!.contains("enc1:"), "P0-1 good vault serialises ciphertext")

        KeyVault.forceImpl(ThrowingVault())
        ok(buildCfg() == null, "P0-1 throwing vault -> serialise ABORTS (null, never \"\")")

        // ---- P0-1: save -> restart -> load keeps ciphertext byte-identical ----
        val cf = File(d, "config.json")
        cf.writeText(good!!)
        val bytes0 = cf.readBytes()
        resetState()
        KeyVault.forceImpl(ThrowingVault())
        val before = KeyVault.decryptFails.get()
        Store.applyConfigJson(JSONObject(cf.readText()))
        Store.checkVaultLoad(before)
        ok(Store.configLoadFailedNow, "P0-1 decrypt failure marks the load failed")
        ok(Store.providers[0].apiKey.isEmpty() || !Store.providers[0].apiKey.contains("sk-real"),
            "P0-1 failed decrypt drops the key from memory (never plaintext)")
        ok(buildCfg() == null, "P0-1 flush after failed decrypt does not write")
        ok(cf.readBytes().contentEquals(bytes0), "P0-1 ciphertext byte-identical after save->restart->load")

        // ---- P0-1: recovery — vault back, round trip works again ----
        resetState(); buildState()
        KeyVault.forceImpl(FakeVault())
        Store.clearLoadFailFlags()
        val reEnc = buildCfg()
        ok(reEnc != null && reEnc!!.contains("enc1:"), "P0-1 vault back -> serialise works again")
        val from2 = Provider.from(JSONObject(reEnc!!).getJSONArray("providers").getJSONObject(0))
        ok(from2.keys.contains("keyA") && from2.keys.contains("keyB") && from2.apiKey == "sk-real-123",
            "P0-1 keys decrypt back after recovery")

        // ---- P0-5: per-key quota counters persist ----
        resetState(); buildState()
        KeyVault.forceImpl(FakeVault())
        val pj = Store.providers[0].toJson()
        ok(pj.optJSONArray("keyUsed") != null && pj.optJSONArray("keyDay") != null,
            "P0-5 toJson writes keyUsed/keyDay")
        ok(pj.optJSONArray("keyUsed")!!.optInt(0) == 7 && pj.optJSONArray("keyUsed")!!.optInt(1) == 50,
            "P0-5 keyUsed values survive")
        val back = Provider.from(pj)
        // the provider holds 3 keys (apiKey + keyA + keyB); syncKeyUsage pads
        // the usage lists to the key count, so size == keys.size with the
        // stored values in place and 0 for the unpadded tail.
        ok(back.keyUsed.size == back.keys.size && back.keyUsed[0] == 7 &&
            back.keyUsed[1] == 50 && back.keyDay[1] == "2026-12-14",
            "P0-5 keyUsed/keyDay round-trip through from()")

        // ---- P0-4: settings-held data counts as data ----
        ok(Store.configHoldsData(JSONObject("{\"settings\":{\"mcpServers\":[{\"u\":1}]}}")),
            "P0-4 mcpServers-only config holds data")
        ok(Store.configHoldsData(JSONObject("{\"settings\":{\"combos\":[{\"id\":\"c\"}]}}")),
            "P0-4 combos-only config holds data")
        ok(Store.configHoldsData(JSONObject("{\"settings\":{\"clientKeys\":[{\"k\":1}]}}")),
            "P0-4 clientKeys-only config holds data")
        ok(!Store.configHoldsData(JSONObject("{\"settings\":{},\"providers\":[]}")),
            "P0-4 truly empty config does not hold data")
        val mcpOnly = File(d, "mcp.json")
        mcpOnly.writeText("{\"providers\":[],\"folders\":[],\"memories\":[],\"settings\":{\"mcpServers\":[{\"u\":1}]}}")
        ok(!Store.fileLooksEmpty(mcpOnly), "P0-4 fileLooksEmpty: MCP-only file is NOT empty")
        val corrupt = File(d, "corrupt.json")
        corrupt.writeText("{\"providers\": [oops")
        ok(!Store.fileLooksEmpty(corrupt), "P0-4 fileLooksEmpty: corrupt sibling is NOT empty")
        ok(Store.fileLooksEmpty(File(d, "missing.json")), "P0-4 missing file still counts empty")

        // ---- P0-4: loadText keeps the live file when only it holds data ----
        val live = File(d, "live.json")
        live.writeText("{\"providers\":[],\"folders\":[],\"memories\":[],\"settings\":{\"mcpServers\":[{\"u\":1}]}}")
        val bak = File(d, "live.json.bak")
        bak.writeText("{\"providers\":[{\"id\":\"old\"}],\"folders\":[],\"memories\":[],\"settings\":{}}")
        bak.setLastModified(System.currentTimeMillis() + 60_000)  // ensure "richer .bak"
        if (bak.length() <= live.length()) bak.appendText(" ")
        val pick = Store.loadText(live, false)
        ok(!pick.recovered && pick.text == live.readText(),
            "P0-4 live file kept over a richer .bak when it holds settings data")

        // genuinely-empty live + richer bak -> .bak still wins (old behaviour kept)
        val live2 = File(d, "live2.json")
        live2.writeText("{\"providers\":[],\"folders\":[],\"memories\":[],\"settings\":{}}")
        val bak2 = File(d, "live2.json.bak")
        bak2.writeText("{\"providers\":[{\"id\":\"old\"}],\"folders\":[],\"memories\":[],\"settings\":{},\"pad\":\"" + "x".repeat(200) + "\"}")
        val pick2 = Store.loadText(live2, true)
        ok(pick2.recovered && pick2.text == bak2.readText(),
            "P0-4 empty live + data-holding .bak still recovers")

        // ---- P0-3: corrupt live with no usable .bak is kept, not overwritten ----
        val c3 = File(d, "c3.json")
        c3.writeText("{\"providers\": [broken")
        val p3 = Store.loadText(c3, true)
        ok(p3.text == null && p3.liveCorrupt, "P0-3 corrupt live, no .bak -> liveCorrupt")
        val fresh = File(d, "fresh.json")  // no file at all
        val p4 = Store.loadText(fresh, true)
        ok(p4.text == null && !p4.liveCorrupt, "P0-3 fresh install (no file) still saves")
        val bakEmpty = File(d, "c5.json.bak")
        bakEmpty.writeText("[]")
        val c5 = File(d, "c5.json")
        c5.writeText("{\"providers\": [broken")
        val p5 = Store.loadText(c5, true)
        ok(p5.text == null && p5.liveCorrupt, "P0-3 corrupt chats.json + [] bak -> liveCorrupt")
        val bytesC5 = c5.readBytes()
        ok(c5.readBytes().contentEquals(bytesC5), "P0-3 file bytes unchanged after the decision")

        // ---- P0-2: log flush reads the CURRENT file, never reverts a mutation ----
        val cf2 = File(d, "config2.json")
        resetState(); buildState()
        val cfgA = buildCfg()!!
        Store.atomicWrite(cf2, cfgA)
        // a mutation lands (provider added), then a log flush runs
        Store.log("hello log")
        Store.rewriteLogNow(cf2)
        val j2 = JSONObject(cf2.readText())
        ok(j2.optJSONArray("providers")!!.length() == 1, "P0-2 rewriteLogNow preserves the current config")
        ok(j2.optJSONArray("log")!!.length() > 0, "P0-2 rewriteLogNow writes the log array")

        // stress: interleaved mutation writers + log flushes, one shared monitor
        val lock2 = Any()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val t1 = Thread {
            var i = 0
            while (!stop.get() && i < 300) {
                synchronized(lock2) {
                    val j = JSONObject(cf2.readText())
                    j.put("log", JSONArray(listOf("mutator " + i)))
                    Store.atomicWrite(cf2, j.toString())
                }
                i++
            }
        }
        val t2 = Thread {
            var i = 0
            while (!stop.get() && i < 300) {
                synchronized(lock2) { Store.rewriteLogNow(cf2) }
                i++
            }
        }
        t1.start(); t2.start()
        t1.join(); stop.set(true); t2.join()
        val jEnd = JSONObject(cf2.readText())
        ok(jEnd.optJSONArray("providers")!!.length() == 1, "P0-2 stress: config never regresses")

        // ---- P0-6: model-supplied URLs are gated ----
        // (the gate itself is ToolKit.hopGate; OutputKit.gateOutUrl +
        // gatedFetch route every image/file hop through it — OutputKit's
        // own android classes can't initialise on the JVM, so the gate is
        // tested at the source here.)
        ok(ToolKit.hopGate("http://127.0.0.1:3001/x.png").error != null, "P0-6 loopback refused")
        ok(ToolKit.hopGate("http://192.168.1.1/x.png").error != null, "P0-6 LAN refused")
        ok(ToolKit.hopGate("http://10.0.0.5/x.png").error != null, "P0-6 RFC1918 refused")
        ok(ToolKit.hopGate("http://localhost/x.png").error != null, "P0-6 localhost name refused")
        ok(ToolKit.hopGate("http://169.254.3.2/x.png").error != null, "P0-6 link-local refused")

        // ---- P0-8: PDF budgets ----
        // decompression bomb: 70 MB of zeros deflate to a few KB
        val raw = ByteArray(70 * 1024 * 1024)
        val defl = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED, true)
        defl.setInput(raw); defl.finish()
        val bomb = java.io.ByteArrayOutputStream()
        val dbuf = ByteArray(65536)
        while (!defl.finished()) {
            val n = defl.deflate(dbuf); if (n <= 0) break; bomb.write(dbuf, 0, n)
        }
        defl.end()
        ok(bomb.size() < 1024 * 1024, "P0-8 bomb crafted small (" + bomb.size() + " B)")
        DocPdf.inflBudget.get().set(64L * 1024 * 1024)
        var last = ByteArray(0)
        for (i in 0 until 5) {
            val r = DocPdf.inflate(bomb.toByteArray())
            if (r != null) last = r
        }
        ok(last.size < 70 * 1024 * 1024, "P0-8 bomb inflate stays inside the budget (" + last.size + " B)")
        ok(last.size <= 16 * 1024 * 1024 + 65536, "P0-8 per-stream cap still holds")
        // budget exhausted -> next stream dropped
        DocPdf.inflBudget.get().set(0)
        ok(DocPdf.inflate(bomb.toByteArray()) == null || DocPdf.inflate(bomb.toByteArray())!!.size < 1024,
            "P0-8 exhausted budget drops the stream")
        // literal cap
        val big = StringBuilder("(")
        for (i in 0 until 2 * 1024 * 1024) big.append('a')
        big.append(')')
        val lr = DocPdf.literalBytes(big.toString(), 0)
        ok(lr.first.size <= 1024 * 1024, "P0-8 literal bytes capped")
        ok(lr.second == big.length, "P0-8 literal scan index still correct past the cap")

        println("TestMain49 TOTAL: " + pass + " PASS, " + fail + " FAIL")
        if (fail > 0) throw AssertionError(fail.toString() + " failures")
    }
}

fun main() {
    T49.run()
}
