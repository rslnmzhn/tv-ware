package com.tvware.launcher.data

import androidx.compose.runtime.Immutable

internal const val BRIGHTNESS_MIN_PERCENT = 15
internal const val BRIGHTNESS_MAX_PERCENT = 100
internal const val BRIGHTNESS_INDICATOR_HIDE_MS = 1_500L
internal const val MUTE_LONG_PRESS_MS = 1_000L
internal const val MUTE_MAX_HOLD_MS = 12_000L
internal const val SLIDER_STEP_INTERVAL_MS = 50L
internal const val SLIDER_REPEAT_START_DELAY_MS = 400L
internal const val SLIDER_IDLE_TIMEOUT_MS = 5_000L
internal const val MUTE_KEY_DEBOUNCE_MS = 40L
internal const val MUTE_BOUNCE_TIMEOUT_MS = 500L

internal const val KEYCODE_VOLUME_MUTE = 164
internal const val KEYCODE_VOLUME_UP = 24
internal const val KEYCODE_VOLUME_DOWN = 25
internal const val KEYCODE_DPAD_LEFT = 21
internal const val KEYCODE_DPAD_RIGHT = 22
internal const val KEYCODE_DPAD_CENTER = 23
internal const val KEYCODE_ENTER = 66
internal const val KEYCODE_BACK = 4
private const val NO_KEY_TIME_MS = -1_000_000_000_000L

internal fun isBrightnessSliderAdjustKey(keyCode: Int): Boolean =
    keyCode == KEYCODE_DPAD_LEFT || keyCode == KEYCODE_DPAD_RIGHT

/** Black overlay opacity for a brightness percentage: 100% -> 0, 15% -> 0.85. */
internal fun brightnessOverlayAlpha(percent: Int): Float =
    (BRIGHTNESS_MAX_PERCENT - percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)) / 100f

internal enum class GestureKeyDecision {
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
    val sliderVisible: Boolean = false,
    val diagnosticMuteEvents: Int = 0,
    val diagnosticMuteShortMutes: Int = 0,
    val diagnosticMuteSliderOpens: Int = 0,
    val diagnosticSystemMuted: Boolean = false,
)

/**
 * Pure MUTE/slider brightness state machine. VOL is never handled here or in the service.
 *
 * - Option enabled + short VOLUME_MUTE (<1 s): SHORT_MUTE once on release.
 * - Option enabled + held VOLUME_MUTE (~1 s): opens the brightness slider without touching audio;
 *   slider stays open after MUTE release.
 * - Slider open: DPAD left/right adjust by +/-1 pp with smooth hold-repeat; center/enter confirm
 *   and close; Back closes; ~5 s idle closes. Every key event while open (and its repeats/UP tail)
 *   is consumed so nothing leaks to the foreground app.
 * - Outside the slider arrows/center and VOL pass through untouched. MUTE is never intercepted
 *   when the option is disabled.
 * - Manual fallback slider open and direct +/- adjustments work regardless of mute/option.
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
    var sliderVisible: Boolean = false
        private set
    var sliderIdleAtMs: Long = 0L
        private set
    var muteHeld: Boolean = false
        private set
    var muteLongPressAtMs: Long = 0L
        private set
    var muteMaxHoldAtMs: Long = 0L
        private set
    var activeSliderKey: Int? = null
        private set
    var repeatStartAtMs: Long = 0L
        private set

    private var longPressTriggered = false
    private var muteDownAtMs = 0L
    private var muteAwaitingLostUp = false
    private var muteBounceIgnored = false
    private var muteBounceAtMs = NO_KEY_TIME_MS
    private var lastMuteUpAtMs = NO_KEY_TIME_MS
    private var closeGuardUntilMs = 0L
    private val suppressedKeys = HashSet<Int>(4)
    private val lastSliderKeyUpAtMs = HashMap<Int, Long>(4)

    val isMuteLongPressPending: Boolean
        get() = muteHeld && !longPressTriggered

    val isRepeating: Boolean
        get() = sliderVisible && activeSliderKey != null

    fun shouldInspectKey(keyCode: Int): Boolean =
        sliderVisible || suppressedKeys.contains(keyCode)

    fun isSuppressed(keyCode: Int): Boolean = suppressedKeys.contains(keyCode)

    fun canStepNext(): Boolean {
        if (!sliderVisible) return false
        val key = activeSliderKey ?: return false
        return if (key == KEYCODE_DPAD_RIGHT) {
            brightnessPercent < BRIGHTNESS_MAX_PERCENT
        } else {
            brightnessPercent > BRIGHTNESS_MIN_PERCENT
        }
    }

    private fun showIndicator(nowMs: Long) {
        indicatorVisible = true
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
    }

    private fun openSlider(nowMs: Long) {
        sliderVisible = true
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        indicatorVisible = false
        indicatorHideAtMs = 0L
        activeSliderKey = null
        repeatStartAtMs = 0L
        closeGuardUntilMs = 0L
    }

    private fun closeSlider(nowMs: Long) {
        sliderVisible = false
        sliderIdleAtMs = 0L
        activeSliderKey = null
        repeatStartAtMs = 0L
        closeGuardUntilMs = nowMs + MUTE_KEY_DEBOUNCE_MS
    }

    private fun stopRepeat() {
        activeSliderKey = null
        repeatStartAtMs = 0L
    }

    private fun applySliderStep(keyCode: Int, nowMs: Long) {
        val direction = if (keyCode == KEYCODE_DPAD_RIGHT) 1 else -1
        brightnessPercent = (brightnessPercent + direction).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
    }

    private fun onMuteDown(nowMs: Long, repeatCount: Int): GestureKeyDecision {
        if (muteHeld) return GestureKeyDecision.CONSUME
        if (isSuppressed(KEYCODE_VOLUME_MUTE)) return GestureKeyDecision.CONSUME
        if (sliderVisible) {
            suppressedKeys.add(KEYCODE_VOLUME_MUTE)
            return GestureKeyDecision.CONSUME
        }
        if (!enabled) return GestureKeyDecision.IGNORE
        if (muteAwaitingLostUp) return GestureKeyDecision.CONSUME
        if (muteBounceIgnored) {
            if (nowMs - muteBounceAtMs <= MUTE_BOUNCE_TIMEOUT_MS) {
                return GestureKeyDecision.CONSUME
            }
            muteBounceIgnored = false
        }
        if (repeatCount > 0) return GestureKeyDecision.CONSUME
        if (nowMs - lastMuteUpAtMs < MUTE_KEY_DEBOUNCE_MS) {
            muteBounceIgnored = true
            muteBounceAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        muteHeld = true
        longPressTriggered = false
        muteDownAtMs = nowMs
        muteLongPressAtMs = nowMs + MUTE_LONG_PRESS_MS
        muteMaxHoldAtMs = nowMs + MUTE_MAX_HOLD_MS
        return GestureKeyDecision.CONSUME
    }

    private fun onMuteUp(nowMs: Long): GestureKeyDecision {
        if (muteHeld) {
            val heldMs = nowMs - muteDownAtMs
            val triggered = longPressTriggered
            muteHeld = false
            longPressTriggered = false
            muteLongPressAtMs = 0L
            muteMaxHoldAtMs = 0L
            lastMuteUpAtMs = nowMs
            if (!triggered && heldMs >= MUTE_LONG_PRESS_MS) {
                openSlider(nowMs)
                return GestureKeyDecision.CONSUME
            }
            return if (!triggered && heldMs < MUTE_LONG_PRESS_MS) {
                GestureKeyDecision.SHORT_MUTE
            } else {
                GestureKeyDecision.CONSUME
            }
        }
        if (muteAwaitingLostUp) {
            muteAwaitingLostUp = false
            lastMuteUpAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        if (isSuppressed(KEYCODE_VOLUME_MUTE)) {
            suppressedKeys.remove(KEYCODE_VOLUME_MUTE)
            return GestureKeyDecision.CONSUME
        }
        if (sliderVisible) return GestureKeyDecision.CONSUME
        if (!enabled) return GestureKeyDecision.IGNORE
        if (muteBounceIgnored) {
            muteBounceIgnored = false
            muteBounceAtMs = NO_KEY_TIME_MS
            lastMuteUpAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        if (nowMs - lastMuteUpAtMs < MUTE_KEY_DEBOUNCE_MS) {
            return GestureKeyDecision.CONSUME
        }
        return GestureKeyDecision.IGNORE
    }

    fun onMuteLongPress(nowMs: Long): Boolean {
        if (!enabled || !muteHeld || longPressTriggered) return false
        longPressTriggered = true
        muteLongPressAtMs = 0L
        openSlider(nowMs)
        return true
    }

    fun onMuteMaxHold(nowMs: Long): Boolean {
        if (!enabled || !muteHeld) return false
        muteHeld = false
        longPressTriggered = false
        muteLongPressAtMs = 0L
        muteMaxHoldAtMs = 0L
        muteAwaitingLostUp = true
        return true
    }

    fun onKeyDown(keyCode: Int, nowMs: Long, repeatCount: Int): GestureKeyDecision {
        if (keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN) {
            return GestureKeyDecision.IGNORE
        }
        if (keyCode == KEYCODE_VOLUME_MUTE) return onMuteDown(nowMs, repeatCount)
        if (isSuppressed(keyCode)) return GestureKeyDecision.CONSUME
        if (!sliderVisible) {
            if (nowMs < closeGuardUntilMs) {
                suppressedKeys.add(keyCode)
                return GestureKeyDecision.CONSUME
            }
            return GestureKeyDecision.IGNORE
        }
        if (repeatCount > 0) {
            // Key was already held when the slider opened: consume its repeats, do not step.
            suppressedKeys.add(keyCode)
            return GestureKeyDecision.CONSUME
        }
        val lastUp = lastSliderKeyUpAtMs[keyCode]
        if (lastUp != null && nowMs - lastUp < MUTE_KEY_DEBOUNCE_MS) {
            suppressedKeys.add(keyCode)
            return GestureKeyDecision.CONSUME
        }
        suppressedKeys.add(keyCode)
        if (isBrightnessSliderAdjustKey(keyCode)) {
            activeSliderKey = keyCode
            applySliderStep(keyCode, nowMs)
            repeatStartAtMs = nowMs + SLIDER_REPEAT_START_DELAY_MS
        }
        return GestureKeyDecision.CONSUME
    }

    fun onKeyUp(keyCode: Int, nowMs: Long): GestureKeyDecision {
        if (keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN) {
            return GestureKeyDecision.IGNORE
        }
        if (keyCode == KEYCODE_VOLUME_MUTE) return onMuteUp(nowMs)
        val wasSuppressed = suppressedKeys.remove(keyCode)
        if (activeSliderKey == keyCode) stopRepeat()
        if (wasSuppressed || sliderVisible) lastSliderKeyUpAtMs[keyCode] = nowMs
        val closesSlider = sliderVisible && wasSuppressed && (
            keyCode == KEYCODE_DPAD_CENTER ||
                keyCode == KEYCODE_ENTER ||
                keyCode == KEYCODE_BACK
            )
        if (closesSlider) {
            closeSlider(nowMs)
        } else if (sliderVisible) {
            sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        }
        return if (wasSuppressed || sliderVisible || closesSlider) {
            GestureKeyDecision.CONSUME
        } else {
            GestureKeyDecision.IGNORE
        }
    }

    /** One smooth auto-repeat step for the held DPAD left/right direction. */
    fun onRepeatTick(nowMs: Long): Boolean {
        if (!sliderVisible) return false
        if (nowMs < repeatStartAtMs) return false
        val key = activeSliderKey ?: return false
        val direction = if (key == KEYCODE_DPAD_RIGHT) 1 else -1
        val next = (brightnessPercent + direction).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        if (next == brightnessPercent) return false
        brightnessPercent = next
        return true
    }

    fun onSliderIdleTimeout(nowMs: Long): Boolean {
        if (!sliderVisible || nowMs < sliderIdleAtMs) return false
        closeSlider(nowMs)
        return true
    }

    fun onIndicatorTimeout(nowMs: Long): Boolean {
        if (!indicatorVisible || sliderVisible) return false
        if (nowMs < indicatorHideAtMs) return false
        indicatorVisible = false
        return true
    }

    fun openSliderManually(nowMs: Long): Boolean {
        if (sliderVisible) {
            sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
            return false
        }
        openSlider(nowMs)
        return true
    }

    fun stopRepeating(nowMs: Long) {
        if (activeSliderKey == null) return
        stopRepeat()
        if (sliderVisible) sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
    }

    /** Direct remote/settings brightness control; works regardless of mute or option. */
    fun adjustBrightness(delta: Int, nowMs: Long): Int {
        brightnessPercent = (brightnessPercent + delta).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        if (sliderVisible) {
            sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        } else {
            showIndicator(nowMs)
        }
        return brightnessPercent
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
        longPressTriggered = false
        muteDownAtMs = 0L
        muteLongPressAtMs = 0L
        muteMaxHoldAtMs = 0L
        muteAwaitingLostUp = false
        muteBounceIgnored = false
        muteBounceAtMs = NO_KEY_TIME_MS
        lastMuteUpAtMs = NO_KEY_TIME_MS
        closeGuardUntilMs = 0L
        suppressedKeys.clear()
        lastSliderKeyUpAtMs.clear()
        sliderVisible = false
        sliderIdleAtMs = 0L
        activeSliderKey = null
        repeatStartAtMs = 0L
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    fun toUi(): BrightnessGestureUiState = BrightnessGestureUiState(
        enabled = enabled,
        brightnessPercent = brightnessPercent,
        holding = muteHeld || sliderVisible,
        indicatorVisible = indicatorVisible,
        sliderVisible = sliderVisible,
    )
}
