package com.tvware.launcher.sleep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import com.tvware.launcher.data.BRIGHTNESS_MAX_PERCENT
import com.tvware.launcher.data.BRIGHTNESS_MIN_PERCENT

/** Compact non-interactive brightness slider with percentage, drawn on the accessibility overlay. */
internal class BrightnessSliderView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 16, 16, 18)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            20f,
            resources.displayMetrics,
        )
    }
    private var percent: Int = BRIGHTNESS_MAX_PERCENT

    fun setPercent(value: Int) {
        val clamped = value.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)
        if (clamped == percent) return
        percent = clamped
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(360), dp(92))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        val radius = dp(22).toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, width, height), radius, radius, pillPaint)

        val text = "Яркость $percent%"
        val textY = dp(36).toFloat()
        canvas.drawText(text, width / 2f, textY, textPaint)

        val trackLeft = dp(34).toFloat()
        val trackRight = width - dp(34)
        val trackTop = dp(54).toFloat()
        val trackBottom = trackTop + dp(10)
        val trackRadius = (trackBottom - trackTop) / 2f
        canvas.drawRoundRect(
            RectF(trackLeft, trackTop, trackRight, trackBottom),
            trackRadius,
            trackRadius,
            trackPaint,
        )
        val fraction = (percent - BRIGHTNESS_MIN_PERCENT).toFloat() /
            (BRIGHTNESS_MAX_PERCENT - BRIGHTNESS_MIN_PERCENT).toFloat()
        val fillRight = trackLeft + (trackRight - trackLeft) * fraction
        if (fillRight > trackLeft) {
            canvas.drawRoundRect(
                RectF(trackLeft, trackTop, fillRight, trackBottom),
                trackRadius,
                trackRadius,
                fillPaint,
            )
        }
        val thumbRadius = dp(9).toFloat()
        canvas.drawCircle(fillRight.coerceAtLeast(trackLeft), (trackTop + trackBottom) / 2f, thumbRadius, fillPaint)
    }

    private fun dp(value: Int): Int = (value * density).toInt().coerceAtLeast(1)
}
