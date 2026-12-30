package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessGestureTest {
    private val threshold = BRIGHTNESS_HOLD_THRESHOLD_MS
    private val step = BRIGHTNESS_STEP_INTERVAL_MS

    @Test
    fun shortPressMutesExactlyOnceAndNeverDims() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 1_000_000L
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down, down, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onKeyUp(down + 200))
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyUp(down + 250))
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyUp(down + 300))
        assertFalse(engine.dimming)
        assertFalse(engine.pendingShortPress)
        assertFalse(engine.indicatorVisible)
        assertEquals(100, engine.brightnessPercent)
    }

    @Test
    fun holdPastThresholdDimsByOnePercentAndReleaseStopsWithoutMute() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 2_000_000L
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down, down, 0))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.onHoldThreshold(down + threshold - 1))
        assertTrue(engine.onHoldThreshold(down + threshold))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.dimming)
        assertTrue(engine.indicatorVisible)
        assertFalse(engine.pendingShortPress)
        assertEquals(down + threshold + step, engine.nextStepAtMs)

        assertFalse(engine.onStepTick(down + threshold + step - 1))
        assertTrue(engine.onStepTick(down + threshold + step))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onStepTick(down + threshold + 2 * step))
        assertEquals(97, engine.brightnessPercent)

        val beforeRelease = engine.brightnessPercent
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyUp(down + threshold + 2 * step + 10))
        assertFalse(engine.dimming)
        assertFalse(engine.onStepTick(down + 1_000_000))
        assertEquals(beforeRelease, engine.brightnessPercent)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(down + threshold + 2 * step + 10 + BRIGHTNESS_INDICATOR_HIDE_MS))
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun delayedStepTickCatchesUpAndStopsAtSafeLowerBound() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 3_000_000L
        engine.onKeyDown(down, down, 0)
        engine.onHoldThreshold(down + threshold)
        // A 200 ms stall means 4 pending steps (at +step, +2step, +3step, +4step).
        assertTrue(engine.onStepTick(down + threshold + 4 * step))
        assertEquals(95, engine.brightnessPercent)
        repeat(500) { engine.onStepTick(down + threshold + 4 * step + (it + 1) * step) }
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)
        assertFalse(engine.onStepTick(down + 10_000_000))
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)
        assertTrue(engine.dimming)
    }

    @Test
    fun repeatsAreConsumedWithoutRestartingOrMuting() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 4_000_000L
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down, down, 0))
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down + 100, down, 1))
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down + 200, down, 2))
        assertTrue(engine.onHoldThreshold(down + threshold))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.onHoldThreshold(down + threshold + step))
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down + threshold + step, down, 3))
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyUp(down + threshold + step + 50))
        assertFalse(engine.dimming)
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyDown(down + 5_000_000, down + 5_000_000, 2))
    }

    @Test
    fun releaseAtThresholdBehavesAsLongPressNotMute() {
        val longEngine = BrightnessGestureEngine(initialEnabled = true)
        assertEquals(MuteKeyDecision.CONSUME, longEngine.onKeyDown(5_000_000, 5_000_000, 0))
        assertEquals(MuteKeyDecision.CONSUME, longEngine.onKeyUp(5_000_000 + threshold))
        assertEquals(99, longEngine.brightnessPercent)
        assertTrue(longEngine.indicatorVisible)
        assertFalse(longEngine.dimming)
        assertFalse(longEngine.pendingShortPress)

        val shortEngine = BrightnessGestureEngine(initialEnabled = true)
        assertEquals(MuteKeyDecision.CONSUME, shortEngine.onKeyDown(6_000_000, 6_000_000, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, shortEngine.onKeyUp(6_000_000 + threshold - 1))
        assertEquals(100, shortEngine.brightnessPercent)
    }

    @Test
    fun lostKeyUpIsBoundedAndRecoversOnNextPress() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 7_000_000L
        engine.onKeyDown(down, down, 0)
        engine.onHoldThreshold(down + threshold)
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onMaxHold(down + BRIGHTNESS_MAX_HOLD_MS))
        assertFalse(engine.dimming)
        assertTrue(engine.awaitingLostKeyUp)
        assertTrue(engine.indicatorVisible)
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(down + BRIGHTNESS_MAX_HOLD_MS + 10, down, 1))
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyUp(down + BRIGHTNESS_MAX_HOLD_MS + 20))
        assertFalse(engine.awaitingLostKeyUp)
        assertFalse(engine.dimming)
        assertTrue(engine.onIndicatorTimeout(down + BRIGHTNESS_MAX_HOLD_MS + 20 + BRIGHTNESS_INDICATOR_HIDE_MS))
        assertEquals(99, engine.brightnessPercent)

        val next = down + BRIGHTNESS_MAX_HOLD_MS + 1000
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(next, next, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onKeyUp(next + 100))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun shortPressAfterLongPressMutesOnceAndKeepsDimmedLevel() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 8_000_000L
        engine.onKeyDown(down, down, 0)
        engine.onHoldThreshold(down + threshold)
        engine.onStepTick(down + threshold + step)
        engine.onKeyUp(down + threshold + step + 1)
        assertEquals(98, engine.brightnessPercent)

        val second = down + 100_000
        assertEquals(MuteKeyDecision.CONSUME, engine.onKeyDown(second, second, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onKeyUp(second + 120))
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyUp(second + 150))
        assertEquals(98, engine.brightnessPercent)
    }

    @Test
    fun disableResetAndServiceDisconnectRestoreFullBrightness() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 9_000_000L
        engine.onKeyDown(down, down, 0)
        engine.onHoldThreshold(down + threshold)
        repeat(10) { engine.onStepTick(down + threshold + (it + 1) * step) }
        assertEquals(89, engine.brightnessPercent)

        engine.setEnabled(false, down + 10_000)
        assertFalse(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.dimming)
        assertFalse(engine.indicatorVisible)
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyDown(down + 10_100, down + 10_100, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onKeyUp(down + 10_200))

        engine.setEnabled(true, down + 11_000)
        assertTrue(engine.enabled)
        assertEquals(100, engine.brightnessPercent)

        engine.onKeyDown(down + 20_000, down + 20_000, 0)
        engine.onHoldThreshold(down + 20_000 + threshold)
        assertEquals(99, engine.brightnessPercent)
        engine.onServiceDisconnected(down + 30_000)
        assertTrue(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.dimming)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.awaitingLostKeyUp)

        engine.resetToFull(down + 40_000)
        assertEquals(100, engine.brightnessPercent)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(down + 40_000 + BRIGHTNESS_INDICATOR_HIDE_MS))
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun onlyVolumeMuteKeycodeAndSafeOverlayOpacity() {
        assertTrue(isBrightnessGestureKeyCode(164))
        assertFalse(isBrightnessGestureKeyCode(91)) // KEYCODE_MUTE is microphone mute
        assertFalse(isBrightnessGestureKeyCode(24)) // VOLUME_UP
        assertFalse(isBrightnessGestureKeyCode(25)) // VOLUME_DOWN
        assertEquals(0f, brightnessOverlayAlpha(100), 0.0001f)
        assertEquals(0.5f, brightnessOverlayAlpha(50), 0.0001f)
        assertEquals(0.85f, brightnessOverlayAlpha(BRIGHTNESS_MIN_PERCENT), 0.0001f)
        assertEquals(0.85f, brightnessOverlayAlpha(0), 0.0001f)
        assertEquals(0f, brightnessOverlayAlpha(150), 0.0001f)
    }
}
