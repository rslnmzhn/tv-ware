package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessGestureTest {
    private val volUp = BRIGHTNESS_VOLUME_UP_KEYCODE
    private val volDown = BRIGHTNESS_VOLUME_DOWN_KEYCODE
    private val hideDelay = BRIGHTNESS_INDICATOR_HIDE_MS
    private val repeatDelay = BRIGHTNESS_REPEAT_START_DELAY_MS
    private val debounce = BRIGHTNESS_KEY_DEBOUNCE_MS

    private fun step(): Long = BRIGHTNESS_STEP_INTERVAL_MS

    @Test
    fun onlyVolumeRockerKeysAreHandledAndMuteIsNeverIntercepted() {
        assertTrue(isBrightnessRockerKeyCode(volUp))
        assertTrue(isBrightnessRockerKeyCode(volDown))
        assertFalse(isBrightnessRockerKeyCode(164)) // KEYCODE_VOLUME_MUTE: fully system
        assertFalse(isBrightnessRockerKeyCode(91)) // KEYCODE_MUTE (microphone)
        assertFalse(isBrightnessRockerKeyCode(19))
    }

    @Test
    fun unmutedVolumePressesAndRepeatsPassThroughUntouched() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 1_000_000L
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t, 0, systemMuted = false))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 50, 1, systemMuted = false))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volDown, t + 100))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volUp, t + 200, 0, systemMuted = false))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volUp, t + 300))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.isRepeating)
        assertFalse(engine.isCaptured(volDown))
    }

    @Test
    fun disabledOptionPassesEvenWhenMuted() {
        val engine = BrightnessGestureEngine(initialEnabled = false)
        val t = 2_000_000L
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volDown, t + 100))
        assertEquals(100, engine.brightnessPercent)
        engine.setEnabled(true, t + 200)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 300, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun mutedRockerClickChangesExactlyOnePercentAndConsumesUp() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 3_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.isCaptured(volDown))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 1, 1, systemMuted = true))
        assertFalse(engine.onRepeatTick(t))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 100))
        assertFalse(engine.isCaptured(volDown))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(t + repeatDelay))
        assertEquals(99, engine.brightnessPercent)

        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volUp, t + 500, 0, systemMuted = true))
        assertEquals(100, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volUp, t + 600))
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(t + 600 + hideDelay))
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun heldRockerAutoRepeatsAfterDelayAndStopsAtBounds() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 4_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.onRepeatTick(t + repeatDelay - 1))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(t + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(t + repeatDelay + step()))
        assertEquals(97, engine.brightnessPercent)
        // Hardware repeat events do not double-step while the timer drives smooth steps.
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + repeatDelay + step() + 10, 2, systemMuted = true))
        assertEquals(97, engine.brightnessPercent)
        repeat(200) { engine.onRepeatTick(t + repeatDelay + 2 * step() + it * step()) }
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)
        assertFalse(engine.canStepNext())
        assertFalse(engine.onRepeatTick(t + 10_600))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 10_700))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(t + 10_750))
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)

        val upper = BrightnessGestureEngine(initialEnabled = true)
        val u = 4_100_000L
        assertEquals(VolumeKeyDecision.CONSUME, upper.onVolumeDown(volUp, u, 0, systemMuted = true))
        assertEquals(100, upper.brightnessPercent)
        assertTrue(upper.indicatorVisible)
        assertFalse(upper.canStepNext())
        assertFalse(upper.onRepeatTick(u + repeatDelay))
        assertEquals(VolumeKeyDecision.CONSUME, upper.onVolumeUp(volUp, u + 100))
        assertEquals(100, upper.brightnessPercent)
    }

    @Test
    fun directionChangeStepsNewDirectionAndReleaseStopsRepeat() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 5_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        val switch = t + 100
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volUp, switch, 0, systemMuted = true))
        assertEquals(100, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, switch + 10, 1, systemMuted = true))
        assertEquals(100, engine.brightnessPercent)
        // Releasing the old captured key stops repeat but its UP is consumed.
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, switch + 50))
        assertFalse(engine.isRepeating)
        assertFalse(engine.isCaptured(volDown))
        assertTrue(engine.isCaptured(volUp))
        assertFalse(engine.onRepeatTick(switch + repeatDelay))
        assertEquals(100, engine.brightnessPercent)
        // Tail UP of the still-captured key is consumed even if now unmuted.
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volUp, switch + repeatDelay + 50))
        assertFalse(engine.isCaptured(volUp))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, switch + repeatDelay + 200, 0, systemMuted = false))
    }

    @Test
    fun unmuteDuringHoldStopsRepeatButConsumesTailsUntilRelease() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 6_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        engine.stopRepeating(t + 100)
        assertFalse(engine.isRepeating)
        assertTrue(engine.isCaptured(volDown))
        assertTrue(engine.indicatorVisible)
        // Even though unmuted, repeat tails and UP of the captured key stay consumed.
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 150, 1, systemMuted = false))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 200, 2, systemMuted = false))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 250))
        assertFalse(engine.isCaptured(volDown))
        assertEquals(99, engine.brightnessPercent)
        // Brightness persists after unmute and the next fresh volume press passes through.
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 500, 0, systemMuted = false))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onIndicatorTimeout(t + 250 + hideDelay))
    }

    @Test
    fun muteDuringStandaloneHoldDoesNotHijackRepeatsUntilNextFreshPress() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 7_000_000L
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t, 0, systemMuted = false))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 100, 1, systemMuted = true))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volDown, t + 150))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.isCaptured(volDown))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 300, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 400))
    }

    @Test
    fun contactBounceDoesNotDoubleStepOrDoubleConsumeStandaloneUp() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 8_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + debounce / 2, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 100))
        // Bounce UP right after captured UP is consumed.
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 100 + debounce / 2))
        // A bounce DOWN/UP within debounce of UP is consumed without stepping.
        val bounce = t + 100 + debounce / 2
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, bounce + 5, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, bounce + 15))
        val bounceUp = bounce + 15
        // After the debounce window a real press steps once again.
        val real = bounceUp + debounce + 50
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, real, 0, systemMuted = true))
        assertEquals(98, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, real + 50))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volDown, real + 300))
    }

    @Test
    fun lostUpTimesOutAndStopsCapturedTails() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 9_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        engine.stopRepeating(t + 100)
        assertTrue(engine.isCaptured(volDown))
        assertEquals(t + BRIGHTNESS_CAPTURE_TIMEOUT_MS, engine.nextCaptureTimeoutAtMs())
        assertTrue(engine.onCaptureTimeout(t + BRIGHTNESS_CAPTURE_TIMEOUT_MS + 1))
        assertFalse(engine.isCaptured(volDown))
        assertEquals(99, engine.brightnessPercent)
        // Stale repeats/UP after timeout pass through; a fresh press works if muted.
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + BRIGHTNESS_CAPTURE_TIMEOUT_MS + 100, 1, systemMuted = true))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeUp(volDown, t + BRIGHTNESS_CAPTURE_TIMEOUT_MS + 150))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + BRIGHTNESS_CAPTURE_TIMEOUT_MS + 300, 0, systemMuted = true))
        assertEquals(98, engine.brightnessPercent)
    }

    @Test
    fun lostUpFreshDownAfterDebounceReplacesStaleCapture() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 10_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        // No UP arrived; after debounce another fresh DOWN while muted is a new step.
        val fresh = t + debounce + 200
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, fresh, 0, systemMuted = true))
        assertEquals(98, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeUp(volDown, fresh + 100))
        // Same fallback while unmuted passes the fresh DOWN to the system.
        val u = 10_500_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volUp, u, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volUp, u + debounce + 200, 0, systemMuted = false))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun resetDisableAndServiceDisconnectRestoreFullAndClearState() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 11_000_000L
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t, 0, systemMuted = true))
        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volUp, t + 100, 0, systemMuted = true))
        assertEquals(100, engine.brightnessPercent)
        engine.resetToFull(t + 200)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.isCaptured(volDown))
        assertFalse(engine.isRepeating)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(t + 200 + hideDelay))
        assertFalse(engine.indicatorVisible)

        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 3_000, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        engine.setEnabled(false, t + 3_100)
        assertFalse(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.isCaptured(volDown))
        assertEquals(VolumeKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 3_200, 0, systemMuted = true))
        engine.setEnabled(true, t + 3_500)
        assertEquals(100, engine.brightnessPercent)

        assertEquals(VolumeKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 4_000, 0, systemMuted = true))
        assertEquals(99, engine.brightnessPercent)
        engine.onServiceDisconnected(t + 4_100)
        assertTrue(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.isCaptured(volDown))
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun directBrightnessControlClampsAndWorksRegardlessOfOptionOrMute() {
        val engine = BrightnessGestureEngine(initialEnabled = false)
        val t = 12_000_000L
        assertEquals(99, engine.adjustBrightness(-1, t))
        assertTrue(engine.indicatorVisible)
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.adjustBrightness(-500, t + 10))
        assertEquals(16, engine.adjustBrightness(1, t + 20))
        assertEquals(BRIGHTNESS_MAX_PERCENT, engine.adjustBrightness(500, t + 30))
        assertTrue(engine.onIndicatorTimeout(t + 30 + hideDelay))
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
