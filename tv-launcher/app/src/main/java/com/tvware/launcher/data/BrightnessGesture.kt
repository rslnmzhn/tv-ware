package com.tvware.launcher.data

import androidx.compose.runtime.Immutable

internal const val BRIGHTNESS_HOLD_THRESHOLD_MS = 550L
internal const val BRIGHTNESS_STEP_INTERVAL_MS = 50L
internal const val BRIGHTNESS_MIN_PERCENT = 15
internal const val BRIGHTNESS_MAX_PERCENT = 100
internal const val BRIGHTNESS_MAX_HOLD_MS = 12_000L
internal const val BRIGHTNESS_INDICATOR_HIDE_MS = 1_500L
internal const val BRIGHTNESS_MUTE_KEYCODE = 164

internal fun isBrightnessGestureKeyCode(keyCode: Int): Boolean =
    keyCode == BRIGHTNESS_MUTE_KEYCODE

/** Black overlay opacity for a brightness percentage: 100% -> 0, 15% -> 0.85. */
internal fun brightnessOverlayAlpha(percent: Int): Float =
    (BRIGHTNESS_MAX_PERCENT - percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)) / 100f

internal enum class MuteKeyDecision {
    IGNORE,
    CONSUME,
    SHORT_MUTE,
}

@Immutable
data class BrightnessGestureUiState(
    val enabled: Boolean = true,
    val brightnessPercent: Int = BRIGHTNESS_MAX_PERCENT,
    val holding: Boolean = false,
    val indicatorVisible: Boolean = false,
)

/**
 * Pure MUTE-hold state machine. Short press reports SHORT_MUTE exactly once; holding past
 * the threshold dims 1 percentage point per step (50 ms) down to a safe lower bound. All
 * timing and audio/overlay side effects are owned by the controller/service.
 */
internal class BrightnessGestureEngine(
    initialEnabled: Boolean = true,
    initialBrightnessPercent: Int = BRIGHTNESS_MAX_PERCENT,
) {
    var enabled: Boolean = initialEnabled
        private set
    var brightnessPercent: Int = initialBrightnessPercent.coerceIn(
        BRIGHTNESS_MIN_PERCENT,
        BRIGHTNESS_MAX_PERCENT,
    )
        private set
    var pendingShortPress: Boolean = false
        private set
    var dimming: Boolean = false
        private set
    var awaitingLostKeyUp: Boolean = false
        private set
    var indicatorVisible: Boolean = false
        private set
    var downTime: Long = 0L
        private set
    var downAtMs: Long = 0L
        private set
    var nextStepAtMs: Long = 0L
        private set
    var maxHoldAtMs: Long = 0L
        private set
    var indicatorHideAtMs: Long = 0L
        private set

    private fun clearTracking() {
        pendingShortPress = false
        dimming = false
        awaitingLostKeyUp = false
        nextStepAtMs = 0L
        maxHoldAtMs = 0L
    }

    fun onKeyDown(nowMs: Long, eventDownTime: Long, repeatCount: Int): MuteKeyDecision {
        if (!enabled) return MuteKeyDecision.IGNORE
        if (repeatCount > 0) {
            return if (pendingShortPress || dimming || awaitingLostKeyUp) {
                MuteKeyDecision.CONSUME
            } else {
                MuteKeyDecision.IGNORE
            }
        }
        if (pendingShortPress || dimming) return MuteKeyDecision.CONSUME
        awaitingLostKeyUp = false
        pendingShortPress = true
        dimming = false
        downTime = eventDownTime
        downAtMs = nowMs
        nextStepAtMs = 0L
        maxHoldAtMs = nowMs + BRIGHTNESS_MAX_HOLD_MS
        return MuteKeyDecision.CONSUME
    }

    fun onHoldThreshold(nowMs: Long): Boolean {
        if (!enabled || !pendingShortPress || dimming) return false
        if (nowMs - downAtMs < BRIGHTNESS_HOLD_THRESHOLD_MS) return false
        beginLongPress(nowMs)
        return true
    }

    private fun beginLongPress(nowMs: Long) {
        pendingShortPress = false
        dimming = true
        awaitingLostKeyUp = false
        indicatorVisible = true
        indicatorHideAtMs = 0L
        stepOnce(nowMs)
        nextStepAtMs = nowMs + BRIGHTNESS_STEP_INTERVAL_MS
    }

    private fun stepOnce(nowMs: Long) {
        if (brightnessPercent > BRIGHTNESS_MIN_PERCENT) brightnessPercent -= 1
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
    }

    fun onStepTick(nowMs: Long): Boolean {
        if (!enabled || !dimming) return false
        if (nowMs < nextStepAtMs) return false
        if (brightnessPercent <= BRIGHTNESS_MIN_PERCENT) return false
        val elapsed = nowMs - nextStepAtMs
        val steps = (elapsed / BRIGHTNESS_STEP_INTERVAL_MS + 1).toInt().coerceAtLeast(1)
        brightnessPercent = (brightnessPercent - steps).coerceAtLeast(BRIGHTNESS_MIN_PERCENT)
        nextStepAtMs += steps * BRIGHTNESS_STEP_INTERVAL_MS
        indicatorVisible = true
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
        return true
    }

    fun onKeyUp(nowMs: Long): MuteKeyDecision {
        if (!enabled) return MuteKeyDecision.IGNORE
        if (awaitingLostKeyUp) {
            awaitingLostKeyUp = false
            indicatorVisible = true
            indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return MuteKeyDecision.CONSUME
        }
        if (dimming) {
            dimming = false
            indicatorVisible = true
            indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return MuteKeyDecision.CONSUME
        }
        if (pendingShortPress) {
            pendingShortPress = false
            if (nowMs - downAtMs >= BRIGHTNESS_HOLD_THRESHOLD_MS) {
                // Released at/after the threshold before the delayed callback ran.
                beginLongPress(nowMs)
                dimming = false
                indicatorVisible = true
                indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
                return MuteKeyDecision.CONSUME
            }
            return MuteKeyDecision.SHORT_MUTE
        }
        return MuteKeyDecision.IGNORE
    }

    /** Lost-keyup protection: stop dimming after a bounded hold and consume until real UP. */
    fun onMaxHold(nowMs: Long): Boolean {
        if (!enabled) return false
        if (!dimming && !pendingShortPress) return false
        pendingShortPress = false
        dimming = false
        awaitingLostKeyUp = true
        indicatorVisible = true
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
        nextStepAtMs = 0L
        return true
    }

    fun onIndicatorTimeout(nowMs: Long): Boolean {
        if (!indicatorVisible || dimming) return false
        if (nowMs < indicatorHideAtMs) return false
        indicatorVisible = false
        return true
    }

    fun setEnabled(enabled: Boolean, nowMs: Long) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        if (!enabled) resetState(nowMs, showIndicator = false)
    }

    fun resetToFull(nowMs: Long, showIndicator: Boolean = true) {
        clearTracking()
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    fun onServiceDisconnected(nowMs: Long) {
        resetState(nowMs, showIndicator = false)
    }

    private fun resetState(nowMs: Long, showIndicator: Boolean) {
        clearTracking()
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        downTime = 0L
        downAtMs = nowMs
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    fun toUi(): BrightnessGestureUiState = BrightnessGestureUiState(
        enabled = enabled,
        brightnessPercent = brightnessPercent,
        holding = pendingShortPress || dimming,
        indicatorVisible = indicatorVisible,
    )
}
