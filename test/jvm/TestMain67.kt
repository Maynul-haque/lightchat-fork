package bd.desertfox.lightchat

/** Muse deep re-verification round, group-6 cluster-2: per-client key list
 *  edits now share the store lock with the LAN snapshots (C2). The TLS
 *  warm-up bind retry (C11) is device-side (real sockets), covered by code
 *  review. */
fun main() {
    var fails = 0
    var total = 0
    fun ck(name: String, ok: Boolean, detail: String = "") {
        total++
        if (ok) println("ok   " + name)
        else { println("FAIL " + name + " " + detail); fails++ }
    }

    val probe = ClientKey("t67-id", "T67 probe",
        "lc-t67probekey0000000000000000", 0L)

    // --- C2: editClientKeys routes through the store lock ---
    Store.editClientKeys { it.add(probe) }
    ck("c2 add visible in snapshot", Store.clientKeysSnapshot().any { it.id == "t67-id" })
    Store.editClientKeys { ks -> ks.removeAll { x -> x.id == "t67-id" } }
    ck("c2 remove visible in snapshot", Store.clientKeysSnapshot().none { it.id == "t67-id" })

    val before = Store.clientKeysSnapshot().size
    Store.editClientKeys { it.add(probe) }
    val snap = Store.clientKeysSnapshot()
    Store.editClientKeys { ks -> ks.removeAll { x -> x.id == "t67-id" } }
    ck("c2 snapshot is a copy (later edit can't touch it)", snap.any { it.id == "t67-id" })
    ck("c2 live list reflects the later remove", Store.clientKeysSnapshot().none { it.id == "t67-id" })
    Store.editClientKeys { ks -> ks.removeAll { x -> x.id == "t67-id" } }
    ck("c2 cleanup restores size", Store.clientKeysSnapshot().size == before)

    println("TestMain67 TOTAL: $total PASS ${total - fails} FAIL $fails")
    if (fails > 0) kotlin.system.exitProcess(1)
}
