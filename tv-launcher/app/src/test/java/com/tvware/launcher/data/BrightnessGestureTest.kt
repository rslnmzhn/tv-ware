package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessGestureTest {
    private val mute = KEYCODE_VOLUME_MUTE
    private val volUp = KEYCODE_VOLUME_UP
    private val volDown = KEYCODE_VOLUME_DOWN
    private val left = KEYCODE_DPAD_LEFT
    private val right = KEYCODE_DPAD_RIGHT
    private val center = KEYCODE_DPAD_CENTER
    private val enter = KEYCODE_ENTER
    private val back = KEYCODE_BACK
    private val longPress = MUTE_LONG_PRESS_MS
    private val repeatDelay = SLIDER_REPEAT_START_DELAY_MS
    private val idleTimeout = SLIDER_IDLE_TIMEOUT_MS
    private val hideDelay = BRIGHTNESS_INDICATOR_HIDE_MS

    private fun openWithMute(engine: BrightnessGestureEngine, downAt: Long) {
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, downAt, 0))
        assertTrue(engine.isMuteLongPressPending)
        assertTrue(engine.onMuteLongPress(downAt + longPress))
        assertTrue(engine.sliderVisible)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, downAt + longPress + 100))
        assertTrue(engine.sliderVisible)
    }

    @Test
    fun volumeRockerAndOtherKeysOutsideSliderAreIgnored() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 1_000_000L
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volUp, t, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volUp, t + 50))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volDown, t + 100, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volDown, t + 150))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(left, t + 200, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(left, t + 250))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(center, t + 300, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(center, t + 350))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(back, t + 400, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(back, t + 450))
        // VOL stays system volume even while the slider is open.
        assertTrue(engine.openSliderManually(t + 500))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volUp, t + 550, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volUp, t + 551, 1))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volUp, t + 555))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volDown, t + 560, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volDown, t + 565))
        assertFalse(engine.isSuppressed(volUp))
        assertFalse(engine.isSuppressed(volDown))
        assertTrue(engine.onSliderIdleTimeout(t + 500 + idleTimeout))
        val afterGuard = t + 500 + idleTimeout + 100
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(left, afterGuard, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(left, afterGuard + 50))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(center, afterGuard + 100, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(center, afterGuard + 150))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(back, afterGuard + 200, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(back, afterGuard + 250))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.sliderVisible)
        assertFalse(engine.shouldInspectKey(mute))
    }

    @Test
    fun shortMuteFiresExactlyOnceOnReleaseAndDoesNotOpenSlider() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 2_000_000L
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t, 0))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t + 100, 1))
        assertEquals(GestureKeyDecision.SHORT_MUTE, engine.onKeyUp(mute, t + 500))
        assertFalse(engine.sliderVisible)
        assertEquals(100, engine.brightnessPercent)
        // Bounce UP and DOWN/UP inside debounce must not mute again.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, t + 510))
        val bounce = t + 500 + MUTE_KEY_DEBOUNCE_MS / 2
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, bounce, 0))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, bounce + 5))
        // Fresh press after debounce works again.
        val real = bounce + MUTE_KEY_DEBOUNCE_MS + 100
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, real, 0))
        assertEquals(GestureKeyDecision.SHORT_MUTE, engine.onKeyUp(mute, real + 200))
    }

    @Test
    fun stripMuteWhenDisabledAndSliderFallbackStillWorks() {
        val engine = BrightnessGestureEngine(initialEnabled = false)
        val t = 3_000_000L
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(mute, t, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(mute, t + 100, 1))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(mute, t + 200))
        assertFalse(engine.sliderVisible)

        // Manual fallback opens and works even with the automatic option disabled.
        assertTrue(engine.openSliderManually(t + 1_000))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, t + 1_100, 0))
        assertEquals(100, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, t + 1_200, 0))
        assertEquals(99, engine.brightnessPercent)
        // MUTE pressed while fallback slider open is swallowed, not a system mute.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t + 1_300, 0))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, t + 1_350))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, t + 1_400))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(right, t + 1_450))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(center, t + 1_500, 0))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(center, t + 1_550))
        assertFalse(engine.sliderVisible)
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun longMuteOpensSliderWithoutMuteAndStaysAfterRelease() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 4_000_000L
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t, 0))
        assertTrue(engine.isMuteLongPressPending)
        assertTrue(engine.onMuteLongPress(t + longPress))
        assertTrue(engine.sliderVisible)
        assertFalse(engine.isMuteLongPressPending)
        assertEquals(100, engine.brightnessPercent)
        // Repeat while held and release are consumed, no short mute.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t + longPress + 50, 2))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, t + longPress + 200))
        assertTrue(engine.sliderVisible)
        assertFalse(engine.muteHeld)
    }

    @Test
    fun releaseAtLongPressThresholdOpensSliderInsteadOfMute() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 5_000_000L
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t, 0))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, t + longPress))
        assertTrue(engine.sliderVisible)
        assertEquals(100, engine.brightnessPercent)
    }

    @Test
    fun lostMuteUpDoesNotMuteAndIsBounded() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 6_000_000L
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t, 0))
        assertTrue(engine.onMuteLongPress(t + longPress))
        assertTrue(engine.sliderVisible)
        // Slider idle timeout closes it while MUTE UP is still missing.
        assertTrue(engine.onSliderIdleTimeout(t + longPress + idleTimeout))
        assertFalse(engine.sliderVisible)
        assertTrue(engine.onMuteMaxHold(t + MUTE_MAX_HOLD_MS))
        assertFalse(engine.muteHeld)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(mute, t + MUTE_MAX_HOLD_MS + 100, 1))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(mute, t + MUTE_MAX_HOLD_MS + 200))
        assertEquals(100, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(left, t + MUTE_MAX_HOLD_MS + 300, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(left, t + MUTE_MAX_HOLD_MS + 350))
    }

    @Test
    fun sliderLeftRightStepsOnePercentWithRepeatDelayAndBounds() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 7_000_000L
        openWithMute(engine, t)
        val down = t + 2_000
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, down, 0))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.onRepeatTick(down + repeatDelay - 1))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(down + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(down + repeatDelay + SLIDER_STEP_INTERVAL_MS))
        assertEquals(97, engine.brightnessPercent)
        // Hardware repeats do not double-step while the auto-repeat timer drives smooth steps.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, down + repeatDelay + 60, 2))
        assertEquals(97, engine.brightnessPercent)
        repeat(200) {
            engine.onRepeatTick(down + repeatDelay + 2 * SLIDER_STEP_INTERVAL_MS + it * SLIDER_STEP_INTERVAL_MS)
        }
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)
        assertFalse(engine.canStepNext())
        val lastTick = down + repeatDelay + 2 * SLIDER_STEP_INTERVAL_MS + 199 * SLIDER_STEP_INTERVAL_MS
        assertFalse(engine.onRepeatTick(lastTick + SLIDER_STEP_INTERVAL_MS))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, lastTick + 2 * SLIDER_STEP_INTERVAL_MS))
        assertFalse(engine.isRepeating)
        // Slider stays open; right works up to 100%.
        val rightAt = lastTick + 3 * SLIDER_STEP_INTERVAL_MS
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, rightAt, 0))
        assertEquals(16, engine.brightnessPercent)
        repeat(100) { engine.onRepeatTick(rightAt + repeatDelay + it * SLIDER_STEP_INTERVAL_MS) }
        assertEquals(BRIGHTNESS_MAX_PERCENT, engine.brightnessPercent)
        assertEquals(
            GestureKeyDecision.CONSUME,
            engine.onKeyUp(right, rightAt + repeatDelay + 100 * SLIDER_STEP_INTERVAL_MS + 100),
        )
        assertTrue(engine.sliderVisible)
    }

    @Test
    fun sliderClickBeforeRepeatDelayIsExactlyOnePercentAndDirectionChangeWorks() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 8_000_000L
        openWithMute(engine, t)
        val openAt = t + longPress + 100
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, openAt, 0))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, openAt + 100))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(openAt + 100 + repeatDelay))
        assertEquals(99, engine.brightnessPercent)

        // Hold left, switch to right while left is still down.
        val switch = openAt + 600
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, switch, 0))
        assertEquals(98, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, switch + 50, 0))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(right, engine.activeSliderKey)
        // Releasing the old key must not stop the new active direction.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, switch + 100))
        assertTrue(engine.isRepeating)
        assertTrue(engine.onRepeatTick(switch + 50 + repeatDelay))
        assertEquals(100, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(right, switch + 600))
        assertFalse(engine.isRepeating)
    }

    @Test
    fun centerEnterAndBackCloseSliderAndConsumeDownUp() {
        for (closeKey in listOf(center, enter, back)) {
            val engine = BrightnessGestureEngine(initialEnabled = true)
            val t = 9_000_000L
            openWithMute(engine, t)
            val openAt = t + longPress + 100
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, openAt, 0))
            assertEquals(99, engine.brightnessPercent)
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, openAt + 50))
            val closeAt = openAt + 100
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(closeKey, closeAt, 0))
            assertTrue(engine.sliderVisible)
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(closeKey, closeAt + 100, 1))
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(closeKey, closeAt + 150))
            assertFalse(engine.sliderVisible)
            assertEquals(99, engine.brightnessPercent)
            // Contact bounce right after closing is swallowed, not passed to the app.
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, closeAt + 160, 0))
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, closeAt + 165))
            // Fresh arrow/center after close is normal again.
            assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(left, closeAt + 500, 0))
            assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(left, closeAt + 550))
            assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(center, closeAt + 600, 0))
            assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(center, closeAt + 650))
        }
    }

    @Test
    fun everyKeyWhileSliderOpenIsConsumedAndTailsSwallowedAfterClose() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 10_000_000L
        openWithMute(engine, t)
        val openAt = t + longPress + 100
        // Up/Down and arbitrary keys are swallowed while open.
        for (key in listOf(20, 19, 85, 12)) {
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(key, openAt, 0))
            assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(key, openAt + 20))
        }
        // VOL is explicitly never intercepted or suppressed.
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volUp, openAt + 30, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volUp, openAt + 31, 1))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volUp, openAt + 35))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(volDown, openAt + 40, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(volDown, openAt + 45))
        // Left held, slider auto-closes by timeout; repeats and UP still consumed.
        val leftAt = openAt + 100
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, leftAt, 0))
        assertEquals(99, engine.brightnessPercent)
        val timeout = engine.sliderIdleAtMs
        assertTrue(engine.onSliderIdleTimeout(timeout))
        assertFalse(engine.sliderVisible)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, timeout + 10, 2))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, timeout + 50))
        assertEquals(99, engine.brightnessPercent)
        // Fresh left after captured UP and close guard is normal.
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyDown(left, timeout + 500, 0))
        assertEquals(GestureKeyDecision.IGNORE, engine.onKeyUp(left, timeout + 550))
    }

    @Test
    fun sliderIdleTimeoutClosesAndKeepsBrightness() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 11_000_000L
        openWithMute(engine, t)
        val openAt = t + longPress + 100
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, openAt, 0))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, openAt + 100))
        assertFalse(engine.onSliderIdleTimeout(openAt + 100 + idleTimeout - 1))
        assertTrue(engine.sliderVisible)
        assertTrue(engine.onSliderIdleTimeout(openAt + 100 + idleTimeout))
        assertFalse(engine.sliderVisible)
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun manualButtonsResetDisableAndServiceDisconnectPreserveExpectedBehavior() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 12_000_000L
        assertEquals(99, engine.adjustBrightness(-1, t))
        assertTrue(engine.indicatorVisible)
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.adjustBrightness(-500, t + 10))
        assertEquals(16, engine.adjustBrightness(1, t + 20))
        assertEquals(BRIGHTNESS_MAX_PERCENT, engine.adjustBrightness(500, t + 30))
        assertTrue(engine.onIndicatorTimeout(t + 30 + hideDelay))

        engine.adjustBrightness(-1, t + 1_000)
        assertEquals(99, engine.brightnessPercent)
        engine.resetToFull(t + 1_100)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.sliderVisible)
        assertTrue(engine.indicatorVisible)

        openWithMute(engine, t + 2_000)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, t + 2_000 + longPress + 200, 0))
        assertEquals(99, engine.brightnessPercent)
        engine.setEnabled(false, t + 4_000)
        assertFalse(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.sliderVisible)
        assertFalse(engine.indicatorVisible)
        assertTrue(engine.openSliderManually(t + 4_100))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, t + 4_200, 0))
        assertEquals(99, engine.brightnessPercent)
        engine.onServiceDisconnected(t + 4_300)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.sliderVisible)
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun brightnessOverlayOpacityIsSafeAndClamped() {
        assertEquals(0f, brightnessOverlayAlpha(100), 0.0001f)
        assertEquals(0.5f, brightnessOverlayAlpha(50), 0.0001f)
        assertEquals(0.85f, brightnessOverlayAlpha(BRIGHTNESS_MIN_PERCENT), 0.0001f)
        assertEquals(0.85f, brightnessOverlayAlpha(0), 0.0001f)
        assertEquals(0f, brightnessOverlayAlpha(150), 0.0001f)
    }
}
