package bd.desertfox.lightchat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** v1.2.3: drawn (non-emoji) icons. The 🌐 emoji rendered violet on some
 *  devices, the ▦ text glyph sat misaligned in the toolbar, and the
 *  Providers header needed an unmistakable import mark. */

/** Globe: circle, one vertical meridian ellipse, equator and two latitude
 *  lines. Recolors with the on/off state of the web-search toggle. */
class GlobeIcon(context: Context) : View(context) {
    var on: Boolean = false
        set(v) { field = v; invalidate() }
    // P2 UI: the ON state draws on a white pill background in BOTH themes —
    // a light theme-text stroke vanished on the dark theme. The on tint
    // follows the pill (dark ink); the caller sets it with the background.
    var onTint: Int = 0xFF1D1B20.toInt()
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2f; val cy = h / 2f
        val r = minOf(w, h) * 0.28f
        p.style = Paint.Style.STROKE
        p.strokeWidth = r * 0.16f
        // P2 UI: ON draws dark ink on its white pill in both themes; OFF
        // keeps the theme-aware dim tint.
        p.color = if (on) onTint else Ui.DIM
        canvas.drawCircle(cx, cy, r, p)
        canvas.save()
        canvas.scale(0.45f, 1f, cx, cy)
        canvas.drawCircle(cx, cy, r, p)
        canvas.restore()
        val half = r * 0.835f
        val dy = r * 0.55f
        canvas.drawLine(cx - r, cy, cx + r, cy, p)
        canvas.drawLine(cx - half, cy - dy, cx + half, cy - dy, p)
        canvas.drawLine(cx - half, cy + dy, cx + half, cy + dy, p)
    }
}

/** 3×3 dot grid — the "more" menu button, drawn centered in the view. */
class GridIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.FILL
        p.color = tint
        val r = s * 0.085f
        val gap = s * 0.24f
        for (i in -1..1) for (j in -1..1)
            canvas.drawCircle(cx + i * gap, cy + j * gap, r, p)
    }
}

/** Downward arrow into an open tray — the standard "import" mark. */
class ImportIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val r = s * 0.26f
        val trayY = cy + r
        canvas.drawLine(cx - r, trayY, cx + r, trayY, p)
        canvas.drawLine(cx - r, trayY, cx - r, trayY - r * 0.45f, p)
        canvas.drawLine(cx + r, trayY, cx + r, trayY - r * 0.45f, p)
        val top = cy - r
        val tip = trayY - r * 0.35f
        canvas.drawLine(cx, top, cx, tip, p)
        canvas.drawLine(cx - r * 0.4f, tip - r * 0.4f, cx, tip, p)
        canvas.drawLine(cx + r * 0.4f, tip - r * 0.4f, cx, tip, p)
    }
}

/** v1.2.8 item 26: drawn hamburger — the "☰" font glyph rendered with
 *  uneven line lengths in the toolbar. Three equal rounded bars, centered. */
class BurgerIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.075f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val half = s * 0.21f
        val gap = s * 0.15f
        for (i in -1..1) canvas.drawLine(cx - half, cy + i * gap, cx + half, cy + i * gap, p)
    }
}

/** v1.3.12 icon task: the last emoji / text glyphs in the app replaced with
 *  hand-drawn views, same style as the icons above (stroke ≈ 7% of the
 *  drawing size, round caps, tint property). */

/** Plus — the sidebar "+ New chat" mark. */
class PlusIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.09f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val half = s * 0.28f
        canvas.drawLine(cx - half, cy, cx + half, cy, p)
        canvas.drawLine(cx, cy - half, cx, cy + half, p)
    }
}

/** Folder — outline with a tab, for "New folder". */
class FolderIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.075f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val w = s * 0.56f; val h = w * 0.74f
        val l = cx - w / 2f; val t = cy - h / 2f
        val tab = w * 0.42f
        val path = android.graphics.Path()
        path.moveTo(l, t + tab * 0.5f)
        path.lineTo(l, t + tab)
        path.lineTo(l + tab, t + tab)
        path.lineTo(l + tab * 1.35f, t)
        path.lineTo(l + w, t)
        path.lineTo(l + w, t + h)
        path.lineTo(l, t + h)
        path.close()
        canvas.drawPath(path, p)
    }
}

/** Logs — three list lines with a leading dot each. */
class LogsIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val rows = floatArrayOf(-0.22f, 0f, 0.22f)
        for (dy in rows) {
            val y = cy + s * dy
            canvas.drawPoint(cx - s * 0.24f, y, p)
            canvas.drawLine(cx - s * 0.12f, y, cx + s * 0.24f, y, p)
        }
    }
}

/** Gear — ring plus eight short teeth, for Settings. */
class GearIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        canvas.drawCircle(cx, cy, s * 0.17f, p)
        val r0 = s * 0.23f; val r1 = s * 0.30f
        for (i in 0 until 8) {
            val a = Math.PI * i / 4.0
            val dx = Math.cos(a).toFloat(); val dy = Math.sin(a).toFloat()
            canvas.drawLine(cx + dx * r0, cy + dy * r0, cx + dx * r1, cy + dy * r1, p)
        }
    }
}

/** Bar chart — three bars of differing heights over a baseline, Analytics. */
class ChartIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.085f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val base = cy + s * 0.24f
        val hs = floatArrayOf(0.20f, 0.34f, 0.26f)
        for ((i, hh) in hs.withIndex()) {
            val x = cx + (i - 1) * s * 0.20f
            canvas.drawLine(x, base, x, base - s * hh, p)
        }
        canvas.drawLine(cx - s * 0.28f, base, cx + s * 0.28f, base, p)
    }
}

/** Key — Providers / Keys: a ring plus a shaft with two teeth. */
class KeyIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.08f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val ringR = s * 0.16f
        val ccx = cx - s * 0.16f
        canvas.drawCircle(ccx, cy, ringR, p)
        val sx = ccx + ringR
        canvas.drawLine(sx, cy, cx + s * 0.30f, cy, p)
        canvas.drawLine(cx + s * 0.16f, cy, cx + s * 0.16f, cy + s * 0.14f, p)
        canvas.drawLine(cx + s * 0.30f, cy, cx + s * 0.30f, cy + s * 0.14f, p)
    }
}

/** Close — an ×, sidebar header / search clear. */
class CloseIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.085f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val half = s * 0.22f
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, p)
        canvas.drawLine(cx - half, cy + half, cx + half, cy - half, p)
    }
}

/** Search — a circle with a handle. */
class SearchIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.08f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val r = s * 0.20f
        canvas.drawCircle(cx - s * 0.05f, cy - s * 0.05f, r, p)
        canvas.drawLine(cx + s * 0.10f, cy + s * 0.10f, cx + s * 0.24f, cy + s * 0.24f, p)
    }
}

/** Chevron — one open angle, up when `up` else down (folder expand). */
class ChevronIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }
    var up: Boolean = false
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.09f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val half = s * 0.18f
        val dy = if (up) -s * 0.10f else s * 0.10f
        val path = android.graphics.Path()
        path.moveTo(cx - half, cy - dy)
        path.lineTo(cx, cy + dy)
        path.lineTo(cx + half, cy - dy)
        canvas.drawPath(path, p)
    }
}

/** Pin — small filled pin for pinned chats. */
class PinIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.color = tint
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy - s * 0.10f, s * 0.16f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(cx, cy + s * 0.04f, cx, cy + s * 0.30f, p)
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy - s * 0.10f, s * 0.05f, p)
    }
}

/** Back arrow — Settings' large back button. */
class ArrowBackIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.08f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        canvas.drawLine(cx + s * 0.22f, cy, cx - s * 0.22f, cy, p)
        canvas.drawLine(cx - s * 0.22f, cy, cx - s * 0.06f, cy - s * 0.16f, p)
        canvas.drawLine(cx - s * 0.22f, cy, cx - s * 0.06f, cy + s * 0.16f, p)
    }
}

/** Copy — two overlapping rounded rectangles (front filled, back offset). */
class CopyIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    // P2 UI: the pocket follows the surface it sits on — a
    // hard-coded dark fill went invisible on the light theme.
    var pocket: Int = Ui.SURFACE
        set(v) { field = v; invalidate() }
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.075f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val w = s * 0.36f; val h = s * 0.44f
        // back sheet, offset up-right
        canvas.drawRoundRect(cx - w / 2f + s * 0.10f, cy - h / 2f - s * 0.10f,
            cx + w / 2f + s * 0.10f, cy + h / 2f - s * 0.10f, s * 0.06f, s * 0.06f, p)
        // front sheet, filled with the view's own background colour pocket
        // P2-C#47: a hardcoded dark colour used to overwrite the pocket, so the
        // sheet drew a dark box on light backgrounds.
        p.color = pocket
        canvas.drawRoundRect(cx - w / 2f, cy - h / 2f + s * 0.10f,
            cx + w / 2f, cy + h / 2f + s * 0.10f, s * 0.06f, s * 0.06f, p)
        p.style = Paint.Style.STROKE
        p.color = tint
        canvas.drawRoundRect(cx - w / 2f, cy - h / 2f + s * 0.10f,
            cx + w / 2f, cy + h / 2f + s * 0.10f, s * 0.06f, s * 0.06f, p)
    }
}

/** Regenerate — an open circle with one arrowhead, clockwise. */
class RegenIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.075f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val r = s * 0.24f
        val arc = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
        // open at the top-right: sweep 300° starting at 45° (degrees, clockwise)
        canvas.drawArc(arc, -75f, 300f, false, p)
        // arrowhead at the end of the arc (top-right), pointing clockwise on
        p.style = Paint.Style.FILL
        val ax = cx + r * Math.cos(Math.toRadians(225.0)).toFloat()
        val ay = cy + r * Math.sin(Math.toRadians(225.0)).toFloat()
        canvas.drawCircle(ax, ay, s * 0.05f, p)
    }
}

/** Three horizontal dots — the folder "…" menu button. */
class DotsIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.FILL
        p.color = tint
        val r = s * 0.06f
        for (i in -1..1) canvas.drawCircle(cx + i * s * 0.16f, cy, r, p)
    }
}

/** v1.3.12 icon task (Settings): the small left-hand row icons. */

/** Moon — the theme row. */
class MoonIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.075f
        p.strokeCap = Paint.Cap.ROUND
        p.color = tint
        val r = s * 0.24f
        val arc = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(arc, 200f, 220f, false, p)
    }
}

/** Speech bubble — chat / system-prompt rows. */
class ChatIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val path = android.graphics.Path()
        val l = cx - s * 0.26f; val t = cy - s * 0.20f
        val r0 = cx + s * 0.26f; val b = cy + s * 0.14f
        path.moveTo(l + s * 0.08f, t)
        path.lineTo(r0 - s * 0.08f, t)
        path.quadTo(r0, t, r0, t + s * 0.08f)
        path.lineTo(r0, b - s * 0.08f)
        path.quadTo(r0, b, r0 - s * 0.08f, b)
        path.lineTo(l + s * 0.06f, b)
        path.lineTo(l - s * 0.02f, b + s * 0.18f)
        path.lineTo(l, b)
        path.lineTo(l, t + s * 0.08f)
        path.quadTo(l, t, l + s * 0.08f, t)
        canvas.drawPath(path, p)
    }
}

/** Photo — image-quality / wallpaper rows: frame, sun and a mountain. */
class ImageIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.065f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val half = s * 0.26f
        canvas.drawRoundRect(cx - half, cy - s * 0.21f, cx + half, cy + s * 0.21f, s * 0.05f, s * 0.05f, p)
        canvas.drawCircle(cx - s * 0.12f, cy - s * 0.08f, s * 0.05f, p)
        val path = android.graphics.Path()
        path.moveTo(cx - half + s * 0.03f, cy + s * 0.17f)
        path.lineTo(cx - s * 0.02f, cy - s * 0.02f)
        path.lineTo(cx + s * 0.10f, cy + s * 0.17f)
        canvas.drawPath(path, p)
    }
}

/** Palette — the visual-style row: a ring with three paint dots. */
class PaletteIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.color = tint
        canvas.drawCircle(cx, cy, s * 0.24f, p)
        p.style = Paint.Style.FILL
        for (i in 0 until 3) {
            val a = Math.PI * (0.7 + i * 0.6)
            canvas.drawCircle(cx + (Math.cos(a) * s * 0.13).toFloat(),
                cy + (Math.sin(a) * s * 0.13).toFloat(), s * 0.045f, p)
        }
    }
}

/** Two opposing arrows — the routing row. */
class SwapIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        canvas.drawLine(cx - s * 0.24f, cy - s * 0.09f, cx + s * 0.24f, cy - s * 0.09f, p)
        val path = android.graphics.Path()
        path.moveTo(cx + s * 0.13f, cy - s * 0.20f)
        path.lineTo(cx + s * 0.26f, cy - s * 0.09f)
        path.lineTo(cx + s * 0.13f, cy + s * 0.02f)
        canvas.drawPath(path, p)
        canvas.drawLine(cx + s * 0.24f, cy + s * 0.11f, cx - s * 0.24f, cy + s * 0.11f, p)
        val p2 = android.graphics.Path()
        p2.moveTo(cx - s * 0.13f, cy + s * 0.02f)
        p2.lineTo(cx - s * 0.26f, cy + s * 0.11f)
        p2.lineTo(cx - s * 0.13f, cy + s * 0.20f)
        canvas.drawPath(p2, p)
    }
}

/** Open book — the memory row. */
class BookIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        canvas.drawLine(cx, cy - s * 0.18f, cx, cy + s * 0.20f, p)
        canvas.drawLine(cx, cy - s * 0.18f, cx - s * 0.06f, cy - s * 0.22f, p)
        canvas.drawLine(cx, cy - s * 0.18f, cx + s * 0.06f, cy - s * 0.22f, p)
        canvas.drawLine(cx - s * 0.06f, cy - s * 0.22f, cx - s * 0.26f, cy - s * 0.16f, p)
        canvas.drawLine(cx + s * 0.06f, cy - s * 0.22f, cx + s * 0.26f, cy - s * 0.16f, p)
        canvas.drawLine(cx - s * 0.26f, cy - s * 0.16f, cx - s * 0.26f, cy + s * 0.20f, p)
        canvas.drawLine(cx + s * 0.26f, cy - s * 0.16f, cx + s * 0.26f, cy + s * 0.20f, p)
        canvas.drawLine(cx - s * 0.26f, cy + s * 0.20f, cx, cy + s * 0.24f, p)
        canvas.drawLine(cx + s * 0.26f, cy + s * 0.20f, cx, cy + s * 0.24f, p)
    }
}

/** Info — the version row: ring with an i. */
class InfoIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.color = tint
        canvas.drawCircle(cx, cy, s * 0.25f, p)
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy - s * 0.12f, s * 0.04f, p)
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(cx, cy - s * 0.02f, cx, cy + s * 0.14f, p)
    }
}

/** Warning — the danger-zone card: a triangle with an exclamation mark. */
class WarnIcon(context: Context) : View(context) {
    var tint: Int = 0xFFDC2626.toInt()
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val path = android.graphics.Path()
        path.moveTo(cx - s * 0.26f, cy + s * 0.20f)
        path.lineTo(cx, cy - s * 0.24f)
        path.lineTo(cx + s * 0.26f, cy + s * 0.20f)
        path.close()
        canvas.drawPath(path, p)
        canvas.drawLine(cx, cy - s * 0.06f, cx, cy + s * 0.06f, p)
        canvas.drawPoint(cx, cy + s * 0.14f, p)
    }
}

/** Bolt — the search-speed row. */
class BoltIcon(context: Context) : View(context) {
    var tint: Int = Ui.TEXT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.07f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val path = android.graphics.Path()
        path.moveTo(cx + s * 0.08f, cy - s * 0.26f)
        path.lineTo(cx - s * 0.12f, cy + s * 0.02f)
        path.lineTo(cx + s * 0.02f, cy + s * 0.02f)
        path.lineTo(cx - s * 0.08f, cy + s * 0.26f)
        path.lineTo(cx + s * 0.12f, cy - s * 0.04f)
        path.lineTo(cx - s * 0.02f, cy - s * 0.04f)
        path.close()
        canvas.drawPath(path, p)
    }
}

/** Show Thinking: a drawn four-point spark (the thinking mark) in the GlobeIcon
 *  stroke style — dark when on, Ui.DIM when off. No emoji anywhere. */
class BrainIcon(context: Context) : View(context) {
    var tint: Int = Ui.DIM
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.055f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        val R = s * 0.28f
        val r = R * 0.32f
        val path = android.graphics.Path()
        path.moveTo(cx, cy - R)
        path.quadTo(cx + r * 0.2f, cy - r * 0.2f, cx + R, cy)
        path.quadTo(cx + r * 0.2f, cy + r * 0.2f, cx, cy + R)
        path.quadTo(cx - r * 0.2f, cy + r * 0.2f, cx - R, cy)
        path.quadTo(cx - r * 0.2f, cy - r * 0.2f, cx, cy - R)
        path.close()
        canvas.drawPath(path, p)
        // two satellite dots — the spark trail
        p.style = Paint.Style.FILL
        canvas.drawCircle(cx + R * 0.9f, cy - R * 0.9f, s * 0.032f, p)
        canvas.drawCircle(cx + R * 1.25f, cy - R * 0.4f, s * 0.025f, p)
    }
}
