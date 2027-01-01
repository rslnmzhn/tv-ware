package com.tvware.launcher.sleep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import com.tvware.launcher.data.BRIGHTNESS_MAX_PERCENT
import com.tvware.launcher.data.BRIGHTNESS_MIN_PERCENT

/** Non-interactive seamless control panel item: one item at a time, drawn directly on screen. */
internal class BrightnessSliderView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val shadowColor = Color.argb(200, 0, 0, 0)
    private val titlePaint = textPaint(17f, Typeface.NORMAL).apply {
        color = Color.argb(205, 255, 255, 255)
    }
    private val valuePaint = textPaint(28f, Typeface.BOLD).apply {
        color = Color.WHITE
    }
    private val hintPaint = textPaint(14f, Typeface.NORMAL).apply {
        color = Color.argb(225, 255, 255, 255)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 255, 255)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private var title: String = "Яркость"
    private var value: String = "$BRIGHTNESS_MAX_PERCENT%"
    private var hint: String? = null
    private var progress: Float? = null

    private fun textPaint(sizeSp: Float, style: Int): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, style)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
        setShadowLayer(dp(5).toFloat(), 0f, dp(2).toFloat(), shadowColor)
    }

    fun setPanel(newTitle: String, newValue: String, newHint: String?, newProgress: Float?) {
        val clampedProgress = newProgress?.coerceIn(0f, 1f)
        if (title == newTitle && value == newValue && hint == newHint && progress == clampedProgress) return
        title = newTitle
        value = newValue
        hint = newHint
        progress = clampedProgress
        invalidate()
    }

    fun setPercent(percent: Int) {
        val clamped = percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)
        val fraction = (clamped - BRIGHTNESS_MIN_PERCENT).toFloat() /
            (BRIGHTNESS_MAX_PERCENT - BRIGHTNESS_MIN_PERCENT).toFloat()
        setPanel("Яркость", "$clamped%", null, fraction)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(480), dp(132))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerX = width / 2f
        val maxTextWidth = width - dp(32)
        drawFitted(canvas, title, titlePaint, centerX, dp(30).toFloat(), maxTextWidth)
        drawFitted(canvas, value, valuePaint, centerX, dp(70).toFloat(), maxTextWidth)
        val hintText = hint
        if (!hintText.isNullOrBlank()) {
            drawFitted(canvas, hintText, hintPaint, centerX, dp(100).toFloat(), maxTextWidth)
        }
        val fraction = progress ?: return
        val trackLeft = width * 0.18f
        val trackRight = width * 0.82f
        val trackCenterY = dp(118).toFloat()
        val halfHeight = dp(2).toFloat()
        canvas.drawRoundRect(
            RectF(trackLeft, trackCenterY - halfHeight, trackRight, trackCenterY + halfHeight),
            halfHeight,
            halfHeight,
            trackPaint,
        )
        val fillRight = trackLeft + (trackRight - trackLeft) * fraction
        if (fillRight > trackLeft) {
            canvas.drawRoundRect(
                RectF(trackLeft, trackCenterY - halfHeight, fillRight, trackCenterY + halfHeight),
                halfHeight,
                halfHeight,
                fillPaint,
            )
        }
    }

    private fun drawFitted(canvas: Canvas, text: String, paint: TextPaint, centerX: Float, y: Float, maxWidth: Int) {
        val fitted = TextUtils.ellipsize(text, paint, maxWidth.toFloat(), TextUtils.TruncateAt.END).toString()
        canvas.drawText(fitted, centerX, y, paint)
    }

    private fun dp(value: Int): Int = (value * density).toInt().coerceAtLeast(1)
}
