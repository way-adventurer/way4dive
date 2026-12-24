package com.way4skydive.app.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.sin

class VoiceWaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff22d3ee.toInt()
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.2f * resources.displayMetrics.density
    }
    override fun onDraw(canvas: Canvas) {
        val t = (drawingTime % 10000) / 140.0
        val mid = height / 2f
        for (i in 1..5) {
            val x = width * i / 6f
            val h = mid * (0.55f + 0.32f * sin(t + i * 1.25).toFloat())
            canvas.drawLine(x, mid - h, x, mid + h, paint)
        }
        if (isShown) postInvalidateOnAnimation()
    }
}
