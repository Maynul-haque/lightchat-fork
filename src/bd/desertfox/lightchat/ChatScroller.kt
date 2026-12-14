package bd.desertfox.lightchat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** v1.3.12 screenshot §10.2: a drag-to-jump fast scroller on the right edge
 *  of the chat list. It appears only when the chat has more than FAST_MIN
 *  messages and not everything is on screen; dragging maps the finger's
 *  position to a list position and jumps there. It draws a small position
 *  bubble while dragging and hides itself again shortly after scrolling
 *  stops, so it never fights the normal swipe scroll or the streaming
 *  auto-scroll (that listener only calls update()). */
class FastScroller(act: Context) : View(act) {

    var rv: RecyclerView? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var active = false
    private var dragging = false
    private var thumbTop = 0f
    private var thumbFrac = 0.25f
    private var label = ""
    private val hide = Runnable { active = false; invalidate() }
    private val trackW get() = Ui.dp(context, 4)

    /** Called from the RecyclerView's scroll listener on every scroll. */
    fun update(list: RecyclerView) {
        rv = list
        val lm = list.layoutManager as? LinearLayoutManager ?: return
        val count = lm.itemCount
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        val visible = if (last >= first) last - first + 1 else 1
        active = count > FAST_MIN && visible < count
        if (active && !dragging) {
            val denom = (count - visible).coerceAtLeast(1)
            val frac = (first.toFloat() / denom).coerceIn(0f, 1f)
            thumbFrac = (visible.toFloat() / count).coerceIn(0.08f, 1f)
            thumbTop = frac * (1f - thumbFrac) * height
            label = ""
            removeCallbacks(hide)
            postDelayed(hide, 900)
        }
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!active) return false
                // P2 UI: the view overlays the list's right edge — only a
                // touch on the thumb/track strip starts a drag; the rest of
                // the strip belongs to the rows underneath.
                if (e.x < width - trackW - Ui.dp(context, 12)) return false
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                jump(e.y)
            }
            MotionEvent.ACTION_MOVE -> if (dragging) jump(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                removeCallbacks(hide)
                postDelayed(hide, 700)
            }
        }
        return true
    }

    private fun jump(y: Float) {
        val list = rv ?: return
        val lm = list.layoutManager as? LinearLayoutManager ?: return
        val count = lm.itemCount
        if (count == 0 || height == 0) return
        val frac = (y / height).coerceIn(0f, 1f)
        val pos = Math.round(frac * (count - 1)).coerceIn(0, count - 1)
        lm.scrollToPosition(pos)
        // while dragging the thumb follows the finger exactly
        thumbFrac = 0.12f
        thumbTop = frac * (1f - thumbFrac) * height
        label = (pos + 1).toString() + "/" + count
        removeCallbacks(hide)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!active) return
        val w = width.toFloat()
        val r = trackW / 2f
        // track
        p.style = Paint.Style.FILL
        p.color = if (Ui.isLight()) 0x1A000000.toInt() else 0x22FFFFFF.toInt()
        canvas.drawRoundRect(w - trackW, 0f, w, height.toFloat(), r, r, p)
        // thumb
        p.color = Ui.ACCENT
        canvas.drawRoundRect(w - trackW, thumbTop, w,
            thumbTop + thumbFrac * height, r, r, p)
        // position bubble while dragging
        if (dragging && label.isNotEmpty()) {
            val tw = Ui.dp(context, 44)
            val th = Ui.dp(context, 20)
            val bx = w - trackW - Ui.dp(context, 8) - tw
            val by = (thumbTop - th / 2f).coerceIn(0f, (height - th).toFloat())
            p.color = Ui.SURFACE
            canvas.drawRoundRect(bx, by, bx + tw, by + th, th / 2f, th / 2f, p)
            p.color = Ui.TEXT
            p.style = Paint.Style.FILL
            p.textSize = Ui.dp(context, 11).toFloat()
            p.textAlign = Paint.Align.CENTER
            canvas.drawText(label, bx + tw / 2f, by + th / 2f - (p.ascent() + p.descent()) / 2f, p)
            p.textAlign = Paint.Align.LEFT
        }
    }

    companion object {
        /** §10.2: the scroller shows only in a 20+ message chat. */
        const val FAST_MIN = 21
    }
}
