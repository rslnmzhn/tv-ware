package com.tvware.launcher.data

import androidx.compose.runtime.Immutable

internal const val BRIGHTNESS_HOLD_THRESHOLD_MS = 550L
internal const val BRIGHTNESS_STEP_INTERVAL_MS = 50L
internal const val BRIGHTNESS_REPEAT_START_DELAY_MS = 400L
internal const val BRIGHTNESS_MIN_PERCENT = 15
internal const val BRIGHTNESS_MAX_PERCENT = 100
internal const val BRIGHTNESS_MAX_HOLD_MS = 12_000L
internal const val BRIGHTNESS_INDICATOR_HIDE_MS = 1_500L
internal const val BRIGHTNESS_KEY_DEBOUNCE_MS = 40L
internal const val BRIGHTNESS_BOUNCE_TIMEOUT_MS = 500L
internal const val BRIGHTNESS_CAPTURE_TIMEOUT_MS = 12_000L

internal const val BRIGHTNESS_MUTE_KEYCODE = 164
internal const val BRIGHTNESS_VOLUME_UP_KEYCODE = 24
internal const val BRIGHTNESS_VOLUME_DOWN_KEYCODE = 25
private const val NO_KEY_TIME_MS = -1_000_000_000_000L

internal fun isBrightnessGestureKeyCode(keyCode: Int): Boolean =
    keyCode == BRIGHTNESS_MUTE_KEYCODE ||
        keyCode == BRIGHTNESS_VOLUME_UP_KEYCODE ||
        keyCode == BRIGHTNESS_VOLUME_DOWN_KEYCODE

internal fun isBrightnessRockerKeyCode(keyCode: Int): Boolean =
    keyCode == BRIGHTNESS_VOLUME_UP_KEYCODE || keyCode == BRIGHTNESS_VOLUME_DOWN_KEYCODE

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
 * Pure MUTE-modifier state machine.
 *
 * - VOLUME_MUTE alone: short (< 550 ms) on release -> SHORT_MUTE once; long -> nothing.
 * - VOLUME_MUTE held as modifier: VOLUME_UP/DOWN change brightness by +/-1 pp per press and
 *   auto-repeat smoothly via [onRepeatTick]; any such combination cancels the pending mute,
 *   never touches volume/mute and consumes rocker events/repeats/UP tails.
 * - Standalone VOLUME_UP/DOWN (modifier not held, key not captured) is IGNORED so it passes
 *   through untouched. Only all other keycodes never reach this engine.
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
    var muteHeld: Boolean = false
        private set
    var combinationUsed: Boolean = false
        private set
    var muteAwaitingLostUp: Boolean = false
        private set
    var indicatorVisible: Boolean = false
        private set
    var indicatorHideAtMs: Long = 0L
        private set
    var muteDownAtMs: Long = 0L
        private set
    var maxHoldAtMs: Long = 0L
        private set
    var repeatStartAtMs: Long = 0L
        private set
    var activeVolumeKey: Int? = null
        private set

    private var muteBounceIgnored = false
    private var muteBounceAtMs = NO_KEY_TIME_MS
    private var lastMuteUpAtMs = NO_KEY_TIME_MS
    private val capturedVolumes = HashMap<Int, Long>(2)
    private val lastVolumeUpAtMs = HashMap<Int, Long>(2)

    val isRepeating: Boolean
        get() = muteHeld && activeVolumeKey != null

    fun canStepNext(): Boolean {
        val key = activeVolumeKey ?: return false
        if (!muteHeld) return false
        return if (key == BRIGHTNESS_VOLUME_UP_KEYCODE) {
            brightnessPercent < BRIGHTNESS_MAX_PERCENT
        } else {
            brightnessPercent > BRIGHTNESS_MIN_PERCENT
        }
    }

    private fun pruneCaptured(nowMs: Long) {
        if (capturedVolumes.isEmpty()) return
        val iterator = capturedVolumes.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value > BRIGHTNESS_CAPTURE_TIMEOUT_MS) {
                if (activeVolumeKey == entry.key) activeVolumeKey = null
                iterator.remove()
            }
        }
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

    fun onMuteDown(nowMs: Long, repeatCount: Int): MuteKeyDecision {
        if (!enabled) return MuteKeyDecision.IGNORE
        pruneCaptured(nowMs)
        if (muteAwaitingLostUp) {
            // Swallow the stale press/retries until its UP arrives.
            return MuteKeyDecision.CONSUME
        }
        if (muteBounceIgnored) {
            if (nowMs - muteBounceAtMs <= BRIGHTNESS_BOUNCE_TIMEOUT_MS) {
                return MuteKeyDecision.CONSUME
            }
            muteBounceIgnored = false
        }
        if (muteHeld) return MuteKeyDecision.CONSUME
        if (repeatCount > 0) return MuteKeyDecision.CONSUME
        if (nowMs - lastMuteUpAtMs < BRIGHTNESS_KEY_DEBOUNCE_MS) {
            muteBounceIgnored = true
            muteBounceAtMs = nowMs
            return MuteKeyDecision.CONSUME
        }
        muteHeld = true
        combinationUsed = false
        muteDownAtMs = nowMs
        maxHoldAtMs = nowMs + BRIGHTNESS_MAX_HOLD_MS
        repeatStartAtMs = 0L
        activeVolumeKey = null
        return MuteKeyDecision.CONSUME
    }

    fun onMuteUp(nowMs: Long): MuteKeyDecision {
        if (!enabled) return MuteKeyDecision.IGNORE
        pruneCaptured(nowMs)
        if (muteAwaitingLostUp) {
            muteAwaitingLostUp = false
            lastMuteUpAtMs = nowMs
            if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return MuteKeyDecision.CONSUME
        }
        if (muteBounceIgnored) {
            muteBounceIgnored = false
            muteBounceAtMs = NO_KEY_TIME_MS
            lastMuteUpAtMs = nowMs
            return MuteKeyDecision.CONSUME
        }
        if (muteHeld) {
            val heldMs = nowMs - muteDownAtMs
            val cancelled = combinationUsed
            muteHeld = false
            combinationUsed = false
            activeVolumeKey = null
            repeatStartAtMs = 0L
            maxHoldAtMs = 0L
            lastMuteUpAtMs = nowMs
            if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return if (!cancelled && heldMs < BRIGHTNESS_HOLD_THRESHOLD_MS) {
                MuteKeyDecision.SHORT_MUTE
            } else {
                MuteKeyDecision.CONSUME
            }
        }
        if (nowMs - lastMuteUpAtMs < BRIGHTNESS_KEY_DEBOUNCE_MS) {
            return MuteKeyDecision.CONSUME
        }
        return MuteKeyDecision.IGNORE
    }

    fun onVolumeDown(keyCode: Int, nowMs: Long, repeatCount: Int): MuteKeyDecision {
        if (!enabled || !isBrightnessRockerKeyCode(keyCode)) return MuteKeyDecision.IGNORE
        pruneCaptured(nowMs)
        val captured = capturedVolumes.containsKey(keyCode)
        if (muteHeld) {
            combinationUsed = true
            if (repeatCount > 0) {
                if (!captured) {
                    // Rocker was already held before MUTE arrived: capture it and start from here.
                    capturedVolumes[keyCode] = nowMs
                    activeVolumeKey = keyCode
                    applyStep(keyCode, nowMs)
                    repeatStartAtMs = nowMs + BRIGHTNESS_REPEAT_START_DELAY_MS
                }
                return MuteKeyDecision.CONSUME
            }
            if (captured) return MuteKeyDecision.CONSUME
            val lastUp = lastVolumeUpAtMs[keyCode] ?: NO_KEY_TIME_MS
            capturedVolumes[keyCode] = nowMs
            if (nowMs - lastUp < BRIGHTNESS_KEY_DEBOUNCE_MS) {
                // Contact bounce right after UP: consume the edge but do not step or repeat.
                return MuteKeyDecision.CONSUME
            }
            activeVolumeKey = keyCode
            applyStep(keyCode, nowMs)
            repeatStartAtMs = nowMs + BRIGHTNESS_REPEAT_START_DELAY_MS
            return MuteKeyDecision.CONSUME
        }
        if (captured) {
            if (repeatCount > 0) return MuteKeyDecision.CONSUME
            // Stale capture after a lost UP: treat this fresh DOWN as a standalone press.
            capturedVolumes.remove(keyCode)
            if (activeVolumeKey == keyCode) activeVolumeKey = null
            return MuteKeyDecision.IGNORE
        }
        return MuteKeyDecision.IGNORE
    }

    fun onVolumeUp(keyCode: Int, nowMs: Long): MuteKeyDecision {
        if (!enabled || !isBrightnessRockerKeyCode(keyCode)) return MuteKeyDecision.IGNORE
        pruneCaptured(nowMs)
        val captured = capturedVolumes.containsKey(keyCode)
        if (muteHeld) {
            combinationUsed = true
            capturedVolumes.remove(keyCode)
            activeVolumeKey = null
            repeatStartAtMs = 0L
            lastVolumeUpAtMs[keyCode] = nowMs
            if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return MuteKeyDecision.CONSUME
        }
        if (captured) {
            capturedVolumes.remove(keyCode)
            activeVolumeKey = null
            repeatStartAtMs = 0L
            lastVolumeUpAtMs[keyCode] = nowMs
            if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
            return MuteKeyDecision.CONSUME
        }
        val lastUp = lastVolumeUpAtMs[keyCode] ?: NO_KEY_TIME_MS
        if (nowMs - lastUp < BRIGHTNESS_KEY_DEBOUNCE_MS) {
            return MuteKeyDecision.CONSUME
        }
        return MuteKeyDecision.IGNORE
    }

    /** One smooth auto-repeat step for the active captured rocker direction. */
    fun onRepeatTick(nowMs: Long): Boolean {
        if (!enabled || !muteHeld) return false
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

    /** Lost-keyup protection: stop the modifier after a bounded hold and swallow until UP. */
    fun onMaxHold(nowMs: Long): Boolean {
        if (!enabled || !muteHeld) return false
        muteHeld = false
        combinationUsed = false
        activeVolumeKey = null
        repeatStartAtMs = 0L
        maxHoldAtMs = 0L
        muteAwaitingLostUp = true
        if (indicatorVisible) indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
        return true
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
        muteHeld = false
        combinationUsed = false
        muteAwaitingLostUp = false
        muteBounceIgnored = false
        muteBounceAtMs = NO_KEY_TIME_MS
        activeVolumeKey = null
        repeatStartAtMs = 0L
        maxHoldAtMs = 0L
        capturedVolumes.clear()
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    fun toUi(): BrightnessGestureUiState = BrightnessGestureUiState(
        enabled = enabled,
        brightnessPercent = brightnessPercent,
        holding = muteHeld || capturedVolumes.isNotEmpty(),
        indicatorVisible = indicatorVisible,
    )
}
