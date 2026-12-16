package bd.desertfox.lightchat

import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Wishlist item 8 (v1.3.0): self-signed TLS for the LAN server. Generates
 *  one RSA-2048 certificate (CN=LightChat LAN, O=DesertFox) on first use,
 *  keeps it in the app's private dir (the private key AES-encrypted through
 *  KeyVault) so the SHA-256 fingerprint stays stable across restarts and
 *  clients can pin it once, and builds the SSLContext the server socket runs
 *  on. The X.509 structure is hand-rolled DER — the app carries no extra
 *  dependency, in line with the lightweight goal. Android's platform
 *  KeyStore verifies the DER on load, so a malformed build fails fast in
 *  ensure() and the server falls back to plain HTTP. */
object TlsKit {
    @Volatile private var cache: Material? = null

    /** P1-16: drops the cached cert material (called by the danger-zone
     *  wipe). Without it a same-process server restart after "Delete
     *  everything" served the OLD cert and key that were just deleted from
     *  disk — the wipe looked incomplete and the old key stayed warm. */
    fun clearCache() = synchronized(this) { cache = null }

    /** P1-15: tmp + rename write for the cert/key files. */
    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp" + System.nanoTime())
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (se: Exception) {}
            }
            if (!tmp.renameTo(f)) {
                tmp.inputStream().use { ins -> f.outputStream().use { ins.copyTo(it) } }
                tmp.delete()
            }
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) {}
            throw e
        }
    }

    class Material(val cert: X509Certificate, val key: java.security.PrivateKey,
                   val fingerprint: String)

    /** Muse residual A15 r2 (Dec 15): regeneration deleted the pair and
     *  re-entered ensure() recursively; a delete() that FAILED re-read the
     *  same broken pair and recursed until stack overflow. A failed wipe now
     *  reports TLS-unusable for this run instead of recursing. A15 r3: the
     *  pair file and both legacy names are wiped, every result checked. */
    private fun wipePair(pairF: File, certF: File, keyF: File): Boolean =
        (!pairF.exists() || pairF.delete()) &&
            (!certF.exists() || certF.delete()) &&
            (!keyF.exists() || keyF.delete())

    /** Muse residual A15 r2: stage a pair file to tmp + fsync BEFORE the
     *  live names change, so the two renames run back to back. A15 r3: a
     *  staging failure deletes its partial tmp instead of leaking it. */
    private fun stageTmp(f: File, text: String): File {
        val tmp = File(f.parentFile, f.name + ".pair." + System.nanoTime())
        try {
            java.io.FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) {}
            throw e
        }
        return tmp
    }

    // Muse residual A15 r3 (Dec 15): the cert/key pair used to be TWO
    // files swapped by two sequential renames — a crash between them left
    // a mismatched pair (healed next start, but the fingerprint churned),
    // and a rename failure fell back to a truncating copy over the live
    // file. The pair now lives in ONE file, swapped by ONE rename:
    // pair-atomic by construction. Format: cert PEM, marker line, the
    // KeyVault-encrypted key. Internal so the JVM suite can pin it
    // (plain strings, no Android Base64 on this surface).
    internal fun pairText(certPem: String, keyEnc: String): String =
        certPem.trimEnd() + "\n@@LCKEY@@\n" + keyEnc.trim() + "\n"

    /** Muse residual A15 r3: parse a pair file's text; null = malformed. */
    internal fun parsePair(text: String): Pair<String, String>? {
        val marker = "\n@@LCKEY@@\n"
        val at = text.indexOf(marker)
        if (at < 0) return null
        val certPem = text.substring(0, at).trim()
        val keyEnc = text.substring(at + marker.length).trim()
        if (!certPem.contains("-----END CERTIFICATE-----") || keyEnc.isEmpty()) return null
        return certPem to keyEnc
    }

    /** Muse residual A15 r3: write the pair tmp+fsync+rename. A rename
     *  failure reports false (TLS unusable this run) — never the old
     *  copyTo(overwrite=true) truncating write of the live file — and the
     *  tmp is cleaned on every path. */
    internal fun writePairAtomic(pairF: File, certPem: String, keyEnc: String): Boolean {
        var tmp: File? = null
        return try {
            tmp = stageTmp(pairF, pairText(certPem, keyEnc))
            tmp.renameTo(pairF)
        } catch (e: Exception) {
            false
        } finally {
            try { tmp?.delete() } catch (e: Exception) {}
        }
    }

    /** Muse residual A15 r3: the stored pair — lan.pair when present,
     *  else the legacy two files (existing installs keep their
     *  fingerprint). Null = nothing usable stored. */
    private fun readStoredPair(pairF: File, certF: File, keyF: File): Pair<String, String>? {
        if (pairF.exists()) {
            return try { parsePair(pairF.readText()) } catch (e: Exception) { null }
        }
        if (certF.exists() && keyF.exists()) {
            return try { certF.readText().trim() to keyF.readText().trim() }
            catch (e: Exception) { null }
        }
        return null
    }

    /** Recheck P2-8: decrypt the stored TLS key. Null = ciphertext
     *  that does not decrypt right now (transient vault lock or a
     *  regenerated keystore) — the caller keeps the pair and disables
     *  TLS this run instead of destroying it. A blank/legacy-plaintext
     *  stored value returns as-is (blank still regenerates). Internal
     *  so the JVM suite can pin the decision without a Context. */
    internal fun storedKeyPlain(stored: String): String? =
        when (val r = KeyVault.decryptRes(stored)) {
            is VaultRes.Ok -> r.value
            VaultRes.Fail -> null
        }

    /** Loads (or generates) the cert material; null when TLS is unusable. */
    fun ensure(): Material? = synchronized(this) {
        cache?.let { return it }
        return try {
            val ctx = Store.appContext() ?: return null
            val dir = File(ctx.filesDir, "lan_tls")
            dir.mkdirs()
            val certF = File(dir, "lan.crt")
            val keyF = File(dir, "lan.key.enc")
            val pairF = File(dir, "lan.pair")
            val kp: KeyPair
            val cert: X509Certificate
            // Muse residual A15 r3: one pair file (legacy two-file installs
            // still read, migrated below after validation).
            val stored = readStoredPair(pairF, certF, keyF)
            if (stored != null) {
                // P2-12: a corrupt or expired cert used to keep TLS broken
                // until app data was cleared (only a blank key regenerated).
                // Parse + validate on load; on failure regenerate from scratch.
                cert = try {
                    val c = CertificateFactory.getInstance("X.509").generateCertificate(
                        pemBody(stored.first).inputStream()) as X509Certificate
                    c.checkValidity()
                    c
                } catch (e: Exception) {
                    Store.log("tls cert unreadable or expired — regenerating")
                    if (!wipePair(pairF, certF, keyF)) { Store.log("tls regen blocked: the old pair could not be deleted"); return null }
                    return ensure()
                }
                // Recheck P2-8 (Dec 16): a stored ciphertext that fails
                // to decrypt RIGHT NOW (keystore temporarily locked at
                // server start) is not proof the pair is dead — wiping
                // and regenerating churned the fingerprint permanently
                // and pinned clients had to re-pin. Keep the pair, TLS
                // is unusable this run, the next start retries the same
                // pair. Only a blank / non-ciphertext stored value (no
                // pair to preserve) regenerates as before.
                val pkcs8b64 = storedKeyPlain(stored.second)
                if (pkcs8b64 == null) {
                    Store.log("tls key cannot be decrypted right now (vault locked?) — keeping the stored pair, TLS disabled this run")
                    return null
                }
                if (pkcs8b64.isBlank()) { Store.log("tls key unreadable — regenerating"); if (!wipePair(pairF, certF, keyF)) { Store.log("tls regen blocked: the old pair could not be deleted"); return null }; return ensure() }
                val kf = KeyFactory.getInstance("RSA")
                // Muse residual A15: an invalid PKCS8 blob used to throw past
                // every regeneration branch into the outer catch as a plain
                // null — the files were never cleared, so every later start
                // failed the same way and TLS stayed dead FOREVER. A parse
                // failure now regenerates the pair like every other
                // unreadable state.
                val priv = try {
                    kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(pkcs8b64, Base64.NO_WRAP)))
                } catch (e: Exception) {
                    Store.log("tls key is not valid PKCS8 — regenerating the pair")
                    if (!wipePair(pairF, certF, keyF)) { Store.log("tls regen blocked: the old pair could not be deleted"); return null }
                    return ensure()
                }
                // P1-15: the cert and the key are two separate files that any
                // interrupted write could desynchronise — a key that does not
                // match the cert bricks TLS until app data is cleared. Prove
                // the pair by signing a probe with the private key and
                // verifying it against the CERT's own public key; a mismatch
                // regenerates the pair from scratch instead of failing the
                // handshake forever.
                val probe = byteArrayOf(0x4c, 0x43) // "LC"
                // Muse residual A15 r2: a probe that THREW (bad key object)
                // escaped into the outer catch as a plain null — the pair was
                // never regenerated and TLS stayed dead forever. The probe is
                // its own try now: any throw regenerates like a mismatch.
                val pairOk = try {
                    val sig = Signature.getInstance("SHA256withRSA")
                    sig.initSign(priv); sig.update(probe)
                    val ver = Signature.getInstance("SHA256withRSA")
                    ver.initVerify(cert.publicKey); ver.update(probe)
                    ver.verify(sig.sign())
                } catch (e: Exception) {
                    Store.log("tls pair probe threw — regenerating the pair")
                    false
                }
                if (!pairOk) {
                    Store.log("tls key does not match the stored cert — regenerating the pair")
                    if (!wipePair(pairF, certF, keyF)) { Store.log("tls regen blocked: the old pair could not be deleted"); return null }
                    return ensure()
                }
                // P2-A: the cert bakes the device's LAN IP into its SAN. The
                // IP changes on every network move (and a VPN's tun address
                // can win lanIp() outright) — a cert whose SAN misses the
                // CURRENT address is one no LAN client can verify. Regenerate
                // when the IP is not covered; the fingerprint changes, but a
                // client pinning the old IP could not connect anyway.
                val ipNow = LanServer.lanIp()
                val covered = try {
                    cert.subjectAlternativeNames?.any { alt ->
                        alt.size > 1 && alt[0] == 7 && alt[1] is ByteArray &&
                            (alt[1] as ByteArray).joinToString(".") {
                                (it.toInt() and 0xFF).toString()
                            } == ipNow
                    } == true
                } catch (e: Exception) { true }
                if (!covered) {
                    Store.log("tls cert SAN misses the current LAN IP (" + ipNow + ") — regenerating")
                    if (!wipePair(pairF, certF, keyF)) { Store.log("tls regen blocked: the old pair could not be deleted"); return null }; return ensure()
                }
                // Muse residual A15 r3: a validated legacy two-file pair
                // migrates into the single pair file (same cert, same
                // fingerprint); the legacy names go only after the pair
                // file landed. Best-effort: a failed migration just
                // retries next start.
                if (!pairF.exists() && writePairAtomic(pairF, stored.first, stored.second)) {
                    try { certF.delete() } catch (e: Exception) {}
                    try { keyF.delete() } catch (e: Exception) {}
                }
                kp = KeyPair(cert.publicKey, priv)
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA")
                kpg.initialize(2048)
                kp = kpg.generateKeyPair()
                cert = selfSign(kp)
                // P1-15: encrypt() returns "" on failure — an empty key file
                // used to be persisted, so every later start saw "unreadable
                // key", regenerated, and the fingerprint churned on every
                // restart (clients re-pinning each time). The write aborts
                // instead, and both files land through tmp+rename so an
                // interrupted write can never leave a mismatched pair.
                val keyEnc = when (val r = KeyVault.encryptRes(
                    Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))) {
                    is VaultRes.Ok -> r.value
                    VaultRes.Fail -> {
                        Store.log("tls key could not be encrypted — TLS disabled this run")
                        return null
                    }
                }
                // Muse residual A15 r3: ONE pair file, ONE rename — the
                // two-rename swap could still tear on a crash between the
                // renames, and its copyTo fallback truncated the live file.
                // A failed write disables TLS this run instead of leaving
                // a half-pair behind.
                if (!writePairAtomic(pairF, pem("CERTIFICATE", cert.encoded), keyEnc)) {
                    Store.log("tls pair could not be written — TLS disabled this run")
                    return null
                }
                try { certF.delete() } catch (e: Exception) {}
                try { keyF.delete() } catch (e: Exception) {}
                Store.log("tls: generated self-signed cert (10 years)")
            }
            val fp = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString(":") { String.format("%02X", it) }
            val m = Material(cert, kp.private, fp)
            cache = m
            m
        } catch (e: Exception) {
            Store.log("tls kit: " + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    fun sslContext(): SSLContext? {
        val m = cache ?: ensure() ?: return null
        return try {
            val ks = java.security.KeyStore.getInstance("PKCS12")
            ks.load(null, null)
            ks.setKeyEntry("lan", m.key, CharArray(0), arrayOf(m.cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, CharArray(0))
            val c = SSLContext.getInstance("TLS")
            c.init(kmf.keyManagers, null, SecureRandom())
            c
        } catch (e: Exception) {
            Store.log("tls context: " + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /** SHA-256 of the cert's DER encoding — shown on the Server screen so a
     *  client can pin it without pulling the PEM off the phone.
     *  P1-6: cache-only — this must never kick the seconds-long RSA keygen
     *  on the calling (UI) thread; callers use warmAsync() to generate. */
    fun fingerprint(): String = cache?.fingerprint ?: ""

    @Volatile private var warming = false
    // P2-A: callbacks queued while a warm-up runs (the old code dropped them).
    private val warmWaiters = ArrayList<(() -> Unit)?>()

    /** P1-6: generate/warm the cert material OFF the caller's thread and run
     *  onReady afterwards (already-cached material calls it immediately).
     *  A refresh() that finds no cached fingerprint kicks one of these and
     *  shows "generating" until it lands. */
    fun warmAsync(onReady: (() -> Unit)? = null) {
        if (cache != null) { onReady?.invoke(); return }
        synchronized(this) {
            // P2-A: a second caller while a warm-up ran used to be dropped
            // silently — its callback never fired and its spinner never
            // cleared. Waiters queue; every one runs when the warm-up lands.
            if (warming) { if (onReady != null) warmWaiters.add(onReady); return }
            warming = true
        }
        Thread {
            try { ensure() } finally {
                val waiters = synchronized(this) {
                    warming = false
                    val w = ArrayList<(() -> Unit)?>(warmWaiters); warmWaiters.clear(); w
                }
                onReady?.invoke()
                for (w in waiters) try { w?.invoke() } catch (e: Exception) {}
            }
        }.apply { isDaemon = true; name = "tls-warm" }.start()
    }

    /** P1-6: internal so the JVM suite can parse the REAL output of this
     *  function with the JDK's X.509 parser. */
    internal fun selfSign(kp: KeyPair): X509Certificate {
        val pub = kp.public as java.security.interfaces.RSAPublicKey
        val now = Calendar.getInstance()
        val then = (now.clone() as Calendar).apply { add(Calendar.YEAR, 10) }
        val serial = BigInteger(63, SecureRandom())
        // P1-6 root cause: an AlgorithmIdentifier is a SEQUENCE of an OID
        // (as a full TLV, tag 0x06) and NULL. The old code put the raw OID
        // VALUE bytes where a TLV belongs, so every generated cert failed to
        // parse and LAN TLS never started (fail-closed, feature simply dead).
        val algId = { d: String -> seq(tlv(0x06, oid(d)), NULLS) }
        val spki = seq(
            algId("1.2.840.113549.1.1.1"),
            bitstring(seq(intOf(pub.modulus), intOf(pub.publicExponent))))
        // P1-6: modern clients also want a SAN and a serverAuth EKU on a
        // server cert — add both (SAN: localhost + the current LAN IP; EKU:
        // id-kp-serverAuth). Extensions ride in [3] EXPLICIT after SPKI.
        val names = ArrayList<ByteArray>()
        names.add(tlv(0x82, "localhost".toByteArray(Charsets.US_ASCII)))
        try {
            val ip = LanServer.lanIp().split(".")
            if (ip.size == 4 && ip.all { (it.toIntOrNull() ?: -1) in 0..255 })
                names.add(tlv(0x87, ip.map { it.toInt().toByte() }.toByteArray()))
        } catch (e: Exception) {}
        val exts = seq(
            ext("2.5.29.17", seq(*names.toTypedArray())),
            ext("2.5.29.37", seq(tlv(0x06, oid("1.3.6.1.5.5.7.3.1")))))
        val tbs = seq(
            tlv(0xA0, intOf(BigInteger.valueOf(2))),      // [0] EXPLICIT version v3
            intOf(serial),
            algId("1.2.840.113549.1.1.11"),               // sha256WithRSAEncryption
            name(),
            seq(utc(now), utc(then)),
            name(),
            spki,
            tlv(0xA3, exts))
        val sig = Signature.getInstance("SHA256withRSA")
            .apply { initSign(kp.private); update(tbs) }.sign()
        val der = seq(tbs, algId("1.2.840.113549.1.1.11"), bitstring(sig))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate
    }

    // ---- DER ----
    private val NULLS = byteArrayOf(0x05, 0x00)
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), (n and 0xFF).toByte())
    }
    private fun tlv(tag: Int, body: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + len(body.size) + body
    private fun seq(vararg parts: ByteArray): ByteArray =
        tlv(0x30, parts.reduce { a, b -> a + b })
    private fun intOf(v: BigInteger): ByteArray = tlv(0x02, v.toByteArray())
    private fun bitstring(b: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0) + b)
    /** P1-6: one X.509 Extension — OID TLV + OCTET STRING wrapping the value. */
    private fun ext(oidDotted: String, value: ByteArray): ByteArray =
        seq(tlv(0x06, oid(oidDotted)), tlv(0x04, value))

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split(".").map { it.toInt() }
        val out = ArrayList<Byte>()
        out.add(((parts[0] * 40) + parts[1]).toByte())
        for (p in parts.drop(2)) {
            var v = p
            val tmp = ArrayList<Byte>()
            tmp.add((v and 0x7F).toByte()); v = v ushr 7
            while (v > 0) { tmp.add(0, ((v and 0x7F) or 0x80).toByte()); v = v ushr 7 }
            out.addAll(tmp)
        }
        return out.toByteArray()
    }
    private fun name(): ByteArray {
        fun rdn(oidStr: String, value: String) = tlv(0x31, seq(
            tlv(0x06, oid(oidStr)), tlv(0x0C, value.toByteArray(Charsets.UTF_8))))
        return seq(rdn("2.5.4.10", "DesertFox"), rdn("2.5.4.3", "LightChat LAN"))
    }
    private fun utc(c: Calendar): ByteArray {
        val f = java.text.SimpleDateFormat("yyMMddHHmmss", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("GMT")
        // P1-6: UTCTime needs the mandatory trailing Z (GMT is already set).
        return tlv(0x17, (f.format(c.time) + "Z").toByteArray(Charsets.US_ASCII))
    }

    private fun pem(label: String, der: ByteArray): String {
        val b64 = Base64.encodeToString(der, Base64.NO_WRAP)
        return "-----BEGIN " + label + "-----\n" +
            b64.chunked(64).joinToString("\n") + "\n-----END " + label + "-----\n"
    }
    private fun pemBody(pem: String): ByteArray {
        val body = pem.lines().filter { !it.startsWith("-----") }.joinToString("")
        return Base64.decode(body, Base64.NO_WRAP)
    }
}
