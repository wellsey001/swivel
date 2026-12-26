package com.wellsey.swivel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View as Box
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max

/** The strip under the picture. The playhead stays in the middle and the video slides under it; pinch for finer steps. */
class Timeline(ctx: Context) : Box(ctx) {
    var length = 1L
        set(v) { field = v; if (width > 0) fit() }
    var edit: Edit? = null
        set(v) { field = v; invalidate() }
    var at = 0L
        set(v) { field = v.coerceIn(0, length); contentDescription = "Timeline, ${clock(field)} of ${clock(length)}"; if (!held) invalidate() }
    var onScrub: (Long) -> Unit = {}
    var onKey: (Key) -> Unit = {}

    private var perSecond = 0f                       // pixels
    private var held = false
    private val roll = OverScroller(ctx)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * resources.displayMetrics.scaledDensity }
    private val gem = Path()
    private fun d(v: Float) = v * resources.displayMetrics.density

    private fun x(t: Long) = width / 2f + (t - at) / 1e6f * perSecond
    private fun least() = (width * 0.8f / (length / 1e6f)).coerceAtMost(d(60f))
    private fun fit() { perSecond = max(least(), d(18f)); invalidate() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = fit()

    private fun scrub(t: Long) { val n = t.coerceIn(0, length); if (n != at) { at = n; invalidate(); onScrub(n) } }

    private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(s: ScaleGestureDetector): Boolean {
            perSecond = (perSecond * s.scaleFactor).coerceIn(least(), max(least(), d(400f))); invalidate(); return true
        }
    })
    private val touch = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { roll.forceFinished(true); return true }
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinch.isInProgress) scrub(at + (dx / perSecond * 1e6f).toLong())
            return true
        }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            roll.fling((at / 1e6f * perSecond).toInt(), 0, -vx.toInt(), 0, 0, (length / 1e6f * perSecond).toInt(), 0, 0)
            postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val k = edit?.keys?.minByOrNull { abs(x(it.at) - e.x) }
            if (k != null && abs(x(k.at) - e.x) < d(24f)) { onKey(k) } else scrub(at + ((e.x - width / 2f) / perSecond * 1e6f).toLong())
            performClick(); return true
        }
    })

    override fun performClick() = super.performClick()
    override fun computeScroll() { if (roll.computeScrollOffset()) { scrub((roll.currX / perSecond * 1e6f).toLong()); postInvalidateOnAnimation() } }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        parent.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(e); touch.onTouchEvent(e)
        return true
    }

    override fun onDraw(c: Canvas) {
        val e = edit ?: return
        val top = d(22f); val bottom = height - d(8f); val r = d(8f)
        paint.style = Paint.Style.FILL
        paint.color = Look.panel; c.drawRoundRect(x(0), top, x(length), bottom, r, r, paint)
        paint.color = Look.raised; c.drawRoundRect(x(e.start), top, x(e.end), bottom, r, r, paint)
        paint.color = Look.sun
        c.drawRoundRect(x(e.start), top, x(e.start) + d(3f), bottom, d(2f), d(2f), paint)
        c.drawRoundRect(x(e.end) - d(3f), top, x(e.end), bottom, d(2f), d(2f), paint)
        // Times, spaced so they never touch
        val step = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 1800).firstOrNull { it * perSecond > d(56f) } ?: 3600
        paint.color = Look.quiet; paint.textAlign = Paint.Align.CENTER
        var s = max(0L, ((at / 1e6 - width / 2f / perSecond) / step).toLong() * step)
        while (s * 1_000_000 <= length && x(s * 1_000_000) < width + d(30f)) { c.drawText(clock(s * 1_000_000), x(s * 1_000_000), d(14f), paint); s += step }
        val mid = (top + bottom) / 2
        if (e.keys.size > 1) { paint.color = 0x66FFFFFF; c.drawRect(x(e.keys.first().at), mid - d(1f), x(e.keys.last().at), mid + d(1f), paint) }
        for (k in e.keys) {
            val g = d(if (abs(k.at - at) <= Edit.SAME) 10f else 7f); val kx = x(k.at)
            gem.rewind(); gem.moveTo(kx, mid - g); gem.lineTo(kx + g, mid); gem.lineTo(kx, mid + g); gem.lineTo(kx - g, mid); gem.close()
            paint.color = if (g > d(8f)) Look.sun else Look.text; c.drawPath(gem, paint)
        }
        paint.color = Look.text; c.drawRoundRect(width / 2f - d(1f), d(18f), width / 2f + d(1f), height - d(3f), d(1f), d(1f), paint)
    }
}
