package bd.desertfox.lightchat

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID

/** v1.0.0: the Server tab — the decoded /server route: start/stop the phone's
 *  OpenAI- and Anthropic-compatible LAN API, copy the base URL and the unified
 *  key, set the port, auto-start and battery guard, and watch recent requests. */
/** P2 part2 #33: the HTTPS row shows the SETTING, with a pending note
 *  while the running listener still speaks the old state — it used to
 *  label the active listener, so a tap while running looked unchanged
 *  and a second tap silently reverted the setting. Pure. */
internal fun httpsRowLabel(setting: Boolean, running: Boolean,
                           active: Boolean): String = when {
    running && setting != active ->
        (if (setting) "On" else "Off") + " (applies on restart)"
    setting -> "On"
    else -> "Off"
}

class ServerActivity : Activity() {

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var urlLine: TextView
    private lateinit var keyLine: TextView
    private lateinit var goBtn: Button
    private lateinit var recentHost: LinearLayout
    private lateinit var batteryLine: TextView
    private lateinit var portVal: TextView
    private lateinit var autoVal: TextView
    private lateinit var guardVal: TextView
    private lateinit var httpsVal: TextView
    private lateinit var fpLine: TextView
    private lateinit var keysHost: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            // P1-28: the battery guard also STOPS a running server at the
            // threshold — the old guard only blocked starting one, while the
            // label promised a stop.
            if (LanServer.isRunning() && Store.settings.serverBatteryGuard) {
                val b = battery()
                if (b.level <= 10 && !b.charging) {
                    LanServer.stop()
                    Ui.toast(this@ServerActivity,
                        "Battery " + b.level + "% and not charging — server stopped")
                }
            }
            refresh()
            // P2: the tick ran every second even while the server was
            // stopped — a 1 s wakeup for a stopped screen wastes battery.
            handler.postDelayed(this, if (LanServer.isRunning()) 1000L else 4000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        if (Store.settings.unifiedKey.isBlank()) {
            Store.settings.unifiedKey = "lc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24)
            // Muse residual A14 r2 (Dec 15): rotating the unified key revokes
            // the live sockets the OLD key was still serving.
            LanServer.revokeKey("unified")
            Store.save()
        }
        build()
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
        refresh()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun header(title: String, sub: String): View {
        val v = LinearLayout(this)
        v.orientation = LinearLayout.VERTICAL
        v.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 6))
        val t = Ui.tv(this, title, 24f, Ui.TEXT)
        t.typeface = Typeface.DEFAULT_BOLD
        v.addView(t)
        v.addView(Ui.tv(this, sub, 12f, Ui.DIM))
        return v
    }

    private fun build() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)
        root.addView(header("Server",
            "This phone becomes an OpenAI- and Anthropic-compatible API on your Wi-Fi"))

        val scroll = android.widget.ScrollView(this)
        val host = LinearLayout(this)
        host.orientation = LinearLayout.VERTICAL
        val pad = Ui.dp(this, 16)
        host.setPadding(pad, pad / 2, pad, pad)
        scroll.addView(host, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // status card
        val st = Ui.card(this)
        val stRow = LinearLayout(this)
        stRow.orientation = LinearLayout.HORIZONTAL
        stRow.gravity = android.view.Gravity.CENTER_VERTICAL
        statusDot = Ui.dot(this, Ui.DIM)
        stRow.addView(statusDot)
        statusText = Ui.tv(this, "Stopped", 16f, Ui.TEXT)
        statusText.typeface = Typeface.DEFAULT_BOLD
        statusText.setPadding(Ui.dp(this, 8), 0, 0, 0)
        stRow.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        st.addView(stRow)
        urlLine = Ui.tv(this, "", 13f, Ui.DIM)
        urlLine.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 4))
        st.addView(urlLine)
        st.addView(pill("Copy base URL") { Ui.copy(this, urlLine.text.toString()) })
        fpLine = Ui.tv(this, "", 12f, Ui.DIM)
        fpLine.setPadding(0, Ui.dp(this, 4), 0, 0)
        st.addView(fpLine)
        st.addView(pill("Copy cert fingerprint") {
            val f = TlsKit.fingerprint()
            if (f.isEmpty()) Ui.toast(this, if (Store.settings.serverTls)
                "Cert still generating — try again in a moment"
                else "TLS is off \u2014 no cert yet")
            else Ui.copy(this, f)
        })
        host.addView(st)

        // unified key card
        val kc = Ui.card(this)
        val kt = Ui.tv(this, "Unified key", 13f, Ui.TEXT)
        kt.typeface = Typeface.DEFAULT_BOLD
        kc.addView(kt)
        keyLine = Ui.tv(this, "", 13f, Ui.DIM)
        keyLine.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4))
        kc.addView(keyLine)
        val krow = LinearLayout(this)
        krow.orientation = LinearLayout.HORIZONTAL
        krow.addView(pill("Copy") { Ui.copy(this, Store.settings.unifiedKey) })
        krow.addView(pill("New key") {
            AlertDialog.Builder(this)
                .setTitle("Replace the unified key?")
                .setMessage("Apps using the old key will stop working.")
                .setPositiveButton("Replace") { _, _ ->
                    Store.settings.unifiedKey =
                        "lc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24)
            // Muse residual A14 r2 (Dec 15): rotating the unified key revokes
            // the live sockets the OLD key was still serving.
            LanServer.revokeKey("unified")
                    Store.save()
                    refresh()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        kc.addView(krow)
        kc.addView(Ui.tv(this, "Created on this phone. Never emailed.", 11f, Ui.DIM))
        host.addView(spaced(kc))

        // Wishlist item 8: per-client keys — one key per device or app, so a
        // leaky client can be revoked without touching the rest. The unified
        // key keeps working; nothing breaks on upgrade.
        val ck = Ui.card(this)
        val ckt = Ui.tv(this, "Client keys", 13f, Ui.TEXT)
        ckt.typeface = Typeface.DEFAULT_BOLD
        ck.addView(ckt)
        ck.addView(Ui.tv(this, "One key per device or app. Revoke any without touching the rest.", 12f, Ui.DIM))
        keysHost = LinearLayout(this)
        keysHost.orientation = LinearLayout.VERTICAL
        ck.addView(keysHost)
        ck.addView(pill("New client key") {
            val input = EditText(this)
            input.hint = "Name, e.g. My laptop"
            AlertDialog.Builder(this)
                .setTitle("New client key")
                .setView(input)
                .setPositiveButton("Create") { _, _ ->
                    Store.editClientKeys { ks ->
                        ks.add(ClientKey(
                            UUID.randomUUID().toString(), input.text.toString().trim(),
                            "lc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24),
                            System.currentTimeMillis()))
                    }
                    Store.save()
                    refresh()
                    Ui.toast(this, "Key created \u2014 tap Copy on its row")
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        host.addView(spaced(ck))

        // options card
        val oc = Ui.card(this)
        val ot = Ui.tv(this, "Options", 13f, Ui.TEXT)
        ot.typeface = Typeface.DEFAULT_BOLD
        oc.addView(ot)
        portRow(oc)
        autoVal = toggleRow(oc, "Auto-start when the app opens") {
            Store.settings.serverAutoStart = !Store.settings.serverAutoStart
            Store.save()
            refresh()
        }.second
        guardVal = toggleRow(oc, "Battery guard — stop at 10% unless charging") {
            Store.settings.serverBatteryGuard = !Store.settings.serverBatteryGuard
            Store.save()
            refresh()
        }.second
        // Wishlist item 8: HTTPS with the self-signed cert (TlsKit). Off keeps
        // the plain-HTTP LAN server; on, the port speaks TLS.
        httpsVal = toggleRow(oc, "HTTPS (self-signed cert)") {
            Store.settings.serverTls = !Store.settings.serverTls
            Store.save()
            refresh()
        }.second
        oc.addView(Ui.tv(this, "Stop and start the server to apply. Clients must trust the self-signed cert \u2014 copy its fingerprint to pin it.", 11f, Ui.DIM))
        host.addView(spaced(oc))

        batteryLine = Ui.tv(this, "", 12f, Ui.DIM)
        batteryLine.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), 0, 0)
        host.addView(batteryLine)

        goBtn = Button(this)
        goBtn.isAllCaps = false
        goBtn.textSize = 15f
        goBtn.setOnClickListener { toggleServer() }
        host.addView(goBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
            it.topMargin = Ui.dp(this, 12)
        })

        // recent requests card
        val rc = Ui.card(this)
        val rt = Ui.tv(this, "Recent requests", 13f, Ui.TEXT)
        rt.typeface = Typeface.DEFAULT_BOLD
        rc.addView(rt)
        recentHost = LinearLayout(this)
        recentHost.orientation = LinearLayout.VERTICAL
        rc.addView(recentHost)
        host.addView(spaced(rc))

        root.addView(Ui.tabBar(this, "server"))
        refresh()
    }

    private fun portRow(host: LinearLayout) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 2))
        val t = Ui.tv(this, "Port", 14f, Ui.TEXT)
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        portVal = Ui.tv(this, "", 14f, Ui.DIM)
        row.addView(portVal)
        row.setOnClickListener {
            // P1-28: the port only applies on the next start — editing it
            // while the server runs would make the display lie about what is
            // listening. Stop first.
            if (LanServer.isRunning()) {
                Ui.toast(this, "Stop the server to change the port")
                return@setOnClickListener
            }
            val input = EditText(this)
            input.setText(Store.settings.serverPort.toString())
            input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
            AlertDialog.Builder(this)
                .setTitle("Server port")
                .setMessage("Stop and start the server to apply.")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    val v = input.text.toString().toIntOrNull() ?: 0
                    if (v in 1024..65535) {
                        Store.settings.serverPort = v
                        Store.save()
                        refresh()
                    } else Ui.toast(this, "Port must be 1024–65535")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        host.addView(row)
    }

    private fun toggleRow(host: LinearLayout, title: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 2))
        val t = Ui.tv(this, title, 14f, Ui.TEXT)
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valTv = Ui.tv(this, "", 14f, Ui.ACCENT)
        row.addView(valTv)
        row.setOnClickListener { onClick() }
        host.addView(row)
        return row to valTv
    }

    private fun pill(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 12f
        b.setTextColor(Ui.TEXT)
        b.background = Ui.round(Ui.BG, 18f)
        b.setPadding(Ui.dp(this, 14), Ui.dp(this, 4), Ui.dp(this, 14), Ui.dp(this, 4))
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 8), 0)
        b.layoutParams = lp
        return b
    }

    private fun spaced(v: View): View {
        val w = LinearLayout(this)
        w.orientation = LinearLayout.VERTICAL
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 12)
        w.addView(v, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        w.layoutParams = lp
        return w
    }

    class Battery(val level: Int, val charging: Boolean)

    private fun battery(): Battery {
        return try {
            val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i == null) Battery(100, true)
            else {
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale
                val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                Battery(lvl, st == BatteryManager.BATTERY_STATUS_CHARGING ||
                    st == BatteryManager.BATTERY_STATUS_FULL)
            }
        } catch (e: Exception) { Battery(100, true) }
    }

    private fun toggleServer() {
        if (LanServer.isRunning()) {
            LanServer.stop()
            refresh()
            return
        }
        val b = battery()
        if (Store.settings.serverBatteryGuard && b.level <= 10 && !b.charging) {
            Ui.toast(this, "Battery " + b.level + "% and not charging — battery guard is on")
            return
        }
        LanServer.port = Store.settings.serverPort
        LanServer.start(applicationContext)
        refresh()
    }

    // P2-21: the per-second tick rebuilds the keys/recent lists only when
    // their content changed — a full rebuild every second made the rows
    // flicker and ate taps mid-press.
    private var lastKeysSig = ""
    private var lastRecentSig = ""

    private fun refresh() {
        val running = LanServer.isRunning()
        val ip = LanServer.lanIp()
        statusDot.background = Ui.round(if (running) 0xFF16A34A.toInt() else Ui.DIM, 99f)
        (statusDot.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.width = Ui.dp(this, 9); it.height = Ui.dp(this, 9); statusDot.layoutParams = it
        }
        val srvErr = LanServer.lastError
        statusText.text = when {
            running -> "Serving on your Wi-Fi"
            LanServer.tlsStarting -> "Starting HTTPS — generating cert…"
            srvErr != null -> srvErr
            else -> "Stopped"
        }
        statusText.setTextColor(if (running) Ui.TEXT else if (srvErr != null) 0xFFF87171.toInt() else Ui.DIM)
        val tls = if (running) LanServer.activeTls() else Store.settings.serverTls
        // P1-28: while the server runs, show/copy the ACTIVE port — the
        // setting may already have been edited for the next start.
        val portShown = if (running) LanServer.port else Store.settings.serverPort
        val url = (if (tls) "https" else "http") + "://" + ip + ":" + portShown + "/v1"
        urlLine.text = url
        if (::httpsVal.isInitialized) {
            // P2 part2 #33: the row labels the setting (with a pending
            // note mid-run); the fingerprint line below still describes
            // the listener that is actually serving.
            val tlsShown = if (running) LanServer.activeTls() else Store.settings.serverTls
            httpsVal.text = httpsRowLabel(Store.settings.serverTls, running,
                LanServer.activeTls())
            val fp = if (tlsShown) TlsKit.fingerprint() else ""
            fpLine.text = when {
                !tlsShown -> "TLS off \u2014 plain HTTP on your Wi-Fi"
                fp.isNotEmpty() -> "Cert SHA-256: " + fp.take(35) + "…"
                else -> {
                    // P1-6: the RSA keygen never runs on the UI thread — warm
                    // in the background and refresh when the cert lands.
                    TlsKit.warmAsync {
                        runOnUiThread { if (!(isFinishing || isDestroyed)) refresh() }
                    }
                    "Generating cert…"
                }
            }
        }
        val k = Store.settings.unifiedKey
        keyLine.text = if (k.length > 10) k.substring(0, 10) + "…" else k
        portVal.text = portShown.toString()
        if (::autoVal.isInitialized) {
            autoVal.text = if (Store.settings.serverAutoStart) "On" else "Off"
            guardVal.text = if (Store.settings.serverBatteryGuard) "On" else "Off"
        }
        val bt = battery()
        batteryLine.text = "Battery " + bt.level + "%" + (if (bt.charging) " · charging" else "")
        if (running) {
            goBtn.text = "Stop server"
            goBtn.setTextColor(Ui.TEXT)
            goBtn.background = Ui.round(Ui.SURFACE, 24f)
        } else {
            goBtn.text = "Start server"
            goBtn.setTextColor(Ui.ACCENT_TEXT)
            goBtn.background = Ui.round(Ui.ACCENT, 24f)
        }
        if (::keysHost.isInitialized) {
            // C2 r4 (owner residue, Dec 16): iterate the snapshot, not
            // the live list a concurrent editClientKeys can mutate.
            val keys = Store.clientKeysSnapshot()
            val kSig = keys.joinToString("|") { it.id + it.name + it.enabled + it.key.takeLast(4) }
            // P2-21: skip the rebuild when nothing changed.
            if (kSig != lastKeysSig) {
                lastKeysSig = kSig
                keysHost.removeAllViews()
                if (keys.isEmpty()) {
                    keysHost.addView(Ui.tv(this, "None yet \u2014 the unified key still works everywhere", 12f, Ui.DIM))
                } else for (k in keys) {
                    val row = LinearLayout(this)
                    row.orientation = LinearLayout.HORIZONTAL
                    row.gravity = android.view.Gravity.CENTER_VERTICAL
                    row.setPadding(0, Ui.dp(this, 6), 0, 0)
                    val label = Ui.tv(this,
                        (if (k.name.isBlank()) "Key" else k.name) + "  ·  …" + k.key.takeLast(4),
                        13f, if (k.enabled) Ui.TEXT else Ui.DIM)
                    row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(pill("Copy") { Ui.copy(this, k.key) })
                    row.addView(pill(if (k.enabled) "Revoke" else "Restore") {
                        // C2 r4: the toggle lands under the same store
                        // lock editClientKeys/clientKeysSnapshot use.
                        var nowEnabled = k.enabled
                        Store.editClientKeys { ks ->
                            ks.firstOrNull { it.id == k.id }?.let {
                                it.enabled = !it.enabled
                                nowEnabled = it.enabled
                            }
                        }
                        // Muse residual A14: revoking closes the sockets that
                        // key is still serving — a revoked key stops streaming.
                        if (!nowEnabled) LanServer.revokeKey(k.id)
                        Store.save()
                        refresh()
                    })
                    row.addView(pill("Delete") {
                        AlertDialog.Builder(this)
                            .setTitle("Delete key?")
                            .setMessage("Apps using it stop working.")
                            .setPositiveButton("Delete") { _, _ ->
                                // Muse residual A14 r4: remove FIRST, then
                                // revoke — revoking first left a window
                                // where a fresh request still matched the
                                // not-yet-removed key and streamed on.
                                Store.editClientKeys { ks -> ks.removeAll { x -> x.id == k.id } }
                                LanServer.revokeKey(k.id) // Muse residual A14: live sockets die with the key
                                Store.save()
                                refresh()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    })
                    keysHost.addView(row)
                }
            }
        }
        val recent = LanServer.recent()
        val rSig = recent.joinToString("\n")
        // P2-21: same skip for the recent-request list — it only changes
        // when a request actually lands.
        if (rSig != lastRecentSig) {
            lastRecentSig = rSig
            recentHost.removeAllViews()
            if (recent.isEmpty()) {
                recentHost.addView(Ui.tv(this, "Nothing yet", 12f, Ui.DIM))
            } else {
                for (l in recent) {
                    val t = Ui.tv(this, l, 12f, Ui.DIM)
                    t.setPadding(0, Ui.dp(this, 3), 0, 0)
                    recentHost.addView(t)
                }
            }
        }
    }
}
