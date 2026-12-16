package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** P0-9: one global guard shared by the combo editor and the model selector —
 *  two Test-all runs must never overlap and overwrite each other's results. */
@Volatile internal var comboTestAllRunning = false

/** v1.0.0: the Routing screen — the auto-failover switch, the per-provider
 *  daily quota and the priority chain with reorder arrows. Since v1.4.3 the
 *  model choice is one Auto strategy plus named combos: each combo is an
 *  ordered chain the picker and fallback walk in order. */
class RoutingActivity : Activity() {
    private lateinit var listHost: LinearLayout
    // v1.4.3 wishlist 63: Test-all results live in Store.settings now
    // (comboResults/comboResultDetails) — they survive restarts and every
    // combo shares the one global result per "providerId|model".

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        normalizePriorities()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 4))
        val back = Button(this)
        back.text = "←"
        back.setBackgroundResource(android.R.color.transparent)
        back.setTextColor(Ui.TEXT)
        back.textSize = 20f
        back.setPadding(0, 0, Ui.dp(this, 12), 0)
        back.setOnClickListener { finish() }
        bar.addView(back)
        val title = Ui.tv(this, "Routing", 18f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        bar.addView(title)
        root.addView(bar, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val scroll = ScrollView(this)
        listHost = LinearLayout(this)
        listHost.orientation = LinearLayout.VERTICAL
        val pad = Ui.dp(this, 16)
        listHost.setPadding(pad, pad / 2, pad, pad)
        scroll.addView(listHost, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rebuild()
    }

    override fun onResume() {
        super.onResume()
        // v1.2.6 item 21: the theme may have changed in Settings while we
        // were away — rebuild this screen in the new palette.
        if (Ui.stale(this)) {
            Ui.applyTheme(Store.settings.theme, this)
            recreate()
            return
        }
        if (::listHost.isInitialized) rebuild()
    }

    private fun normalizePriorities() {
        // P2-6 (recheck part 3): priority reads/writes under the
        // provider monitor, like every other live-row field.
        val sorted = Store.providersSnapshot()
            .map { p -> p to synchronized(p) { p.priority } }
            .sortedBy { it.second }.map { it.first }
        sorted.forEachIndexed { i, p -> synchronized(p) { p.priority = i } }
    }

    private fun rebuild() {
        listHost.removeAllViews()

        // v1.4.3 wishlist 64: ONE auto strategy — Test-all results order the
        // chain: Ready fastest first, 429-Ready next, untested, Failed last.
        listHost.addView(label("Auto order", true))
        listHost.addView(label("One strategy: models run in Test all order — Ready " +
            "fastest first, then rate-limited Ready, then untested, Failed last. " +
            "Test all in a combo or the picker ranks them.", true))
        listHost.addView(spacer())

        // v1.4.3 wishlist 65: named combos, edited right here.
        listHost.addView(label("Combos", true))
        listHost.addView(label("One ordered chain per combo. The model picker's combo " +
            "row routes through the active one and never falls back outside it.", true))
        val combos = synchronized(Store.settings.comboLock) {
            ArrayList(Store.settings.combos)
        }
        if (combos.isEmpty()) {
            listHost.addView(label("No combos yet — make one below.", true))
        } else {
            for (c in combos) listHost.addView(comboCard(c))
        }
        listHost.addView(newComboBtn())
        listHost.addView(spacer())

        listHost.addView(toggleRow("Auto failover",
            if (Store.settings.autoFailover)
                "ON — busy or limited providers are skipped automatically"
            else "OFF — only the picked provider is tried") {
            Store.settings.autoFailover = !Store.settings.autoFailover
            Store.save(); rebuild()
        })
        listHost.addView(spacer())

        val running = LanServer.isRunning()
        listHost.addView(toggleRow("LAN server",
            (if (running) "Running — http://" + LanServer.lanIp() + ":" +
                Store.settings.serverPort + "/v1" else "Stopped") +
                " — tap to open the Server tab") {
            startActivity(Intent(this, ServerActivity::class.java))
        })
        listHost.addView(spacer())

        listHost.addView(label("Providers", true))
        listHost.addView(label("Tap the name to switch a provider in or out of the " +
            "auto chain.", true))
        for (p in Store.providersSnapshot()) listHost.addView(providerRow(p))
        listHost.addView(spacer())
    }

    private fun providerRow(p: Provider): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
        row.background = Ui.round(Ui.SURFACE, 10f)
        // Muse residual (item 69): liveness is not p.enabled alone — the
        // chain builder also filters through the Allowed set, so a provider
        // whose Allowed set hides every model is out of the chain too and
        // the row says which of the two it is.
        // P2-6 (recheck part 3): display fields copied under the
        // provider monitor — models/allowed/keys were iterated
        // unlocked while import/heal threads mutated them (CME).
        val disp = synchronized(p) {
            Triple(p.enabled, ArrayList(p.models), HashSet(p.allowed)) to
                Triple(p.name, p.dailyLimit, p.dailyUsed to p.keys.size)
        }
        val inChain = Router.providerInChain(disp.first.first, disp.first.second, disp.first.third)
        val suffix = when {
            inChain -> ""
            !disp.first.first -> "   (out of chain)"
            else -> "   (no allowed models)"
        }
        val name = Ui.tv(this, disp.second.first + suffix, 15f, if (inChain) Ui.TEXT else Ui.DIM)
        name.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        name.setOnClickListener {
            // C2 r4: the toggle writes under the provider monitor.
            p.edit { enabled = !enabled }
            Store.save()
            rebuild()
        }
        row.addView(name)
        val quota = Ui.tv(this,
            // v1.2.0: per-key limits stack — show the pooled total.
            if (disp.second.second > 0) "today " + disp.second.third.first + "/" +
                (disp.second.second.toLong() * Math.max(1, disp.second.third.second)) +
                (if (disp.second.third.second > 1) " · " + disp.second.third.second + " keys" else "") else "quota off",
            12f, Ui.DIM)
        quota.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0)
        quota.setOnClickListener { editQuota(p) }
        row.addView(quota)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 6)
        row.layoutParams = lp
        return row
    }

    private fun editQuota(p: Provider) {
        val input = EditText(this)
        input.setText(p.dailyLimit.toString())
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        AlertDialog.Builder(this)
            .setTitle(p.name + " daily limit")
            .setMessage("Free requests per day (UTC). 0 = no quota tracking.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                // C2 r4: same monitor as the enabled toggle above.
                // P2-12 (recheck part 3): a value too large for Int
                // parsed null and saved as 0 — silently DISABLING
                // the quota. Clamp instead of zeroing.
                val lim = parseDailyLimit(input.text.toString())
                p.edit { dailyLimit = lim }
                Store.save()
                rebuild()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- v1.4.3: the combos section ----

    /** v1.4.3 wishlist 63: the persisted last-test summary with an age. */
    private fun lastTestLine(): String {
        val s = Store.settings.comboTestSummary
        if (s.isEmpty()) return ""
        val mins = (System.currentTimeMillis() - Store.settings.comboTestAt) / 60000
        val ago = when {
            mins < 1 -> "just now"
            mins < 60 -> mins.toString() + "m ago"
            mins < 1440 -> (mins / 60).toString() + "h ago"
            else -> (mins / 1440).toString() + "d ago"
        }
        return "Last test all: " + s + " \u00b7 " + ago
    }

    /** v1.4.3: the shared Test-all runner — one real request per model,
     *  results stored globally (wishlist 63), repaints after each answer,
     *  and on finish records the summary + prunes stale entries. The button
     *  flips to Stop while running; a second tap stops after the current
     *  model, results already gathered stay. */
    private inner class TestAllRun(
        val queue: List<Pair<Provider, String>>,
        val prog: TextView,
        val btn: Button,
        val onTick: () -> Unit,
        val onDone: () -> Unit
    ) {
        var running = false
        var stopReq = false
        fun start() {
            running = true; stopReq = false
            comboTestAllRunning = true
            btn.text = "Stop"
            Thread {
                var done = 0; var ready = 0; var failed = 0
                try {
                for ((pr, m) in queue) {
                    if (stopReq) break
                    val k = pr.id + "|" + m
                    val t0 = System.currentTimeMillis()
                    val r = ChatClient.testProvider(pr, m)
                    val ms = System.currentTimeMillis() - t0
                    val res = Router.ComboResult(r.ok, r.ok && r.detail.contains("rate limited"), ms)
                    // P2-10: persisted test details are redacted.
                    val det: String? = if (!r.ok) TraceLog.redact(r.detail).take(300) else null
                    done++; if (r.ok) ready++ else failed++
                    runOnUiThread {
                        // P1-64: the result is recorded (under the combo lock,
                        // P0-9) and saved even when the activity is going away
                        // — a rotation mid-run must not throw away completed
                        // tests. Only the UI updates below are skipped, and a
                        // dying screen stops the run: no further quota burn.
                        synchronized(Store.settings.comboLock) {
                            Store.settings.comboResults[k] = res
                            if (det != null) Store.settings.comboResultDetails[k] = det
                            else Store.settings.comboResultDetails.remove(k)
                        }
                        Store.save()
                        if (isFinishing || isDestroyed) {  // P0-10 + P1-64
                            stopReq = true
                            return@runOnUiThread
                        }
                        prog.text = done.toString() + "/" + queue.size + " — " + ready + " ready" +
                            (if (failed > 0) ", " + failed + " failed" else "")
                        onTick()
                    }
                }
                runOnUiThread {
                    // P1-64: the summary, prune and save land even when the
                    // activity died mid-run — results survive a rotation; the
                    // UI updates below stay skipped.
                    Store.settings.comboTestSummary = ready.toString() + " ready, " + failed.toString() + " failed"
                    Store.settings.comboTestAt = System.currentTimeMillis()
                    // P1-65: prune against ALL providers' model lists — a
                    // result for a disabled provider or an Allowed-filtered
                    // model is history, not a stale entry; only deleted
                    // providers and removed models get pruned.
                    // R2-C P1-9: snapshot the list, and copy each model
                    // list under its provider monitor — the live lists
                    // race a concurrent import/edit otherwise.
                    val live = Router.comboLiveKeys(Store.providersSnapshot()
                        .map { p -> synchronized(p) {
                            Triple(p.id, ArrayList(p.models), p.models.toSet()) } })
                    synchronized(Store.settings.comboLock) {
                        Store.settings.comboResults.keys.retainAll(live)
                        Store.settings.comboResultDetails.keys.retainAll(live)
                    }
                    Store.save()
                    if (isFinishing || isDestroyed) return@runOnUiThread  // P0-10
                    btn.text = "Test all"
                    prog.text = "Test done: " + ready + " ready, " + failed + " failed"
                    onDone()
                }
                } finally {
                    // 6e: the shared guard clears on EVERY exit path — a worker
                    // that dies exceptionally can no longer leave
                    // comboTestAllRunning stuck true (all Test-all buttons
                    // blocked forever).
                    running = false; stopReq = false
                    comboTestAllRunning = false
                }
            }.start()
        }
    }

    /** One combo entry: model id, provider name under it (dim). Unavailable
     *  entries (provider deleted, or the model left its fetched list) show
     *  dimmed with a suffix — never silently dropped; the runtime skips
     *  them and the user decides. Every change saves immediately. */
    private fun comboRow(
        entries: MutableList<ComboEntry>, e: ComboEntry, index: Int, count: Int,
        onChange: () -> Unit
    ): LinearLayout {
        val p = Store.providersSnapshot().firstOrNull { it.id == e.p }
        // P2-6: models read under the provider monitor.
        val unavailable = p == null || synchronized(p) { !p.models.contains(e.m) }
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
        row.background = Ui.round(Ui.SURFACE, 10f)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.addView(Ui.tv(this, e.m + (if (unavailable) "  · unavailable" else ""),
            15f, if (unavailable) Ui.DIM else Ui.TEXT))
        box.addView(Ui.tv(this, p?.name ?: "provider deleted", 12f, Ui.DIM))
        row.addView(box, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (index > 0) row.addView(arrowBtn("↑") {
            synchronized(Store.settings.comboLock) {
                val tmp = entries[index]; entries[index] = entries[index - 1]; entries[index - 1] = tmp
            }
            Store.save(); onChange()
        })
        if (index < count - 1) row.addView(arrowBtn("↓") {
            synchronized(Store.settings.comboLock) {
                val tmp = entries[index]; entries[index] = entries[index + 1]; entries[index + 1] = tmp
            }
            Store.save(); onChange()
        })
        row.addView(arrowBtn("✕") {
            synchronized(Store.settings.comboLock) { entries.removeAt(index) }
            Store.save(); onChange()
        })
        // v1.4.5: long-press a row and drop it on another row to move the
        // entry there (the user's drag-and-drop preference for combos); the
        // arrows stay for single steps. Router.comboMove adjusts the target
        // for the removal shift.
        row.setOnLongClickListener {
            val cd = android.content.ClipData("lc-combo-index", arrayOf("text/plain"),
                android.content.ClipData.Item(index.toString()))
            row.startDragAndDrop(cd, android.view.View.DragShadowBuilder(row), null, 0)
            true
        }
        // The slim build-time android.jar lacks DragEvent's named constants,
        // so the actions are matched by their stable values: 5 = ENTERED,
        // 6 = EXITED, 4 = DRAG_ENDED, 3 = DROP.
        row.setOnDragListener { v, ev ->
            when (ev.action) {
                5 -> { v.alpha = 0.55f; true }
                6, 4 -> { v.alpha = 1f; true }
                3 -> {
                    v.alpha = 1f
                    val from = ev.clipData?.getItemAt(0)?.text?.toString()?.toIntOrNull() ?: -1
                    if (from < 0 || from >= entries.size || from == index) true
                    else { synchronized(Store.settings.comboLock) { Router.comboMove(entries, from, index) }; Store.save(); onChange(); true }
                }
                else -> true
            }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 6)
        row.layoutParams = lp
        return row
    }

    /** v1.4.3 wishlist 65: one combo card on the Routing screen — tap to
     *  edit, ★ makes it the picker's active combo, ✎ renames (wishlist 66). */
    private fun comboCard(c: Combo): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
        row.background = Ui.round(Ui.SURFACE, 10f)
        row.setOnClickListener { openComboEditor(c) }
        val active = Router.activeCombo()?.id == c.id
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.addView(Ui.tv(this, c.name + (if (active) "  · in use" else ""), 15f,
            if (active) Ui.ACCENT else Ui.TEXT))
        box.addView(Ui.tv(this, c.entries.size.toString() + " models", 12f, Ui.DIM))
        row.addView(box, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(arrowBtn("★") {
            synchronized(Store.settings.comboLock) { Store.settings.activeComboId = c.id }
            Store.save(); rebuild()
        })
        row.addView(arrowBtn("✎") { renameCombo(c) })
        // P2-17: combos can be deleted, with confirmation — deleting the
        // active combo falls back to Auto mode (activeComboId blank).
        row.addView(arrowBtn("🗑") { deleteCombo(c) })
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 6)
        row.layoutParams = lp
        return row
    }

    /** v1.4.3 wishlist 65: make a new named combo and open its editor. */
    private fun newComboBtn(): Button {
        val b = Button(this)
        b.text = "+ New combo"
        b.textSize = 14f
        b.setTextColor(Ui.TEXT)
        b.background = Ui.round(Ui.SURFACE, 10f)
        b.isAllCaps = false
        b.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        b.setOnClickListener {
            val id = "c" + System.currentTimeMillis()
            synchronized(Store.settings.comboLock) {
                Store.settings.combos.add(Combo(id, "Combo " + (Store.settings.combos.size + 1)))
                if (Store.settings.activeComboId.isBlank()) Store.settings.activeComboId = id
            }
            Store.save()
            rebuild()
            synchronized(Store.settings.comboLock) {
                Store.settings.combos.firstOrNull { it.id == id }
            }?.let { openComboEditor(it) }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 6)
        b.layoutParams = lp
        return b
    }

    /** v1.4.3 wishlist 66: every combo renames — the migrated favourite too. */
    /** P2-17: delete a combo after confirmation. */
    private fun deleteCombo(c: Combo) {
        AlertDialog.Builder(this)
            .setTitle("Delete " + c.name + "?")
            .setMessage("The combo's ordered chain is removed. Its Test-all results are kept. If it was the active combo, the first remaining combo becomes active.")
            .setPositiveButton("Delete") { _, _ ->
                synchronized(Store.settings.comboLock) {
                    Store.settings.combos.removeAll { it.id == c.id }
                    if (Store.settings.activeComboId == c.id) Store.settings.activeComboId = ""
                }
                Store.save()
                rebuild()
                // P1-66: with the active combo gone the blank id resolves to
                // the FIRST remaining combo (Router.activeCombo), never Auto —
                // say so here instead of leaving the reader to guess.
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renameCombo(c: Combo) {
        val input = EditText(this)
        input.setText(c.name)
        AlertDialog.Builder(this)
            .setTitle("Rename " + c.name)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) { synchronized(Store.settings.comboLock) { c.name = n }; Store.save(); rebuild() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** v1.4.3 wishlist 65: one combo's editor — the ordered entries with
     *  arrows, Rename (66), Add models and Test all over this combo's
     *  entries (each test is a real request; >30 confirms once).
     *  v1.4.5: the Rename/Add models/Test all row is PINNED at the bottom
     *  of the dialog — with many entries it used to sit below the fold —
     *  and the header always shows the live entry count. Every change
     *  rebuilds the entry list into a fresh container, and a row that
     *  fails to build falls back to a raw line instead of silently
     *  truncating the list (the v1.4.4 report: only the first entry drew).
     *  Rows also reorder by long-press drag; the arrows stay. */
    private fun openComboEditor(c: Combo) {
        val pad = Ui.dp(this, 12)
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(pad, pad / 2, pad, pad)
        val scroll = ScrollView(this)
        scroll.addView(box, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wrap.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val info = Ui.tv(this, lastTestLine(), 12f, Ui.DIM)
        box.addView(info)
        val countLine = Ui.tv(this, c.entries.size.toString() + " models", 12f, Ui.DIM)
        box.addView(countLine)

        val list = LinearLayout(this)
        box.addView(list)
        fun refresh() {
            countLine.text = c.entries.size.toString() + " models"
            val fresh = LinearLayout(this)
            fresh.orientation = LinearLayout.VERTICAL
            // P2-6: entries copied under comboLock before the walk.
            val entriesSnap = synchronized(Store.settings.comboLock) { ArrayList(c.entries) }
            if (entriesSnap.isEmpty()) {
                fresh.addView(label("Empty — add models below.", true))
            } else entriesSnap.forEachIndexed { i, e ->
                try {
                    fresh.addView(comboRow(c.entries, e, i, entriesSnap.size) { Store.save(); refresh() })
                } catch (ex: Exception) {
                    // A row that fails to build must never truncate the list
                    // silently — the entry shows raw and the rest still draw.
                    fresh.addView(label((i + 1).toString() + ". " + e.p + " | " + e.m, true))
                }
            }
            list.removeAllViews()
            list.addView(fresh, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        refresh()

        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        btnRow.gravity = android.view.Gravity.CENTER_VERTICAL
        btnRow.setPadding(pad, Ui.dp(this, 8), pad, 0)
        fun smallBtn(text: String, onClick: () -> Unit): Button {
            val b = Button(this)
            b.text = text
            b.textSize = 12f
            b.setTextColor(Ui.TEXT)
            b.background = Ui.round(Ui.SURFACE, 10f)
            b.isAllCaps = false
            b.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
            b.setOnClickListener { onClick() }
            btnRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = Ui.dp(this@RoutingActivity, 8)
            })
            return b
        }
        smallBtn("Rename") { renameCombo(c) }
        // The listener lands below: syncTestBtn is a local fun declared after
        // the buttons, and Kotlin locals must be declared before reference.
        val addBtn = smallBtn("Add models") {}
        val testBtn = smallBtn("Test all") {}
        var run: TestAllRun? = null
        fun syncTestBtn() { testBtn.text = "Test all (" + c.entries.size + ")" }
        syncTestBtn()
        addBtn.setOnClickListener { openComboSelector(c) { refresh(); syncTestBtn() } }
        testBtn.setOnClickListener {
            val r = run
            if (r != null && r.running) { r.stopReq = true; return@setOnClickListener }
            // P0-9: the editor and the selector share one run guard — the old
            // separate guards let two runs overwrite each other's prune/summary.
            if (comboTestAllRunning) { Ui.toast(this, "A Test all is already running"); return@setOnClickListener }
            // P2-6: deep copies — the probe walk reads keys/models on
            // a worker while the editor can mutate the live rows.
            val byId = Store.providersSnapshot(true).associateBy { it.id }
            val queue = c.entries.mapNotNull { e ->
                byId[e.p]?.let { it to e.m }
            }
            if (queue.isEmpty()) { Ui.toast(this, "The combo is empty"); return@setOnClickListener }
            fun go() {
                run = TestAllRun(queue, info, testBtn,
                    onTick = { refresh() },
                    onDone = { refresh(); syncTestBtn() })
                run!!.start()
            }
            // Each test is a real request that can spend quota — confirm a
            // big run once, naming the count.
            if (queue.size > 30)
                Dialogs.confirm(this, "Test all (" + queue.size + ")",
                    "Testing " + queue.size + " models sends one real request each and can spend quota. Run it?",
                    "Test all") { go() }
            else go()
        }
        wrap.addView(btnRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val dlg = AlertDialog.Builder(this)
            .setTitle(c.name)
            .setView(wrap)
            .setPositiveButton("Done", null)
            .create()
        dlg.show()
        Dialogs.beautify(dlg)
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
            (resources.displayMetrics.heightPixels * 0.85f).toInt())
        dlg.setOnDismissListener { rebuild() }
    }

    /** The combo model picker: every enabled provider's visible models (the
     *  Allowed set filters a provider's list when one is set — wishlist 62).
     *  Search box + Test all pinned at the top, near-full-height dialog.
     *  Tapping a row toggles the entry in this combo immediately (duplicate
     *  pairs refused, no length cap — wishlist 67). Test all here tests the
     *  whole shown catalog; results persist globally (wishlist 63). */
    private fun openComboSelector(c: Combo, onChange: (() -> Unit)? = null) {
        class Item(val p: Provider, val m: String)
        val all = ArrayList<Item>()
        for (p in Store.providersSnapshot()) {
            // P2-6: enabled/models/allowed copied under the monitor.
            val snap = synchronized(p) {
                Triple(p.enabled, ArrayList(p.models), HashSet(p.allowed))
            }
            if (!snap.first) continue
            for (m in Router.comboVisibleModels(snap.second, snap.third)) all.add(Item(p, m))
        }
        val keyOf = { it: Item -> it.p.id + "|" + it.m }
        var ranked: List<Item> = emptyList()
        val ranks = HashMap<String, Int>()
        fun reRank() {
            // A33 r2: copy under comboLock — the Test-all writer mutates
            // the live map under that lock from its worker thread.
            val res = synchronized(Store.settings.comboLock) {
                HashMap(Store.settings.comboResults)
            }
            val triples = all.mapIndexed { i, it -> Triple(keyOf(it), res[keyOf(it)], i) }
            val keys = Router.comboRank(triples)
            ranked = keys.mapNotNull { k -> all.firstOrNull { keyOf(it) == k } }
            ranks.clear()
            ranked.forEachIndexed { i, it -> ranks[keyOf(it)] = i + 1 }
        }
        reRank()
        var shown: List<Item> = ranked
        var query = ""
        var run: TestAllRun? = null

        val lv = android.widget.ListView(this)
        lv.divider = null
        lv.adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(pos: Int): Item = shown[pos]
            override fun getItemId(pos: Int): Long = pos.toLong()
            override fun getViewTypeCount(): Int = 1
            override fun getItemViewType(position: Int): Int = 0
            override fun getView(pos: Int, cv: android.view.View?, parent: ViewGroup): android.view.View {
                val item = shown[pos]
                val k = keyOf(item)
                val row = cv as? LinearLayout ?: LinearLayout(this@RoutingActivity)
                row.removeAllViews()
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = android.view.Gravity.CENTER_VERTICAL
                row.setPadding(Ui.dp(this@RoutingActivity, 4), Ui.dp(this@RoutingActivity, 6),
                    Ui.dp(this@RoutingActivity, 4), Ui.dp(this@RoutingActivity, 6))
                val cb = android.widget.CheckBox(this@RoutingActivity)
                fun inCombo() = c.entries.any { x -> x.p == item.p.id && x.m == item.m }
                // The checkbox must not eat the tap: a tap on it toggled only
                // the checkmark and the entry never changed, so scrolling
                // showed the unticked truth. Non-clickable = the whole row
                // (checkbox included) goes through the row toggle below.
                cb.isClickable = false
                cb.isFocusable = false
                cb.isChecked = inCombo()
                row.addView(cb, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val box = LinearLayout(this@RoutingActivity)
                box.orientation = LinearLayout.VERTICAL
                box.addView(Ui.tv(this@RoutingActivity, item.m, 14f, Ui.TEXT))
                box.addView(Ui.tv(this@RoutingActivity, item.p.name, 12f, Ui.DIM))
                row.addView(box, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val r = Store.settings.comboResults[k]
                if (r != null) {
                    val label = when {
                        r.ok && !r.rateLimited ->
                            "Ready · " + String.format(java.util.Locale.US, "%.1fs", r.ms / 1000.0)
                        r.ok -> "Ready · rate limited"
                        else -> "Failed"
                    }
                    val chip = Ui.tv(this@RoutingActivity, label,
                        11f, if (r.ok) 0xFF7ED4A6.toInt() else Ui.ERROR)
                    chip.background = Ui.round(Ui.SURFACE, 6f)
                    chip.setPadding(Ui.dp(this@RoutingActivity, 8), Ui.dp(this@RoutingActivity, 2),
                        Ui.dp(this@RoutingActivity, 8), Ui.dp(this@RoutingActivity, 2))
                    if (!r.ok) chip.maxLines = 1
                    row.addView(chip, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = Ui.dp(this@RoutingActivity, 8)
                    })
                    if (r.ok) {
                        val rank = Ui.tv(this@RoutingActivity, "#" + (ranks[k] ?: 0), 11f, Ui.DIM)
                        rank.setPadding(Ui.dp(this@RoutingActivity, 6), 0, 0, 0)
                        row.addView(rank, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                }
                row.setOnClickListener {
                    if (inCombo()) {
                        synchronized(Store.settings.comboLock) {
                            c.entries.removeAll { x -> x.p == item.p.id && x.m == item.m }
                        }
                        Store.save()
                        cb.isChecked = false
                    } else {
                        val added = synchronized(Store.settings.comboLock) {
                            Router.comboAdd(c.entries, item.p.id, item.m)
                        }
                        if (!added) {
                            Ui.toast(this@RoutingActivity, "Already in the combo")
                        } else {
                            Store.save()
                            cb.isChecked = true
                        }
                    }
                }
                return row
            }
        }

        fun refilter() {
            val t = query.trim().lowercase()
            // Filtering preserves the current ranking order.
            shown = ranked.filter {
                t.isEmpty() || it.m.lowercase().contains(t) || it.p.name.lowercase().contains(t)
            }
            (lv.adapter as android.widget.BaseAdapter).notifyDataSetChanged()
        }
        refilter()

        val testAllBtn = Button(this)
        testAllBtn.text = "Test all (" + shown.size + ")"
        testAllBtn.textSize = 12f
        testAllBtn.setTextColor(Ui.TEXT)
        testAllBtn.background = Ui.round(Ui.SURFACE, 10f)
        testAllBtn.isAllCaps = false
        testAllBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8))
        val prog = Ui.tv(this, lastTestLine(), 12f, Ui.DIM)
        val testRow = LinearLayout(this)
        testRow.orientation = LinearLayout.HORIZONTAL
        testRow.gravity = android.view.Gravity.CENTER_VERTICAL
        testRow.addView(testAllBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = Ui.dp(this@RoutingActivity, 10)
        })
        testRow.addView(prog, LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        testAllBtn.setOnClickListener {
            val r = run
            if (r != null && r.running) { r.stopReq = true; return@setOnClickListener }
            // P0-9: shared global guard (see the editor site).
            if (comboTestAllRunning) { Ui.toast(this, "A Test all is already running"); return@setOnClickListener }
            val queue = ArrayList(shown.map { it.p to it.m })
            if (queue.isEmpty()) { prog.text = "Nothing shown to test"; return@setOnClickListener }
            fun go() {
                run = TestAllRun(queue, prog, testAllBtn,
                    // P1-22: the ranking is applied ONCE at run end — reRank()
                    // on every tick made the rows move under the finger while
                    // a test was landing. On tick only the list is re-filtered
                    // (order preserved), so the live Ready/Failed chips still
                    // repaint in place without reordering.
                    onTick = { refilter() },
                    onDone = { reRank(); refilter(); testAllBtn.text = "Test all (" + shown.size + ")" })
                run!!.start()
            }
            // Each test is a real request that can spend quota — confirm a
            // big run once, naming the count.
            if (queue.size > 30)
                Dialogs.confirm(this, "Test all (" + queue.size + ")",
                    "Testing " + queue.size + " models sends one real request each and can spend quota. Run it?",
                    "Test all") { go() }
            else go()
        }

        val search = EditText(this)
        search.hint = "Search model or provider…"
        search.setHintTextColor(Ui.DIM)
        search.setTextColor(Ui.TEXT)
        search.textSize = 14f
        search.background = Ui.round(Ui.INPUT_BG, 10f)
        search.isSingleLine = true
        search.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10))
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, q: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, q: Int) {
                query = s?.toString() ?: ""
                refilter()
                if (shown.isNotEmpty()) lv.setSelection(0)
                if (run?.running != true) testAllBtn.text = "Test all (" + shown.size + ")"
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        val slp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        slp.setMargins(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8))
        wrap.addView(search, slp)
        val tlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tlp.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 6))
        wrap.addView(testRow, tlp)
        wrap.addView(lv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val dlg = AlertDialog.Builder(this)
            .setTitle(c.name + " models")
            .setView(wrap)
            .setPositiveButton("Done", null)
            .create()
        dlg.show()
        Dialogs.beautify(dlg)
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
            (resources.displayMetrics.heightPixels * 0.90f).toInt())
        // The editor behind stays open while this picker runs — hand it the
        // fresh entries when the picker closes.
        dlg.setOnDismissListener { onChange?.invoke() }
    }

    private fun arrowBtn(glyph: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = glyph
        b.textSize = 14f
        b.setPadding(0, 0, 0, 0)
        b.minimumWidth = Ui.dp(this, 40)
        b.background = Ui.round(Ui.BG, 8f)
        b.setTextColor(Ui.TEXT)
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 34))
        lp.setMargins(Ui.dp(this, 4), 0, 0, 0)
        b.layoutParams = lp
        return b
    }

    private fun toggleRow(title: String, sub: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.VERTICAL
        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        row.background = Ui.round(Ui.SURFACE, 10f)
        row.setOnClickListener { onClick() }
        val t = Ui.tv(this, title, 15f, Ui.TEXT)
        t.typeface = Typeface.DEFAULT_BOLD
        row.addView(t)
        row.addView(Ui.tv(this, sub, 12f, Ui.DIM))
        return row
    }

    private fun label(text: String, dim: Boolean = false): TextView =
        Ui.tv(this, text, if (dim) 12f else 15f, if (dim) Ui.DIM else Ui.TEXT)

    private fun spacer(): View = View(this).also {
        it.layoutParams = LinearLayout.LayoutParams(1, Ui.dp(this, 10))
    }
}

/** P2-12 (recheck part 3): daily-limit field parse — an overflowing
 *  value clamps to Int.MAX_VALUE instead of parsing null and saving
 *  0 (which silently disabled the quota). Blank/garbage/negative = 0
 *  (quota off), as before. Pure, so the JVM tests pin it. */
internal fun parseDailyLimit(s: String): Int {
    val v = s.trim().toLongOrNull() ?: return 0
    return v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
