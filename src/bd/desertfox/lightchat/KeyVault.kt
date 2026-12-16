package bd.desertfox.lightchat

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** P0-2: provider API keys are encrypted at rest.
 *
 *  On disk (config.json) keys are stored as "enc1:" + base64(iv || ciphertext),
 *  AES-256/GCM with a key held in the Android Keystore, so a leaked config.json
 *  or backup file no longer yields usable API keys. Keys stay plaintext in
 *  memory — every request needs the real key for the Authorization header —
 *  but nothing plaintext is ever serialized again. Legacy plaintext values
 *  load unchanged (decrypt passes them through) and are encrypted on the
 *  next save, so a v1.2.9 config.json migrates on first run.
 *
 *  unifiedKey (the LAN server access key) is protected the same way. */
object KeyVault {
    const val PREFIX = "enc1:"
    private const val KEY_ALIAS = "lightchat.vault"
    private const val IV_LEN = 12

    interface Impl { fun enc(plain: String): String; fun dec(data: String): String }

    @Volatile private var impl: Impl? = null
    @Volatile private var tried = false
    @Volatile private var lastTryMs = 0L
    /** Muse residual A10 (Dec 15): how many times the keystore backend was
     *  actually (re)attempted — the JVM suite pins the bounded retry. */
    internal var initAttempts = 0
    private val initLock = Any()

    /** Wire the real Keystore vault; called once from Store.load on Android.
     *  P1-10: the failure no longer poisons the whole process — impl is set
     *  BEFORE tried flips, and a failed init can be retried by the next
     *  init() call, so a transient keystore hiccup at boot recovers instead
     *  of leaving the vault permanently disabled (which compounded P0-1:
     *  every key then failed closed and every flush aborted). */
    fun init() {
        synchronized(initLock) {
            if (impl != null) return
            // Muse residual A10 (Dec 15): the sole init caller sits behind
            // Store's loaded guard, so a keystore hiccup at first init left
            // impl null FOREVER — every later encrypt failed closed. While
            // no backend exists, init() retries the keystore on a bounded
            // 5 s cadence; the next encrypt/decrypt attempt heals itself.
            val now = System.currentTimeMillis()
            if (tried && now - lastTryMs < 5000L) return
            lastTryMs = now
            initAttempts++
            impl = try { KeystoreVault() } catch (e: Throwable) {
                TraceLog.log("vault", "keystore unavailable: " + e.javaClass.simpleName)
                null
            }
            tried = true
        }
    }

    /** Test hook: swap the vault backend (JVM tests use a fake). */
    fun forceImpl(i: Impl?) { impl = i; tried = true }

    // P0-1: a vault failure is a FACT the caller acts on, never an empty
    // string that reads as "no key". encrypt() failures tally per thread so
    // the config serialiser can abort the whole write; decrypt() failures
    // count globally so Store.load can tell "no key configured" apart from
    // "the device lost the keystore and every ciphertext is unreadable" —
    // the load then sets its load-failed flag and the ciphertext on disk
    // stays byte-identical instead of being overwritten with empty keys.
    private val encFails = ThreadLocal.withInitial { java.util.concurrent.atomic.AtomicInteger(0) }
    val decryptFails = java.util.concurrent.atomic.AtomicInteger(0)

    /** Muse residual A10 r3 (Dec 15): after any decrypt failure since boot (a
     *  boot-locked keystore), the FIRST successful decrypt fires onVaultHealed
     *  once — Store re-reads the config it had to skip while the vault was
     *  locked, so the keys come back without an app restart. Cleared after
     *  firing; Store re-wires it on every load. */
    @Volatile var onVaultHealed: (() -> Unit)? = null
    private val sawDecryptFail = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun noteVaultHealed() {
        if (!sawDecryptFail.get()) return
        val cb = onVaultHealed
        onVaultHealed = null
        try { cb?.invoke() } catch (e: Exception) {}
    }

    /** Muse residual A10 r5 (Dec 15): the latch never reset — after one
     *  heal, a SECOND lock/heal cycle in the same process could not fire
     *  again. Store clears it once the heal re-read has succeeded (a
     *  failed re-read keeps the latch, so the next success re-fires). */
    internal fun clearHealLatch() { sawDecryptFail.set(false) }

    /** Muse residual A10 r5: has any decrypt failed since the last heal? */
    internal fun healPending(): Boolean = sawDecryptFail.get()

    /** P0-1: how many encrypts failed on this thread since the last reset. */
    fun encFailTally(): Int = encFails.get().get()

    /** P0-1: clear the per-thread encrypt-failure tally before a serialise. */
    fun resetEncFailTally() { encFails.get().set(0) }

    fun encrypt(s: String): String = when (val r = encryptRes(s)) {
        is VaultRes.Ok -> r.value
        VaultRes.Fail -> ""
    }

    /** P0-1: encrypt with a real failure signal. Ok carries the ciphertext;
     *  Fail means the key would have been silently lost. */
    fun encryptRes(s: String): VaultRes {
        if (s.isBlank()) return VaultRes.Ok(s)
        if (impl == null && tried) init() // Muse residual A10: a failed init retries itself here
        if (s.startsWith(PREFIX)) {
            // P2-A: a REAL key can itself start with "enc1:" — the old
            // passthrough stored such a plaintext key as-is and the load's
            // decrypt then failed and lost it. Only a value that actually
            // decrypts passes through unchanged (re-saving an already
            // encrypted key stays idempotent); anything else is encrypted
            // like any other key.
            val v0 = impl
            if (v0 != null) {
                val already = try { v0.dec(s.substring(PREFIX.length)); true }
                catch (e: Throwable) { false }
                // Muse residual A10 r5: a value that decrypts proves the
                // vault is back — fire the heal like a decrypt success.
                if (already) { noteVaultHealed(); return VaultRes.Ok(s) }
            } else if (!tried) return VaultRes.Ok(s)
            // falls through to the normal encrypt path below
        }
        return encryptRaw(s)
    }

    /** Recheck P2-4 (Dec 16): encrypt a LITERAL value that may itself
     *  start with "enc1:" (a real key with that prefix, unescaped from a
     *  portable backup) — encryptRes's idempotent passthrough would
     *  store a literal that happens to decrypt as ciphertext for a
     *  different plaintext. Same fail-closed contract as encryptRes. */
    fun encryptLiteral(s: String): VaultRes {
        if (s.isBlank()) return VaultRes.Ok(s)
        if (impl == null && tried) init()
        return encryptRaw(s)
    }

    private fun encryptRaw(s: String): VaultRes {
        // P0-2: an encrypt failure must never hand plaintext back to be saved.
        val v = impl
        if (v == null) {
            // No backend wired. Before init()/forceImpl ever ran (pure-JVM
            // tests and scripts) there is no keystore to consult and the
            // legacy passthrough keeps those runs honest; once the vault HAS
            // been tried and is missing, fail closed: the key is dropped
            // rather than written to disk in the clear.
            if (!tried) return VaultRes.Ok(s)
            TraceLog.log("vault", "no keystore \u2014 refusing to save key in plaintext (P0-2)")
            encFails.get().incrementAndGet()
            return VaultRes.Fail
        }
        // Muse residual A10 r5: encrypt success also proves the vault
        // healed (the old code waited for a decrypt that normal chat flow
        // never makes once keys read back empty).
        return try { VaultRes.Ok(PREFIX + v.enc(s)).also { noteVaultHealed() } } catch (e: Throwable) {
            // Muse residual A10 r3 (Dec 15): the encrypt path had no self-heal
            // — a keystore invalidated mid-run failed every save until a
            // decrypt happened to swap the impl. Symmetric to decryptRes:
            // retry once on a fresh backend; only a SUCCESSFUL retry re-wires
            // it, and the key is still never saved in plaintext on failure.
            val freshEnc = try { KeystoreVault() } catch (e2: Throwable) { null }
            if (freshEnc != null) {
                val retryEnc = try { VaultRes.Ok(PREFIX + freshEnc.enc(s)) } catch (e3: Throwable) { null }
                if (retryEnc != null) { impl = freshEnc; noteVaultHealed(); return retryEnc }
            }
            TraceLog.log("vault", "encrypt failed \u2014 key NOT saved in plaintext (P0-2)")
            encFails.get().incrementAndGet()
            VaultRes.Fail
        }
    }

    fun decrypt(s: String): String = when (val r = decryptRes(s)) {
        is VaultRes.Ok -> r.value
        VaultRes.Fail -> ""
    }

    /** P0-1: decrypt with a real failure signal, and a count the load path
     *  compares before/after. */
    fun decryptRes(s: String): VaultRes {
        if (!s.startsWith(PREFIX)) return VaultRes.Ok(s) // legacy plaintext or blank
        if (impl == null && tried) init() // Muse residual A10: a failed init retries itself here
        val v = impl ?: run { decryptFails.incrementAndGet(); sawDecryptFail.set(true); return VaultRes.Fail }
        val ct = s.substring(PREFIX.length)
        return try { VaultRes.Ok(v.dec(ct)).also { noteVaultHealed() } } catch (e: Throwable) {
            TraceLog.log("vault", "decrypt failed — key unreadable on this device")
            // Muse residual A10 r2 (Dec 15): KeystoreVault() never throws at
            // construction, so impl is never null and the null-retry branch
            // above is dead code. A keystore that was still locked at BOOT
            // failed every decrypt until the process restarted; a failed dec
            // now re-wires a fresh backend once and retries the same
            // ciphertext in-process, so the vault heals as soon as the
            // keystore unlocks instead of failing all day.
            val fresh = try { KeystoreVault() } catch (e2: Throwable) { null }
            if (fresh != null) {
                val retry = try { VaultRes.Ok(fresh.dec(ct)) } catch (e3: Throwable) { null }
                if (retry != null) {
                    // Only a SUCCESSFUL retry re-wires the backend — a backend
                    // that is still locked (or a test's failing fake) must
                    // survive the heal attempt untouched.
                    impl = fresh
                    noteVaultHealed()
                    return retry
                }
            }
            VaultRes.Fail.also { decryptFails.incrementAndGet(); sawDecryptFail.set(true) }
        }
    }

    /** A10: side-effect-free decrypt probe for the vault-locked merge
     *  save — no decryptFails tally, no heal latch, no onVaultHealed
     *  callback (firing the heal re-read from inside a flush that holds
     *  the store lock would swap config mid-serialise), no init retry.
     *  Null means "this ciphertext does not decrypt right now"; a
     *  non-enc1 value is legacy plaintext and returns itself. */
    internal fun decryptQuiet(s: String): String? {
        if (!s.startsWith(PREFIX)) return s
        val v = impl ?: return null
        return try { v.dec(s.substring(PREFIX.length)) } catch (e: Throwable) { null }
    }

    fun isEncrypted(s: String): Boolean = s.startsWith(PREFIX)

    private class KeystoreVault : Impl {
        // P1-9: key() used to be unsynchronised — two threads encrypting at
        // the same instant on a fresh install could each generate a key under
        // the same alias (the second replacing the first), leaving ciphertext
        // from the first thread undecryptable after restart. One lock, one
        // cached key, double-checked.
        private val keyLock = Any()
        @Volatile private var cachedKey: SecretKey? = null
        private fun key(): SecretKey {
            cachedKey?.let { return it }
            synchronized(keyLock) {
                cachedKey?.let { return it }
                val ks = KeyStore.getInstance("AndroidKeyStore")
                ks.load(null)
                val entry = ks.getEntry(KEY_ALIAS, null)
                if (entry is KeyStore.SecretKeyEntry) {
                    // P1-9: a non-AES entry under our alias is not ours to
                    // use — fail loudly instead of silently regenerating a
                    // key that can no longer decrypt the old ciphertext.
                    val k = entry.secretKey
                    if (!"AES".equals(k.algorithm, ignoreCase = true))
                        throw IllegalStateException("keystore alias " + KEY_ALIAS +
                            " holds a non-AES key (" + k.algorithm + ")")
                    cachedKey = k
                    return k
                }
                if (entry != null)
                    throw IllegalStateException("keystore alias " + KEY_ALIAS +
                        " holds a " + entry.javaClass.simpleName + ", not a secret key")
                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
                val k = gen.generateKey()
                cachedKey = k
                return k
            }
        }

        override fun enc(plain: String): String {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = c.iv
            val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
            return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
        }

        override fun dec(data: String): String {
            val raw = android.util.Base64.decode(data, android.util.Base64.NO_WRAP)
            if (raw.size <= IV_LEN) throw IllegalArgumentException("short blob")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_LEN))
            return String(c.doFinal(raw, IV_LEN, raw.size - IV_LEN), Charsets.UTF_8)
        }
    }
}

/** P0-1: the outcome of one vault operation. Fail is a fact the caller must
 *  act on (abort the config write, keep the ciphertext), never an empty
 *  string that reads as "no key". */
sealed class VaultRes {
    data class Ok(val value: String) : VaultRes()
    object Fail : VaultRes()
}
