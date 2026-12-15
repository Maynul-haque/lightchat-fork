package bd.desertfox.lightchat

/** Muse re-verification Group A2 (Dec 15): A6 blank/non-array backup ids,
 *  A7 rollback snapshot honesty, A10 in-process vault self-heal, A12
 *  enqueue-anchored deadline, A13 empty-model Allowed check. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL " + name) } }

    // ---- A12: deadline anchored to the enqueue time; timeout = time left
    val now = System.currentTimeMillis()
    val d0 = LanServer.deadlineFor(0L)
    ck("a12.1 fresh mint ~60s", d0 in (now + 59_000)..(now + 61_000))
    val enq = now - 29_000
    ck("a12.2 queued socket keeps its own budget", LanServer.deadlineFor(enq) == enq + 60_000L)
    ck("a12.3 timeout = time left", LanServer.socketTimeoutFor(now + 60_000L) in 59_000..60_000)
    ck("a12.4 expired deadline floors at 1s", LanServer.socketTimeoutFor(now - 5_000L) == 1000)

    // ---- A13: an EMPTY model id must clear the Allowed set too
    val p = Provider("px", "PX", "https://x", "k", mutableListOf("a", "b", "c"), enabled = true)
    p.allowed.add("b"); p.allowed.add("c")
    ck("a13.1 empty id walks Allowed", LanServer.pickModel("", p) == "b")
    val p2 = Provider("py", "PY", "https://y", "k", mutableListOf("a", "b"), enabled = true)
    ck("a13.2 empty Allowed = first listed", LanServer.pickModel("", p2) == "a")
    p2.allowed.add("zz")
    ck("a13.3 no Allowed match = refuse", LanServer.pickModel("", p2) == "")

    // ---- A7: snapshot/rollback honesty
    val d = java.io.File(System.getProperty("java.io.tmpdir"), "lc-a7-" + System.nanoTime())
    d.mkdirs()
    val live = java.io.File(d, "config.json"); live.writeText("hello")
    val snap75 = Backup.snapshotLiveFile(live)
    ck("a7.1 round-trip snapshot", snap75 != null && snap75.readText() == "hello")
    ck("a7.2 missing file = null", Backup.snapshotLiveFile(java.io.File(d, "nope")) == null)
    val dirFile = java.io.File(d, "adir"); dirFile.mkdirs()
    var threw = false
    try { Backup.snapshotLiveFile(dirFile) } catch (e: Exception) { threw = true }
    ck("a7.3 unreadable live file THROWS (no silent null)", threw)
    live.writeText("changed")
    Backup.restoreLiveFile(live, snap75)
    ck("a7.4 restore round-trip", live.readText() == "hello")
    Backup.restoreLiveFile(java.io.File(d, "gone"), null)
    ck("a7.5 null = the missing file stays missing", !java.io.File(d, "gone").exists())
    live.delete(); dirFile.delete(); d.delete()

    // ---- A10: a failed decrypt self-heals in-process, never crashes
    KeyVault.forceImpl(object : KeyVault.Impl {
        override fun enc(plain: String): String = "ciphertext"
        override fun dec(data: String): String = throw IllegalStateException("keystore locked")
    })
    val before = KeyVault.decryptFails.get()
    ck("a10.1 failed dec = empty, no crash", KeyVault.decrypt("enc1:abc") == "")
    ck("a10.2 failure tallied once", KeyVault.decryptFails.get() == before + 1)

    println("TestMain75 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
