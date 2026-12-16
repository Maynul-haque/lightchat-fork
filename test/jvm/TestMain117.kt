package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** TestMain117 — full-recheck PART 1 (data) P2 items, fork (Dec 16):
 *  P2-1 configHoldsData counts settings secrets/scalars + usage
 *  sections; P2-2 explicit deletions while vault-locked stay deleted
 *  (merge save + heal); P2-3 fillMissingSections never blanks live
 *  secrets on encrypt failure; P2-4 portable backup round-trips a key
 *  whose plaintext starts with "enc1:"; P2-5 atomicWrite fallback
 *  throws instead of deleting the live file and reporting success;
 *  P2-6 legacy transient "Searching the web…" note relabels on load;
 *  P2-7 persisted log comes from the picked (.bak) text; P2-8 a TLS
 *  key that cannot decrypt right now keeps the stored pair. */
object T117 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String, note: String = "") {
        if (c) { pass++; println("ok " + name) }
        else { fail++; println("FAIL " + name + " " + note) }
    }

    fun dir(): File {
        val d = File("/tmp/lc117_" + System.nanoTime())
        d.mkdirs()
        return d
    }

    class FakeVault : KeyVault.Impl {
        override fun enc(plain: String): String =
            java.util.Base64.getEncoder().encodeToString(
                plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun dec(data: String): String =
            String(java.util.Base64.getDecoder().decode(data)
                .map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
    }

    /** Working vault, different key: old ciphertext never decrypts. */
    class FreshVault : KeyVault.Impl {
        override fun enc(plain: String): String =
            java.util.Base64.getEncoder().encodeToString(("FV2:" + plain).toByteArray(Charsets.UTF_8))
        override fun dec(data: String): String {
            val s = String(java.util.Base64.getDecoder().decode(data), Charsets.UTF_8)
            if (!s.startsWith("FV2:")) throw IllegalStateException("bad tag")
            return s.substring(4)
        }
    }

    /** Encrypt always fails, decrypt works: mid-session vault hiccup. */
    class EncFailVault : KeyVault.Impl {
        override fun enc(plain: String): String { throw IllegalStateException("enc down") }
        override fun dec(data: String): String = FakeVault().dec(data)
    }

    fun resetState() {
        Store.providers.clear(); Store.chats.clear(); Store.folders.clear()
        Store.memories.clear(); Store.modelParams.clear(); Store.stats.clear()
        Store.events.clear(); Store.clearLoadFailFlags()
        Store.settings = Settings("You are a helpful assistant.", "", "")
        Store.logLines.clear()
        Store.bootLoadDone = true
        KeyVault.onVaultHealed = null
    }

    fun run() {
        val loc0 = Store.configLocator
        try {
            // ---------- P2-1: configHoldsData ----------
            KeyVault.forceImpl(FakeVault())
            val defCfg = JSONObject()
                .put("providers", JSONArray()).put("folders", JSONArray())
                .put("memories", JSONArray())
                .put("settings", Settings("You are a helpful assistant.", "", "").toJson())
                .put("stats", JSONObject()).put("events", JSONArray())
                .put("modelParams", JSONObject())
                .put("log", JSONArray().put("12-16 00:00:00 boot"))
            ok(!Store.configHoldsData(defCfg),
                "p2-1a fresh defaults + log only = empty")
            fun withSettings(mutate: (Settings) -> Unit): JSONObject {
                val s = Settings("You are a helpful assistant.", "", "")
                mutate(s)
                return JSONObject().put("settings", s.toJson())
            }
            ok(Store.configHoldsData(withSettings { it.unifiedKey = "uni-1" }),
                "p2-1b unified key only = data")
            ok(Store.configHoldsData(withSettings { it.searchTavilyKey = "tav-1" }),
                "p2-1c search key only = data")
            ok(Store.configHoldsData(withSettings { it.systemPrompt = "Be terse." }),
                "p2-1d custom system prompt = data")
            ok(Store.configHoldsData(withSettings { it.theme = "light" }),
                "p2-1e non-default scalar = data")
            ok(Store.configHoldsData(withSettings {
                it.promptTemplates = mutableListOf("Mine:\n\n") }),
                "p2-1f edited prompt templates = data")
            ok(Store.configHoldsData(withSettings {
                it.deadModels["p1"] = mutableSetOf("m-x") }),
                "p2-1g deadModels = data")
            ok(Store.configHoldsData(withSettings {
                it.comboResults["p1|m"] = Router.ComboResult(true, false, 5L) }),
                "p2-1h comboResults = data")
            ok(Store.configHoldsData(JSONObject().put("stats",
                JSONObject().put("p1|m", JSONObject()))), "p2-1i stats = data")
            ok(Store.configHoldsData(JSONObject().put("events",
                JSONArray().put(JSONObject()))), "p2-1j events = data")
            ok(Store.configHoldsData(JSONObject().put("modelParams",
                JSONObject().put("p1|m", JSONObject()))), "p2-1k modelParams = data")

            // Both-lost signature: live holds ONLY a unified key, chats
            // empty, richer .bak beside it — live must win now.
            run {
                val d = dir()
                val live = File(d, "config.json")
                val liveBody = withSettings { it.unifiedKey = "uni-live" }.toString()
                live.writeText(liveBody)
                val rich = JSONObject().put("providers",
                    JSONArray().put(JSONObject().put("id", "p9")
                        .put("name", "Old").put("baseUrl", "https://old/v1")))
                    .put("settings", Settings("You are a helpful assistant.", "", "").toJson())
                File(d, "config.json.bak").writeText(rich.toString() +
                    " ".repeat(liveBody.length + 10))
                val pick = Store.loadText(live, true)
                ok(!pick.recovered && pick.text == liveBody,
                    "p2-1l secret-only live not overwritten by richer .bak")
                // Corrupt live + .bak holding only a secret: recover it.
                live.writeText("{corrupt")
                File(d, "config.json.bak").writeText(liveBody)
                val pick2 = Store.loadText(live, true)
                ok(pick2.recovered && pick2.text == liveBody,
                    "p2-1m secret-only .bak is a usable recovery source")
            }

            // ---------- P2-7: log from picked text ----------
            run {
                val bakText = JSONObject()
                    .put("log", JSONArray().put("bak-line-1").put("bak-line-2"))
                    .toString()
                val la = Store.cfgLogArray(bakText)
                ok(la.length() == 2 && la.optString(0) == "bak-line-1",
                    "p2-7a log read from picked (.bak) text")
                ok(Store.cfgLogArray(null).length() == 0,
                    "p2-7b no picked text = empty log")
                resetState()
                Store.mergePersistedLog(la)
                ok(Store.logLines == listOf("bak-line-1", "bak-line-2"),
                    "p2-7c .bak log survives the merge", Store.logLines.toString())
            }

            // ---------- P2-6: legacy transient searching note ----------
            run {
                val ms = arrayListOf(
                    Msg("user", "q", 1L),
                    Msg("note", "🔍 Searching the web…", 2L))
                ok(markInterruptedTail(ms, 9L), "p2-6a legacy searching note converts")
                ok(ms[1].content == "🔍 Searching the web — interrupted",
                    "p2-6b relabelled interrupted, not left searching", ms[1].content)
                ok(ms.last().role == "error", "p2-6c interrupted turn gets Retry")
                val ms2 = arrayListOf(
                    Msg("user", "q", 1L),
                    Msg("note", "🔍 Searching the web…", 2L),
                    Msg("assistant", "done", 3L))
                markInterruptedTail(ms2, 9L)
                ok(ms2.size == 3 && ms2[1].content.endsWith("interrupted"),
                    "p2-6d completed reply after it: relabel only, no error")
                val ms3 = arrayListOf(
                    Msg("user", "q", 1L),
                    Msg("note", "🔍 Searched the web — 3 results", 2L),
                    Msg("assistant", "done", 3L))
                ok(!markInterruptedTail(ms3, 9L) &&
                    ms3[1].content == "🔍 Searched the web — 3 results",
                    "p2-6e finished search note untouched")
            }

            // ---------- P2-5: atomicWrite fallback ----------
            run {
                val d = dir()
                val f = File(d, "config.json")
                Store.atomicWrite(f, "one")
                Store.atomicWrite(f, "two-two")
                ok(f.readText() == "two-two", "p2-5a normal write + overwrite")
                // Target is a NON-EMPTY directory: rename fails, copy
                // fails, delete fails — old code returned normally with
                // the file gone/unwritten; now it must throw and leave
                // the target exactly as it was.
                val dirF = File(d, "chats.json")
                dirF.mkdirs(); File(dirF, "keep.txt").writeText("keep")
                var threw = false
                try { Store.atomicWrite(dirF, "new") }
                catch (e: Exception) { threw = true }
                ok(threw, "p2-5b ultimate failure throws (dirty flag kept)")
                ok(File(dirF, "keep.txt").readText() == "keep",
                    "p2-5c live target not deleted/truncated on failure")
            }

            // ---------- P2-8: TLS key decrypt failure keeps pair ----------
            run {
                KeyVault.forceImpl(FakeVault())
                val ct = KeyVault.encrypt("pkcs8-b64")
                ok(TlsKit.storedKeyPlain(ct) == "pkcs8-b64",
                    "p2-8a decryptable stored key loads")
                KeyVault.forceImpl(FreshVault())
                ok(TlsKit.storedKeyPlain(ct) == null,
                    "p2-8b undecryptable ciphertext = keep pair, TLS off this run")
                ok(TlsKit.storedKeyPlain("") == "",
                    "p2-8c blank stored value still regenerates")
                KeyVault.forceImpl(FakeVault())
            }

            // ---------- P2-4: enc1: plaintext key backup round-trip ----------
            run {
                KeyVault.forceImpl(FakeVault())
                val p = Provider("p1", "TestAI", "https://api.test/v1", "",
                    mutableListOf("m-a"))
                p.keys.clear(); p.keys.add("enc1:not-a-ciphertext")
                p.keys.add("enc1plain:also-literal"); p.syncKeyUsage()
                p.customHeaders["X-Auth"] = "enc1:header-literal"
                val s = Settings("Be brief.", "", "")
                s.unifiedKey = "enc1:uni-literal"
                s.clientKeys.add(ClientKey("ck1", "phone", "enc1:client-literal", 1L))
                s.mcpServers.add(McpServer("m1", "srv", "https://mcp.test",
                    true, "Authorization", "enc1:mcp-literal"))
                val cfg = JSONObject()
                    .put("providers", JSONArray().put(p.toJson()))
                    .put("settings", s.toJson())
                // Export: decrypt key fields (portable form).
                val brokenExp = Backup.decryptKeyFields(cfg)
                ok(brokenExp.isEmpty(), "p2-4a export decrypts clean",
                    brokenExp.toString())
                val expKeys = cfg.getJSONArray("providers").getJSONObject(0)
                    .getJSONArray("keys")
                ok(expKeys.optString(0) == "enc1plain:enc1:not-a-ciphertext",
                    "p2-4b enc1: plaintext escaped on export", expKeys.optString(0))
                // Import on a fresh device vault: rekey, then load.
                val brokenImp = ArrayList<String>()
                Backup.prepareConfig(cfg, brokenImp)
                ok(brokenImp.isEmpty(), "p2-4c import reports nothing broken",
                    brokenImp.toString())
                resetState()
                Store.applyConfigJson(cfg)
                val rp = Store.providers[0]
                ok(rp.validKeys().contains("enc1:not-a-ciphertext") &&
                    rp.validKeys().contains("enc1plain:also-literal"),
                    "p2-4d literal keys survive the round-trip",
                    rp.validKeys().toString())
                ok(rp.customHeaders["X-Auth"] == "enc1:header-literal",
                    "p2-4e header literal survives")
                ok(Store.settings.unifiedKey == "enc1:uni-literal" &&
                    Store.settings.clientKeys[0].key == "enc1:client-literal" &&
                    Store.settings.mcpServers[0].headerValue == "enc1:mcp-literal",
                    "p2-4f settings/client/MCP literals survive")
            }

            // ---------- P2-3: fillMissingSections encrypt failure ----------
            run {
                val d = dir()
                val f = File(d, "config.json")
                KeyVault.forceImpl(FakeVault())
                resetState()
                Store.settings.unifiedKey = "uni-live"
                Store.settings.searchTavilyKey = "tav-live"
                Store.settings.clientKeys.add(
                    ClientKey("ck1", "phone", "client-live", 1L))
                Store.settings.mcpServers.add(McpServer("m1", "srv",
                    "https://mcp.test", true, "Authorization", "mcp-live"))
                // Disk config carries the same secrets as ciphertext.
                val diskCfg = JSONObject().put("settings", Store.settings.toJson())
                f.writeText(diskCfg.toString())
                Store.configLocator = { f }
                val diskUniCt = diskCfg.getJSONObject("settings").optString("unifiedKey")
                // Encrypt path dies mid-session; restore omits settings.
                KeyVault.forceImpl(EncFailVault())
                val cfg = JSONObject().put("providers", JSONArray())
                val broken = Store.fillMissingSections(cfg)
                val sj = cfg.getJSONObject("settings")
                ok(sj.optString("unifiedKey") == diskUniCt &&
                    sj.optString("unifiedKey").isNotBlank(),
                    "p2-3a disk ciphertext kept, secret not blanked")
                ok(sj.getJSONArray("clientKeys").getJSONObject(0)
                        .optString("key").isNotBlank() &&
                    sj.getJSONArray("mcpServers").getJSONObject(0)
                        .optString("headerValue").isNotBlank(),
                    "p2-3b client/MCP ciphertext kept too")
                ok(broken.isEmpty(), "p2-3c nothing broken when disk copy exists",
                    broken.toString())
                // No disk ciphertext to keep: owner named, not silent.
                Store.settings.searchExaKey = "exa-new-never-saved"
                val cfg2 = JSONObject().put("providers", JSONArray())
                val broken2 = Store.fillMissingSections(cfg2)
                ok(broken2.contains("settings · searchExaKey"),
                    "p2-3d unkeepable secret named in broken list",
                    broken2.toString())
                KeyVault.forceImpl(FakeVault())
            }

            // ---------- P2-2: deletions while vault-locked ----------
            run {
                val d = dir()
                val f = File(d, "config.json")
                KeyVault.forceImpl(FakeVault())
                resetState()
                val p1 = Provider("p1", "Keep", "https://api.test/v1", "",
                    mutableListOf("m-a"))
                p1.keys.clear(); p1.keys.add("sk-old-1"); p1.syncKeyUsage()
                p1.customHeaders["X-Delete"] = "hdr-del"
                p1.customHeaders["X-Keep"] = "hdr-keep"
                val p2 = Provider("p2", "DeleteMe", "https://api2.test/v1", "",
                    mutableListOf("m-b"))
                p2.keys.clear(); p2.keys.add("sk-old-2"); p2.syncKeyUsage()
                val s0 = Settings("Be brief.", "", "")
                s0.unifiedKey = "uni-old"
                s0.clientKeys.add(ClientKey("ck1", "phone", "client-old", 1L))
                s0.mcpServers.add(McpServer("m1", "srv", "https://mcp.test",
                    true, "Authorization", "mcp-old"))
                val body = JSONObject()
                    .put("providers", JSONArray().put(p1.toJson()).put(p2.toJson()))
                    .put("settings", s0.toJson()).toString()
                f.writeText(body)
                Store.configLocator = { f }
                // Boot under a regenerated keystore: everything blanked.
                resetState()
                KeyVault.forceImpl(FreshVault())
                val d0 = KeyVault.decryptFails.get()
                Store.applyConfigJson(JSONObject(body))
                Store.checkVaultLoad(d0)
                ok(Store.configLoadFailedNow, "p2-2a vault-locked load flagged")
                // Explicit deletions while locked + one re-entered key.
                Store.providers.removeAll { it.id == "p2" }
                Store.providers[0].edit { customHeaders.remove("X-Delete") }
                Store.settings.clientKeys.clear()
                Store.settings.mcpServers.clear()
                Store.providers[0].edit {
                    keys.clear(); keys.add("sk-new-1"); syncKeyUsage() }
                // Merge save: deleted header/entry must not come back,
                // untouched header ciphertext preserved verbatim.
                val merged = Store.buildConfigJson(
                    ArrayList(Store.providers), emptyList(), emptyList(), emptyList())
                ok(merged != null, "p2-2b merge save allowed after re-entry")
                val mj = JSONObject(merged!!)
                val mp1 = mj.getJSONArray("providers").getJSONObject(0)
                ok(mj.getJSONArray("providers").length() == 1,
                    "p2-2c deleted provider stays deleted in merge save")
                ok(!mp1.getJSONObject("customHeaders").has("X-Delete"),
                    "p2-2d deleted header not copied back in merge save")
                ok(mp1.getJSONObject("customHeaders").optString("X-Keep")
                        .startsWith("enc1:"),
                    "p2-2e untouched header preserved verbatim")
                ok(mj.getJSONObject("settings").getJSONArray("clientKeys")
                        .length() == 0 &&
                    mj.getJSONObject("settings").getJSONArray("mcpServers")
                        .length() == 0,
                    "p2-2f deleted client key / MCP server stay deleted")
                // Heal BEFORE the merge save lands (file still original):
                // re-read must not resurrect the deletions.
                KeyVault.forceImpl(FakeVault())
                Store.reReadConfigAfterHeal()
                ok(!Store.configLoadFailedNow, "p2-2g heal unblocks saves")
                ok(Store.providers.map { it.id } == listOf("p1"),
                    "p2-2h deleted provider not resurrected by heal",
                    Store.providers.map { it.id }.toString())
                ok(!Store.providers[0].customHeaders.containsKey("X-Delete") &&
                    Store.providers[0].customHeaders["X-Keep"] == "hdr-keep",
                    "p2-2i deleted header stays deleted, kept header healed")
                ok(Store.settings.clientKeys.isEmpty() &&
                    Store.settings.mcpServers.isEmpty(),
                    "p2-2j deleted client key / MCP server not resurrected")
                ok(Store.providers[0].validKeys().contains("sk-new-1") &&
                    Store.providers[0].validKeys().contains("sk-old-1"),
                    "p2-2k re-entered + healed keys both kept",
                    Store.providers[0].validKeys().toString())
                ok(Store.settings.unifiedKey == "uni-old",
                    "p2-2l untouched secret healed from file")
            }
        } finally {
            Store.configLocator = loc0
            resetState()
            KeyVault.forceImpl(null)
        }
        println("T117: " + pass + " pass, " + fail + " fail")
        if (fail > 0) kotlin.system.exitProcess(1)
    }
}

fun main() {
    T117.run()
}
