package com.tvware.launcher.sleep

import com.tvware.launcher.data.ControlPanelItem
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val CONTROL_PANEL_ITEM_KEYS: List<String> = ControlPanelItem.entries.map { it.key }

internal const val CONTROL_PANEL_OVERSCAN_FRACTION = 0.05f
internal const val CAROUSEL_MAX_VISIBLE_OFFSET = 1.22f
internal const val CAROUSEL_NEIGHBOR_SCALE = 0.58f
internal const val CAROUSEL_NEIGHBOR_ALPHA = 0.42f
internal const val CAROUSEL_MIN_TEXT_SCALE = 0.72f

internal fun controlPanelIndexForKey(key: String): Int {
    val index = ControlPanelItem.entries.indexOfFirst { it.key == key }
    return if (index >= 0) index else 0
}

internal fun controlPanelHasScale(key: String, progress: Float?): Boolean =
    key != "bluetooth" && progress != null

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
    val slots = ArrayList<CarouselSlot>(3)
    val half = count / 2f
    for (item in 0 until count) {
        val raw = (item - position) % count
        val normalized = if (raw < 0f) raw + count else raw
        val offset = if (normalized >= half) normalized - count else normalized
        val distance = abs(offset)
        if (distance > CAROUSEL_MAX_VISIBLE_OFFSET) continue
        val inside = distance <= 1f
        val scale = if (inside) {
            lerp(1f, CAROUSEL_NEIGHBOR_SCALE, smoothStep(distance))
        } else {
            lerp(
                CAROUSEL_NEIGHBOR_SCALE,
                0.50f,
                smoothStep((distance - 1f) / (CAROUSEL_MAX_VISIBLE_OFFSET - 1f)),
            )
        }
        val alpha = if (inside) {
            lerp(1f, CAROUSEL_NEIGHBOR_ALPHA, smoothStep(distance))
        } else {
            lerp(
                CAROUSEL_NEIGHBOR_ALPHA,
                0f,
                smoothStep((distance - 1f) / (CAROUSEL_MAX_VISIBLE_OFFSET - 1f)),
            )
        }
        slots.add(
            CarouselSlot(
                itemIndex = item,
                offset = offset,
                scale = scale,
                alpha = alpha,
                blur = if (inside) smoothStep(distance) else 1f,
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
    val heightDp: Int = 204,
    val centerYdp: Float = 102f,
    val slotSpacingDp: Float = 64f,
    val iconSizeDp: Float = 44f,
    val iconLeftDp: Float = 17f,
    val textLeftDp: Float = 72f,
    val rightPaddingDp: Float = 14f,
    val scaleYdp: Float = 139f,
    val blurredPaddingDp: Float = 16f,
    val blurRadiusDp: Float = 6f,
) {
    val iconCenterXdp: Float get() = iconLeftDp + iconSizeDp / 2f
    val maxTextWidthDp: Float get() = widthDp - textLeftDp - rightPaddingDp
    val scaleLeftDp: Float get() = iconLeftDp
    val scaleRightDp: Float get() = widthDp - rightPaddingDp
    val titleBaselineDp: Float get() = centerYdp - 8f
    val valueBaselineDp: Float get() = centerYdp + 24f
    val hintBaselineDp: Float get() = centerYdp + 56f

    fun iconCenterYdp(offset: Float): Float = centerYdp + offset * slotSpacingDp
}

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

internal data class ControlPanelOverlayOffset(val xPx: Int, val yPx: Int)

internal fun controlPanelOverlayOffsetPx(
    screenWidthPx: Int,
    screenHeightPx: Int,
    insetLeftPx: Int = 0,
    insetBottomPx: Int = 0,
): ControlPanelOverlayOffset {
    val safeWidth = screenWidthPx.coerceAtLeast(0)
    val safeHeight = screenHeightPx.coerceAtLeast(0)
    val overscanX = ceil(safeWidth * CONTROL_PANEL_OVERSCAN_FRACTION).toInt()
    val overscanY = ceil(safeHeight * CONTROL_PANEL_OVERSCAN_FRACTION).toInt()
    val x = maxOf(overscanX, insetLeftPx.coerceAtLeast(0))
    val y = maxOf(overscanY, insetBottomPx.coerceAtLeast(0))
    return ControlPanelOverlayOffset(x, y)
}

private fun lerp(start: Float, end: Float, fraction: Float): Float =
    start + (end - start) * fraction.coerceIn(0f, 1f)

private fun smoothStep(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
