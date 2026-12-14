package bd.desertfox.lightchat

/** v1.4.2 favourite-combo batch: combo persistence (dedupe, blanks, order),
 *  comboAdd rules, comboCandidates filters (Allowed deliberately ignored,
 *  cooled entries stay), comboRank buckets, coolSlow key, displayModel,
 *  comboOutcome mapping, and the combo send loop through streamAuto (mock
 *  upstream): user order held with failover off, first good wins, switch
 *  prefix, empty-combo and all-fail errors, and the non-combo regression. */
var p29 = 0; var f29 = 0
fun check29(name: String, cond: Boolean, extra: String = "") {
    if (cond) { p29++; println("PASS  $name") } else { f29++; println("FAIL  $name  $extra") }
}

/** v1.4.3: set up one active combo for the current section. */
fun combo29(entries: List<ComboEntry>, id: String = "favourite",
            name: String = "Favourite combo"): Combo {
    Store.settings.combos.clear()
    Store.settings.activeComboId = id
    Store.settings.combos.add(Combo(id, name, entries.toMutableList()))
    return Store.settings.combos[0]
}

fun main() {
    java.io.File("/tmp/mockcount").delete()

    // --- A: combo persistence ---
    Store.settings.combos.clear(); Store.settings.activeComboId = ""
    check29("A: absent key loads empty", Settings.from(Store.settings.toJson()).combos.isEmpty())
    combo29(listOf(ComboEntry("p1", "m1"), ComboEntry("p2", "m2")))
    val back = Settings.from(Store.settings.toJson())
    check29("A: round-trip keeps user order",
        back.combos.size == 1 && back.combos[0].entries.size == 2 &&
            back.combos[0].entries[0].p == "p1" && back.combos[0].entries[0].m == "m1" &&
            back.combos[0].entries[1].p == "p2")
    check29("A: name + active id round-trip",
        back.combos[0].name == "Favourite combo" && back.activeComboId == "favourite")
    val ej = ComboEntry("x", "y").toJson()
    check29("A: entry json shape", ej.optString("p") == "x" && ej.optString("m") == "y")
    // duplicate pairs collapse, blank ids skipped
    val raw = org.json.JSONArray()
        .put(org.json.JSONObject().put("p", "a").put("m", "m"))
        .put(org.json.JSONObject().put("p", "a").put("m", "m"))
        .put(org.json.JSONObject().put("p", "").put("m", "m"))
        .put(org.json.JSONObject().put("p", "b").put("m", ""))
    val sj = Store.settings.toJson()
        .put("combos", org.json.JSONArray().put(
            org.json.JSONObject().put("id", "c9").put("name", "T").put("entries", raw)))
    val from2 = Settings.from(sj)
    check29("A: dedupe + blanks skipped",
        from2.combos.size == 1 && from2.combos[0].entries.size == 1 &&
            from2.combos[0].entries[0].p == "a", "" + from2.combos[0].entries)
    // legacy migration: an old config carries only the single favouriteCombo
    val legacy = Store.settings.toJson()
        .put("combos", org.json.JSONArray())
        .put("favouriteCombo", org.json.JSONArray()
            .put(org.json.JSONObject().put("p", "a").put("m", "m")))
    val mig = Settings.from(legacy)
    check29("A: legacy favouriteCombo migrates as a renameable combo",
        mig.combos.size == 1 && mig.combos[0].id == "favourite" &&
            mig.combos[0].name == "Favourite combo" && mig.combos[0].entries.size == 1,
        "" + mig.combos)
    // dangling active id clears instead of pointing at nothing
    val dang = Settings.from(Store.settings.toJson().put("activeComboId", "ghost"))
    check29("A: dangling active id cleared", dang.activeComboId.isEmpty())

    // --- B: comboAdd rules ---
    val list = mutableListOf<ComboEntry>()
    check29("B: add ok", Router.comboAdd(list, "a", "m") && list.size == 1)
    check29("B: duplicate pair rejected", !Router.comboAdd(list, "a", "m") && list.size == 1)
    check29("B: same model other provider is NOT a duplicate",
        Router.comboAdd(list, "z", "m") && !Router.comboAdd(list, "a", ""))
    check29("B: blank ids rejected", !Router.comboAdd(list, "", "m") && !Router.comboAdd(list, "b", ""))
    while (list.size < 12) Router.comboAdd(list, "p" + list.size, "m")
    check29("B: no cap — entries past 12 still add",
        Router.comboAdd(list, "zz", "m") && Router.comboAdd(list, "yy", "m") && list.size == 14)

    // --- C: comboCandidates filters ---
    Router.reset(); Store.stats.clear(); Store.providers.clear()
    val c1 = Provider("c1", "C1", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("m1"))
    val c2 = Provider("c2", "C2", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("m2"))
    c2.enabled = false
    val c3 = Provider("c3", "C3", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("m3"))
    val c5 = Provider("c5", "C5", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("m5"))
    c5.keys.clear()
    val c6 = Provider("c6", "C6", "http://127.0.0.1:8931/good/v1", "k", mutableListOf("m6"))
    Store.providers.addAll(listOf(c1, c2, c3, c5, c6))
    c1.allowed.add("other")                       // Allowed must NOT gate the combo
    Store.settings.deadModels.getOrPut("c3") { LinkedHashSet() }.add("m3")
    combo29(listOf(
        ComboEntry("c1", "m1"), ComboEntry("c2", "m2"), ComboEntry("c3", "m3"),
        ComboEntry("gone", "m4"), ComboEntry("c5", "m5"), ComboEntry("c6", "m6")))
    Router.coolSlow(Router.Candidate(c6, "m6"), 30_000L)
    val ch = Router.comboCandidates()
    check29("C: user order held, only the valid entries walk",
        ch.map { it.p.id + "/" + it.model } == listOf("c1/m1", "c6/m6"), "" + ch)
    check29("C: disabled provider skipped", ch.none { it.p.id == "c2" })
    check29("C: dead model skipped", ch.none { it.p.id == "c3" })
    check29("C: deleted provider skipped", ch.none { it.p.id == "gone" })
    check29("C: no-valid-keys provider skipped", ch.none { it.p.id == "c5" })
    check29("C: Allowed does NOT apply", ch.any { it.p.id == "c1" && it.model == "m1" })
    check29("C: slow-cooled entry still walks", ch.any { it.p.id == "c6" })
    check29("C: coolSlow key is pid|model",
        Router.modelCool["c6|m6"] ?: 0L > System.currentTimeMillis())

    // --- D: comboRank buckets ---
    val rk = Router.comboRank(listOf(
        Triple("A", Router.ComboResult(true, false, 3000), 0),
        Triple("B", Router.ComboResult(true, false, 1000), 1),
        Triple("C", Router.ComboResult(true, true, 200), 2),
        Triple("D", null, 3),
        Triple("E", Router.ComboResult(false, false, 0), 4),
        Triple("F", null, 5)))
    check29("D: ready first, fastest probe first", rk[0] == "B" && rk[1] == "A", "" + rk)
    check29("D: 429-ready next, then untested in original order",
        rk[2] == "C" && rk[3] == "D" && rk[4] == "F", "" + rk)
    check29("D: failed last", rk[5] == "E", "" + rk)
    check29("D: empty in, empty out", Router.comboRank(emptyList()).isEmpty())

    // --- E: displayModel ---
    check29("E: combo sentinel displays", Router.displayModel(Router.COMBO) == "Favourite combo")
    check29("E: auto sentinel displays", Router.displayModel(Router.AUTO) == "Auto")
    check29("E: real model unchanged", Router.displayModel("gpt-4o-mini") == "gpt-4o-mini")

    // --- F: comboOutcome mapping ---
    check29("F: retryable text routes next", ChatClient.comboOutcome("rate limited, try later", false, false) == "next")
    check29("F: timeout routes next", ChatClient.comboOutcome("anything", true, false) == "next")
    check29("F: stopped routes fail", ChatClient.comboOutcome("anything", false, true) == "fail")
    check29("F: hard error routes fail",
        ChatClient.comboOutcome("Your authentication token is invalid.", false, false) == "fail")

    // --- G: the combo send loop (mock upstream) ---
    Router.reset(); Store.stats.clear(); Store.providers.clear()
    combo29(listOf(ComboEntry("bad", "m1"), ComboEntry("good", "g1")))
    Store.settings.autoFailover = false
    val bad = Provider("bad", "Bad", "http://127.0.0.1:8931/bad/v1", "k", mutableListOf("m1"))
    val good = Provider("good", "Good", "http://127.0.0.1:8931/good/v1", "gk", mutableListOf("g1"))
    Store.providers.addAll(listOf(bad, good))
    val hist = listOf(Msg("user", "hi", System.currentTimeMillis()))
    var reply = ""; var err = ""; var switches = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { reply += it },
        onSwitch = { switches = it }, onDone = { full, _ -> reply = full },
        onError = { m, _ -> err = m }, combo = true)
    check29("G: combo fails over to good with failover OFF", reply == "hello" && err.isEmpty(),
        "reply=$reply err=$err")
    check29("G: switch note names the combo",
        switches.startsWith("Favourite combo: switching to"), switches)

    // empty combo
    combo29(emptyList())
    var err2 = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = {},
        onSwitch = {}, onDone = { _, _ -> }, onError = { m, _ -> err2 = m }, combo = true)
    check29("G: empty combo error", err2.contains("empty"), err2)

    // every entry fails
    combo29(listOf(ComboEntry("bad", "m1")))
    var err3 = ""; var reply3 = ""
    ChatClient.streamAuto(bad, "m1", true, "sys", hist, StopFlag(), onDelta = { reply3 += it },
        onSwitch = {}, onDone = { full, _ -> reply3 = full }, onError = { m, _ -> err3 = m }, combo = true)
    // P1-25/P1-27: the combo's auth failure now parks the key properly and
    // the all-cooled chain makes one real last-resort attempt — so the final
    // error names the provider that was actually attempted, not a blanket.
    check29("G: all-fail names the attempted provider (P1-25/27)",
        err3.contains("API key is missing or invalid") && reply3.isEmpty(), err3)

    check29("G: failed combo entry leaves no combo-log noise",
        Store.stat("good").attempts == 1 && Store.stat("good").successes == 1)

    // regression: plain Auto with failover off stays single-model
    combo29(emptyList())
    Store.settings.autoFailover = false
    var reply4 = ""; var err4 = ""
    ChatClient.streamAuto(bad, "m1", false, "sys", hist, StopFlag(), onDelta = { reply4 += it },
        onSwitch = {}, onDone = { full, _ -> reply4 = full }, onError = { m, _ -> err4 = m })
    check29("G: non-combo failover-off stays single", reply4.isEmpty() && err4.isNotEmpty(), "r=$reply4 e=$err4")

    // testProvider: probe (non-stream, /json/ mock route) ok; bad probe fails
    val goodJson = Provider("gj", "GoodJson", "http://127.0.0.1:8931/json/v1", "gk", mutableListOf("g1"))
    val tpGood = ChatClient.testProvider(goodJson, "g1")
    check29("G: testProvider ok on good", tpGood.ok && !tpGood.detail.contains("rate limited"), tpGood.detail)
    val tpBad = ChatClient.testProvider(bad, "m1")
    check29("G: testProvider fails on bad", !tpBad.ok, tpBad.detail)

    println("TOTAL29 p29=$p29 f29=$f29")
    if (f29 > 0) kotlin.system.exitProcess(1)
}
