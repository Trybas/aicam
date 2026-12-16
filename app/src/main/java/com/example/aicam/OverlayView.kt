package com.example.aicam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Soft yellow focus frame. Hidden until a subject is found, then it appears large and
 * shrinks smoothly onto the subject; it fades out when the subject is lost.
 */
class OverlayView(c: Context, a: AttributeSet?) : View(c, a) {
    private val dp = resources.displayMetrics.density
    private var imgW = 3
    private var imgH = 4
    private val cur = RectF()
    private val tgt = RectF()
    private var alphaF = 0f
    private var want = false
    private var ready = false
    private var active = false
    private var activeF = 0f
    private var readyF = 0f

    private fun stroke(w: Float, col: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = w; color = col
    }
    private val glow = stroke(10f * dp, Color.rgb(255, 214, 10))
    private val black = stroke(5.5f * dp, Color.BLACK)
    private val yellow = stroke(3f * dp, Color.rgb(255, 214, 10))

    fun setReady(r: Boolean) { ready = r }
    fun setActive(a: Boolean) { active = a }

    fun setSource(w: Int, h: Int) { imgW = max(w, 1); imgH = max(h, 1) }

    /** r = subject box in 0..1 coordinates of the camera frame, or null when nothing is found. */
    fun setTarget(r: RectF?) {
        if (r == null || width == 0) { want = false; return }
        val pad = 0.04f
        val bw = r.width(); val bh = r.height()
        val s = max(width / imgW.toFloat(), height / imgH.toFloat())   // FILL_CENTER mapping
        val ox = (width - imgW * s) / 2f
        val oy = (height - imgH * s) / 2f
        tgt.set(
            ox + (r.left - bw * pad) * imgW * s, oy + (r.top - bh * pad) * imgH * s,
            ox + (r.right + bw * pad) * imgW * s, oy + (r.bottom + bh * pad) * imgH * s
        )
        val m = 10f * dp
        if (!tgt.intersect(m, m, width - m, height - m) || tgt.width() < 24f * dp || tgt.height() < 24f * dp) {
            want = false; return
        }
        if (!want && alphaF < 0.03f) {
            // appearing: start big, then shrink onto the subject
            cur.set(16f * dp, 110f * dp, width - 16f * dp, height - 270f * dp)
        }
        want = true
    }

    fun step(dt: Float) {
        alphaF += ((if (want) 1f else 0f) - alphaF) * (1f - exp(-dt * (if (want) 6f else 9f)))
        readyF += ((if (ready) 1f else 0f) - readyF) * (1f - exp(-dt * 5f))
        if (want) {
            val k = 1f - exp(-dt * 6.5f)
            cur.left += (tgt.left - cur.left) * k
            cur.top += (tgt.top - cur.top) * k
            cur.right += (tgt.right - cur.right) * k
            cur.bottom += (tgt.bottom - cur.bottom) * k
        }
        activeF += ((if (active) 1f else 0f) - activeF) * (1f - exp(-dt * 8f))
        if (alphaF > 0.01f || activeF > 0.01f) invalidate()
    }

    private val dotY = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.rgb(255, 214, 10) }
    private val dotK = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.BLACK }
    private val lineY = stroke(1.6f * dp, Color.rgb(255, 214, 10)).apply { strokeCap = Paint.Cap.ROUND }
    private val lineK = stroke(3.4f * dp, Color.BLACK).apply { strokeCap = Paint.Cap.ROUND }

    private fun dot(canvas: Canvas, x: Float, y: Float, a: Float) {
        dotK.alpha = (150 * a).toInt(); dotY.alpha = (255 * a).toInt()
        canvas.drawCircle(x, y, 6f * dp, dotK)
        canvas.drawCircle(x, y, 4.2f * dp, dotY)
    }

    override fun onDraw(canvas: Canvas) {
        val mx = width / 2f; val my = height / 2f
        if (activeF > 0.02f) dot(canvas, mx, my, activeF)                    // aim point: centre of the camera
        if (alphaF < 0.02f) return
        val radius = min(24f * dp, min(cur.width(), cur.height()) * 0.2f)
        glow.alpha = ((40 + 50 * readyF) * alphaF).toInt()
        black.alpha = (130 * alphaF).toInt()
        yellow.alpha = (245 * alphaF).toInt()
        canvas.drawRoundRect(cur, radius, radius, glow)
        canvas.drawRoundRect(cur, radius, radius, black)
        canvas.drawRoundRect(cur, radius, radius, yellow)
        if (activeF > 0.3f) {
            val bx = cur.centerX(); val by = cur.centerY()
            val dx = bx - mx; val dy = by - my
            val len = kotlin.math.sqrt(dx * dx + dy * dy)
            val a = alphaF * activeF
            if (len > 22f * dp) {                                              // thin line: aim point -> subject centre
                val ux = dx / len; val uy = dy / len; val gap = 9f * dp
                lineK.alpha = (120 * a).toInt(); lineY.alpha = (235 * a).toInt()
                canvas.drawLine(mx + ux * gap, my + uy * gap, bx - ux * gap, by - uy * gap, lineK)
                canvas.drawLine(mx + ux * gap, my + uy * gap, bx - ux * gap, by - uy * gap, lineY)
            }
            dot(canvas, bx, by, a)                                             // subject centre
        }
    }
}
