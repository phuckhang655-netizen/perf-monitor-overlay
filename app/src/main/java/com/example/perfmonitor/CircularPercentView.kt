package com.example.perfmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

class CircularPercentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var percent: Int = 0
    private var accentColor: Int = Color.parseColor("#38BDF8")
    private var labelText: String = ""

    private val arcRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#2A3342")
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textAlign = Paint.Align.CENTER
    }

    fun setData(percentValue: Int?, colorHex: String, label: String = "") {
        percent = percentValue?.coerceIn(0, 100) ?: 0
        accentColor = Color.parseColor(colorHex)
        progressPaint.color = accentColor
        labelText = label
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val strokeWidth = (size * 0.11f).coerceIn(5f, 16f)
        trackPaint.strokeWidth = strokeWidth
        progressPaint.strokeWidth = strokeWidth

        val pad = strokeWidth / 2f + 4f
        val left = (width - size) / 2f + pad
        val top = (height - size) / 2f + pad
        val right = left + size - pad * 2f
        val bottom = top + size - pad * 2f
        arcRect.set(left, top, right, bottom)

        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
        val sweep = (percent / 100f) * 360f
        canvas.drawArc(arcRect, -90f, sweep, false, progressPaint)

        val cx = width / 2f
        val cy = height / 2f

        if (labelText.isNotEmpty()) {
            valuePaint.textSize = size * 0.23f
            labelPaint.textSize = size * 0.14f
            canvas.drawText("$percent%", cx, cy + valuePaint.textSize * 0.1f, valuePaint)
            canvas.drawText(labelText, cx, cy + valuePaint.textSize * 0.1f + labelPaint.textSize * 1.15f, labelPaint)
        } else {
            valuePaint.textSize = size * 0.25f
            val textOffset = (valuePaint.descent() + valuePaint.ascent()) / 2f
            canvas.drawText("$percent%", cx, cy - textOffset, valuePaint)
        }
    }
}
