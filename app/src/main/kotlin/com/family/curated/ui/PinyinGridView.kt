package com.family.curated.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * 标准汉语拼音「四线三格」展示视图（RQ-016）。
 *
 * 按字母 x-height 精确对齐基线：
 *  - 第 3 线（中格下线）精确贴合拉丁字母基线，中格高度贴合小写字母 x 高度；
 *  - 上格高度略宽松（1.12 × 中格高），确保带两点或声调的 ü / i / b / d / h 舒展不压线；
 *  - 下格高度与上格一致，确保 g / j / p / q / y 的下伸部清晰落在下格。
 */
class PinyinGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var pinyinText: String = ""

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val boxRect = RectF()
    private val xBounds = Rect()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#182133")
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3D5A")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val middleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#18F59E0B")
        style = Paint.Style.FILL
    }

    private val outerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6B82A8")
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)
    }

    private val innerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E87966")
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    fun setPinyin(text: String) {
        if (pinyinText != text) {
            pinyinText = text
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 2f * density
        val radius = 16f * density
        boxRect.set(pad, pad, w - pad, h - pad)
        canvas.drawRoundRect(boxRect, radius, radius, bgPaint)
        canvas.drawRoundRect(boxRect, radius, radius, borderPaint)

        // 根据拼音长度自适应字号，确保 4 字母音节（yuan / ying）在四线三格内依然宽敞清晰
        val baseSp = when {
            pinyinText.length >= 4 -> 58f
            pinyinText.length == 3 -> 66f
            else -> 76f
        }
        textPaint.textSize = baseSp * scaledDensity
        textPaint.getTextBounds("x", 0, 1, xBounds)
        var xHeight = xBounds.height().toFloat().coerceAtLeast(h * 0.22f)

        // 若高度受限则按可用高度等比微调字号，保证四线三格上下留白充足
        val maxGridUnit = (h - 28f * density) / 3.32f
        if (xHeight > maxGridUnit && maxGridUnit > 10f) {
            val scale = maxGridUnit / xHeight
            textPaint.textSize = textPaint.textSize * scale
            textPaint.getTextBounds("x", 0, 1, xBounds)
            xHeight = xBounds.height().toFloat().coerceAtLeast(maxGridUnit * 0.9f)
        }

        val upperH = xHeight * 1.15f
        val lowerH = xHeight * 1.12f
        val totalGridH = upperH + xHeight + lowerH

        val topY = (h - totalGridH) * 0.5f
        val line1Y = topY
        val line2Y = line1Y + upperH
        val line3Y = line2Y + xHeight
        val line4Y = line3Y + lowerH

        val lineStartX = 24f * density
        val lineEndX = w - 24f * density

        // 中格淡暖色底带，帮助孩子一眼识别基准格
        canvas.drawRect(lineStartX, line2Y, lineEndX, line3Y, middleFillPaint)

        // 四条横线：第 1 / 4 线虚线，第 2 / 3 线珊瑚红实线
        canvas.drawLine(lineStartX, line1Y, lineEndX, line1Y, outerLinePaint)
        canvas.drawLine(lineStartX, line2Y, lineEndX, line2Y, innerLinePaint)
        canvas.drawLine(lineStartX, line3Y, lineEndX, line3Y, innerLinePaint)
        canvas.drawLine(lineStartX, line4Y, lineEndX, line4Y, outerLinePaint)

        if (pinyinText.isNotBlank()) {
            // 基线精确落在第 3 线上（微调 +1dp 抵消抗锯齿像素偏移）
            val baselineY = line3Y - 0.5f * density
            canvas.drawText(pinyinText, w * 0.5f, baselineY, textPaint)
        }
    }
}
