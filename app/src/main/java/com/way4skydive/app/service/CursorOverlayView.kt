package com.way4skydive.app.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator

class CursorOverlayView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val cyan = Color.rgb(34, 211, 238)
    private var start = PointF()
    private var end = PointF()
    private var trail: LinearGradient? = null
    private val scale = Matrix()
    private var guidance: String? = null
    private val box = RectF()
    private var fraction = 1f
    private val animation = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 550
        interpolator = LinearInterpolator()
        addUpdateListener {
            fraction = it.animatedFraction
            invalidate()
        }
    }

    fun showTap(x: Float, y: Float) = showSwipe(x, y, x, y)
    fun showSwipe(x: Float, y: Float, x2: Float, y2: Float) {
        guidance = null
        animation.duration = 550
        start = PointF(x, y)
        end = PointF(x2, y2)
        trail = if (x == x2 && y == y2) null else
            LinearGradient(x, y, x2, y2, Color.TRANSPARENT, cyan, Shader.TileMode.CLAMP)
        animation.start()
    }

    fun preview(a: com.way4skydive.app.llm.AgentAction, guide: Boolean) {
        val x = (a.x ?: 500) * width / 1000f
        val y = (a.y ?: 500) * height / 1000f
        showSwipe(x, y, a.x2?.let { it * width / 1000f } ?: x, a.y2?.let { it * height / 1000f } ?: y)
        if (guide) {
            guidance = when (a.action) {
                "tap" -> "请点击这里"
                "longpress" -> "请长按这里"
                "type" -> "请输入 ${a.text.take(10)}"
                "swipe" -> "请沿轨迹滑动"
                else -> a.status.take(12)
            }
            animation.duration = 3000
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (fraction >= 1) return
        val t = minOf(1f, fraction * 550 / 350)
        val x = start.x + (end.x - start.x) * t
        val y = start.y + (end.y - start.y) * t
        paint.color = cyan
        paint.alpha = (255 * (1 - fraction)).toInt()
        paint.strokeWidth = density * 4
        if (x != start.x || y != start.y) {
            scale.setScale(t, t, start.x, start.y)
            trail?.setLocalMatrix(scale)
            paint.shader = trail
            canvas.drawLine(start.x, start.y, x, y, paint)
            paint.shader = null
        }
        paint.style = Paint.Style.STROKE
        paint.setShadowLayer(7*density, 0f, 0f, cyan)
        canvas.drawCircle(x, y, (7 + 30*fraction)*density, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 5*density, paint)
        guidance?.let { label ->
            paint.alpha = 255
            paint.style = Paint.Style.STROKE
            val r = density * (24f + 5f * kotlin.math.sin(20f * fraction))
            canvas.drawRoundRect(x-r, y-r, x+r, y+r, 10*density, 10*density, paint)
            paint.style = Paint.Style.FILL
            paint.textSize = 15*density
            val w = paint.measureText(label) + 24*density
            val left = (x-w/2).coerceIn(0f, (width-w).coerceAtLeast(0f))
            val top = if (y > density*104) y-density*88 else y+density*40
            box.set(left, top, left+w, top+density*36)
            paint.color = 0xff0b1220.toInt()
            canvas.drawRoundRect(box, 14*density, 14*density, paint)
            paint.color = Color.WHITE
            canvas.drawText(label, left+12*density, top+23*density, paint)
        }
    }

    override fun onDetachedFromWindow() {
        animation.cancel()
        super.onDetachedFromWindow()
    }
}
