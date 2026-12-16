package bd.desertfox.lightchat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.recyclerview.widget.RecyclerView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

object Ui {
    // v0.6.0 (Batch B / UI-1): ChatGPT-like neutral dark greys — the purple
    // bubble/accent is gone. ACCENT is now a light neutral grey; it is only
    // used where a light surface needs dark text (picker chip, save button).
    // FreeLLMAPI-style theme: near-black surfaces, emerald accent, switchable dark/light/system.
    var BG = 0xFF0A0A0A.toInt()
    var SURFACE = 0xFF151718.toInt()
    var SIDEBAR = 0xFF121415.toInt()
    var ACCENT = 0xFF10B981.toInt()
    var ACCENT_TEXT = 0xFF04241A.toInt()
    var TEXT = 0xFFF3F4F6.toInt()
    var DIM = 0xFF8A8A8A.toInt()
    var BUBBLE = 0xFF1F2428.toInt()
    /** P2: chip/pill background on top of SURFACE — the Providers/Logs
     *  header buttons used to hardcode the dark chip color and went
     *  invisible on the light theme. */
    var RAISED = 0xFF2A2E38.toInt()
    // Wishlist item 6: Messenger-style distinct bubbles — sender gets a
    // faint emerald tint so user and reply read apart at a glance.
    var BUBBLE_MINE = 0xFF1C3B33.toInt()
    // v1.5.2 P1: text colour on the sender bubble - white on dark, dark ink on
    // light backgrounds (the owner's screenshot showed white on light mint).
    var BUBBLE_MINE_TEXT = 0xFFFFFFFF.toInt()
    var ERROR = 0xFFDC2626.toInt()
    var CODE_BG = 0xFF0D0D0D.toInt()
    var INLINE_CODE_BG = 0xFF202425.toInt()
    var INPUT_BG = 0xFF151718.toInt()
    var BORDER = 0xFF202425.toInt()
    var themeMode = "dark"
    /** v1.3.7 item 42: bubble corner radius — the Material style rounds more. */
    var bubbleRadiusDp = 20
    /** Perf (v1.3.17): bumped on applyTheme when the palette CHANGES — render
     *  caches key on it, so a theme switch repaints with the new palette
     *  instead of stale colors. v1.3.19 item 63: an unchanged applyTheme call
     *  no longer bumps it (see lastAppliedKey). */
    var themeEpoch = 0
    /** v1.3.19 item 63: the palette identity applyTheme last built; a repeat
     *  call with the same key no-ops instead of bumping the epoch. */
    private var lastAppliedKey: String? = null
    /** v1.2.6 item 21, reworked in v1.2.8 item 28: the theme each Activity
     *  was BUILT with, tracked per instance. The old single global flag broke:
     *  Settings applying the new palette updated the global for every screen,
     *  so screens still open saw "no change" and stayed on the old palette. */
    // P1-30: a WeakHashMap — the old IdentityHashMap retained every Activity
    // instance forever (one leak per recreation); entries now die with the
    // Activity they describe. Identity-equals semantics are kept: Activity
    // does not override equals/hashCode.
    private val builtWith = java.util.WeakHashMap<Activity, String>()

    /** Call at the end of onCreate, after the palette was applied. */
    fun markBuilt(a: Activity) { builtWith[a] = Store.settings.theme }

    /** onResume: true when the theme changed in Settings while this screen was away. */
    /** P0-10: an Activity with NO entry is not stale — it was never built
     *  (its onCreate failed), and recreating it again is the infinite loop
     *  the markBuilt-in-finally fix closes; a missing entry now reads as
     *  "not stale" instead of "theme changed". */
    fun stale(a: Activity): Boolean = builtWith[a]?.let { it != Store.settings.theme } ?: false

    /** P2 UI: the effective dark state of the last applied palette;
     *  "system" resolves through it. */
    var darkTheme = true
        private set

    /** P2 UI: the light state for colour checks and the status-bar icon
     *  appearance — themeMode=="light" missed a system-light device. */
    fun isLight(): Boolean = !darkTheme

    fun applyTheme(mode: String, ctx: Context) {
        val dark = when (mode) {
            "light" -> false
            "system" -> (ctx.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) !=
                android.content.res.Configuration.UI_MODE_NIGHT_NO
            else -> true
        }
        // P2 UI: set before the key check so the effective state is right
        // even on a no-op repeat call.
        darkTheme = dark
        density = ctx.resources.displayMetrics.density
        // v1.3.19 item 63: every activity's onCreate AND onResume calls this,
        // and the user switches screens mid-stream constantly — each call used
        // to bump themeEpoch and churn the render caches even when nothing
        // changed. "system" re-reads the night mode every call, so the
        // EFFECTIVE dark value is in the key, not just the mode string.
        val key = themeKey(mode, dark, Store.settings.dynamicColor, Store.settings.themeStyle)
        if (key == lastAppliedKey) { themeMode = mode; return }
        lastAppliedKey = key
        themeEpoch++
        themeMode = mode
        // Modernisation: Material 3 surface colours on the same dark theme.
        if (dark) {
            BG = 0xFF131218.toInt(); SURFACE = 0xFF1D1B20.toInt(); SIDEBAR = 0xFF17161B.toInt()
            TEXT = 0xFFF3F4F6.toInt(); DIM = 0xFF9A929E.toInt(); BUBBLE = 0xFF26232B.toInt()
            BUBBLE_MINE = 0xFF1E3A34.toInt()
            CODE_BG = 0xFF17161C.toInt(); INLINE_CODE_BG = 0xFF2B2930.toInt()
            INPUT_BG = 0xFF1D1B20.toInt(); BORDER = 0xFF2B2930.toInt()
            RAISED = 0xFF2A2E38.toInt()
        } else {
            BG = 0xFFFDFBFF.toInt(); SURFACE = 0xFFFFFFFF.toInt(); SIDEBAR = 0xFFFFFFFF.toInt()
            TEXT = 0xFF1C1B1F.toInt(); DIM = 0xFF49454F.toInt(); BUBBLE = 0xFFECE6F0.toInt()
            BUBBLE_MINE = 0xFFCDE8DE.toInt()
            CODE_BG = 0xFFF3F0F7.toInt(); INLINE_CODE_BG = 0xFFECE6F0.toInt()
            INPUT_BG = 0xFFFFFFFF.toInt(); BORDER = 0xFFE5E1E9.toInt()
            RAISED = 0xFFECEEF2.toInt()
        }
        ACCENT = 0xFF10B981.toInt(); ACCENT_TEXT = 0xFF04241A.toInt(); ERROR = 0xFFDC2626.toInt()
        // Modernisation: Material 3 dynamic colour on Android 12+ - the accent
        // takes its hue from the system wallpaper. One WallpaperManager read
        // per theme build, no new dependency; anything older or unavailable
        // keeps the built-in emerald.
        if (android.os.Build.VERSION.SDK_INT >= 31 && Store.settings.dynamicColor) {
            try {
                val wm = ctx.getSystemService(android.app.WallpaperManager::class.java)
                val p = wm?.getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM)
                    ?.primaryColor
                if (p != null) {
                    val hsv = FloatArray(3)
                    android.graphics.Color.colorToHSV(p.toArgb(), hsv)
                    hsv[1] = if (dark) Math.min(hsv[1] + 0.15f, 0.6f)
                             else Math.max(hsv[1] - 0.1f, 0.25f)
                    hsv[2] = if (dark) Math.max(hsv[2], 0.72f) else Math.min(hsv[2], 0.55f)
                    // Muse residual C48: the loop used to settle the accent
                    // against BG only, so an accent that cleared BG could
                    // still fail on SURFACE/BUBBLE, and ACCENT_TEXT was
                    // never contrast-checked at all. settleAccent() binds
                    // against the theme's binding surface and picks a text
                    // ink that itself clears 4.5:1.
                    val settled = settleAccent(hsv, dark)
                    ACCENT = settled[0]
                    ACCENT_TEXT = settled[1]
                }
            } catch (e: Exception) { /* keep the built-in accent */ }
        }
        // v1.3.7 item 42: the Material look — Material You tonal surfaces on
        // top of the palette, bigger bubble radii, and a sender bubble tinted
        // from the accent.
        if (Store.settings.themeStyle == "material") {
            if (dark) {
                BG = 0xFF0F0E13.toInt(); SURFACE = 0xFF1D1B22.toInt(); SIDEBAR = 0xFF16151B.toInt()
                TEXT = 0xFFE6E1E9.toInt(); DIM = 0xFF948F99.toInt(); BUBBLE = 0xFF26232E.toInt()
                CODE_BG = 0xFF16151B.toInt(); INLINE_CODE_BG = 0xFF2A2733.toInt()
                INPUT_BG = 0xFF1D1B22.toInt(); BORDER = 0xFF2A2733.toInt()
            } else {
                BG = 0xFFFEF7FF.toInt(); SURFACE = 0xFFFFFFFF.toInt(); SIDEBAR = 0xFFFFFFFF.toInt()
                TEXT = 0xFF1D1B20.toInt(); DIM = 0xFF49454F.toInt(); BUBBLE = 0xFFF3EDF7.toInt()
                CODE_BG = 0xFFF3F0F7.toInt(); INLINE_CODE_BG = 0xFFECE6F0.toInt()
                INPUT_BG = 0xFFFFFFFF.toInt(); BORDER = 0xFFE5E1E9.toInt()
            }
            BUBBLE_MINE = blend(ACCENT, if (dark) BG else SURFACE, if (dark) 0.80f else 0.84f)
            bubbleRadiusDp = 26
        } else {
            bubbleRadiusDp = 20
        }
        // v1.5.2 P1: sender-bubble text follows the bubble, not a hard-coded
        // white - read from the FINAL BUBBLE_MINE after every branch above.
        BUBBLE_MINE_TEXT = readableTextOn(BUBBLE_MINE)
    }

    /** v1.3.7: blend colour a toward b by t (0..1), per channel. */
    fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(c: Int, s: Int) = (c shr s) and 0xFF
        fun mix(x: Int, y: Int) = Math.round(x + (y - x) * t).coerceIn(0, 255)
        return (0xFF shl 24) or (mix(ch(a, 16), ch(b, 16)) shl 16) or
            (mix(ch(a, 8), ch(b, 8)) shl 8) or mix(ch(a, 0), ch(b, 0))
    }

    /** P2 UI: WCAG contrast ratio between two colours. Pure — the JVM
     *  suite pins the dynamic-accent floor. */
    fun contrastRatio(a: Int, b: Int): Float {
        fun lin(x: Int): Double {
            val s = (x and 0xFF) / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val la = 0.2126 * lin(a shr 16) + 0.7152 * lin(a shr 8) + 0.0722 * lin(a)
        val lb = 0.2126 * lin(b shr 16) + 0.7152 * lin(b shr 8) + 0.0722 * lin(b)
        val hi = Math.max(la, lb); val lo = Math.min(la, lb)
        return ((hi + 0.05) / (lo + 0.05)).toFloat()
    }

    /** Muse residual C48: pure HSV→ARGB (java-only, matches
     *  android.graphics.Color.HSVToColor) so the JVM suite can pin
     *  settleAccent without the android.graphics stub. */
    fun hsvToColor(h: Float, s: Float, v: Float): Int {
        val hi = Math.floorMod((h / 60f).toInt(), 6)
        val f = h / 60f - (h / 60f).toInt().toFloat()
        val p = v * (1 - s)
        val q = v * (1 - f * s)
        val t = v * (1 - (1 - f) * s)
        var r = 0f; var g = 0f; var b = 0f
        when (hi) {
            0 -> { r = v; g = t; b = p }
            1 -> { r = q; g = v; b = p }
            2 -> { r = p; g = v; b = t }
            3 -> { r = p; g = q; b = v }
            4 -> { r = t; g = p; b = v }
            else -> { r = v; g = p; b = q }
        }
        return (0xFF shl 24) or ((r * 255f).toInt() shl 16) or
            ((g * 255f).toInt() shl 8) or (b * 255f).toInt()
    }

    /** Muse residual C48: settles the wallpaper-derived accent so it holds
     *  4.5:1 against the BINDING surface of its theme — the surface the
     *  accent moves AWAY from: dark theme pushes the accent lighter, so the
     *  lightest dark surface (0xFF26232E) binds; light theme pushes it
     *  darker, so the darkest light surface (0xFFECE6F0, the BUBBLE family
     *  bottom) binds. Settling on BG alone let accents that cleared BG fail
     *  on SURFACE/BUBBLE. It then picks whichever text ink pole
     *  (near-black 0xFF101418 / white) itself clears 4.5:1, nudging the
     *  value channel toward the theme's pole and, once the value channel
     *  is exhausted (a saturated mid-luminance hue such as pure blue),
     *  draining saturation toward the pole until one clears. Pure so the
     *  JVM suite can pin it. Returns [accent, accentText]. */
    fun settleAccent(hsv: FloatArray, dark: Boolean): IntArray {
        val bg = if (dark) 0xFF26232E.toInt() else 0xFFECE6F0.toInt()
        var acc = hsvToColor(hsv[0], hsv[1], hsv[2])
        var guard = 0
        while (contrastRatio(acc, bg) < 4.5f && guard++ < 96) {
            if (if (dark) hsv[2] < 1f else hsv[2] > 0f)
                hsv[2] = if (dark) Math.min(1f, hsv[2] + 0.02f) else Math.max(0f, hsv[2] - 0.02f)
            else hsv[1] = Math.max(0f, hsv[1] - 0.02f)
            acc = hsvToColor(hsv[0], hsv[1], hsv[2])
        }
        val darkTxt = 0xFF101418.toInt()
        val whiteTxt = 0xFFFFFFFF.toInt()
        var txt = if (contrastRatio(acc, darkTxt) >= contrastRatio(acc, whiteTxt)) darkTxt else whiteTxt
        guard = 0
        while (contrastRatio(acc, txt) < 4.5f && guard++ < 96) {
            if (if (dark) hsv[2] < 1f else hsv[2] > 0f)
                hsv[2] = if (dark) Math.min(1f, hsv[2] + 0.02f) else Math.max(0f, hsv[2] - 0.02f)
            else hsv[1] = Math.max(0f, hsv[1] - 0.02f)
            acc = hsvToColor(hsv[0], hsv[1], hsv[2])
            txt = if (contrastRatio(acc, darkTxt) >= contrastRatio(acc, whiteTxt)) darkTxt else whiteTxt
        }
        return intArrayOf(acc, txt)
    }

    /** P2 UI: Ui.round's radius argument is a dp value; scale it with the
     *  real density (set on every palette build; the system metric until
     *  then). */
    // 1f until the first palette build sets the real metric — the JVM
    // suite touches this object and must not hit android APIs at init.
    var density: Float = 1f

    fun dp(ctx: Context, n: Int): Int = Math.round(n * ctx.resources.displayMetrics.density)

    /** v1.3.12 perf §7.3: the drawable SPEC is cached by (colour, radius) — a
     *  long chat list no longer constructs a fresh GradientDrawable from
     *  scratch per call. P2-15: the framework mutates the drawable it is
     *  given (bounds, attach callback), so each view gets its own mutate()
     *  copy of the cached spec instead of sharing one instance. */
    private val roundCache = java.util.HashMap<String, GradientDrawable>()
    fun round(color: Int, radiusDp: Float): GradientDrawable {
        // P1-49: the key now carries the density, so a density change cannot
        // hand out a spec whose radius was baked in the old screen's pixels.
        val key = color.toString() + "/" + radiusDp + "/" + density
        val spec = roundCache.getOrPut(key) {
            GradientDrawable().apply { setColor(color); cornerRadius = radiusDp * density }
        }
        // P1-49: never hand out the cached spec itself — the framework mutates
        // the drawable it is given (bounds, attach callback), and mutate() on
        // an already-mutable instance returns the same object. Every caller
        // gets a fresh drawable rebuilt from the cached constant state.
        return spec.constantState!!.newDrawable() as GradientDrawable
    }

    fun toast(ctx: Context, s: String) {
        Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
    }

    fun copy(ctx: Context, s: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("text", s))
        toast(ctx, "Copied")
    }

    fun tv(ctx: Context, text: String, sizeSp: Float, color: Int): TextView {
        val t = TextView(ctx)
        t.text = text
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        t.setTextColor(color)
        return t
    }
    fun statusBar(act: android.app.Activity) {
        act.window.statusBarColor = BG
        act.window.navigationBarColor = BG
        // P2 UI: on the light theme the bars were white with WHITE system
        // icons — dark status/nav icons on light, default on dark.
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val c = act.window.insetsController
            if (c != null) {
                val m = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                c.setSystemBarsAppearance(if (isLight()) m else 0, m)
            }
        } else {
            val v = act.window.decorView
            var f = v.systemUiVisibility
            f = if (isLight()) f or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                else f and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                f = if (isLight()) f or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    else f and android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
            v.systemUiVisibility = f
        }
    }

    /** v1.2.1 FreeLLMAPI-style bottom tab bar: Chat / Server / Keys. Models
     *  moved to the sidebar, Settings lives in the sidebar header as an icon,
     *  and New chat / New folder are sidebar icons now. A hairline separates
     *  the bar from the content above it. */
    fun tabBar(act: android.app.Activity, current: String): LinearLayout {
        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        val hair = View(act)
        hair.setBackgroundColor(BORDER)
        wrap.addView(hair, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 1)))
        val bar = LinearLayout(act)
        bar.orientation = LinearLayout.HORIZONTAL
        // P2 UI: the EFFECTIVE light state — a system-light device was missed.
        bar.setBackgroundColor(if (!darkTheme) 0xFFFFFFFF.toInt() else 0xFF0D0D0D.toInt())
        val labels = linkedMapOf("chat" to "Chat", "server" to "Server", "keys" to "Keys")
        // v1.3.12 §8.5: drawn vector icons on the bar — no font-glyph icons.
        for ((key, label) in labels) {
            val col = LinearLayout(act)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = android.view.Gravity.CENTER
            // v1.3.11 item 50: slimmer bottom bar.
            col.setPadding(0, dp(act, 5), 0, dp(act, 5))
            val active = key == current
            val icon: View = when (key) {
                "chat" -> ChatIcon(act).apply { tint = if (active) ACCENT else DIM }
                "server" -> SwapIcon(act).apply { tint = if (active) ACCENT else DIM }
                else -> KeyIcon(act).apply { tint = if (active) ACCENT else DIM }
            }
            col.addView(icon, LinearLayout.LayoutParams(dp(act, 20), dp(act, 20)))
            val l = tv(act, label, 11f, if (active) ACCENT else DIM)
            l.gravity = android.view.Gravity.CENTER
            col.addView(l)
            col.setOnClickListener {
                if (!active) {
                    val target = when (key) {
                        "chat" -> MainActivity::class.java
                        "server" -> ServerActivity::class.java
                        else -> ProvidersActivity::class.java
                    }
                    val i = Intent(act, target)
                    i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    act.startActivity(i)
                }
            }
            bar.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        wrap.addView(bar)
        return wrap
    }

    fun card(ctx: Context): LinearLayout {
        val c = LinearLayout(ctx)
        c.orientation = LinearLayout.VERTICAL
        c.background = round(SURFACE, 12f)
        c.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        return c
    }

    fun dot(ctx: Context, color: Int): View {
        val v = View(ctx)
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(color)
        v.background = g
        v.layoutParams = LinearLayout.LayoutParams(dp(ctx, 9), dp(ctx, 9))
        return v
    }

}

/** Chat message list. View types: 0 user bubble, 1 assistant, 2 note / error. */
/** Item 9 (fork): pure helpers for the RecyclerView chat list, kept top-level
 *  so the JVM suite can test them without Android UI classes. */
fun viewTypeOf(role: String): Int = when (role) {
    "user" -> 0
    "assistant" -> 1
    else -> 2
}

fun chatAtBottom(lastVisible: Int, itemCount: Int): Boolean =
    itemCount > 0 && lastVisible >= 0 && lastVisible >= itemCount - 1

class ChatAdapter(private val act: MainActivity, val conv: Conversation) : RecyclerView.Adapter<ChatAdapter.VH>() {

    companion object {
        // P2 part2 #20: which notes' tool results the user expanded —
        // process-wide (weak keys), not per-adapter. renderChat() used
        // to build a new adapter on every call, so a 60-line expansion
        // reset to 3 on the next live tick. UI thread only.
        val expandedTools: MutableSet<Msg> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<Msg, Boolean>())
    }

    // P1-1: cache the parsed markdown blocks per message, invalidated when
    // the content changes — a streaming reply was re-parsed every 150 ms.
    private val blockCache = WeakHashMap<Msg, Pair<String, List<Markdown.Block>>>()

    // P1-43 r3 (Muse residual): per-message incremental split + view-reuse
    // state for the streaming repaint. LRU-capped: older rows fall back to a
    // fresh split and build.
    private class PaintState {
        val inc = Markdown.IncrementalSplit()
        var epoch = -1
        val fps = ArrayList<Any?>()
        val views = ArrayList<android.view.View>()
        // B43 r5: the bubble object is reused across binds when every
        // committed block kept its fingerprint, so committed children are
        // never detached and reparented per tick.
        var bubble: LinearLayout? = null
        val extras = ArrayList<android.view.View>()
        // B43 r5: the srcs hash the current views were linkified with — a
        // srcs change forces a full rebuild so citation spans never go stale.
        var srcsKey = Int.MIN_VALUE
        // B43 r5: incremental render of the growing last text block — the
        // completed-line prefix is rendered once and extended in place; only
        // the unfinished trailing line re-renders per tick.
        // B43 r7: the completed-line prefix is fingerprinted (length +
        // head/tail windows), not held as a String — the warm tick no
        // longer copies substring(0, cut) or scans startsWith(doneText).
        var doneLen = -1
        var doneHead = ""
        var doneTail = ""
        // P2 part2 #11/#16: FNV hash of the completed-line prefix
        // text[0, doneLen), accumulated as lines merge — the final paint
        // verifies the whole prefix against it (O(n) char scan, no span
        // render) instead of cold-rendering the whole block, and a
        // middle edit the head/tail windows missed fails the hash.
        var doneHash = Markdown.FNV_SEED
        var doneRender: android.text.SpannableStringBuilder? = null
        // B43 r7: root children that are NOT the bubble (thinking card,
        // tokens line, action row), so a tick can drop exactly those and
        // leave the bubble attached instead of removeAllViews+reparent.
        val rootExtras = ArrayList<android.view.View>()
        var tailText: String = ""
        // Recheck R2-C P1-2: index of the separator newline before the
        // tail render in doneRender (== completed-prefix render length),
        // so deleting from here removes separator + stale tail together.
        var tailStart: Int = 0
    }
    private val paintStates = object : LinkedHashMap<Msg, PaintState>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Msg, PaintState>): Boolean = size > 24
    }
    /** Structural identity of a block: two blocks with equal fingerprints
     *  render identically, so their built view can be reused. */
    private fun blockKey(b: Markdown.Block): Any? = listOf(
        b.text, b.code?.lang, b.code?.code, b.table, b.img, b.fileUrl)
    /** Perf (v1.3.17): rendered text blocks, so a streaming repaint re-uses the
     *  Spannables of every block that did not change instead of re-rendering the
     *  whole reply on each tick. Keyed on content + theme epoch; only Markdown
     *  spans live here (no Activity refs), linkify stays per-bind. */
    private val renderCache = WeakHashMap<Msg, Triple<String, Int, MutableList<CharSequence?>>>()
    private val CIT = Regex("\\[(\\d{1,2})\\]")
    // Item 9 (fork): RecyclerView.Adapter. All per-role view builders below
    // are unchanged — they still build into one reused LinearLayout per row.
    val count: Int get() = itemCount
    override fun getItemCount(): Int = conv.messages.size
    inner class VH(val root: LinearLayout) : RecyclerView.ViewHolder(root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
            // ListView handed rows MATCH_PARENT width; RecyclerView's own
            // generated params are not, which made the sender bubble's
            // gravity END a no-op (it sat left). Explicit full width.
            it.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
    override fun onBindViewHolder(h: VH, position: Int) {
        bindView(conv.messages[position], h.root, position)
    }
    /** Item 9: repaint one row in place (the streaming path) without a full
     *  notifyDataSetChanged pass. Same dispatch the old getView used. */
    fun repaint(position: Int, row: View?) {
        val m = conv.messages.getOrNull(position) ?: return
        if (row != null) bindView(m, row, position)
    }
    private fun bindView(m: Msg, view: View?, position: Int): View = when (m.role) {
        "user" -> userView(m, view)
        "assistant" -> assistantView(m, position, view)
        "note" -> noteView(m, view)
        else -> errorView(m, view)
    }
    override fun getItemViewType(position: Int): Int = viewTypeOf(conv.messages[position].role)

    /** v1.2.1: make [1]-style citations tappable — each number opens its
     *  web-search source URL. Sources ride on the message as
     *  "title<US>url" pairs so they survive a restart. */
    private fun linkifyCitations(tv: TextView, m: Msg) {
        if (m.srcs.isEmpty()) return
        val srcs = m.srcs.mapNotNull { s ->
            val i = s.indexOf('\u0001')
            if (i > 0) s.substring(0, i) to s.substring(i + 1) else null
        }
        if (srcs.isEmpty()) return
        val base = tv.text ?: return
        val sp = android.text.SpannableStringBuilder(base)
        var changed = false
        for (mm in CIT.findAll(base)) {
            val n = mm.groupValues[1].toIntOrNull() ?: continue
            if (n < 1 || n > srcs.size) continue
            val url = srcs[n - 1].second
            sp.setSpan(object : android.text.style.ClickableSpan() {
                override fun onClick(widget: View) {
                    try { act.startActivity(Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (e: Exception) {}
                }
                override fun updateDrawState(ds: android.text.TextPaint) {
                    ds.color = Ui.ACCENT
                    ds.isUnderlineText = true
                }
            }, mm.range.first, mm.range.last + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            changed = true
        }
        if (changed) {
            tv.text = sp
            tv.movementMethod = LinkMovementMethod.getInstance()
            tv.highlightColor = Color.TRANSPARENT
        }
    }

    private fun userView(m: Msg, convertView: View?): View {
        val root = convertView as? LinearLayout ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        }
        root.orientation = LinearLayout.VERTICAL
        root.removeAllViews()
        val bubble = LinearLayout(act)
        bubble.orientation = LinearLayout.VERTICAL
        bubble.background = Ui.round(Ui.BUBBLE_MINE, Ui.bubbleRadiusDp.toFloat())
        if (m.atts.isEmpty()) bubble.setPadding(Ui.dp(act, 14), Ui.dp(act, 9), Ui.dp(act, 14), Ui.dp(act, 9))
        else bubble.setPadding(Ui.dp(act, 6), Ui.dp(act, 6), Ui.dp(act, 6), Ui.dp(act, 6))
        for ((idx, a) in m.atts.withIndex()) {
            val v = attView(a)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (idx > 0) lp.setMargins(0, Ui.dp(act, 10), 0, 0)
            bubble.addView(v, lp)
        }
        if (m.content.isNotBlank()) {
            val tv = TextView(act)
            tv.text = m.content
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            tv.setTextColor(Ui.BUBBLE_MINE_TEXT)
            // v1.3.20: selectable text swallowed the long-press (selection
            // handles came up instead of the menu) — the long-press menu owns
            // the gesture now; Copy in the menu copies the whole message.
            tv.setTextIsSelectable(false)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (m.atts.isNotEmpty()) lp.setMargins(0, Ui.dp(act, 8), 0, Ui.dp(act, 2))
            bubble.addView(tv, lp)
        }
        // Wishlist item 6: an offline-send shows a small queued hint inside
        // the bubble until the network flushes it.
        if (m.queued) {
            val q = TextView(act)
            q.text = "\u23F3 Queued \u2014 no network yet"
            q.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            // P2 UI: follows the bubble ink — a fixed light tint vanished
            // on the light theme's pale bubble.
            q.setTextColor(Ui.BUBBLE_MINE_TEXT)
            val qlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            qlp.setMargins(Ui.dp(act, 2), Ui.dp(act, 4), 0, 0)
            bubble.addView(q, qlp)
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.gravity = Gravity.END
        lp.marginStart = Ui.dp(act, 56)
        // v1.4.4: the bubble sat flush on the screen edge — on the top row the
        // display's corner curve cut the rounded corner off and the theme read
        // broken. A real gutter on both sides now.
        lp.marginEnd = Ui.dp(act, 12)
        root.addView(bubble, lp)
        // No action row under user messages: the copy/edit buttons used to
        // overlay the bubble (FrameLayout root). Copy/Edit stay in the
        // long-press menu (MainActivity.messageMenu).
        bubble.setOnLongClickListener { act.messageMenu(m); true }
        bubble.isLongClickable = true
        return root
    }

    private fun attView(a: Att): View {
        if (a.kind == "image") {
            val iv = android.widget.ImageView(act)
            // Muse follow-up item 51: the image decode moved OFF the bind
            // path — thumb() hit the disk twice per row on the UI thread.
            iv.adjustViewBounds = true
            iv.maxWidth = Ui.dp(act, 240)
            iv.contentDescription = a.name
            iv.setOnClickListener { act.viewImageDialog(a) }
            Attachments.thumbAsync(a.path, 480) { b -> iv.setImageBitmap(b) }
            return iv
        }
        val row = LinearLayout(act)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.background = Ui.round(0x33000000.toInt(), 8f)
        row.setPadding(Ui.dp(act, 10), Ui.dp(act, 6), Ui.dp(act, 10), Ui.dp(act, 6))
        row.addView(Ui.tv(act, "\uD83D\uDCC4", 13f, Ui.BUBBLE_MINE_TEXT))
        row.addView(Ui.tv(act, a.name + " (" + Attachments.sizeLabel(a.size) + ")", 13f, Ui.BUBBLE_MINE_TEXT))
        return row
    }

    /** Phase B (d): one row of the note's tool-call card. */
    private data class ToolCallRow(val name: String, val args: String,
                                   val allowed: Boolean, val result: String)

    /** Phase B (d): the note's toolCalls JSON, parsed defensively — a
     *  malformed or old note falls back to the plain label line. */
    private fun parseToolCalls(s: String): List<ToolCallRow>? {
        if (s.isBlank()) return null
        return try {
            val arr = JSONArray(s)
            val out = ArrayList<ToolCallRow>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: return null
                out.add(ToolCallRow(o.optString("n"), o.optString("a"),
                    o.optBoolean("ok", true), o.optString("r")))
            }
            if (out.isEmpty()) null else out
        } catch (e: Exception) { null }
    }

    private fun noteView(m: Msg, convertView: View?): View {
        // P1-17: the ViewHolder root is ALWAYS a LinearLayout, so the old
        // FrameLayout cast silently failed, built a detached view the caller
        // threw away, and note rows stayed blank while a recycled error row
        // kept its stale error + Retry. Notes now draw into the same
        // LinearLayout root the other row types use (viewTypeOf maps note and
        // error to the same type, so the removeAllViews reset protects both
        // directions of recycling).
        val root = convertView as? LinearLayout ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(0, Ui.dp(act, 2), 0, Ui.dp(act, 2))
        }
        root.removeAllViews()
        val calls = parseToolCalls(m.toolCalls)
        if (calls != null && m.collapsed) {
            // P2 fork-only: a FINISHED reply's tool cards fold into ONE
            // "N tools used" row above the answer — tap to expand the
            // per-call cards again. A LIVE note (reply still streaming)
            // has collapsed=false and renders fully below.
            val chip = Ui.tv(act, "\uD83E\uDDE0 " + calls.size + " tools used \u25B8", 12f, Ui.ACCENT)
            chip.background = Ui.round(Ui.SURFACE, 10f)
            chip.setPadding(Ui.dp(act, 10), Ui.dp(act, 7), Ui.dp(act, 10), Ui.dp(act, 7))
            chip.setOnClickListener {
                m.collapsed = false
                val p2 = conv.messages.indexOf(m)
                if (p2 >= 0) notifyItemChanged(p2) else notifyDataSetChanged()
            }
            root.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else if (calls != null) {
            // Phase B (d): one card for the round's tool calls — per call the
            // name, an args summary, the approval state (✓ allowed / ⛔ denied)
            // and the result. The result shows 3 lines; a tap opens it full.
            val card = LinearLayout(act)
            card.orientation = LinearLayout.VERTICAL
            card.background = Ui.round(Ui.SURFACE, 10f)
            card.setPadding(Ui.dp(act, 10), Ui.dp(act, 7), Ui.dp(act, 10), Ui.dp(act, 7))
            // P2 fork-only: the open card carries a header that folds the
            // whole block back into the one-row form.
            val head = Ui.tv(act, "\uD83E\uDDE0 " + calls.size + " tools used \u25BE", 12f, Ui.ACCENT)
            head.setOnClickListener {
                m.collapsed = true
                val p3 = conv.messages.indexOf(m)
                if (p3 >= 0) notifyItemChanged(p3) else notifyDataSetChanged()
            }
            card.addView(head, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            for (tc in calls) {
                val row = LinearLayout(act)
                row.orientation = LinearLayout.HORIZONTAL
                val mark = Ui.tv(act, if (tc.allowed) "\u2713" else "\u26D4", 13f,
                    if (tc.allowed) Ui.ACCENT else Ui.ERROR)
                row.addView(mark, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val col = LinearLayout(act)
                col.orientation = LinearLayout.VERTICAL
                col.addView(Ui.tv(act, tc.name, 13f, Ui.TEXT), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (tc.args.isNotBlank()) {
                    val argsTv = Ui.tv(act, tc.args, 12f, Ui.DIM)
                    argsTv.maxLines = 1
                    argsTv.ellipsize = TextUtils.TruncateAt.END
                    col.addView(argsTv, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                if (tc.result.isNotBlank()) {
                    val resTv = Ui.tv(act, tc.result, 12f, Ui.DIM)
                    resTv.maxLines = if (m in expandedTools) 60 else 3
                    resTv.ellipsize = TextUtils.TruncateAt.END
                    col.addView(resTv, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                val clp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                clp.marginStart = Ui.dp(act, 6)
                row.addView(col, clp)
                row.setOnClickListener {
                    if (m in expandedTools) expandedTools.remove(m) else expandedTools.add(m)
                    val p2 = conv.messages.indexOf(m)
                    if (p2 >= 0) notifyItemChanged(p2) else notifyDataSetChanged()
                }
                // v1.5.2 P0 (owner crash 08:43, tool_calls=2): spacing is set on
                // the LayoutParams the row is ADDED with, never read back from
                // row.layoutParams - before addView that field is null, and
                // `null as LinearLayout.LayoutParams` threw during onLayout on
                // every round with 2+ tool calls.
                val rlp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                if (card.childCount > 0) rlp.topMargin = Ui.dp(act, 6)
                card.addView(row, rlp)
            }
            root.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            val tv = Ui.tv(act, m.content, 12f, Ui.DIM)
            tv.gravity = Gravity.CENTER
            root.addView(tv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return root
    }

    private fun errorView(m: Msg, convertView: View?): View {
        val root = convertView as? LinearLayout ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        }
        root.removeAllViews()
        root.addView(Ui.tv(act, m.content, 14f, Ui.ERROR))
        // v0.6.0: flat Retry text link, not a pill button.
        val retry = TextView(act)
        retry.text = "↻ Retry"
        retry.textSize = 14f
        retry.setTextColor(Ui.TEXT)
        retry.isClickable = true
        retry.setPadding(Ui.dp(act, 4), Ui.dp(act, 8), Ui.dp(act, 4), Ui.dp(act, 8))
        // P2 UI: the row's own error retries THAT turn, not the tail.
        retry.setOnClickListener { act.retryErrorRow(m) }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(act, 4)
        root.addView(retry, lp)
        return root
    }

    private fun assistantView(m: Msg, position: Int, convertView: View?): View {
        val root = convertView as? LinearLayout ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        }

        // Wishlist item 6: Messenger-style bubbles — the reply sits in its
        // own rounded bubble, left-aligned. Wishlist item 32: the reply side
        // is wider — a 24 dp right margin (the sender keeps 56 dp) gives long
        // replies more room; the sender side took the faint emerald
        // tint (Ui.BUBBLE_MINE) so the two read apart at a glance.
        val st = paintStates.getOrPut(m) { PaintState() }
        val blocks = st.inc.blocks(m.content, final = !act.isStreaming())
        val themeFresh = st.epoch != Ui.themeEpoch
        if (themeFresh) {
            st.views.clear(); st.fps.clear(); st.epoch = Ui.themeEpoch
            st.bubble = null
        }
        // B43 r5: srcs changed since the views were linkified — every reused
        // view would keep the stale citation spans. A srcs update is rare
        // (once, when search results land), so fall back to a full rebuild.
        if (st.srcsKey != m.srcs.hashCode()) {
            st.bubble = null
            st.views.clear(); st.fps.clear()
        }
        st.srcsKey = m.srcs.hashCode()
        var rcFresh = false
        val rc: MutableList<CharSequence?> = renderCache[m]
            ?.takeIf { it.first == m.content && it.second == Ui.themeEpoch }?.third
            ?: MutableList<CharSequence?>(blocks.size) { null }.also { rcFresh = true }

        // Visible blocks in order — a blank text block paints no view, so the
        // bubble children and st.fps/st.views are indexed over these only.
        val vis = ArrayList<Int>(blocks.size)
        for ((i, b) in blocks.withIndex()) if (blockVisible(b)) vis.add(i)

        // B43 r5 (Muse residual): REUSE THE BUBBLE when every block except
        // possibly the growing last one kept its fingerprint. The committed
        // children stay in place — no per-tick removeAllViews + reparent
        // churn; only the last child is rebuilt. The old path built a fresh
        // bubble every bind and moved every reused view into it.
        var reuse = !themeFresh && st.bubble != null &&
            st.fps.size >= vis.size - 1 && st.fps.size <= vis.size
        if (reuse) {
            val lim = if (st.fps.size == vis.size) vis.size - 1 else st.fps.size
            var k = 0
            while (k < lim) {
                if (st.fps[k] != blockKey(blocks[vis[k]])) { reuse = false; break }
                k++
            }
        }
        val bubble: LinearLayout = st.bubble ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.background = Ui.round(Ui.BUBBLE, Ui.bubbleRadiusDp.toFloat())
            it.setPadding(Ui.dp(act, 14), Ui.dp(act, 9), Ui.dp(act, 14), Ui.dp(act, 9))
        }
        // B43 r6: when the reused bubble is already this root's only child,
        // leave it attached — the steady streaming tick no longer pays a
        // removeAllViews + re-add of the whole bubble every bind. Recycling
        // and every structural change (theme, srcs, a new bubble) still
        // clear the root the old way.
        // B43 r7: clean = the bubble is attached to THIS root and every
        // other child is a tracked extra. The old childCount==1 test
        // failed whenever a thinking card (or tokens/action row) shared
        // the root, so every DeepThink tick paid removeAllViews+reparent.
        val rootClean = st.bubble === bubble && bubble.childCount > 0 &&
            bubble.parent === root &&
            (0 until root.childCount).all {
                val ch = root.getChildAt(it)
                ch === bubble || ch in st.rootExtras
            }
        if (rootClean) {
            for (e in st.rootExtras) root.removeView(e)
            st.rootExtras.clear()
        } else {
            root.removeAllViews()
            st.rootExtras.clear()
        }
        if (reuse) {
            // drop the previous streaming extras (cursor / thinking dots)
            for (e in st.extras) bubble.removeView(e)
            st.extras.clear()
            var j = 0
            for (bi2 in vis) {
                val fp = blockKey(blocks[bi2])
                if (j < st.fps.size && st.fps[j] == fp) { j++; continue }
                val v = buildBlockView(m, blocks[bi2], bi2, blocks.size - 1, st)
                if (v != null) {
                    if (j < bubble.childCount) {
                        bubble.removeViewAt(j)
                        bubble.addView(v, j, blockLp(blocks[bi2]))
                    } else {
                        bubble.addView(v, blockLp(blocks[bi2]))
                    }
                    if (j < st.fps.size) st.fps[j] = fp else st.fps.add(fp)
                    if (j < st.views.size) st.views[j] = v else st.views.add(v)
                }
                j++
            }
            while (bubble.childCount > st.fps.size) bubble.removeViewAt(bubble.childCount - 1)
            while (st.views.size > st.fps.size) st.views.removeAt(st.views.size - 1)
        } else {
            // Recheck R2-C P1-3: a non-reuse bind starts from an EMPTY
            // bubble. The old children (and streaming extras) used to stay
            // in place while the rebuilt views were appended after them —
            // a stale duplicate survived, and the next reuse trim (from
            // the END) could delete a legit last block and keep it.
            // Views reused positionally below are detached here and
            // re-added by the loop.
            bubble.removeAllViews()
            st.extras.clear()
            // P1-43 r3 (Muse residual): the split is incremental — finished
            // blocks are committed once and only the growing tail is re-split
            // per tick — and built child views are REUSED positionally while a
            // block's fingerprint is unchanged, so a streaming tick re-renders
            // only the growing last block instead of repainting the whole
            // reply. A theme change discards the reused views (their colours
            // are from the old theme).
            var bi = 0
            var built = 0
            val builtViews = ArrayList<android.view.View>(blocks.size)
            val builtFps = ArrayList<Any?>(blocks.size)
            for (block in blocks) {
                val fp = blockKey(block)
                var v: android.view.View? = null
                if (!themeFresh && built < st.views.size && st.fps[built] == fp) {
                    v = st.views[built]
                }
                if (v == null) v = buildBlockView(m, block, bi, blocks.size - 1, st)
                if (v != null) {
                    // a reused view still hangs off the previous (discarded)
                    // bubble — detach before re-adding.
                    (v.parent as? android.view.ViewGroup)?.removeView(v)
                    bubble.addView(v, blockLp(block))
                    builtViews.add(v); builtFps.add(fp); built++
                }
                bi++
            }
            st.views.clear(); st.views.addAll(builtViews)
            st.fps.clear(); st.fps.addAll(builtFps)
        }
        st.bubble = bubble
        if (rcFresh) {
            if (renderCache.size > 200) renderCache.clear()
            renderCache[m] = Triple(m.content, Ui.themeEpoch, rc)
        }

        // P0-1: thinking indicator while the placeholder is still blank, and
        // a streaming cursor while text is arriving (last message only) —
        // both live inside the bubble now, so it visibly grows while streaming.
        // B43 r5: tracked as extras so the next bind (reuse path included)
        // drops them before the blocks are re-synced.
        if (act.isStreaming() && position == itemCount - 1) {
            if (m.content.isBlank()) {
                // Wishlist item 8: pulsing dots while the model thinks.
                val d = thinkingDots()
                st.extras.add(d)
                bubble.addView(d)
            } else {
                val c = Ui.tv(act, "\u258D", 15f, Ui.ACCENT)
                // Wishlist item 8: the cursor blinks — alpha follows the wall
                // clock, so every streaming repaint animates it with no extra
                // timer running.
                c.alpha = 0.35f + 0.65f * ((System.currentTimeMillis() % 600) / 600f)
                st.extras.add(c)
                bubble.addView(c)
            }
        }

        // DeepThink: the thinking card sits ABOVE the answer bubble and
        // appears only when the model actually sent thinking text.
        if (m.thinking.isNotBlank()) {
            val tlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            tlp.bottomMargin = Ui.dp(act, 5)
            // B43 r6: the card sits ABOVE the bubble; on an attached-bubble
            // tick it goes in at index 0.
            val card = thinkCard(m, position)
            if (rootClean) root.addView(card, 0, tlp)
            else root.addView(card, tlp)
            st.rootExtras.add(card)
        }

        if (bubble.childCount > 0) {
            val blp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            // Wishlist item 32: 56 dp mirrored the sender's margin and
            // wasted a third of the row on long replies. v1.4.4: the user
            // asked for the reply even wider — 24 → 8 dp keeps a hairline
            // gutter and hands nearly the whole row to the answer.
            blp.marginEnd = Ui.dp(act, 8)
            if (!rootClean) root.addView(bubble, blp)
            bubble.setOnLongClickListener { act.messageMenu(m); true }
        }

        if (m.tokens > 0) {
            val tk = Ui.tv(act, "tokens: " + m.tokens, 11f, Ui.DIM)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = Ui.dp(act, 2)
            root.addView(tk, lp)
            st.rootExtras.add(tk)
        }

        if (!act.isStreaming() && m.content.isNotBlank()) {
            // v1.3.12 screenshot §10.3: the \u29C9 / \u21BB font glyphs read as
            // broken squares on the realme system font — replaced with drawn
            // vector icons in 48 dp tap targets, aligned with the bubble edge.
            val row = LinearLayout(act)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            val copy = actionView(CopyIcon(act), "Copy")
            copy.setOnClickListener {
                // batch-4 (item 47): one toast is enough — Ui.copy already
                // shows "Copied"; the second stacked right on top of it.
                Ui.copy(act, m.content)
            }
            row.addView(copy)
            row.addView(View(act), LinearLayout.LayoutParams(Ui.dp(act, 8), 1))
            val regen = actionView(RegenIcon(act), "Regenerate")
            regen.setOnClickListener { act.regenerateFrom(m) }
            row.addView(regen)
            root.addView(row)
            st.rootExtras.add(row)
        }

        // B43 r5: the incremental-render state is only useful while the reply
        // is still growing; clear it once the stream is done so a long chat
        // does not keep one rendered copy per message alive.
        if (!act.isStreaming()) {
            st.doneLen = -1; st.doneHead = ""; st.doneTail = ""
            st.doneRender = null; st.tailText = ""; st.tailStart = 0
        }

        root.setOnLongClickListener { act.messageMenu(m); true }
        root.isLongClickable = true
        return root
    }

    /** B43 r5: does a block paint a view at all (blank text does not). */
    private fun blockVisible(b: Markdown.Block): Boolean =
        b.code != null || b.table != null || b.img != null ||
            b.fileUrl != null || !b.text.isNullOrBlank()

    /** B43 r5: the layout params each block type gets inside the bubble —
     *  shared by the full-rebuild and the bubble-reuse paths so a rebuilt
     *  child sits exactly like the one it replaces. */
    private fun blockLp(block: Markdown.Block): LinearLayout.LayoutParams = when {
        block.code != null || block.table != null -> LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        !block.text.isNullOrBlank() -> LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
            it.topMargin = Ui.dp(act, 2)
        }
        else -> LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** B43 r5: one block's view — the build branch shared by both bind
     *  paths. Returns null for a block that paints nothing (blank text).
     *  The growing LAST text block renders through incrementalRender. */
    private fun buildBlockView(
        m: Msg, block: Markdown.Block, bi: Int, lastIdx: Int, st: PaintState
    ): android.view.View? {
        return when {
            block.code != null -> codeView(block.code)
            block.table != null -> tableView(block.table)
            block.img != null -> imgView(block.img)
            block.fileUrl != null -> fileChipView(block.fileUrl.first, block.fileUrl.second)
            !block.text.isNullOrBlank() -> {
                val text = block.text!!
                val tv = TextView(act)
                tv.text = if (bi == lastIdx) incrementalRender(st, text, !act.isStreaming())
                else {
                    val ts = text.toString()
                    blockRenderCache[renderKey(ts, bi)]
                        ?: Markdown.render(ts, act, Ui.ACCENT, Ui.INLINE_CODE_BG)
                            .also { rememberRender(ts, bi, it) }
                }
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                tv.setTextColor(Ui.TEXT)
                // v1.3.20: same long-press ownership as user bubbles — the
                // menu (Copy / Regenerate / Save as .md/.docx) replaces
                // drag-selection; code blocks below stay selectable.
                tv.setTextIsSelectable(false)
                tv.movementMethod = LinkMovementMethod.getInstance()
                tv.setLineSpacing(0f, 1.15f)
                // v1.2.1: [1] citations open their web-search source.
                linkifyCitations(tv, m)
                tv
            }
            else -> null
        }
    }

    /** B43 r5: render only the GROWTH of the last text block per tick. The
     *  completed-line prefix is rendered once and kept in the paint state;
     *  the unfinished trailing line is re-rendered (short) and, when it
     *  completes, merged into the prefix in place. Markdown.render is
     *  line-independent (spans never cross a line), so appending the renders
     *  of whole lines equals rendering the joined text — a tick costs
     *  O(new text) instead of a full render of the whole block. */
    private fun incrementalRender(st: PaintState, text: CharSequence, final: Boolean): CharSequence {
        val base = st.doneRender
        // B43 r7: warm = the fingerprinted completed-line prefix plus the
        // old tail still prefix the text (window checks, O(1)) — no
        // substring(0, cut) copy and no startsWith(doneText) scan per
        // tick.
        // P2 part2 #11/#16: the final paint used to cold-render the whole
        // last block on the UI thread (one big jank on completion). It
        // now stays warm when the completed prefix hashes to doneHash —
        // an O(n) char scan with no span work — so only the last tail
        // renders; a middle edit the windows missed fails the hash and
        // still cold-rebuilds, so exactness at final is unchanged.
        var warm = base != null && st.doneLen >= 0 &&
            text.length >= st.doneLen + st.tailText.length &&
            text.regionMatches(0, st.doneHead, 0, st.doneHead.length) &&
            text.regionMatches(st.doneLen - st.doneTail.length, st.doneTail, 0, st.doneTail.length) &&
            text.regionMatches(st.doneLen, st.tailText, 0, st.tailText.length)
        if (warm && final) {
            var h = Markdown.FNV_SEED
            for (i in 0 until st.doneLen)
                h = (h xor text[i].code.toLong()) * Markdown.FNV_PRIME
            warm = h == st.doneHash
        }
        if (!warm) {
            // cold start, a non-append edit, or the final paint: build the
            // completed-line prefix once.
            val cut = text.lastIndexOf('\n') + 1
            val done = text.substring(0, cut)
            val tail = text.substring(cut)
            val nb = Markdown.render(done, act, Ui.ACCENT, Ui.INLINE_CODE_BG)
                as android.text.SpannableStringBuilder
            st.doneLen = cut
            st.doneHead = text.substring(0, minOf(64, cut))
            st.doneTail = text.substring(maxOf(0, cut - 256), cut)
            var dh = Markdown.FNV_SEED
            for (i in 0 until cut)
                dh = (dh xor text[i].code.toLong()) * Markdown.FNV_PRIME
            st.doneHash = dh
            st.doneRender = nb
            st.tailText = tail
            if (tail.isEmpty()) {
                st.tailStart = nb.length
                return nb
            }
            // R2-C P1-2: tailStart sits ON the separator, not after it —
            // after it, every warm tick left one '\n' behind and appended
            // another ("line1\n\npartial", growing per tick).
            st.tailStart = nb.length
            if (nb.isNotEmpty()) nb.append('\n')
            nb.append(Markdown.render(tail, act, Ui.ACCENT, Ui.INLINE_CODE_BG))
            return nb
        }
        val b = base!!
        // warm: doneLen + tailText is a prefix of text. The old tail held
        // no newline, so any newly completed line ends at a newline in
        // the growth region — scan only that, backwards.
        var cut = st.doneLen
        var i = text.length - 1
        val floor = st.doneLen + st.tailText.length
        while (i >= floor) {
            if (text[i] == '\n') { cut = i + 1; break }
            i--
        }
        val tail = text.substring(cut)
        if (cut > st.doneLen + st.tailText.length) {
            // the trailing line (and any further lines) completed: drop the
            // stale tail render and merge the completed lines in place.
            if (st.tailStart < b.length) b.delete(st.tailStart, b.length)
            val seg = text.substring(st.doneLen, cut).removeSuffix("\n")
            var first = true
            for (ln in seg.split('\n')) {
                if (!first || b.isNotEmpty()) b.append('\n')
                b.append(Markdown.render(ln, act, Ui.ACCENT, Ui.INLINE_CODE_BG))
                first = false
            }
            // P2 part2 #11/#16: extend the prefix hash over the merged
            // segment [old doneLen, cut) before doneLen moves.
            for (i in st.doneLen until cut)
                st.doneHash = (st.doneHash xor text[i].code.toLong()) * Markdown.FNV_PRIME
            st.doneLen = cut
            if (st.doneHead.length < 64) st.doneHead = text.substring(0, minOf(64, cut))
            st.doneTail = text.substring(maxOf(0, cut - 256), cut)
            // R2-C P1-2: the merge grew b past the old tailStart; without
            // this the tail append below deleted from the STALE offset
            // and removed the just-completed line from the bubble.
            st.tailStart = b.length
        }
        val oldTail = st.tailText
        st.tailText = tail
        if (tail.isEmpty()) {
            st.tailStart = b.length
            return b
        }
        // P2 part2 #16: a huge unfinished single line was copied and
        // re-rendered whole every tick. Past the inline-scan cap the
        // render is plain text anyway, so append only the growth to the
        // existing tail render (the final paint re-renders the tail
        // whole through the merge/cold paths above when it completes,
        // and a non-append tail falls through to the full re-render).
        if (!final && tail.length > 50_000 && oldTail.isNotEmpty() &&
            tail.startsWith(oldTail) && st.tailStart < b.length) {
            b.append(Markdown.render(tail.substring(oldTail.length),
                act, Ui.ACCENT, Ui.INLINE_CODE_BG))
            return b
        }
        if (st.tailStart > b.length) st.tailStart = b.length
        if (st.tailStart < b.length) b.delete(st.tailStart, b.length)
        st.tailStart = b.length
        if (b.isNotEmpty()) b.append('\n')
        b.append(Markdown.render(tail, act, Ui.ACCENT, Ui.INLINE_CODE_BG))
        return b
    }

    /** DeepThink: the collapsible thinking card. Header = spark icon + label
     *  + chevron; body = the raw thinking text (plain, dim, 13sp, ~200dp max
     *  height with its own scroll, no markdown). Expanded while thinking
     *  streams, auto-collapsed on the first answer delta; the user's tap
     *  overrides for that message (in memory only). */
    private fun thinkCard(m: Msg, position: Int): View {
        val streamingThink = act.isStreaming() && position == itemCount - 1 && m.content.isBlank()
        val auto = streamingThink
        val open = m.thinkOpen ?: auto
        val card = LinearLayout(act)
        card.orientation = LinearLayout.VERTICAL
        card.background = Ui.round(Ui.SURFACE, 10f)
        card.setPadding(Ui.dp(act, 10), Ui.dp(act, 7), Ui.dp(act, 10), Ui.dp(act, 7))
        val head = LinearLayout(act)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val icon = BrainIcon(act)
        icon.tint = if (streamingThink) Ui.ACCENT else Ui.DIM
        head.addView(icon, LinearLayout.LayoutParams(Ui.dp(act, 16), Ui.dp(act, 16)))
        val label = Ui.tv(act,
            if (streamingThink) "Thinking…"
            else if (m.thinkSecs > 0) "Thought for " + m.thinkSecs + "s"
            else "Thought", 12f, Ui.DIM)
        val hlp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        hlp.marginStart = Ui.dp(act, 6)
        head.addView(label, hlp)
        val chev = ChevronIcon(act)
        chev.tint = Ui.DIM
        chev.up = open
        head.addView(chev, LinearLayout.LayoutParams(Ui.dp(act, 14), Ui.dp(act, 14)))
        card.addView(head)
        if (open) {
            val body = TextView(act)
            body.text = m.thinking
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            body.setTextColor(Ui.DIM)
            body.setLineSpacing(0f, 1.1f)
            body.movementMethod = ScrollingMovementMethod()
            body.maxHeight = Ui.dp(act, 200)
            val blp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            blp.topMargin = Ui.dp(act, 5)
            card.addView(body, blp)
        }
        head.setOnClickListener {
            m.thinkOpen = !(m.thinkOpen ?: auto)
            // P2-15: the captured bind-time position goes stale after an
            // insert/delete above the row — resolve the row by message
            // identity at click time.
            val p = conv.messages.indexOf(m)
            if (p >= 0) notifyItemChanged(p) else notifyDataSetChanged()
        }
        return card
    }

    /** Wishlist item 8: ChatGPT-style pulsing dots for the thinking state —
     *  one ValueAnimator drives all three dots' alpha with a phase offset.
     *  The animator cancels itself when the row leaves the screen: views are
     *  rebuilt on every repaint, so an uncanceled one would pile up. */
    private fun thinkingDots(): View {
        val row = LinearLayout(act)
        row.orientation = LinearLayout.HORIZONTAL
        val dots = Array(3) { Ui.tv(act, "\u25CF", 13f, Ui.DIM) }
        for (i in dots.indices) {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.rightMargin = Ui.dp(act, if (i == dots.size - 1) 0 else 4)
            row.addView(dots[i], lp)
        }
        // P2 UI: the dots' phase follows the wall clock at bind time, like
        // the streaming cursor. A per-repaint ValueAnimator used to pile up
        // on recycled rows and keep invalidating through scrolls; the
        // repaint cadence drives the pulse now.
        val phase = (System.currentTimeMillis() % 1350) / 1350.0 * Math.PI * 2.0
        for (i in dots.indices) {
            val s2 = 0.5 + 0.5 * Math.sin(phase - i * (2.0 * Math.PI / 3.0))
            dots[i].alpha = (0.25f + 0.75f * s2).toFloat()
        }
        return row
    }

    private fun tableView(rows: List<List<String>>): View {
        val scroll = android.widget.HorizontalScrollView(act)
        scroll.isHorizontalScrollBarEnabled = false
        val tbl = android.widget.TableLayout(act)
        // v0.6.0: visible 1 dp borders on every cell, and a 200-row cap —
        // a 1000-row table used to build one TextView per cell and freeze.
        val shown = rows.take(200)
        for ((ri, r) in shown.withIndex()) {
            val tr = android.widget.TableRow(act)
            for (cell in r) {
                val tv = TextView(act)
                tv.text = cell
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                tv.setTextColor(Ui.TEXT)
                tv.setTypeface(null, if (ri == 0) Typeface.BOLD else Typeface.NORMAL)
                tv.setPadding(Ui.dp(act, 10), Ui.dp(act, 5), Ui.dp(act, 10), Ui.dp(act, 5))
                val cellBg = GradientDrawable()
                cellBg.setColor(if (ri == 0) Ui.CODE_BG else 0x00000000)
                cellBg.setStroke(Ui.dp(act, 1), Ui.BORDER)
                tv.background = cellBg
                tr.addView(tv)
            }
            tbl.addView(tr)
        }
        scroll.addView(tbl)
        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        wrap.addView(scroll)
        if (rows.size > shown.size) {
            val note = Ui.tv(act, "Showing first 200 of " + rows.size + " rows", 12f, Ui.DIM)
            note.setPadding(0, Ui.dp(act, 4), 0, 0)
            wrap.addView(note)
        }
        return wrap
    }

    private fun imgView(im: Markdown.Img): View {
        val iv = android.widget.ImageView(act)
        iv.adjustViewBounds = true
        iv.maxWidth = Ui.dp(act, 260)
        iv.tag = im.url
        iv.minimumHeight = Ui.dp(act, 60)
        iv.setOnClickListener { act.viewOutputImage(im.alt, im.url) }
        if (im.url.startsWith("data:")) {
            // P0-6: decode off the UI thread, sampled, cached per URL — the
            // old code decoded full-res on every repaint.
            OutputKit.loadDataUrl(act, im.url, 1200) { bmp ->
                if (iv.tag == im.url && bmp != null) {
                    iv.setImageBitmap(bmp)
                    iv.minimumHeight = 0
                }
            }
        } else {
            OutputKit.load(act, im.url, 1200) { bmp ->
                if (iv.tag == im.url) {
                    if (bmp != null) {
                        iv.setImageBitmap(bmp)
                        iv.minimumHeight = 0
                    } else {
                        iv.setImageDrawable(null)
                    }
                }
            }
        }
        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        wrap.addView(iv)
        return wrap
    }

    private fun fileChipView(name: String, url: String): View {
        val row = LinearLayout(act)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.background = Ui.round(Ui.SURFACE, 10f)
        row.setPadding(Ui.dp(act, 12), Ui.dp(act, 8), Ui.dp(act, 12), Ui.dp(act, 8))
        row.addView(Ui.tv(act, "\u2B07", 13f, Ui.TEXT))
        row.addView(Ui.tv(act, " " + name, 13f, Ui.TEXT))
        row.setOnClickListener { act.downloadAndOpen(url) }
        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        wrap.addView(row)
        return wrap
    }

    /** v1.3.12 §10.3: a drawn vector icon inside a 48 dp tap target, with a
     *  light press state (alpha dip). No font glyph, no emoji, no PNG. */
    private fun actionView(icon: View, desc: String): FrameLayout {
        val w = FrameLayout(act)
        icon.layoutParams = FrameLayout.LayoutParams(
            Ui.dp(act, 24), Ui.dp(act, 24), Gravity.CENTER)
        w.addView(icon)
        w.contentDescription = desc
        w.isClickable = true
        w.minimumWidth = Ui.dp(act, 48)
        w.minimumHeight = Ui.dp(act, 48)
        w.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> v.alpha = 0.55f
                else -> v.alpha = 1f
            }
            false   // let the click still fire
        }
        return w
    }

    // P1-43: per-block rendered-text cache — unchanged blocks reuse their
    // rendered CharSequence across streaming ticks; only the growing last
    // block re-renders. The old cache keyed on the WHOLE message content, so
    // every 150 ms tick invalidated every block (O(n^2) on a long reply).
    // Bounded; the theme epoch and the block's own text form the key.
    private val blockRenderCache = LinkedHashMap<String, CharSequence>()
    // Muse residual (item 43 r5): the sampled head/tail hash could collide —
    // two different blocks with the same length, same 48-char head and a
    // colliding tail hash shared one cache entry and one was served the
    // other's render. The key now carries the FULL content hashCode (one
    // pass, no allocation) plus length and head, so a collision needs a full
    // 32-bit hash match over the whole text.
    private fun renderKey(text: String, bi: Int): String =
        Ui.themeEpoch.toString() + ":" + bi + ":" + text.length + ":" +
            text.take(48) + ":" + Integer.toHexString(text.hashCode())
    private fun rememberRender(text: String, bi: Int, r: CharSequence) {
        if (blockRenderCache.size > 400) blockRenderCache.clear()
        blockRenderCache[renderKey(text, bi)] = r
    }

    private fun codeView(code: Markdown.Code): View {
        // v0.6.0: flatter code box — thin 1 dp border instead of a heavy
        // rounded fill; Copy/Save are flat text links, not pill buttons.
        val box = LinearLayout(act)
        box.orientation = LinearLayout.VERTICAL
        val boxBg = GradientDrawable()
        boxBg.setColor(Ui.CODE_BG)
        boxBg.setStroke(Ui.dp(act, 1), Ui.BORDER)
        boxBg.cornerRadius = 8f
        box.background = boxBg
        box.setPadding(Ui.dp(act, 10), Ui.dp(act, 6), Ui.dp(act, 10), Ui.dp(act, 8))

        val head = LinearLayout(act)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(Ui.tv(act, if (code.lang.isBlank()) "code" else code.lang, 11f, Ui.DIM))
        head.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        val cp = TextView(act)
        cp.text = "Copy"
        cp.textSize = 11f
        cp.setTextColor(Ui.DIM)
        cp.isClickable = true
        cp.setPadding(Ui.dp(act, 8), Ui.dp(act, 4), Ui.dp(act, 8), Ui.dp(act, 4))
        cp.setOnClickListener { Ui.copy(act, code.code.toString()) }
        head.addView(cp)
        val sv = TextView(act)
        sv.text = "Save"
        sv.textSize = 11f
        sv.setTextColor(Ui.DIM)
        sv.isClickable = true
        sv.setPadding(Ui.dp(act, 8), Ui.dp(act, 4), Ui.dp(act, 8), Ui.dp(act, 4))
        val svlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        svlp.marginStart = Ui.dp(act, 6)
        sv.setOnClickListener { act.saveCodeAsFile(code.code.toString(), code.lang) }
        head.addView(sv, svlp)
        box.addView(head)

        val body = TextView(act)
        body.text = code.code
        body.typeface = Typeface.MONOSPACE
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        body.setTextColor(Ui.TEXT)
        // v0.6.0: code text is selectable (was copy/save only).
        body.setTextIsSelectable(true)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(act, 4)
        box.addView(body, lp)

        val wrap = LinearLayout(act)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4))
        wrap.addView(box)
        return wrap
    }
}

/** Sidebar rows: a date-group header, a folder header, or one chat. */
sealed class SidebarRow {
    class Header(val label: String) : SidebarRow()
    class FolderHead(val folder: Folder, val expanded: Boolean, val count: Int) : SidebarRow()
    /** v1.3.12 icon task (sidebar step 2): two-line rows. The preview, the
     *  model/date text and the open-chat highlight are snapshotted here so
     *  DiffUtil sees a change when any of them moves. */
    class Chat(val conv: Conversation, val preview: String, val model: String,
               val dateText: String, val open: Boolean) : SidebarRow()
}

/** v1.3.12 icon task (sidebar step 6): pure row-equality rules for the
 *  sidebar's DiffUtil callback, top-level so the JVM suite can test them
 *  without Android UI classes. */
object SidebarDiff {
    fun sameItem(a: SidebarRow, b: SidebarRow): Boolean = when {
        a is SidebarRow.Header && b is SidebarRow.Header -> a.label == b.label
        a is SidebarRow.FolderHead && b is SidebarRow.FolderHead -> a.folder.id == b.folder.id
        a is SidebarRow.Chat && b is SidebarRow.Chat -> a.conv.id == b.conv.id
        else -> false
    }
    fun sameContent(a: SidebarRow, b: SidebarRow): Boolean = when {
        a is SidebarRow.Header && b is SidebarRow.Header -> a.label == b.label
        a is SidebarRow.FolderHead && b is SidebarRow.FolderHead ->
            a.folder.id == b.folder.id && a.expanded == b.expanded &&
            a.count == b.count && a.folder.name == b.folder.name
        a is SidebarRow.Chat && b is SidebarRow.Chat ->
            a.conv.id == b.conv.id && a.conv.title == b.conv.title &&
            a.conv.pinned == b.conv.pinned && a.preview == b.preview &&
            a.model == b.model && a.dateText == b.dateText && a.open == b.open
        else -> false
    }
}

/** Sidebar conversation rows: date-grouped or search-filtered, with
 *  collapsible folder sections on top. v1.3.12 icon task (sidebar step 6):
 *  moved from ListView to RecyclerView + DiffUtil, so a refresh rebinding
 *  only the rows whose snapshot actually changed instead of every row. */
class ChatsAdapter(private val act: MainActivity) : RecyclerView.Adapter<ChatsAdapter.VH>() {
    var rows: List<SidebarRow> = emptyList()
    // Launch-crash fix (Dec 9): the ViewHolder must match the row TYPE —
    // header rows are plain TextViews, the other rows are LinearLayouts.
    // One LinearLayout for every type made headerView's `root as TextView`
    // throw ClassCastException on the first bind (the sidebar is translated
    // off-screen, not GONE, so its list lays out and binds at launch).
    inner class VH(val root: View) : RecyclerView.ViewHolder(root)
    override fun getItemCount(): Int = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        if (viewType == 0) VH(TextView(act).also {
            it.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }) else VH(LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is SidebarRow.Header -> 0
        is SidebarRow.FolderHead -> 1
        else -> 2
    }
    override fun onBindViewHolder(h: VH, position: Int) {
        when (val r = rows[position]) {
            is SidebarRow.Header -> headerView(r.label, h.root)
            is SidebarRow.FolderHead -> folderHeadView(r, h.root)
            is SidebarRow.Chat -> chatView(r, h.root)
        }
    }

    /** v1.3.12 icon task: one diff pass per refresh; changed rows only. */
    fun submitList(next: List<SidebarRow>) {
        val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(
            object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize(): Int = rows.size
                override fun getNewListSize(): Int = next.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean =
                    SidebarDiff.sameItem(rows[o], next[n])
                override fun areContentsTheSame(o: Int, n: Int): Boolean =
                    SidebarDiff.sameContent(rows[o], next[n])
            })
        rows = next
        diff.dispatchUpdatesTo(this)
    }

    private fun headerView(label: String, root: View): View {
        val tv = root as TextView
        tv.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 8), Ui.dp(act, 4))
        tv.text = label
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        tv.setTextColor(Ui.DIM)
        tv.typeface = Typeface.DEFAULT_BOLD
        tv.isAllCaps = true
        return tv
    }

    private fun folderHeadView(r: SidebarRow.FolderHead, root: View): View {
        val lin = root as LinearLayout
        lin.removeAllViews()
        lin.orientation = LinearLayout.HORIZONTAL
        lin.gravity = Gravity.CENTER_VERTICAL
        lin.minimumHeight = Ui.dp(act, 48)
        lin.background = null
        lin.setPadding(Ui.dp(act, 10), Ui.dp(act, 6), Ui.dp(act, 6), Ui.dp(act, 6))
        val chev = ChevronIcon(act)
        chev.up = r.expanded
        chev.tint = Ui.DIM
        lin.addView(chev, LinearLayout.LayoutParams(Ui.dp(act, 18), Ui.dp(act, 18)))
        val name = Ui.tv(act, r.folder.name, 14f, Ui.TEXT)
        name.typeface = Typeface.DEFAULT_BOLD
        name.maxLines = 1
        name.ellipsize = TextUtils.TruncateAt.END
        val nlp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        nlp.marginStart = Ui.dp(act, 6)
        lin.addView(name, nlp)
        lin.addView(Ui.tv(act, r.count.toString(), 12f, Ui.DIM))
        // v1.3.12 icon task (sidebar step 5): a visible menu button —
        // long-press stays as a shortcut but is no longer the only way.
        val dots = DotsIcon(act)
        dots.tint = Ui.DIM
        dots.setPadding(Ui.dp(act, 14), Ui.dp(act, 14), Ui.dp(act, 14), Ui.dp(act, 14))
        dots.setOnClickListener { act.folderMenu(r.folder) }
        dots.contentDescription = "Folder menu"
        val dlp = LinearLayout.LayoutParams(Ui.dp(act, 48), Ui.dp(act, 48))
        dlp.marginStart = Ui.dp(act, 2)
        lin.addView(dots, dlp)
        lin.setOnClickListener { act.toggleFolder(r.folder.id) }
        lin.setOnLongClickListener { act.folderMenu(r.folder); true }
        return lin
    }

    private fun chatView(r: SidebarRow.Chat, root: View): View {
        val lin = root as LinearLayout
        lin.removeAllViews()
        lin.orientation = LinearLayout.HORIZONTAL
        // v1.3.12 icon task (sidebar step 2): the open chat gets a surface
        // background and a 3dp accent bar on its left edge.
        lin.background = if (r.open) Ui.round(Ui.SURFACE, 8f) else null
        if (r.open) {
            val bar = View(act)
            bar.setBackgroundColor(Ui.ACCENT)
            lin.addView(bar, LinearLayout.LayoutParams(
                Ui.dp(act, 3), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val col = LinearLayout(act)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(Ui.dp(act, if (r.open) 13 else 16), Ui.dp(act, 10),
            Ui.dp(act, 12), Ui.dp(act, 10))
        // v1.3.12 §8.2: every sidebar row keeps a ≥48dp touch target.
        lin.minimumHeight = Ui.dp(act, 48)
        val titleRow = LinearLayout(act)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER_VERTICAL
        if (r.conv.pinned) {
            val pin = PinIcon(act)
            pin.tint = Ui.ACCENT
            titleRow.addView(pin, LinearLayout.LayoutParams(Ui.dp(act, 13), Ui.dp(act, 13)))
        }
        val title = Ui.tv(act, r.conv.title.ifBlank { "(untitled)" }, 15f, Ui.TEXT)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        val tlp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        if (r.conv.pinned) tlp.marginStart = Ui.dp(act, 5)
        titleRow.addView(title, tlp)
        col.addView(titleRow)
        // Dec 10 ask: the per-chat description line is gone — title only.
        lin.addView(col, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        lin.minimumHeight = Ui.dp(act, 48)
        lin.setOnClickListener { act.openConversation(r.conv) }
        lin.setOnLongClickListener { act.chatMenu(r.conv); true }
        return lin
    }
}

/** Provider list rows for the Providers screen. */
class ProvidersAdapter(private val act: ProvidersActivity) : BaseAdapter() {
    // Recheck R2-C P1-9: rows read a snapshot, never the live list — a
    // background import mutating Store.providers under the list's
    // getCount/getView could crash (index past the shrunk list) or tear.
    // The snapshot refreshes on every notifyDataSetChanged (refresh()).
    private var shown: List<Provider> = Store.providersSnapshot()
    override fun notifyDataSetChanged() {
        shown = Store.providersSnapshot()
        super.notifyDataSetChanged()
    }
    override fun getCount(): Int = shown.size
    override fun getItem(position: Int): Provider = shown[position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun getViewTypeCount(): Int = 1
    override fun getItemViewType(position: Int): Int = 0

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val p = shown[position]
        val root = convertView as? LinearLayout ?: LinearLayout(act).also {
            it.orientation = LinearLayout.VERTICAL
            it.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 16), Ui.dp(act, 10))
        }
        root.removeAllViews()
        // v1.0.0: the FreeLLMAPI keyless section header sits above the first
        // no-key provider — "Always available (no key needed)".
        val firstKeyless = shown.indexOfFirst { it.apiKey.isBlank() }
        if (position == firstKeyless && firstKeyless >= 0) {
            val h = Ui.tv(act, "Always available (no key needed)", 12f, Ui.DIM)
            h.typeface = Typeface.DEFAULT_BOLD
            h.setPadding(0, Ui.dp(act, 8), 0, Ui.dp(act, 2))
            root.addView(h)
        }
        // v1.2.6 item 23: the provider's agent identity shows on its row.
        val tag = if (p.agentMode.isNotBlank()) "  ·  " + AgentKit.label(p.agentMode) else ""
        val name = Ui.tv(act, p.name.ifBlank { "(unnamed)" } + tag, 15f, if (p.enabled) Ui.TEXT else Ui.DIM)
        name.typeface = Typeface.DEFAULT_BOLD
        root.addView(name)
        val url = Ui.tv(act, p.baseUrl, 12f, Ui.DIM)
        url.maxLines = 1
        url.ellipsize = TextUtils.TruncateAt.MIDDLE
        root.addView(url)
        // v1.2.3: key labels so each key's account shows at a glance.
        val lbls = p.keyLabels.filterNotNull().filter { it.isNotBlank() }
        if (lbls.isNotEmpty()) {
            val kl = Ui.tv(act, p.keys.size.toString() + " keys: " + lbls.joinToString(", "), 12f, Ui.DIM)
            kl.maxLines = 1
            kl.ellipsize = TextUtils.TruncateAt.END
            root.addView(kl)
        }
        val cnt = Ui.tv(act, p.models.size.toString() + " models", 12f, Ui.DIM)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(act, 1)
        root.addView(cnt, lp)
        root.setOnClickListener { act.editProvider(p) }
        root.setOnLongClickListener { act.deleteProvider(p); true }
        return root
    }
}
