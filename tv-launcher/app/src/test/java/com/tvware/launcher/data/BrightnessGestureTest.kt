package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessGestureTest {
    private val mute = BRIGHTNESS_MUTE_KEYCODE
    private val volUp = BRIGHTNESS_VOLUME_UP_KEYCODE
    private val volDown = BRIGHTNESS_VOLUME_DOWN_KEYCODE
    private val threshold = BRIGHTNESS_HOLD_THRESHOLD_MS
    private val debounce = BRIGHTNESS_KEY_DEBOUNCE_MS
    private val hideDelay = BRIGHTNESS_INDICATOR_HIDE_MS
    private val repeatDelay = BRIGHTNESS_REPEAT_START_DELAY_MS

    private fun holdMute(engine: BrightnessGestureEngine, at: Long) {
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(at, 0))
    }

    @Test
    fun shortSingleMuteFiresOnceOnReleaseAndDoesNotChangeBrightness() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 1_000_000L
        holdMute(engine, down)
        assertEquals(100, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(down + 200))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.muteHeld)
        // Bounce/second UP must not mute again.
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(down + 210))
        assertEquals(MuteKeyDecision.IGNORE, engine.onMuteUp(down + 400))
        assertEquals(MuteKeyDecision.IGNORE, engine.onMuteUp(down + 500))
    }

    @Test
    fun longMuteAloneDoesNothingAndNeverChangesBrightness() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        holdMute(engine, 2_000_000L)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(2_000_000L + threshold))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.muteHeld)

        holdMute(engine, 2_001_000L)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(2_001_000L + 5_000))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun mutePlusVolumeDownBeforeThresholdCancelsMuteAndDimsOnePercent() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 3_000_000L
        holdMute(engine, down)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, down + 100, 0))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.combinationUsed)
        assertTrue(engine.muteHeld)
        assertTrue(engine.indicatorVisible)
        assertEquals(volDown, engine.activeVolumeKey)

        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, down + 150))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.isRepeating)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(down + 200))
        assertFalse(engine.muteHeld)
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(down + 200 + hideDelay))
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun standaloneVolumeKeysPassThroughAndOtherKeysAreNotGestureKeys() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, 4_000_000, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, 4_000_050, 1))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeUp(volDown, 4_000_100))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volUp, 4_000_200, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeUp(volUp, 4_000_300))
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.muteHeld)
        assertFalse(engine.indicatorVisible)

        assertTrue(isBrightnessGestureKeyCode(mute))
        assertTrue(isBrightnessGestureKeyCode(volUp))
        assertTrue(isBrightnessGestureKeyCode(volDown))
        assertFalse(isBrightnessGestureKeyCode(91)) // KEYCODE_MUTE is microphone mute
        assertFalse(isBrightnessGestureKeyCode(19))
        assertTrue(isBrightnessRockerKeyCode(volUp))
        assertTrue(isBrightnessRockerKeyCode(volDown))
        assertFalse(isBrightnessRockerKeyCode(mute))
    }

    @Test
    fun holdRockerAutoRepeatsOnePercentAndStopsAtLowerAndUpperBounds() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 5_000_000L
        holdMute(engine, down)
        val press = down + 100
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, press, 0))
        assertEquals(99, engine.brightnessPercent)
        // A click before the initial repeat delay is exactly one percentage point.
        assertFalse(engine.onRepeatTick(press + repeatDelay - 1))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(press + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(press + repeatDelay + step()))
        assertEquals(97, engine.brightnessPercent)
        // Hardware repeat events must not double-step while the timer handles repeats.
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, press + repeatDelay + step() + 10, 2))
        assertEquals(97, engine.brightnessPercent)
        repeat(200) {
            engine.onRepeatTick(press + repeatDelay + 2 * step() + it * step())
        }
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)
        assertFalse(engine.canStepNext())
        assertFalse(engine.onRepeatTick(down + 1_000_000))
        assertTrue(engine.indicatorVisible)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, down + 1_000_100))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(down + 1_000_150))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(down + 1_000_200))
        assertEquals(BRIGHTNESS_MIN_PERCENT, engine.brightnessPercent)

        // Upper bound at 100 and modifier cancellation.
        val upper = BrightnessGestureEngine(initialEnabled = true)
        holdMute(upper, 5_100_000)
        assertEquals(MuteKeyDecision.CONSUME, upper.onVolumeDown(volUp, 5_100_100, 0))
        assertEquals(100, upper.brightnessPercent)
        assertTrue(upper.indicatorVisible)
        assertFalse(upper.canStepNext())
        assertFalse(upper.onRepeatTick(5_100_100 + repeatDelay))
        upper.onVolumeUp(volUp, 5_100_150)
        assertEquals(MuteKeyDecision.CONSUME, upper.onMuteUp(5_100_200))
        assertEquals(100, upper.brightnessPercent)
    }

    private fun step(): Long = BRIGHTNESS_STEP_INTERVAL_MS

    @Test
    fun directionChangeWorksAndAnyReleaseStopsAutoRepeat() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 6_000_000L
        holdMute(engine, t)
        repeat(5) { index ->
            val base = t + 100 + index * 200L
            engine.onVolumeDown(volDown, base, 0)
            engine.onVolumeUp(volDown, base + 80)
        }
        assertEquals(95, engine.brightnessPercent)

        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 2_000, 0))
        assertEquals(94, engine.brightnessPercent)
        assertEquals(volDown, engine.activeVolumeKey)
        // Switch to VOL+ while VOL- is still captured.
        val switch = t + 2_050
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volUp, switch, 0))
        assertEquals(95, engine.brightnessPercent)
        assertEquals(volUp, engine.activeVolumeKey)
        assertFalse(engine.onRepeatTick(switch + repeatDelay - 1))
        assertTrue(engine.onRepeatTick(switch + repeatDelay))
        assertEquals(96, engine.brightnessPercent)

        // Releasing the old captured key (VOL-) is consumed and stops auto-repeat.
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, switch + repeatDelay + 50))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(switch + repeatDelay + 100))
        assertEquals(96, engine.brightnessPercent)

        // Tail UP of VOL+ is consumed; MUTE release does not mute.
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volUp, switch + repeatDelay + 110))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(switch + repeatDelay + 150))
        assertEquals(96, engine.brightnessPercent)
    }

    @Test
    fun muteAndVolumeBounceIsDebounced() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 7_000_000L
        holdMute(engine, t)
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(t + 100))
        // Bounce DOWN/UP right after release is swallowed without a second mute.
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(t + 100 + debounce / 2, 0))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 100 + debounce / 2 + 5))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 100 + debounce + 15))
        // After the debounce window a new short press mutes once again.
        val real = t + 100 + debounce + 100
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(real, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(real + 120))

        // Volume bounce: duplicate DOWN and DOWN-right-after-UP must not double-step.
        val v = 7_100_000L
        holdMute(engine, v)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, v + 100, 0))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, v + 110, 0))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, v + 150))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, v + 170, 0))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.isRepeating)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, v + 190))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, v + 300, 0))
        assertEquals(98, engine.brightnessPercent)
        engine.onVolumeUp(volDown, v + 350)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(v + 400))
        assertEquals(98, engine.brightnessPercent)
    }

    @Test
    fun lostMuteUpStopsModifierAndSwallowsUntilRealUp() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val down = 8_000_000L
        holdMute(engine, down)
        engine.onVolumeDown(volDown, down + 100, 0)
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(down + 100 + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onMaxHold(down + BRIGHTNESS_MAX_HOLD_MS))
        assertFalse(engine.muteHeld)
        assertTrue(engine.muteAwaitingLostUp)
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(down + BRIGHTNESS_MAX_HOLD_MS + 50))

        // Retries and eventual UP are consumed without mute or brightness changes.
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(down + BRIGHTNESS_MAX_HOLD_MS + 100, 1))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(down + BRIGHTNESS_MAX_HOLD_MS + 150, 0))
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(down + BRIGHTNESS_MAX_HOLD_MS + 200))
        assertFalse(engine.muteAwaitingLostUp)
        assertEquals(98, engine.brightnessPercent)

        val next = down + BRIGHTNESS_MAX_HOLD_MS + 500
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(next, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(next + 100))
        assertEquals(98, engine.brightnessPercent)
    }

    @Test
    fun trailingRepeatsAndUpAreConsumedUntilCapturedKeyReleased() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 9_000_000L
        holdMute(engine, t)
        engine.onVolumeDown(volDown, t + 100, 0)
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 150))
        assertFalse(engine.muteHeld)

        // MUTE is up, but VOL- is still captured: repeated DOWN and UP are consumed.
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 200, 1))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 250, 2))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 300))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 310))
        // After the captured key was released, standalone volume passes normally.
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 500, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeUp(volDown, t + 560))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun staleCapturedRockerFromLostUpIsDroppedAfterTimeout() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 10_000_000L
        holdMute(engine, t)
        engine.onVolumeDown(volDown, t + 100, 0)
        engine.onMuteUp(t + 150)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 200, 1))
        val later = t + 100 + BRIGHTNESS_CAPTURE_TIMEOUT_MS + 100
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, later, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeUp(volDown, later + 100))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun strayRockerUpWhileMuteHeldStillCancelsMute() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 11_000_000L
        holdMute(engine, t)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volUp, t + 100))
        assertTrue(engine.combinationUsed)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 200))
        assertEquals(100, engine.brightnessPercent)
    }

    @Test
    fun disableResetAndServiceDisconnectRestoreFullBrightnessAndClearState() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 12_000_000L
        holdMute(engine, t)
        engine.onVolumeDown(volDown, t + 100, 0)
        engine.onRepeatTick(t + 100 + repeatDelay)
        assertEquals(98, engine.brightnessPercent)

        engine.resetToFull(t + 600)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.muteHeld)
        assertFalse(engine.isRepeating)
        assertTrue(engine.indicatorVisible)
        assertTrue(engine.onIndicatorTimeout(t + 600 + hideDelay))
        assertFalse(engine.indicatorVisible)

        holdMute(engine, t + 3_000)
        engine.onVolumeDown(volDown, t + 3_100, 0)
        assertEquals(99, engine.brightnessPercent)
        engine.setEnabled(false, t + 3_200)
        assertFalse(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.indicatorVisible)
        assertFalse(engine.muteHeld)
        assertEquals(MuteKeyDecision.IGNORE, engine.onMuteDown(t + 3_300, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 3_400, 0))
        engine.setEnabled(true, t + 3_500)
        assertTrue(engine.enabled)
        assertEquals(100, engine.brightnessPercent)

        holdMute(engine, t + 5_000)
        engine.onVolumeDown(volDown, t + 5_100, 0)
        assertEquals(99, engine.brightnessPercent)
        engine.onServiceDisconnected(t + 5_200)
        assertTrue(engine.enabled)
        assertEquals(100, engine.brightnessPercent)
        assertFalse(engine.muteHeld)
        assertFalse(engine.indicatorVisible)
    }

    @Test
    fun clickBeforeRepeatDelayIsOnePercentAndStopsOnRelease() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 13_000_000L
        holdMute(engine, t)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 100, 0))
        assertEquals(99, engine.brightnessPercent)
        assertFalse(engine.onRepeatTick(t + 100 + repeatDelay - 1))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 200))
        assertFalse(engine.isRepeating)
        assertFalse(engine.onRepeatTick(t + 100 + repeatDelay))
        assertEquals(99, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 250))
        assertEquals(99, engine.brightnessPercent)
    }

    @Test
    fun rockerHeldBeforeMuteIsCapturedOnRepeatWithoutLeaking() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 14_000_000L
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, t, 0))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 100, 1))
        holdMute(engine, t + 150)
        val repeatAt = t + 200
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, repeatAt, 2))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.combinationUsed)
        assertTrue(engine.isRepeating)
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, repeatAt + 50, 3))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(repeatAt + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteUp(t + 700))
        assertEquals(98, engine.brightnessPercent)
        // Still-captured rocker tail is consumed until its UP; next standalone press passes.
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeDown(volDown, t + 750, 4))
        assertEquals(MuteKeyDecision.CONSUME, engine.onVolumeUp(volDown, t + 800))
        assertEquals(MuteKeyDecision.IGNORE, engine.onVolumeDown(volDown, t + 900, 0))
        assertEquals(98, engine.brightnessPercent)
    }

    @Test
    fun lostBounceUpRecoversAfterTimeoutAndStaleMuteRepeatIsConsumed() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 15_000_000L
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(t, 1))
        assertFalse(engine.muteHeld)
        holdMute(engine, t + 100)
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(t + 200))
        // Bounce DOWN without its UP must not swallow MUTE forever.
        val bounce = t + 200 + debounce / 2
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(bounce, 0))
        val real = bounce + BRIGHTNESS_BOUNCE_TIMEOUT_MS + 10
        assertEquals(MuteKeyDecision.CONSUME, engine.onMuteDown(real, 0))
        assertEquals(MuteKeyDecision.SHORT_MUTE, engine.onMuteUp(real + 100))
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
