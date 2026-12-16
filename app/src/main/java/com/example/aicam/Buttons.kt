package com.example.aicam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils

/** Base: a 0..1 value that eases smoothly between two states. */
abstract class EasedView(c: Context, a: AttributeSet?) : View(c, a) {
    protected val dp = resources.displayMetrics.density
    protected var p = 0f
    private var anim: ValueAnimator? = null
    protected fun easeTo(target: Float, ms: Long = 240) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(p, target).apply {
            duration = ms; interpolator = DecelerateInterpolator()
            addUpdateListener { p = it.animatedValue as Float; invalidate() }
            start()
        }
    }
}

/** iPhone-style shutter: white ring + white disc. Ring turns yellow when the AI says "ready". */
class ShutterView(c: Context, a: AttributeSet?) : EasedView(c, a) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f * dp }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    var ready = false
        set(v) { if (field != v) { field = v; easeTo(if (v) 1f else 0f, 350) } }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
        ring.color = ColorUtils.blendARGB(Color.WHITE, Color.rgb(255, 214, 10), p)
        canvas.drawCircle(cx, cy, r - 2f * dp, ring)
        canvas.drawCircle(cx, cy, r - 9f * dp, disc)
    }
}

/** White dot with a red dot inside; morphs into a black rounded square while recording. */
class RecordView(c: Context, a: AttributeSet?) : EasedView(c, a) {
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    var recording = false
        set(v) { if (field != v) { field = v; easeTo(if (v) 1f else 0f, 260) } }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
        canvas.drawCircle(cx, cy, r, white)
        val half = (11f - 2f * p) * dp
        val corner = half + (3f * dp - half) * p
        inner.color = ColorUtils.blendARGB(Color.rgb(255, 59, 48), Color.BLACK, p)
        rect.set(cx - half, cy - half, cx + half, cy + half)
        canvas.drawRoundRect(rect, corner, corner, inner)
    }
}
