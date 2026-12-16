package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A10: re-entered keys while configLoadFailed must save (production
 *  shape: boot-locked / regenerated-keystore load -> user re-enters a
 *  key -> merge save -> restart-reload keeps the re-entered key), the
 *  still-undecryptable old entries must be preserved verbatim (never
 *  silently dropped), a later heal must not discard unsaved re-entered
 *  edits, and the P0-2 refusals (no re-entry, corrupt file) must hold. */
object T93 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String) {
        if (c) { pass++; println("ok " + name) } else { fail++; println("FAIL " + name) }
    }

    fun dir(): File {
        val d = File("/tmp/lc93_" + System.nanoTime())
        d.mkdirs()
        return d
    }

    /** Working fake vault (same shape as T82's). */
    class FakeVault : KeyVault.Impl {
        override fun enc(plain: String): String =
            java.util.Base64.getEncoder().encodeToString(
                plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun dec(data: String): String =
            String(java.util.Base64.getDecoder().decode(data)
                .map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
    }

    /** Throwing vault: keystore locked at boot. */
    class ThrowingVault : KeyVault.Impl {
        override fun enc(plain: String): String { throw IllegalStateException("keystore down") }
        override fun dec(data: String): String { throw IllegalStateException("keystore down") }
    }

    /** Working vault with a DIFFERENT key (keystore regenerated): its own
     *  ciphertext round-trips, the old ciphertext never decrypts again. */
    class FreshVault : KeyVault.Impl {
        override fun enc(plain: String): String =
            java.util.Base64.getEncoder().encodeToString(("FV2:" + plain).toByteArray(Charsets.UTF_8))
        override fun dec(data: String): String {
            val s = String(java.util.Base64.getDecoder().decode(data), Charsets.UTF_8)
            if (!s.startsWith("FV2:")) throw IllegalStateException("bad tag")
            return s.substring(4)
        }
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

    /** Production-shape config.json: two provider keys, a Tavily key and
     *  a unified key, all encrypted by FakeVault on the way out. */
    fun cfg(): String {
        KeyVault.forceImpl(FakeVault())
        val p = Provider("p1", "TestAI", "https://api.test/v1", "", mutableListOf("m-a"))
        p.keys.clear(); p.keys.add("sk-old-1"); p.keys.add("sk-old-2"); p.syncKeyUsage()
        val s = Settings("Be brief.", "", "")
        s.searchTavilyKey = "tav-old"
        s.unifiedKey = "uni-old"
        val o = JSONObject()
        o.put("providers", JSONArray().put(p.toJson()))
        o.put("settings", s.toJson())
        return o.toString()
    }

    /** Boot load exactly as load() drives it, under the given vault. */
    fun bootLoad(f: File, body: String, impl: KeyVault.Impl) {
        f.writeText(body)
        Store.configLocator = { f }
        KeyVault.forceImpl(impl)
        val d0 = KeyVault.decryptFails.get()
        Store.applyConfigJson(JSONObject(body))
        Store.checkVaultLoad(d0)
    }

    fun diskKeys(body: String): List<String> {
        val ka = JSONObject(body).getJSONArray("providers")
            .getJSONObject(0).getJSONArray("keys")
        return (0 until ka.length()).map { ka.optString(it) }
    }

    fun build(): String? = Store.buildConfigJson(
        ArrayList(Store.providers), emptyList(), emptyList(), emptyList())

    fun run() {
        val loc0 = Store.configLocator
        try {
            // ---- 1. Regenerated keystore: old ciphertext undecryptable
            // forever. No re-entry -> save still refuses, file untouched.
            resetState()
            val f1 = File(dir(), "config.json")
            val body1 = cfg()
            val oldCts = diskKeys(body1)
            val oldUniCt = JSONObject(body1).getJSONObject("settings")
                .optString("unifiedKey")
            bootLoad(f1, body1, FreshVault())
            ok(Store.configLoadFailedNow, "a10.1a flag set (regenerated keystore)")
            ok(Store.providers[0].validKeys().isEmpty(), "a10.1b old keys unreadable")
            ok(build() == null, "a10.1c no re-entry: serialise still refuses")
            ok(f1.readText() == body1, "a10.1d file untouched")

            // User re-enters one provider key + the Tavily key (editor
            // shape), leaves the unified key blank. Merge save must land.
            Store.providers[0].edit {
                keys.clear(); keys.add("sk-new-1"); syncKeyUsage()
            }
            Store.settings.searchTavilyKey = "tav-new"
            val merged = build()
            ok(merged != null, "a10.2a re-entered keys: serialise allowed")
            Store.atomicWrite(f1, merged!!)
            val disk1 = f1.readText()
            val keys1 = diskKeys(disk1)
            ok(keys1.any { KeyVault.decryptQuiet(it) == "sk-new-1" },
                "a10.2b re-entered key encrypted on disk")
            ok(oldCts.all { ct -> keys1.count { it == ct } == 1 },
                "a10.2c undecryptable old keys preserved verbatim, once each")
            val set1 = JSONObject(disk1).getJSONObject("settings")
            ok(KeyVault.decryptQuiet(set1.optString("searchTavilyKey")) == "tav-new",
                "a10.2d re-entered Tavily key saved (explicit replacement)")
            ok(set1.optString("unifiedKey") == oldUniCt,
                "a10.2e untouched undecryptable unified key preserved verbatim")
            ok(JSONObject(disk1).optBoolean("vaultLockedMerge", false),
                "a10.2f merge save explicitly marked")

            // Restart-reload under the regenerated vault: re-entered key
            // survives, old entries still unreadable, flag set again.
            resetState()
            bootLoad(f1, disk1, FreshVault())
            ok(Store.configLoadFailedNow, "a10.3a flag set again after restart")
            ok(Store.providers[0].validKeys() == listOf("sk-new-1"),
                "a10.3b restart-reload keeps the re-entered key")
            ok(Store.settings.searchTavilyKey == "tav-new",
                "a10.3c restart-reload keeps re-entered Tavily key")
            ok(Store.settings.unifiedKey.isEmpty(),
                "a10.3d preserved unified key still unreadable, not invented")

            // After a restart, plain config edits keep saving (marker),
            // and preservation stays exactly-once (no duplication growth).
            Store.providers[0].name = "TestAI Renamed"
            val merged2 = build()
            ok(merged2 != null, "a10.4a post-restart edit saves via merge marker")
            Store.atomicWrite(f1, merged2!!)
            val keys2 = diskKeys(f1.readText())
            ok(oldCts.all { ct -> keys2.count { it == ct } == 1 } &&
                keys2.any { KeyVault.decryptQuiet(it) == "sk-new-1" },
                "a10.4b second merge save: old preserved once, new kept")
            ok(JSONObject(f1.readText()).getJSONArray("providers")
                .getJSONObject(0).optString("name") == "TestAI Renamed",
                "a10.4c config edit persisted")

            // ---- 2. Heal before the debounced save: unsaved re-entered
            // edits must merge with the healed file state, not vanish.
            resetState()
            val f2 = File(dir(), "config.json")
            val body2 = cfg()
            bootLoad(f2, body2, ThrowingVault())
            ok(Store.configLoadFailedNow, "a10.5a boot-locked flag set")
            Store.providers[0].edit {
                keys.clear(); keys.add("sk-typed-while-locked"); syncKeyUsage()
            }
            Store.settings.searchTavilyKey = "tav-typed-while-locked"
            // Keystore unlocks; a successful decrypt fires the real heal
            // callback synchronously. No save happened in between.
            KeyVault.forceImpl(FakeVault())
            KeyVault.decrypt(KeyVault.PREFIX + FakeVault().enc("trigger"))
            ok(!Store.configLoadFailedNow, "a10.5b heal cleared the flag")
            ok(Store.providers[0].validKeys().containsAll(
                listOf("sk-old-1", "sk-old-2", "sk-typed-while-locked")),
                "a10.5c heal kept old keys AND unsaved re-entered key")
            ok(Store.settings.searchTavilyKey == "tav-typed-while-locked",
                "a10.5d heal kept unsaved re-entered Tavily key")
            ok(Store.settings.unifiedKey == "uni-old",
                "a10.5e heal restored untouched unified key")

            // ---- 3. Corrupt disk file: re-entry never overwrites it.
            resetState()
            val f3 = File(dir(), "config.json")
            val body3 = cfg()
            bootLoad(f3, body3, FreshVault())
            f3.writeText("{not json")
            Store.providers[0].edit {
                keys.clear(); keys.add("sk-new-3"); syncKeyUsage()
            }
            ok(build() == null, "a10.6a corrupt file: serialise refuses")
            ok(f3.readText() == "{not json", "a10.6b corrupt file untouched")

            // ---- 4. Settings-only re-entry unlocks; provider old
            // ciphertext still preserved verbatim.
            resetState()
            val f4 = File(dir(), "config.json")
            val body4 = cfg()
            val oldCts4 = diskKeys(body4)
            bootLoad(f4, body4, FreshVault())
            Store.settings.searchExaKey = "exa-new"
            val merged4 = build()
            ok(merged4 != null, "a10.7a settings-only re-entry unlocks save")
            val keys4 = diskKeys(merged4!!)
            ok(oldCts4.all { ct -> keys4.count { it == ct } == 1 },
                "a10.7b provider old keys preserved verbatim")
            ok(KeyVault.decryptQuiet(JSONObject(merged4)
                .getJSONObject("settings").optString("searchExaKey")) == "exa-new",
                "a10.7c re-entered Exa key saved")
            // ---- 5. Fork only: MCP auth header re-entry unlocks and
            // the untouched server's undecryptable header is preserved.
            resetState()
            val f5 = File(dir(), "config.json")
            val body5o = JSONObject(cfg())
            KeyVault.forceImpl(FakeVault())
            val mcpArr = JSONArray()
                .put(McpServer("m1", "Srv1", "https://mcp1.test", true,
                    "Authorization", "Bearer old-1").toJson())
                .put(McpServer("m2", "Srv2", "https://mcp2.test", true,
                    "Authorization", "Bearer old-2").toJson())
            body5o.getJSONObject("settings").put("mcpServers", mcpArr)
            val body5 = body5o.toString()
            val oldM2Ct = JSONObject(body5).getJSONObject("settings")
                .getJSONArray("mcpServers").getJSONObject(1)
                .optString("headerValue")
            bootLoad(f5, body5, FreshVault())
            ok(Store.settings.mcpServers.size == 2 &&
                Store.settings.mcpServers.all { it.headerValue.isEmpty() },
                "a10.8a MCP headers unreadable while locked")
            Store.settings.mcpServers[0].headerValue = "Bearer new-1"
            val merged5 = build()
            ok(merged5 != null, "a10.8b MCP header re-entry unlocks save")
            val outMcp = JSONObject(merged5!!).getJSONObject("settings")
                .getJSONArray("mcpServers")
            ok(KeyVault.decryptQuiet(outMcp.getJSONObject(0)
                .optString("headerValue")) == "Bearer new-1",
                "a10.8c re-entered MCP header saved")
            ok(outMcp.getJSONObject(1).optString("headerValue") == oldM2Ct,
                "a10.8d untouched MCP header preserved verbatim")
        } finally {
            Store.configLocator = loc0
            resetState()
            KeyVault.forceImpl(null)
        }
        println("T93: " + pass + " pass, " + fail + " fail")
        if (fail > 0) kotlin.system.exitProcess(1)
    }
}

fun main() {
    T93.run()
}
