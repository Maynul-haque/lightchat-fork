package bd.desertfox.lightchat

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** v1.0.0: first-run onboarding, the FreeLLMAPI /onboarding route: BYOK +
 *  auto routing in four lines, then straight to the catalog or the chat. */
class OnboardingActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        // P2: the flag used to be set only on the final button, so an
        // activity kill mid-flow (call, home, rotation) replayed the tour on
        // every launch. Opening the tour at all is the user starting it —
        // set the flag at the start.
        Store.settings.onboarded = true
        Store.save()
        Ui.applyTheme(Store.settings.theme, this)   // v1.2.6 item 21: open in the saved palette
        Ui.markBuilt(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        // Follow-up: the onboarding screen exceeded one screen height on
        // small devices — wrap it in a ScrollView so nothing is unreachable.
        val scroll = ScrollView(this)
        scroll.addView(root, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        EdgeToEdge.fit(root)
        Ui.statusBar(this)
        val pad = Ui.dp(this, 24)
        root.setPadding(pad, pad * 2, pad, pad)
        val title = Ui.tv(this, "LightChat", 28f, Ui.TEXT)
        title.typeface = Typeface.DEFAULT_BOLD
        root.addView(title)
        root.addView(Ui.tv(this,
            "Bring your own keys. One chat, every free tier, auto-routed.",
            14f, Ui.DIM))
        root.addView(spacer(Ui.dp(this, 20)))
        val points = listOf(
            "★  Free catalog — audited free-tier providers, one tap to add",
            "⚡  Auto failover — a provider busy or out of quota? the next one takes over",
            "⇅  Routing — one Auto strategy plus named combos, your choice",
            "⇄  LAN server — this phone becomes an OpenAI- and Anthropic-compatible API",
            "🔒  Keys stay on this device and are only sent to their provider")
        for (s in points) {
            val t = Ui.tv(this, s, 14f, Ui.TEXT)
            t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6))
            root.addView(t)
        }
        root.addView(spacer(Ui.dp(this, 24)))
        val go = Button(this)
        go.text = "Get started"
        go.setTextColor(Ui.ACCENT_TEXT)
        go.background = Ui.round(Ui.ACCENT, 24f)
        go.isAllCaps = false
        go.setOnClickListener {
            // P2: flag is set at start (above); the button just finishes.
            Store.save()
            finish()
        }
        root.addView(go, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(spacer(Ui.dp(this, 10)))
        val catalog = Button(this)
        catalog.text = "Browse the free catalog"
        catalog.setTextColor(Ui.TEXT)
        catalog.background = Ui.round(Ui.SURFACE, 24f)
        catalog.isAllCaps = false
        catalog.setOnClickListener {
            // P2-23: coming back from the catalog must not re-show onboarding
            // — the flag is now set at start (above).
            Store.save()
            startActivity(Intent(this, ProvidersActivity::class.java))
        }
        root.addView(catalog, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun spacer(h: Int) = View(this).also {
        it.layoutParams = LinearLayout.LayoutParams(1, h)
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
    }

}
