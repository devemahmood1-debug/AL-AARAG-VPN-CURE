package com.mahmood.vpn

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import java.util.Locale
import kotlin.math.min

internal class SpeedDialView(context: Context) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(9f)
        color = 0xFF1E3D58.toInt()
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(9f)
        color = 0xFF4AC7FF.toInt()
        setShadowLayer(dp(7f), 0f, 0f, 0x884AC7FF.toInt())
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD3E0ED.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF77CFF6.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8199B1.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    @Volatile private var currentMbps = 0.0

    fun setSpeed(mbps: Double) {
        currentMbps = if (mbps.isFinite() && mbps >= 0.0) mbps else 0.0
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val diameter = min(width, height).toFloat()
        if (diameter <= 0f) return
        val scale = diameter / dp(154f)
        canvas.save()
        canvas.translate((width - diameter) / 2f, (height - diameter) / 2f)
        canvas.scale(scale, scale)

        val bounds = RectF(dp(12f), dp(12f), dp(142f), dp(142f))
        canvas.drawArc(bounds, 135f, 270f, false, trackPaint)
        val progress = (currentMbps / 100.0).coerceIn(0.0, 1.0).toFloat()
        canvas.drawArc(bounds, 135f, 270f * progress, false, progressPaint)

        valuePaint.textSize = dp(25f)
        canvas.drawText(String.format(Locale.US, "%.1f", currentMbps), dp(77f), dp(75f), valuePaint)
        unitPaint.textSize = dp(10f)
        canvas.drawText("Mbps", dp(77f), dp(94f), unitPaint)
        captionPaint.textSize = dp(8f)
        canvas.drawText("تنزيل مباشر", dp(77f), dp(111f), captionPaint)
        canvas.restore()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
