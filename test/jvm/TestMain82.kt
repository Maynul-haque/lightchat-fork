package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Muse A10-r4 (Dec 15): regression tests for the vault-heal CONFIG
 *  RE-READ itself (not just the KeyVault heal signal): a boot-locked skip
 *  -> heal -> keys back + flag cleared + save unblocked; a heal whose keys
 *  STILL fail -> flag stays, file untouched; a corrupt file -> flag stays;
 *  the mid-boot guard. Drives the REAL wiring: checkVaultLoad wires
 *  KeyVault.onVaultHealed, and a successful decrypt fires that callback
 *  synchronously on this thread. */
object T82 {
    var pass = 0
    var fail = 0
    fun ok(c: Boolean, name: String) {
        if (c) { pass++; println("ok " + name) } else { fail++; println("FAIL " + name) }
    }

    fun dir(): File {
        val d = File("/tmp/lc82_" + System.nanoTime())
        d.mkdirs()
        return d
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

    /** Throwing vault: every cipher call dies (keystore locked at boot). */
    class ThrowingVault : KeyVault.Impl {
        override fun enc(plain: String): String { throw IllegalStateException("keystore down") }
        override fun dec(data: String): String { throw IllegalStateException("keystore down") }
    }

    /** A WORKING vault with a DIFFERENT key: its own ciphertext round-trips
     *  (a "FV2:" marker plays the GCM tag), anything else throws. Simulates
     *  a keystore key regenerated after the vault "healed" — the stored
     *  ciphertext is then unreadable no matter that the vault works. */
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

    /** A config.json body exactly as the app writes it: plaintext in the
     *  provider, encrypted by FakeVault on the way out. */
    fun cfg(key: String): String {
        KeyVault.forceImpl(FakeVault())
        val p = Provider("p1", "TestAI", "https://api.test/v1", "", mutableListOf("m-a"))
        p.keys.clear(); p.keys.add(key)
        val o = JSONObject()
        o.put("providers", JSONArray().put(p.toJson()))
        o.put("settings", Settings("Be brief.", "", "").toJson())
        return o.toString()
    }

    /** A still-failing boot-locked load: encrypted keys on disk, a locked
     *  vault at load, checkVaultLoad's flag + heal wiring, all through the
     *  same internal entry points load() uses. */
    fun bootLock(f: File, body: String): Int {
        f.writeText(body)
        KeyVault.forceImpl(ThrowingVault())
        val d0 = KeyVault.decryptFails.get()
        Store.applyConfigJson(JSONObject(body))
        Store.checkVaultLoad(d0)
        return d0
    }

    fun run() {
        val loc0 = Store.configLocator
        try {
            // T82.1 boot-locked skip: keys skipped, flag set, heal wired.
            resetState()
            val f1 = File(dir(), "config.json")
            val body = cfg("sk-real-123")
            val d0 = bootLock(f1, body)
            ok(Store.configLoadFailedNow, "T82.1a flag set")
            ok(Store.providers.size == 1 &&
                Store.providers[0].name == "TestAI" && Store.providers[0].validKeys().isEmpty(), "T82.1b keys skipped")
            ok(KeyVault.onVaultHealed != null, "T82.1c heal wired")
            ok(f1.readText() == body, "T82.1d file untouched")

            // T82.2 heal -> targeted re-read: keys back, flag cleared, save
            // unblocked, no duplicates, chats/settings intact.
            Store.configLocator = { f1 }
            KeyVault.forceImpl(FakeVault())
            // A successful decrypt fires the REAL heal callback synchronously.
            KeyVault.decrypt(KeyVault.PREFIX + FakeVault().enc("trigger"))
            ok(!Store.configLoadFailedNow, "T82.2a flag cleared")
            ok(Store.providers.size == 1 &&
                Store.providers[0].validKeys() == listOf("sk-real-123"), "T82.2b keys back")
            ok(f1.readText() == body, "T82.2c file untouched by the re-read")
            ok(Store.buildConfigJson(
                ArrayList(Store.providers), emptyList(), emptyList(), emptyList()) != null, "T82.2d save unblocked")
            ok(Store.settings.systemPrompt == "Be brief.", "T82.2e settings re-applied")

            // T82.3 heal with still-failing keys (keystore key regenerated):
            // flag stays, file untouched, the pre-read snapshot restored.
            resetState()
            val f3 = File(dir(), "config.json")
            val body3 = cfg("sk-real-456")
            bootLock(f3, body3)
            ok(Store.configLoadFailedNow, "T82.3a flag set")
            Store.configLocator = { f3 }
            KeyVault.forceImpl(FreshVault())
            KeyVault.decrypt(KeyVault.PREFIX + FreshVault().enc("trigger"))
            ok(Store.configLoadFailedNow, "T82.3b flag STAYS")
            ok(f3.readText() == body3, "T82.3c file untouched")
            ok(Store.providers.size == 1 &&
                Store.providers[0].name == "TestAI" && Store.providers[0].validKeys().isEmpty(), "T82.3d memory restored")
            ok(Store.buildConfigJson(
                ArrayList(Store.providers), emptyList(), emptyList(), emptyList()) == null, "T82.3e serialise still refuses")

            // T82.4 a corrupt config.json: the re-read aborts before touching
            // anything, flag stays.
            resetState()
            val f4 = File(dir(), "config.json")
            f4.writeText("{not json")
            bootLock(File(dir(), "x"), cfg("sk-x"))
            ok(Store.configLoadFailedNow, "T82.4a flag set")
            Store.configLocator = { f4 }
            KeyVault.forceImpl(FakeVault())
            KeyVault.decrypt(KeyVault.PREFIX + FakeVault().enc("trigger"))
            ok(Store.configLoadFailedNow, "T82.4b flag stays on a corrupt file")
            ok(f4.readText() == "{not json", "T82.4c file untouched")

            // T82.5 mid-boot guard: a heal consumed while the boot load is
            // still running must NOT re-read; the flag waits for the next
            // successful decrypt (checkVaultLoad re-wires the callback).
            resetState()
            val f5 = File(dir(), "config.json")
            bootLock(f5, cfg("sk-real-789"))
            Store.bootLoadDone = false
            Store.configLocator = { f5 }
            KeyVault.forceImpl(FakeVault())
            KeyVault.decrypt(KeyVault.PREFIX + FakeVault().enc("trigger"))
            ok(Store.configLoadFailedNow &&
                Store.providers[0].validKeys().isEmpty(), "T82.5a mid-boot heal skipped")
            ok(KeyVault.onVaultHealed == null, "T82.5b callback consumed, re-wire pending")
        } finally {
            Store.configLocator = loc0
            resetState()
        }
        println("T82: " + pass + " pass, " + fail + " fail")
        if (fail > 0) kotlin.system.exitProcess(1)
    }
}

fun main() {
    T82.run()
}
