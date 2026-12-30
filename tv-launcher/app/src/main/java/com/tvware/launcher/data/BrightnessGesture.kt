package com.tvware.launcher.data

import androidx.compose.runtime.Immutable

internal const val BRIGHTNESS_STEP_INTERVAL_MS = 50L
internal const val BRIGHTNESS_REPEAT_START_DELAY_MS = 400L
internal const val BRIGHTNESS_MIN_PERCENT = 15
internal const val BRIGHTNESS_MAX_PERCENT = 100
internal const val BRIGHTNESS_INDICATOR_HIDE_MS = 1_500L
internal const val BRIGHTNESS_KEY_DEBOUNCE_MS = 40L
internal const val BRIGHTNESS_CAPTURE_TIMEOUT_MS = 12_000L

internal const val BRIGHTNESS_VOLUME_UP_KEYCODE = 24
internal const val BRIGHTNESS_VOLUME_DOWN_KEYCODE = 25
private const val NO_KEY_TIME_MS = -1_000_000_000_000L

internal fun isBrightnessRockerKeyCode(keyCode: Int): Boolean =
    keyCode == BRIGHTNESS_VOLUME_UP_KEYCODE || keyCode == BRIGHTNESS_VOLUME_DOWN_KEYCODE

/** Black overlay opacity for a brightness percentage: 100% -> 0, 15% -> 0.85. */
internal fun brightnessOverlayAlpha(percent: Int): Float =
    (BRIGHTNESS_MAX_PERCENT - percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)) / 100f

internal enum class VolumeKeyDecision {
    IGNORE,
    CONSUME,
}

@Immutable
data class BrightnessGestureUiState(
    val enabled: Boolean = true,
    val brightnessPercent: Int = BRIGHTNESS_MAX_PERCENT,
    val holding: Boolean = false,
    val indicatorVisible: Boolean = false,
    val diagnosticVolumeEvents: Int = 0,
    val diagnosticBrightnessEvents: Int = 0,
    val diagnosticVolumePassedEvents: Int = 0,
    val diagnosticSystemMuted: Boolean = false,
)

/**
 * Pure volume-rocker brightness state machine. It never handles MUTE and never changes audio.
 *
 * - Unmuted or option disabled: everything is IGNORED so the system handles volume normally.
 * - Muted and enabled: a fresh VOLUME_UP/DOWN DOWN is captured, changes brightness by +/-1 pp,
 *   and auto-repeats smoothly after [BRIGHTNESS_REPEAT_START_DELAY_MS] via [onRepeatTick].
 * - Captured key repeats/UP tails are consumed until UP even if the mute state changes.
 * - A state change to unmuted stops auto-repeat via [stopRepeating] but keeps brightness.
 * - Lost UP is bounded by [BRIGHTNESS_CAPTURE_TIMEOUT_MS]; short contact bounce is debounced.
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
    var indicatorVisible: Boolean = false
        private set
    var indicatorHideAtMs: Long = 0L
        private set
    var activeVolumeKey: Int? = null
        private set
    var repeatStartAtMs: Long = 0L
        private set

    private val capturedVolumes = HashMap<Int, Long>(2)
    private val lastVolumeUpAtMs = HashMap<Int, Long>(2)

    val isRepeating: Boolean
        get() = activeVolumeKey != null

    fun isCaptured(keyCode: Int): Boolean = capturedVolumes.containsKey(keyCode)

    fun nextCaptureTimeoutAtMs(): Long {
        var earliest = Long.MAX_VALUE
        for (capturedAt in capturedVolumes.values) {
            if (capturedAt < earliest) earliest = capturedAt
        }
        return if (earliest == Long.MAX_VALUE) 0L else earliest + BRIGHTNESS_CAPTURE_TIMEOUT_MS
    }

    fun canStepNext(): Boolean {
        val key = activeVolumeKey ?: return false
        return if (key == BRIGHTNESS_VOLUME_UP_KEYCODE) {
            brightnessPercent < BRIGHTNESS_MAX_PERCENT
        } else {
            brightnessPercent > BRIGHTNESS_MIN_PERCENT
        }
    }

    private fun stopActive() {
        activeVolumeKey = null
        repeatStartAtMs = 0L
    }

    private fun pruneCaptured(nowMs: Long): Boolean {
        if (capturedVolumes.isEmpty()) return false
        var changed = false
        val iterator = capturedVolumes.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value > BRIGHTNESS_CAPTURE_TIMEOUT_MS) {
                val wasActive = activeVolumeKey == entry.key
                if (wasActive) stopActive()
                iterator.remove()
                changed = true
                if (wasActive && indicatorVisible) {
                    indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
                }
            }
        }
        return changed
    }

    private fun showIndicator(nowMs: Long) {
        indicatorVisible = true
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
    }

    private fun applyStep(keyCode: Int, nowMs: Long) {
        val direction = if (keyCode == BRIGHTNESS_VOLUME_UP_KEYCODE) 1 else -1
        brightnessPercent = (brightnessPercent + direction).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        showIndicator(nowMs)
    }

    fun onVolumeDown(
        keyCode: Int,
        nowMs: Long,
        repeatCount: Int,
        systemMuted: Boolean,
    ): VolumeKeyDecision {
        if (!enabled || !isBrightnessRockerKeyCode(keyCode)) return VolumeKeyDecision.IGNORE
        pruneCaptured(nowMs)
        val capturedAt = capturedVolumes[keyCode]
        if (capturedAt != null) {
            if (repeatCount > 0) return VolumeKeyDecision.CONSUME
            if (nowMs - capturedAt <= BRIGHTNESS_KEY_DEBOUNCE_MS) return VolumeKeyDecision.CONSUME
            // Lost UP: drop the stale capture and treat this fresh DOWN as a new press.
            capturedVolumes.remove(keyCode)
            if (activeVolumeKey == keyCode) stopActive()
        }
        if (!systemMuted || repeatCount > 0) return VolumeKeyDecision.IGNORE
        val lastUp = lastVolumeUpAtMs[keyCode] ?: NO_KEY_TIME_MS
        capturedVolumes[keyCode] = nowMs
        if (nowMs - lastUp < BRIGHTNESS_KEY_DEBOUNCE_MS) {
            // Contact bounce right after UP: consume the edge without stepping or repeating.
            return VolumeKeyDecision.CONSUME
        }
        activeVolumeKey = keyCode
        applyStep(keyCode, nowMs)
        repeatStartAtMs = nowMs + BRIGHTNESS_REPEAT_START_DELAY_MS
        return VolumeKeyDecision.CONSUME
    }

    fun onVolumeUp(keyCode: Int, nowMs: Long): VolumeKeyDecision {
        if (!enabled || !isBrightnessRockerKeyCode(keyCode)) return VolumeKeyDecision.IGNORE
        pruneCaptured(nowMs)
        if (capturedVolumes.remove(keyCode) != null) {
            stopActive()
            lastVolumeUpAtMs[keyCode] = nowMs
            if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return VolumeKeyDecision.CONSUME
        }
        val lastUp = lastVolumeUpAtMs[keyCode] ?: NO_KEY_TIME_MS
        if (nowMs - lastUp < BRIGHTNESS_KEY_DEBOUNCE_MS) return VolumeKeyDecision.CONSUME
        return VolumeKeyDecision.IGNORE
    }

    /** One smooth auto-repeat step for the active captured rocker direction. */
    fun onRepeatTick(nowMs: Long): Boolean {
        if (!enabled) return false
        if (nowMs < repeatStartAtMs) return false
        val key = activeVolumeKey ?: return false
        val direction = if (key == BRIGHTNESS_VOLUME_UP_KEYCODE) 1 else -1
        val next = (brightnessPercent + direction).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        showIndicator(nowMs)
        if (next == brightnessPercent) return false
        brightnessPercent = next
        return true
    }

    /** Stop auto-repeat on unmute/release without leaking rocker tails or changing brightness. */
    fun stopRepeating(nowMs: Long) {
        if (activeVolumeKey == null) return
        stopActive()
        if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
    }

    /** Direct remote/settings brightness control; works regardless of mute or auto-gesture option. */
    fun adjustBrightness(delta: Int, nowMs: Long): Int {
        brightnessPercent = (brightnessPercent + delta).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        showIndicator(nowMs)
        return brightnessPercent
    }

    fun onCaptureTimeout(nowMs: Long): Boolean {
        if (!enabled) return false
        return pruneCaptured(nowMs)
    }

    fun onIndicatorTimeout(nowMs: Long): Boolean {
        if (!indicatorVisible || isRepeating) return false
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
        resetState(nowMs, showIndicator)
    }

    fun onServiceDisconnected(nowMs: Long) {
        resetState(nowMs, showIndicator = false)
    }

    private fun resetState(nowMs: Long, showIndicator: Boolean) {
        stopActive()
        capturedVolumes.clear()
        lastVolumeUpAtMs.clear()
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    fun toUi(): BrightnessGestureUiState = BrightnessGestureUiState(
        enabled = enabled,
        brightnessPercent = brightnessPercent,
        holding = capturedVolumes.isNotEmpty(),
        indicatorVisible = indicatorVisible,
    )
}
