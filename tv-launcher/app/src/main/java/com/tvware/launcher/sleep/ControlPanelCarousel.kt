package com.tvware.launcher.sleep

import android.view.Gravity
import com.tvware.launcher.data.ControlPanelItem
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val CONTROL_PANEL_ITEM_KEYS: List<String> = ControlPanelItem.entries.map { it.key }

internal const val CONTROL_PANEL_OVERSCAN_FRACTION = 0.05f
internal const val CAROUSEL_VISIBLE_RADIUS = 2
internal const val CAROUSEL_FADE_END_OFFSET = 2.5f
internal const val CAROUSEL_CENTER_SCALE = 1f
internal const val CAROUSEL_NEIGHBOR_SCALE = 0.75f
internal const val CAROUSEL_NEIGHBOR_ALPHA = 0.75f
internal const val CAROUSEL_OUTER_SCALE = 0.5f
internal const val CAROUSEL_OUTER_ALPHA = 0.5f
internal const val CONTROL_PANEL_BLUR_RADIUS_DP = 1.5f
internal const val CAROUSEL_MIN_TEXT_SCALE = 0.72f

internal fun controlPanelIndexForKey(key: String): Int {
    val index = ControlPanelItem.entries.indexOfFirst { it.key == key }
    return if (index >= 0) index else 0
}

internal fun controlPanelHasScale(key: String, progress: Float?): Boolean =
    key != "bluetooth" && key != "quality" && progress != null

internal data class CarouselSlot(
    val itemIndex: Int,
    val offset: Float,
    val scale: Float,
    val alpha: Float,
    val blur: Float,
) {
    val sharpness: Float get() = 1f - blur
}

internal fun computeCarouselSlots(
    position: Float,
    count: Int = CONTROL_PANEL_ITEM_KEYS.size,
): List<CarouselSlot> {
    if (count <= 0 || !position.isFinite()) return emptyList()
    val half = count / 2f
    val nearest = ArrayList<Pair<Int, Float>>(count)
    for (item in 0 until count) {
        val raw = (item - position) % count
        val normalized = if (raw < 0f) raw + count else raw
        val signed = if (normalized >= half) normalized - count else normalized
        val offset = if (signed == 0f) 0f else signed
        if (abs(offset) < CAROUSEL_FADE_END_OFFSET) nearest.add(item to offset)
    }
    val visible = nearest
        .sortedBy { abs(it.second) }
        .take(CAROUSEL_VISIBLE_RADIUS * 2 + 1)
    val maxOffset = CAROUSEL_VISIBLE_RADIUS.toFloat()
    val slots = ArrayList<CarouselSlot>(visible.size)
    for ((item, offset) in visible) {
        val distance = abs(offset)
        val scale: Float
        val alpha: Float
        val blur: Float
        if (distance <= 1f) {
            val inward = smoothStep(distance)
            scale = lerp(CAROUSEL_CENTER_SCALE, CAROUSEL_NEIGHBOR_SCALE, inward)
            alpha = lerp(1f, CAROUSEL_NEIGHBOR_ALPHA, inward)
            blur = 0f
        } else if (distance <= CAROUSEL_VISIBLE_RADIUS) {
            val outward = smoothStep(distance - 1f)
            scale = lerp(CAROUSEL_NEIGHBOR_SCALE, CAROUSEL_OUTER_SCALE, outward)
            alpha = lerp(CAROUSEL_NEIGHBOR_ALPHA, CAROUSEL_OUTER_ALPHA, outward)
            blur = outward
        } else {
            val fade = smoothStep(
                (distance - CAROUSEL_VISIBLE_RADIUS) /
                    (CAROUSEL_FADE_END_OFFSET - CAROUSEL_VISIBLE_RADIUS),
            )
            scale = CAROUSEL_OUTER_SCALE
            alpha = lerp(CAROUSEL_OUTER_ALPHA, 0f, fade)
            blur = 1f
        }
        slots.add(
            CarouselSlot(
                itemIndex = item,
                offset = offset.coerceIn(-maxOffset, maxOffset),
                scale = scale,
                alpha = alpha,
                blur = blur,
            ),
        )
    }
    slots.sortByDescending { abs(it.offset) }
    return slots
}

internal class ControlPanelCarousel(
    private val count: Int = CONTROL_PANEL_ITEM_KEYS.size,
) {
    var position: Float = 0f
        private set
    var targetIndex: Int = 0
        private set
    var initialized: Boolean = false
        private set

    val selectedIndex: Int
        get() = Math.floorMod(targetIndex, count)

    fun snapTo(index: Int) {
        val normalized = Math.floorMod(index, count)
        position = normalized.toFloat()
        targetIndex = normalized
        initialized = true
    }

    /** Returns true only when the selected item changes; keeps [position] continuous. */
    fun select(index: Int): Boolean {
        if (!initialized) {
            snapTo(index)
            return false
        }
        val normalized = Math.floorMod(index, count)
        var delta = Math.floorMod(normalized - selectedIndex, count)
        if (delta > count / 2) delta -= count
        if (delta == 0) return false
        targetIndex += delta
        return true
    }

    fun setPositionForFrame(value: Float) {
        position = value
    }
}

internal const val CAROUSEL_DURATION_PER_SLOT_MS = 220L
internal const val CAROUSEL_MIN_DURATION_MS = 110L
internal const val CAROUSEL_MAX_DURATION_MS = 420L

internal fun carouselDurationMs(distanceSlots: Float): Long {
    if (distanceSlots <= 0f || !distanceSlots.isFinite()) return 0L
    return (distanceSlots * CAROUSEL_DURATION_PER_SLOT_MS)
        .roundToInt()
        .toLong()
        .coerceIn(CAROUSEL_MIN_DURATION_MS, CAROUSEL_MAX_DURATION_MS)
}

/** New text/scale alpha: hidden while the item is a full slot away, visible at rest. */
internal fun controlPanelContentAlpha(distanceToTargetSlots: Float): Float {
    val progress = (1f - distanceToTargetSlots).coerceIn(0f, 1f)
    return smoothStep(((progress - 0.15f) / 0.85f).coerceIn(0f, 1f))
}

/** Outgoing text/scale alpha: fades out early so old and new lines do not linger together. */
internal fun controlPanelOutgoingAlpha(distanceToTargetSlots: Float): Float {
    val progress = (1f - distanceToTargetSlots).coerceIn(0f, 1f)
    return 1f - smoothStep((progress / 0.35f).coerceIn(0f, 1f))
}

internal data class ControlPanelLayout(
    val widthDp: Int = 360,
    val heightDp: Int = 300,
    val centerYdp: Float = 150f,
    val slotSpacingDp: Float = 54f,
    val iconSizeDp: Float = 44f,
    val iconLeftDp: Float = 17f,
    val textLeftDp: Float = 72f,
    val rightPaddingDp: Float = 14f,
    val scaleYdp: Float = 212f,
    val scaleSpacingDp: Float = 38f,
    val scaleArrowHeadDp: Float = 3.8f,
    val scaleArrowShadowDyDp: Float = 1.2f,
    val qualityLabelBaselineOffsetDp: Float = 13f,
    val qualityLabelAscentDp: Float = 14f,
    val qualityMinGapDp: Float = 2f,
    val qualityBottomMarginDp: Float = 8f,
    val blurredPaddingDp: Float = 8f,
    val blurRadiusDp: Float = CONTROL_PANEL_BLUR_RADIUS_DP,
    val glassCornerRadiusDp: Float = 28f,
    val glassBorderDp: Float = 1f,
) {
    val iconCenterXdp: Float get() = iconLeftDp + iconSizeDp / 2f
    val maxTextWidthDp: Float get() = widthDp - textLeftDp - rightPaddingDp
    val scaleLeftDp: Float get() = textLeftDp
    val scaleRightDp: Float get() = widthDp - rightPaddingDp
    val secondScaleYdp: Float get() = scaleYdp + scaleSpacingDp
    val titleBaselineDp: Float get() = centerYdp - 32f
    val valueBaselineDp: Float get() = centerYdp + 2f
    val hintBaselineDp: Float get() = centerYdp + 32f

    fun iconCenterYdp(offset: Float): Float = centerYdp + offset * slotSpacingDp
}

internal fun controlPanelBlurRadiusDp(slotBlur: Float): Float =
    slotBlur.coerceIn(0f, 1f) * CONTROL_PANEL_BLUR_RADIUS_DP

internal fun controlPanelVerticalGravity(): Int = Gravity.START or Gravity.CENTER_VERTICAL

internal fun fitTextScale(
    measuredWidth: Float,
    maxWidth: Float,
    minScale: Float = CAROUSEL_MIN_TEXT_SCALE,
): Float {
    if (measuredWidth <= 0f || maxWidth <= 0f || !measuredWidth.isFinite() || !maxWidth.isFinite()) {
        return 1f
    }
    if (measuredWidth <= maxWidth) return 1f
    return (maxWidth / measuredWidth).coerceIn(minScale, 1f)
}

internal data class ControlPanelOverlayOffset(val xPx: Int)

internal fun controlPanelOverlayOffsetPx(
    screenWidthPx: Int,
    insetLeftPx: Int = 0,
): ControlPanelOverlayOffset {
    val safeWidth = screenWidthPx.coerceAtLeast(0)
    val overscanX = ceil(safeWidth * CONTROL_PANEL_OVERSCAN_FRACTION).toInt()
    val x = maxOf(overscanX, insetLeftPx.coerceAtLeast(0))
    return ControlPanelOverlayOffset(x)
}

private fun lerp(start: Float, end: Float, fraction: Float): Float =
    start + (end - start) * fraction.coerceIn(0f, 1f)

private fun smoothStep(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
