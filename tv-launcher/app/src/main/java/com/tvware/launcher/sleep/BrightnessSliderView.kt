package com.tvware.launcher.sleep

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.animation.PathInterpolator
import com.tvware.launcher.data.BRIGHTNESS_MAX_PERCENT
import com.tvware.launcher.data.BRIGHTNESS_MIN_PERCENT
import com.tvware.launcher.data.ControlPanelItem
import com.tvware.launcher.data.QualityPanelUi
import com.tvware.launcher.data.QualityScale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Non-interactive seamless control panel item: vertical cyclic carousel drawn directly on screen. */
internal class BrightnessSliderView(context: Context) : View(context) {
    private data class PanelContent(
        val key: String,
        val title: String,
        val value: String,
        val hint: String?,
        val progress: Float?,
        val quality: QualityPanelUi? = null,
    )

    private val layout = ControlPanelLayout()
    private val density = resources.displayMetrics.density
    private val shadowRadiusPx = dp(5f)
    private val shadowDyPx = dp(2f)
    private val renderer = ControlPanelIconRenderer(
        baseIconPx = dp(layout.iconSizeDp),
        blurRadiusPx = dp(layout.blurRadiusDp),
        blurPaddingPx = dp(layout.blurredPaddingDp),
    )
    private val carousel = ControlPanelCarousel()
    private var animator: ValueAnimator? = null

    private val titlePaint = textPaint(17f, Typeface.NORMAL).apply {
        color = Color.argb(TITLE_ALPHA, 255, 255, 255)
        textAlign = Paint.Align.LEFT
    }
    private val valuePaint = textPaint(28f, Typeface.BOLD).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
    }
    private val hintPaint = textPaint(14f, Typeface.NORMAL).apply {
        color = Color.argb(HINT_ALPHA, 255, 255, 255)
        textAlign = Paint.Align.LEFT
    }
    private val qualityLabelPaint = textPaint(14f, Typeface.NORMAL).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
    }
    private val qualityValuePaint = textPaint(14f, Typeface.BOLD).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
    }
    private val titleBasePx = titlePaint.textSize
    private val valueBasePx = valuePaint.textSize
    private val hintBasePx = hintPaint.textSize
    private val qualityTextBasePx = qualityLabelPaint.textSize
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(TRACK_ALPHA, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3.4f)
    }
    private val trackShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(TRACK_SHADOW_ALPHA, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3.4f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3.4f)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(ARROW_ALPHA, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(1.8f)
    }
    private val arrowShadowPaint = Paint(arrowPaint).apply {
        color = Color.argb(ARROW_SHADOW_ALPHA, 0, 0, 0)
    }
    private val glassBounds = RectF()
    private val glassPath = Path()
    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glassHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glassBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(GLASS_BORDER_ALPHA, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(layout.glassBorderDp)
    }

    private val locationOnScreen = IntArray(2)

    private var content = PanelContent(
        key = CONTROL_PANEL_ITEM_KEYS[0],
        title = "Яркость",
        value = "$BRIGHTNESS_MAX_PERCENT%",
        hint = null,
        progress = null,
    )
    private var outgoingContent: PanelContent? = null

    private fun textPaint(sizeSp: Float, style: Int): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, style)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
        setShadowLayer(shadowRadiusPx, 0f, shadowDyPx, Color.argb(SHADOW_ALPHA, 0, 0, 0))
    }

    fun setPanel(
        panelItem: ControlPanelItem,
        newTitle: String,
        newValue: String,
        newHint: String?,
        newProgress: Float?,
        quality: QualityPanelUi? = null,
    ) {
        val clampedProgress = newProgress?.coerceIn(0f, 1f)
        val index = controlPanelIndexForKey(panelItem.key)
        val newContent = PanelContent(
            key = CONTROL_PANEL_ITEM_KEYS[index],
            title = newTitle,
            value = newValue,
            hint = newHint,
            progress = clampedProgress,
            quality = quality,
        )
        val firstPanel = !carousel.initialized
        val itemChanged = carousel.select(index)
        if (firstPanel) {
            content = newContent
            outgoingContent = null
            invalidate()
            return
        }
        if (!itemChanged && content == newContent) return
        if (itemChanged) {
            outgoingContent = content
            content = newContent
            animateToTarget()
        } else {
            content = newContent
        }
        invalidate()
    }

    fun setPercent(percent: Int) {
        val clamped = percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)
        val fraction = (clamped - BRIGHTNESS_MIN_PERCENT).toFloat() /
            (BRIGHTNESS_MAX_PERCENT - BRIGHTNESS_MIN_PERCENT).toFloat()
        setPanel(ControlPanelItem.BRIGHTNESS, "Яркость", "$clamped%", null, fraction)
    }

    fun release() {
        stopAnimation()
        outgoingContent = null
        renderer.release()
        PanelBackdropSource.setPanelListener(null)
        PanelBackdropRenderer.setListener(null)
        PanelBackdropSource.closePanel()
        PanelBackdropRenderer.clear()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(layout.widthDp.toFloat()).roundToInt(), dp(layout.heightDp.toFloat()).roundToInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = dp(layout.glassBorderDp) / 2f
        glassBounds.set(inset, inset, w - inset, h - inset)
        val radius = dp(layout.glassCornerRadiusDp)
        glassPath.reset()
        glassPath.addRoundRect(glassBounds, radius, radius, Path.Direction.CW)
        glassFillPaint.shader = LinearGradient(
            glassBounds.left,
            glassBounds.top,
            glassBounds.left,
            glassBounds.bottom,
            GLASS_TOP_COLOR,
            GLASS_BOTTOM_COLOR,
            Shader.TileMode.CLAMP,
        )
        glassHighlightPaint.shader = LinearGradient(
            glassBounds.left,
            glassBounds.top,
            glassBounds.left,
            glassBounds.top + glassBounds.height() * 0.45f,
            GLASS_HIGHLIGHT_COLOR,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        PanelBackdropSource.setPanelListener {
            PanelBackdropRenderer.clear()
            postInvalidate()
        }
        PanelBackdropRenderer.setListener {
            postInvalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawBackdrop(canvas)
        canvas.save()
        canvas.clipPath(glassPath)
        canvas.drawRect(glassBounds, glassFillPaint)
        canvas.drawRect(glassBounds, glassHighlightPaint)
        val iconCenterX = dp(layout.iconCenterXdp)
        for (slot in computeCarouselSlots(carousel.position)) {
            val key = CONTROL_PANEL_ITEM_KEYS[slot.itemIndex]
            val centerY = dp(layout.iconCenterYdp(slot.offset))
            if (slot.blur > 0f) {
                renderer.drawBlurred(canvas, key, iconCenterX, centerY, slot.scale, slot.alpha * slot.blur)
            }
            if (slot.sharpness > 0f) {
                renderer.drawSharp(canvas, key, iconCenterX, centerY, slot.scale, slot.alpha * slot.sharpness)
            }
        }
        val distance = abs(carousel.targetIndex - carousel.position).coerceAtLeast(0f)
        val outgoing = outgoingContent
        if (outgoing != null && animator != null) {
            val outgoingAlpha = controlPanelOutgoingAlpha(distance)
            if (outgoingAlpha > 0.01f) drawContent(canvas, outgoing, outgoingAlpha)
        }
        val contentAlpha = controlPanelContentAlpha(distance)
        if (contentAlpha > 0.01f) drawContent(canvas, content, contentAlpha)
        canvas.restore()
        val radius = dp(layout.glassCornerRadiusDp)
        canvas.drawRoundRect(glassBounds, radius, radius, glassBorderPaint)
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        outgoingContent = null
        renderer.release()
        PanelBackdropSource.setPanelListener(null)
        PanelBackdropRenderer.setListener(null)
        PanelBackdropSource.closePanel()
        PanelBackdropRenderer.clear()
        super.onDetachedFromWindow()
    }

    private fun drawBackdrop(canvas: Canvas) {
        if (glassBounds.width() <= 0f || glassBounds.height() <= 0f) return
        val mode = PanelBackdropSource.currentMode()
        val frame = if (mode == PanelBackdropMode.LOCAL_WALLPAPER_BLUR) {
            getLocationOnScreen(locationOnScreen)
            val padding = ceil(LOCAL_BACKDROP_BLUR_RADIUS_DP * density * 2f).toInt().coerceAtLeast(0)
            val left = (locationOnScreen[0] + glassBounds.left).roundToInt() - padding
            val top = (locationOnScreen[1] + glassBounds.top).roundToInt() - padding
            val right = (locationOnScreen[0] + glassBounds.right).roundToInt() + padding
            val bottom = (locationOnScreen[1] + glassBounds.bottom).roundToInt() + padding
            PanelBackdropSource.obtain(
                mode,
                intArrayOf(left, top, right - left, bottom - top),
            )
        } else {
            PanelBackdropFrame(mode, null, null)
        }
        PanelBackdropRenderer.draw(
            canvas = canvas,
            bounds = glassBounds,
            frame = frame,
            wallpaperCrop = { region -> PanelBackdropSource.crop(region) },
            cornerRadiusPx = dp(layout.glassCornerRadiusDp),
            density = density,
        )
    }

    private fun drawContent(canvas: Canvas, panel: PanelContent, alpha: Float) {
        val quality = panel.quality
        if (quality != null) {
            drawQuality(canvas, panel, quality, alpha)
            return
        }
        drawRow(canvas, panel, alpha)
        if (controlPanelHasScale(panel.key, panel.progress)) {
            drawScale(canvas, panel.progress, alpha)
        }
    }

    private fun drawQuality(
        canvas: Canvas,
        panel: PanelContent,
        quality: QualityPanelUi,
        alpha: Float,
    ) {
        val textX = dp(layout.textLeftDp)
        val maxTextWidth = (width - textX - dp(layout.rightPaddingDp)).coerceAtLeast(1f)
        drawFitted(
            canvas,
            panel.title,
            titlePaint,
            titleBasePx,
            TITLE_ALPHA,
            textX,
            dp(layout.titleBaselineDp),
            maxTextWidth,
            alpha,
        )
        drawQualityScale(
            canvas = canvas,
            label = "Разрешение",
            value = quality.resolutionLabel,
            progress = quality.resolutionProgress,
            y = dp(layout.scaleYdp),
            active = quality.focused == QualityScale.RESOLUTION,
            alpha = alpha,
            textX = textX,
            maxTextWidth = maxTextWidth,
        )
        drawQualityScale(
            canvas = canvas,
            label = "Размытие",
            value = quality.blurLabel,
            progress = quality.blurProgress,
            y = dp(layout.secondScaleYdp),
            active = quality.focused == QualityScale.BLUR,
            alpha = alpha,
            textX = textX,
            maxTextWidth = maxTextWidth,
        )
    }

    private fun drawQualityScale(
        canvas: Canvas,
        label: String,
        value: String,
        progress: Float,
        y: Float,
        active: Boolean,
        alpha: Float,
        textX: Float,
        maxTextWidth: Float,
    ) {
        val emphasis = if (active) 1f else QUALITY_INACTIVE_EMPHASIS
        val textAlpha = if (active) QUALITY_ACTIVE_ALPHA else QUALITY_INACTIVE_ALPHA
        val baseline = y - dp(layout.qualityLabelBaselineOffsetDp)
        val labelPaint = if (active) qualityValuePaint else qualityLabelPaint
        drawFitted(
            canvas,
            label,
            labelPaint,
            qualityTextBasePx,
            textAlpha,
            textX,
            baseline,
            maxTextWidth,
            alpha,
        )
        val valueX = textX + labelPaint.measureText(label) + dp(12f)
        drawFitted(
            canvas,
            value,
            qualityValuePaint,
            qualityTextBasePx,
            textAlpha,
            valueX,
            baseline,
            (textX + maxTextWidth - valueX).coerceAtLeast(1f),
            alpha,
        )
        drawScaleAt(canvas, progress, alpha, y, emphasis)
    }

    private fun drawRow(canvas: Canvas, panel: PanelContent, alpha: Float) {
        val textX = dp(layout.textLeftDp)
        val maxTextWidth = (width - textX - dp(layout.rightPaddingDp)).coerceAtLeast(1f)
        drawFitted(
            canvas,
            panel.title,
            titlePaint,
            titleBasePx,
            TITLE_ALPHA,
            textX,
            dp(layout.titleBaselineDp),
            maxTextWidth,
            alpha,
        )
        drawFitted(
            canvas,
            panel.value,
            valuePaint,
            valueBasePx,
            VALUE_ALPHA,
            textX,
            dp(layout.valueBaselineDp),
            maxTextWidth,
            alpha,
        )
        val hintText = panel.hint
        if (!hintText.isNullOrBlank()) {
            drawFitted(
                canvas,
                hintText,
                hintPaint,
                hintBasePx,
                HINT_ALPHA,
                textX,
                dp(layout.hintBaselineDp),
                maxTextWidth,
                alpha,
            )
        }
    }

    private fun drawFitted(
        canvas: Canvas,
        text: String,
        paint: TextPaint,
        baseSizePx: Float,
        baseAlpha: Int,
        x: Float,
        baseline: Float,
        maxWidth: Float,
        alpha: Float,
    ) {
        if (text.isEmpty() || alpha <= 0f) return
        paint.textSize = baseSizePx
        val fittedScale = fitTextScale(paint.measureText(text), maxWidth)
        paint.textSize = baseSizePx * fittedScale
        paint.alpha = (baseAlpha * alpha).roundToInt().coerceIn(0, 255)
        paint.setShadowLayer(
            shadowRadiusPx,
            0f,
            shadowDyPx,
            Color.argb((SHADOW_ALPHA * alpha).roundToInt().coerceIn(0, 255), 0, 0, 0),
        )
        val fitted = TextUtils.ellipsize(text, paint, maxWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(fitted, x, baseline, paint)
    }

    private fun drawScale(canvas: Canvas, progress: Float?, alpha: Float) {
        drawScaleAt(canvas, progress, alpha, dp(layout.scaleYdp), 1f)
    }

    private fun drawScaleAt(
        canvas: Canvas,
        progress: Float?,
        alpha: Float,
        y: Float,
        emphasis: Float,
    ) {
        if (alpha <= 0f) return
        val level = alpha * emphasis
        trackPaint.alpha = (TRACK_ALPHA * level).roundToInt().coerceIn(0, 255)
        trackShadowPaint.alpha = (TRACK_SHADOW_ALPHA * level).roundToInt().coerceIn(0, 255)
        fillPaint.alpha = (VALUE_ALPHA * level).roundToInt().coerceIn(0, 255)
        arrowPaint.alpha = (ARROW_ALPHA * level).roundToInt().coerceIn(0, 255)
        arrowShadowPaint.alpha = (ARROW_SHADOW_ALPHA * level).roundToInt().coerceIn(0, 255)

        val left = dp(layout.scaleLeftDp)
        val right = width - dp(layout.rightPaddingDp)
        val arrowLeftX = left + dp(8f)
        val arrowRightX = right - dp(8f)
        val trackLeft = left + dp(24f)
        val trackRight = right - dp(24f)
        val shaft = dp(9f)
        val head = dp(layout.scaleArrowHeadDp)
        val shadowDy = dp(layout.scaleArrowShadowDyDp)

        canvas.drawLine(trackLeft, y + shadowDy, trackRight, y + shadowDy, trackShadowPaint)
        drawArrows(canvas, arrowLeftX, arrowRightX, y + shadowDy, shaft, head, arrowShadowPaint)
        canvas.drawLine(trackLeft, y, trackRight, y, trackPaint)
        if (progress != null) {
            val fillRight = trackLeft + (trackRight - trackLeft) * progress
            if (fillRight > trackLeft) {
                canvas.drawLine(trackLeft, y, fillRight, y, fillPaint)
            }
        }
        drawArrows(canvas, arrowLeftX, arrowRightX, y, shaft, head, arrowPaint)
    }

    private fun drawArrows(
        canvas: Canvas,
        leftX: Float,
        rightX: Float,
        y: Float,
        shaft: Float,
        head: Float,
        paint: Paint,
    ) {
        drawArrow(canvas, leftX, y, -1f, shaft, head, paint)
        drawArrow(canvas, rightX, y, 1f, shaft, head, paint)
    }

    private fun drawArrow(canvas: Canvas, centerX: Float, y: Float, direction: Float, shaft: Float, head: Float, paint: Paint) {
        val half = shaft / 2f
        val tipX = centerX + direction * half
        val tailX = centerX - direction * half
        canvas.drawLine(tailX, y, tipX, y, paint)
        canvas.drawLine(tipX, y, tipX - direction * head, y - head, paint)
        canvas.drawLine(tipX, y, tipX - direction * head, y + head, paint)
    }

    private fun animateToTarget() {
        stopAnimation()
        val from = carousel.position
        val to = carousel.targetIndex.toFloat()
        if (from == to || !ValueAnimator.areAnimatorsEnabled() || !isAttachedToWindow) {
            carousel.setPositionForFrame(to)
            outgoingContent = null
            invalidate()
            return
        }
        val running = ValueAnimator.ofFloat(from, to)
        running.duration = carouselDurationMs(abs(to - from))
        running.interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        running.addUpdateListener { anim ->
            if (animator === running) {
                carousel.setPositionForFrame(anim.animatedValue as Float)
                invalidate()
            }
        }
        running.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator === running) {
                    animator = null
                    carousel.setPositionForFrame(to)
                    outgoingContent = null
                    invalidate()
                }
            }
        })
        animator = running
        running.start()
    }

    private fun stopAnimation() {
        val running = animator ?: return
        animator = null
        running.removeAllUpdateListeners()
        running.removeAllListeners()
        running.cancel()
    }

    private fun dp(value: Float): Float = value * density

    private companion object {
        const val TITLE_ALPHA = 205
        const val VALUE_ALPHA = 255
        const val HINT_ALPHA = 225
        const val SHADOW_ALPHA = 200
        const val TRACK_ALPHA = 92
        const val TRACK_SHADOW_ALPHA = 110
        const val ARROW_ALPHA = 225
        const val ARROW_SHADOW_ALPHA = 120
        const val QUALITY_ACTIVE_ALPHA = 245
        const val QUALITY_INACTIVE_ALPHA = 140
        const val QUALITY_INACTIVE_EMPHASIS = 0.45f
        const val GLASS_BORDER_ALPHA = 105
        val GLASS_TOP_COLOR: Int = Color.argb(96, 36, 44, 58)
        val GLASS_BOTTOM_COLOR: Int = Color.argb(84, 12, 16, 24)
        val GLASS_HIGHLIGHT_COLOR: Int = Color.argb(34, 255, 255, 255)
    }
}
