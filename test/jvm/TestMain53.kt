package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/** P2 Group A regression tests (persistence/backup/keys/LAN). */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    // 1. KeyVault: a PLAINTEXT key that starts with "enc1:" must be encrypted
    //    (the old passthrough stored it as-is and the load lost it), while an
    //    already-encrypted value still passes through unchanged.
    run {
        val fake = object : KeyVault.Impl {
            override fun enc(s: String): String = "X" + s.reversed() + "X"
            override fun dec(s: String): String =
                if (s.startsWith("X") && s.endsWith("X") && s.length > 2)
                    s.substring(1, s.length - 1).reversed()
                else throw IllegalArgumentException("not ours")
        }
        KeyVault.forceImpl(fake)
        val plain = "enc1:my-real-key-42"
        val enc1 = KeyVault.encrypt(plain)
        ck("enc1-prefixed plaintext is encrypted",
            enc1.startsWith("enc1:") && enc1 != plain, enc1)
        ck("enc1-prefixed plaintext round-trips", KeyVault.decrypt(enc1) == plain)
        ck("already-encrypted value passes through", KeyVault.encrypt(enc1) == enc1)
        KeyVault.forceImpl(null)
    }

    // 2. Provider customHeaders: encrypted at rest/export, round-trips, and
    //    legacy plaintext values still load.
    run {
        val fake = object : KeyVault.Impl {
            override fun enc(s: String): String = "X" + s.reversed() + "X"
            override fun dec(s: String): String =
                if (s.startsWith("X") && s.endsWith("X") && s.length > 2)
                    s.substring(1, s.length - 1).reversed()
                else throw IllegalArgumentException("not ours")
        }
        KeyVault.forceImpl(fake)
        val p = Provider("id1", "P1", "https://x.example", "k1", mutableListOf("m1"))
        p.customHeaders["X-Auth"] = "secret-token-123"
        val j = p.toJson()
        val chJson = j.optJSONObject("customHeaders")!!
        ck("customHeaders encrypted at rest",
            chJson.optString("X-Auth").startsWith("enc1:") &&
            !chJson.optString("X-Auth").contains("secret"))
        val back = Provider.from(j)
        ck("customHeaders round-trip", back.customHeaders["X-Auth"] == "secret-token-123")
        j.put("customHeaders", JSONObject().put("X-Auth", "plain-old-value"))
        ck("legacy plaintext header still loads",
            Provider.from(j).customHeaders["X-Auth"] == "plain-old-value")
        KeyVault.forceImpl(null)
    }

    // 3. TraceLog.redact: masks sk-, Bearer, x-api-key and configured keys.
    run {
        val probe = Provider("id2", "RedactP", "https://r.example",
            "sk-abcdef1234567890", mutableListOf())
        probe.keys.add("CONFIGKEY99zz")
        Store.providers.add(probe)
        val line = "Authorization: Bearer abcdefgh12345678 x-api-key: Zx9wK2mQ81aa " +
            "CONFIGKEY99zz sk-abcdef1234567890"
        val masked = TraceLog.redact(line)
        ck("redact masks bearer", !masked.contains("abcdefgh12345678"), masked)
        ck("redact masks x-api-key", !masked.contains("Zx9wK2mQ81aa"), masked)
        ck("redact masks configured key", !masked.contains("CONFIGKEY99zz"), masked)
        ck("redact masks sk- key", !masked.contains("sk-abcdef1234567890"), masked)
        Store.providers.remove(probe)
    }

    // 4. lanIp interface ranking: Wi-Fi/Ethernet before mobile data, VPN last.
    ck("ifaceRank wlan first", LanServer.ifaceRank("wlan0") == 0)
    ck("ifaceRank rmnet middle", LanServer.ifaceRank("rmnet_data0") == 1)
    ck("ifaceRank tun last", LanServer.ifaceRank("tun0") == 2)
    ck("ifaceRank ordering",
        LanServer.ifaceRank("wlan0") < LanServer.ifaceRank("rmnet0") &&
        LanServer.ifaceRank("rmnet0") < LanServer.ifaceRank("tun0"))

    // 5. Anthropic system-as-array no longer stringifies the JSON into the prompt.
    run {
        val arr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "Be brief."))
            .put(JSONObject().put("type", "text").put("text", "Use Bangla."))
        ck("anthropic system array -> text",
            LanServer.anthropicSystem(JSONObject().put("system", arr)) ==
                "Be brief.\nUse Bangla.")
        ck("anthropic system string kept",
            LanServer.anthropicSystem(JSONObject().put("system", "plain")) == "plain")
        ck("anthropic system array of non-text -> empty",
            LanServer.anthropicSystem(JSONObject().put("system", JSONArray()
                .put(JSONObject().put("type", "image")))) == "")
    }

    // 6. KeyImport: a duplicate row merges its key AND its models (the model
    //    list used to be dropped), via an index map (no O(n^2) walk).
    run {
        val text = "{\"providers\":[" +
            "{\"name\":\"Dup\",\"baseUrl\":\"https://d.example\",\"apiKey\":\"key1\",\"models\":[\"m1\"]}," +
            "{\"name\":\"Dup\",\"baseUrl\":\"https://d.example\",\"apiKey\":\"key2\",\"models\":[\"m2\"]}]}"
        val out = KeyImport.parse(text)
        ck("key import dedupes rows", out.size == 1, "" + out.size)
        if (out.size == 1) {
            ck("dup keys merged", out[0].keys.contains("key1") && out[0].keys.contains("key2"))
            ck("dup models merged", out[0].models.contains("m1") && out[0].models.contains("m2"))
        }
    }

    // 7. Backup restore prune: attachment refs whose file is absent are
    //    dropped; refs with a real file stay.
    run {
        val home = java.nio.file.Files.createTempDirectory("t53atts").toFile()
        File(home, "keep.png").writeBytes(byteArrayOf(1, 2))
        val conv = Conversation("c1", "T", "p", "m", 0L, 0L, mutableListOf(), "", false)
        val msg = Msg("user", "hi", 0L, 0, mutableListOf(
            Att("a1", "keep.png", "image/png", "keep.png", 2, "image"),
            Att("a2", "gone.png", "image/png", "gone.png", 2, "image")))
        conv.messages.add(msg)
        val dropped = Backup.pruneMissingAtts(listOf(conv), home)
        ck("prune drops only missing-file atts",
            dropped == 1 && msg.atts.size == 1 && msg.atts[0].path == "keep.png",
            "dropped=" + dropped + " left=" + msg.atts.size)
        home.deleteRecursively()
    }

    println("TestMain53 TOTAL: " + (total - fails) + " PASS, " + fails + " FAIL")
    exitProcess(if (fails > 0) 1 else 0)
}
