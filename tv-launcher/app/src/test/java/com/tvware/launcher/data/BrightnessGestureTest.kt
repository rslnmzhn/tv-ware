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

    private class FakeWallpapers : WallpaperSelectionSource {
        private val labelsByItem = mutableMapOf<String, List<String>>()
        private val indices = mutableMapOf<String, Int>()
        val selections = mutableListOf<Pair<String, Int>>()

        fun set(item: String, labels: List<String>, initialIndex: Int = 0) {
            labelsByItem[item] = labels
            indices[item] = initialIndex
        }

        override fun labels(item: String): List<String> = labelsByItem[item].orEmpty()

        override fun index(item: String): Int = indices[item] ?: 0

        override fun select(item: String, index: Int) {
            indices[item] = index
            selections += item to index
        }
    }

    private class FakeGainAudio : GainAudioBridge {
        var attached: Boolean = false
        var error: Boolean = false
        var errorText: String = GAIN_ERROR_HINT
        var guard: (() -> Boolean)? = null
        var guardDuringCall: (() -> Boolean)? = null
        var lastGuardAllowed: Boolean = false
        var syncIdleOnZero: Boolean = true
        var syncErrorDuringApply: String? = null
        var returnTrueOnSyncError: Boolean = true
        var coordinator: GainControlCoordinator? = null
        val calls = mutableListOf<Int>()
        val events = mutableListOf<String>()
        var releaseCalls: Int = 0

        override fun applyGain(db10: Int): Boolean {
            calls += db10
            events += "applyStart:$db10"
            guardDuringCall = guard
            lastGuardAllowed = guard?.invoke() == true
            syncErrorDuringApply?.let { hint ->
                error = true
                errorText = hint
                events += "emitError:$hint"
                coordinator?.onAudioError(hint)
                events += "applyEnd:$db10"
                return returnTrueOnSyncError
            }
            if (db10 == 0) {
                if (attached) attached = false
                if (syncIdleOnZero) {
                    events += "emitIdle"
                    coordinator?.onAudioIdle()
                }
                events += "applyEnd:$db10"
                return true
            }
            if (!attached) {
                if (!lastGuardAllowed) {
                    error = true
                    errorText = GAIN_ERROR_HINT
                    events += "applyEnd:$db10"
                    return false
                }
                attached = true
            }
            events += "applyEnd:$db10"
            return true
        }

        override fun release() {
            releaseCalls++
            attached = false
        }

        override fun isError(): Boolean = error

        override fun errorHint(): String = errorText

        override fun getAttachGuard(): (() -> Boolean)? = guard

        override fun setAttachGuard(guard: (() -> Boolean)?) {
            this.guard = guard
        }
    }

    private fun press(engine: BrightnessGestureEngine, key: Int, atMs: Long): GestureKeyDecision {
        val down = engine.onKeyDown(key, atMs, 0)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(key, atMs + 30))
        return down
    }

    private fun openGain(engine: BrightnessGestureEngine, openAt: Long) {
        var at = openAt
        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.GAIN, engine.panelItem)
    }

    @Test
    fun upDownCycleAllPanelItemsWrapAndResetToBrightnessOnReopen() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 13_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        assertEquals(ControlPanelItem.BRIGHTNESS, engine.panelItem)
        for (expected in listOf(
            ControlPanelItem.GAIN,
            ControlPanelItem.RESOLUTION,
            ControlPanelItem.VIDEO,
            ControlPanelItem.SVG,
            ControlPanelItem.BRIGHTNESS,
        )) {
            press(engine, KEYCODE_DPAD_DOWN, at)
            at += 100
            assertEquals(expected, engine.panelItem)
            assertTrue(engine.sliderVisible)
        }
        press(engine, KEYCODE_DPAD_UP, at)
        at += 100
        assertEquals(ControlPanelItem.SVG, engine.panelItem)
        press(engine, KEYCODE_DPAD_UP, at)
        at += 100
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)

        // Hardware repeat of UP/DOWN never cycles more than once per explicit press.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(KEYCODE_DPAD_UP, at, 0))
        assertEquals(ControlPanelItem.RESOLUTION, engine.panelItem)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(KEYCODE_DPAD_UP, at + 10, 1))
        assertEquals(ControlPanelItem.RESOLUTION, engine.panelItem)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(KEYCODE_DPAD_UP, at + 30))
        at += 100

        // Reopening always starts on brightness.
        val idleAt = engine.sliderIdleAtMs
        assertTrue(engine.onSliderIdleTimeout(idleAt))
        at = idleAt + 200
        openWithMute(engine, at)
        assertEquals(ControlPanelItem.BRIGHTNESS, engine.panelItem)
        assertEquals("Яркость", engine.toUi().panelTitle)
        assertEquals("100%", engine.toUi().panelValue)
    }

    @Test
    fun gainStepsTenthsDbWithinRangeResetsOnOkAndClamps() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 14_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 200
        assertEquals("Усиление", engine.toUi().panelTitle)
        assertEquals("0.0 дБ", engine.toUi().panelValue)

        press(engine, left, at)
        at += 100
        assertEquals(-1, engine.gainDb10)
        assertEquals("-0.1 дБ", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals(0, engine.gainDb10)

        val holdAt = at
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, holdAt, 0))
        var tickAt = holdAt + repeatDelay
        engine.onRepeatTick(tickAt)
        var guard = 0
        while (engine.gainDb10 > GAIN_MIN_DB10 && guard++ < 2_000) {
            tickAt += SLIDER_STEP_INTERVAL_MS
            engine.onRepeatTick(tickAt)
        }
        assertEquals(GAIN_MIN_DB10, engine.gainDb10)
        assertEquals("-60.0 дБ", engine.toUi().panelValue)
        assertFalse(engine.canStepNext())
        assertFalse(engine.onRepeatTick(tickAt + SLIDER_STEP_INTERVAL_MS))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, tickAt + 2 * SLIDER_STEP_INTERVAL_MS))
        at = tickAt + 200
        press(engine, center, at)
        at += 100
        assertEquals(0, engine.gainDb10)
        assertTrue(engine.sliderVisible)
        assertEquals(ControlPanelItem.GAIN, engine.panelItem)

        // Upper range clamps at +18.0 dB once confirmed.
        engine.restoreGainDb10(GAIN_MAX_DB10 - 1)
        press(engine, right, at)
        at += 100
        assertEquals(GAIN_MAX_DB10, engine.gainDb10)
        assertFalse(engine.canStepNext())
        press(engine, right, at)
        at += 100
        assertEquals(GAIN_MAX_DB10, engine.gainDb10)
        assertEquals("+18.0 дБ", engine.toUi().panelValue)
    }

    @Test
    fun gainAbovePlusSixRequiresExplicitOkConfirmationAtBoundary() {
        val engine = BrightnessGestureEngine(initialEnabled = true, initialGainDb10 = 59)
        val t = 15_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 100
        assertEquals("+5.9 дБ", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals(60, engine.gainDb10)
        assertFalse(engine.gainConfirmPending)

        // Right at +6.0 only arms the confirmation prompt.
        press(engine, right, at)
        at += 100
        assertEquals(60, engine.gainDb10)
        assertTrue(engine.gainConfirmPending)
        assertTrue(engine.toUi().panelHint!!.isNotBlank())
        assertFalse(engine.canStepNext())

        // Releasing the key cancels repeat scheduling; OK confirms and steps above +6.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(center, at, 0))
        assertEquals(61, engine.gainDb10)
        assertFalse(engine.gainConfirmPending)
        assertTrue(engine.gainConfirmedAboveLimit)
        assertEquals("+6.1 дБ", engine.toUi().panelValue)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(center, at + 30))
        assertTrue(engine.sliderVisible)
        at += 100

        press(engine, right, at)
        at += 100
        assertEquals(62, engine.gainDb10)
        press(engine, left, at)
        at += 100
        assertEquals(61, engine.gainDb10)
        press(engine, left, at)
        at += 100
        assertEquals(60, engine.gainDb10)
        assertFalse(engine.gainConfirmedAboveLimit)

        // Crossing again needs OK again; left cancels the pending prompt.
        press(engine, right, at)
        at += 100
        assertTrue(engine.gainConfirmPending)
        press(engine, left, at)
        at += 100
        assertEquals(59, engine.gainDb10)
        assertFalse(engine.gainConfirmPending)
        press(engine, right, at)
        at += 100
        press(engine, right, at)
        at += 100
        assertTrue(engine.gainConfirmPending)
        // Switching items cancels pending confirmation.
        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.RESOLUTION, engine.panelItem)
        assertFalse(engine.gainConfirmPending)
        press(engine, KEYCODE_DPAD_UP, at)
        at += 100
        assertEquals(ControlPanelItem.GAIN, engine.panelItem)
        assertEquals(60, engine.gainDb10)
        assertFalse(engine.gainConfirmPending)
        press(engine, right, at)
        at += 100
        assertTrue(engine.gainConfirmPending)
        press(engine, center, at)
        at += 100
        assertEquals(61, engine.gainDb10)
        // OK outside the pending prompt resets gain to 0 dB.
        press(engine, center, at)
        at += 100
        assertEquals(0, engine.gainDb10)
        assertFalse(engine.gainConfirmedAboveLimit)
        assertTrue(engine.sliderVisible)
    }

    @Test
    fun repeatAcceleratesForNumericItemsOnly() {
        val wallpapers = FakeWallpapers().apply {
            set("resolution", listOf("1080p", "720p", "480p"))
            set("video", listOf("Нет", "Один", "Два"))
            set("svg", listOf("Выкл", "Вкл"))
        }
        val engine = BrightnessGestureEngine(initialEnabled = true, wallpapers = wallpapers)
        val t = 16_000_000L
        openWithMute(engine, t)
        val openAt = t + longPress + 100

        // Brightness still starts at 1 pp per tick, then accelerates after 1 s hold.
        val brightDown = openAt
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, brightDown, 0))
        assertEquals(99, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(brightDown + repeatDelay))
        assertEquals(98, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(brightDown + SLIDER_REPEAT_ACCEL_1_AT_MS))
        assertEquals(96, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(brightDown + SLIDER_REPEAT_ACCEL_2_AT_MS))
        assertEquals(92, engine.brightnessPercent)
        assertTrue(engine.onRepeatTick(brightDown + SLIDER_REPEAT_ACCEL_3_AT_MS))
        assertEquals(84, engine.brightnessPercent)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, brightDown + SLIDER_REPEAT_ACCEL_3_AT_MS + 10))

        // Gain repeats and accelerates in 0.1 dB steps.
        val gainStart = brightDown + SLIDER_REPEAT_ACCEL_3_AT_MS + 200
        openGain(engine, gainStart)
        val gainAt = gainStart + 200
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, gainAt, 0))
        assertEquals(-1, engine.gainDb10)
        assertTrue(engine.onRepeatTick(gainAt + repeatDelay))
        assertEquals(-2, engine.gainDb10)
        assertTrue(engine.onRepeatTick(gainAt + SLIDER_REPEAT_ACCEL_1_AT_MS))
        assertEquals(-4, engine.gainDb10)
        assertTrue(engine.onRepeatTick(gainAt + SLIDER_REPEAT_ACCEL_2_AT_MS))
        assertEquals(-8, engine.gainDb10)
        assertTrue(engine.onRepeatTick(gainAt + SLIDER_REPEAT_ACCEL_3_AT_MS))
        assertEquals(-16, engine.gainDb10)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, gainAt + SLIDER_REPEAT_ACCEL_3_AT_MS + 10))

        // Wallpaper selection never repeats or accelerates.
        val videoAt = gainAt + SLIDER_REPEAT_ACCEL_3_AT_MS + 200
        press(engine, KEYCODE_DPAD_DOWN, videoAt)
        press(engine, KEYCODE_DPAD_DOWN, videoAt + 100)
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
        val selectAt = videoAt + 300
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, selectAt, 0))
        assertEquals(1, wallpapers.index("video"))
        assertFalse(engine.isRepeating)
        assertFalse(engine.canStepNext())
        assertFalse(engine.onRepeatTick(selectAt + repeatDelay))
        assertFalse(engine.onRepeatTick(selectAt + 10_000))
        assertEquals(1, wallpapers.index("video"))
        // Hardware repeat on an explicit wallpaper press is swallowed without selecting.
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, selectAt + 100, 1))
        assertEquals(1, wallpapers.index("video"))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(right, selectAt + 150))
        assertEquals(1, wallpapers.index("video"))
    }

    @Test
    fun wallpaperItemsCycleByExplicitPressesWithWrapAndUseWallpaperKeys() {
        val wallpapers = FakeWallpapers().apply {
            set("resolution", listOf("1080p", "720p", "480p"))
            set("video", listOf("Нет", "Один", "Два"))
            set("svg", listOf("Выкл", "Вкл"))
        }
        val engine = BrightnessGestureEngine(initialEnabled = true, wallpapers = wallpapers)
        val t = 17_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.RESOLUTION, engine.panelItem)
        assertEquals("Разрешение + блюр", engine.toUi().panelTitle)
        assertEquals("1080p", engine.toUi().panelValue)

        press(engine, right, at)
        at += 100
        assertEquals("resolution" to 1, wallpapers.selections.last())
        assertEquals("720p", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals("resolution" to 2, wallpapers.selections.last())
        press(engine, right, at)
        at += 100
        assertEquals("resolution" to 0, wallpapers.selections.last())
        assertEquals("1080p", engine.toUi().panelValue)
        press(engine, left, at)
        at += 100
        assertEquals("resolution" to 2, wallpapers.selections.last())
        assertEquals("480p", engine.toUi().panelValue)

        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
        assertEquals("Видеообои", engine.toUi().panelTitle)
        press(engine, right, at)
        at += 100
        assertEquals("video" to 1, wallpapers.selections.last())
        assertEquals("Один", engine.toUi().panelValue)

        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.SVG, engine.panelItem)
        assertEquals("SVG-анимации", engine.toUi().panelTitle)
        press(engine, right, at)
        at += 100
        assertEquals("svg" to 1, wallpapers.selections.last())
        assertEquals("Вкл", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals("svg" to 0, wallpapers.selections.last())
        assertEquals("Выкл", engine.toUi().panelValue)

        // Center/Enter confirms and closes on list items; OK resets only on gain.
        press(engine, center, at)
        at += 100
        assertFalse(engine.sliderVisible)
        assertEquals(BRIGHTNESS_MAX_PERCENT, engine.brightnessPercent)
    }

    @Test
    fun wallpaperWithoutOptionsIsSafeAndConsumed() {
        val wallpapers = FakeWallpapers().apply { set("video", emptyList()) }
        val engine = BrightnessGestureEngine(initialEnabled = true, wallpapers = wallpapers)
        val t = 18_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        repeat(3) {
            press(engine, KEYCODE_DPAD_DOWN, at)
            at += 100
        }
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
        press(engine, right, at)
        at += 100
        assertTrue(wallpapers.selections.isEmpty())
        assertEquals("—", engine.toUi().panelValue)
        press(engine, KEYCODE_DPAD_DOWN, at)
        at += 100
        assertEquals(ControlPanelItem.SVG, engine.panelItem)
        assertTrue(wallpapers.selections.isEmpty())
    }

    @Test
    fun singleOptionVideoAppliesOnExplicitPressAndSwitchesFromSvg() {
        val wallpapers = FakeWallpapers().apply {
            set("video", listOf("Видео"))
            set("svg", listOf("Выкл", "Аврора", "Неон"), initialIndex = 2)
        }
        val engine = BrightnessGestureEngine(initialEnabled = true, wallpapers = wallpapers)
        val t = 18_500_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        repeat(4) {
            press(engine, KEYCODE_DPAD_DOWN, at)
            at += 100
        }
        assertEquals(ControlPanelItem.SVG, engine.panelItem)
        assertEquals("Неон", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals("svg" to 0, wallpapers.selections.last())
        assertEquals("Выкл", engine.toUi().panelValue)

        // Video stays index 0 / labels size 1; an explicit press must still call select(0).
        press(engine, KEYCODE_DPAD_UP, at)
        at += 100
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
        assertEquals("Видео", engine.toUi().panelValue)
        press(engine, right, at)
        at += 100
        assertEquals("video" to 0, wallpapers.selections.last())
        press(engine, left, at)
        at += 100
        assertEquals("video" to 0, wallpapers.selections.last())
        assertEquals(2, wallpapers.selections.count { it.first == "video" })
    }

    @Test
    fun svgOffCyclesToFirstFromOffLeftToLastAndReturnsToSingleVideo() {
        val wallpapers = FakeWallpapers().apply {
            set("video", listOf("Видео"))
            set("svg", listOf("Выкл", "Аврора", "Неон", "Матрица"), initialIndex = 0)
        }
        val engine = BrightnessGestureEngine(initialEnabled = true, wallpapers = wallpapers)
        val t = 18_700_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        repeat(4) {
            press(engine, KEYCODE_DPAD_DOWN, at)
            at += 100
        }
        assertEquals(ControlPanelItem.SVG, engine.panelItem)
        assertEquals("Выкл", engine.toUi().panelValue)

        // Off → right selects the first SVG (index 1).
        press(engine, right, at)
        at += 100
        assertEquals("svg" to 1, wallpapers.selections.last())
        assertEquals("Аврора", engine.toUi().panelValue)
        // First SVG → left returns to Off (index 0).
        press(engine, left, at)
        at += 100
        assertEquals("svg" to 0, wallpapers.selections.last())
        assertEquals("Выкл", engine.toUi().panelValue)
        // Off → left wraps to the last SVG variant.
        press(engine, left, at)
        at += 100
        assertEquals("svg" to 3, wallpapers.selections.last())
        assertEquals("Матрица", engine.toUi().panelValue)

        // Return to the single video option from SVG and select it explicitly.
        press(engine, KEYCODE_DPAD_UP, at)
        at += 100
        assertEquals(ControlPanelItem.VIDEO, engine.panelItem)
        press(engine, right, at)
        at += 100
        assertEquals("video" to 0, wallpapers.selections.last())
        assertEquals("Видео", engine.toUi().panelValue)
    }

    @Test
    fun gainConfirmationClearedByBackTimeoutAndDisconnect() {
        val engine = BrightnessGestureEngine(initialEnabled = true, initialGainDb10 = 60)
        val t = 19_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 100
        press(engine, right, at)
        at += 100
        assertTrue(engine.gainConfirmPending)
        press(engine, back, at)
        at += 100
        assertFalse(engine.sliderVisible)
        assertFalse(engine.gainConfirmPending)
        assertEquals(60, engine.gainDb10)

        openWithMute(engine, at)
        at += longPress + 200
        openGain(engine, at)
        at += 100
        assertEquals("+6.0 дБ", engine.toUi().panelValue)
        assertFalse(engine.gainConfirmedAboveLimit)
        press(engine, right, at)
        at += 100
        assertTrue(engine.gainConfirmPending)
        assertTrue(engine.onSliderIdleTimeout(engine.sliderIdleAtMs))
        assertFalse(engine.sliderVisible)
        assertFalse(engine.gainConfirmPending)
        assertEquals(60, engine.gainDb10)

        engine.restoreGainDb10(120)
        assertEquals("+12.0 дБ", engine.toUi().panelValue)
        assertTrue(engine.gainConfirmedAboveLimit)
        engine.onServiceDisconnected(at + 1_000)
        assertEquals(0, engine.gainDb10)
        assertEquals(BRIGHTNESS_MAX_PERCENT, engine.brightnessPercent)
        assertEquals(ControlPanelItem.BRIGHTNESS, engine.panelItem)
        assertFalse(engine.gainConfirmPending)
        assertFalse(engine.gainConfirmedAboveLimit)
        assertFalse(engine.sliderVisible)
    }

    @Test
    fun gainFormattingAndSingleItemUiState() {
        assertEquals("0.0 дБ", formatGainDb(0))
        assertEquals("+0.1 дБ", formatGainDb(1))
        assertEquals("-0.1 дБ", formatGainDb(-1))
        assertEquals("+6.0 дБ", formatGainDb(60))
        assertEquals("+18.0 дБ", formatGainDb(180))
        assertEquals("-60.0 дБ", formatGainDb(-600))
        assertEquals("Яркость", ControlPanelItem.BRIGHTNESS.title)
        assertEquals("Усиление", ControlPanelItem.GAIN.title)
        assertEquals("Разрешение + блюр", ControlPanelItem.RESOLUTION.title)
        assertEquals("Видеообои", ControlPanelItem.VIDEO.title)
        assertEquals("SVG-анимации", ControlPanelItem.SVG.title)
        assertEquals("resolution", ControlPanelItem.RESOLUTION.key)
        assertEquals("video", ControlPanelItem.VIDEO.key)
        assertEquals("svg", ControlPanelItem.SVG.key)
        val engine = BrightnessGestureEngine(initialEnabled = true, initialGainDb10 = 61)
        val ui = engine.toUi()
        assertEquals(ControlPanelItem.BRIGHTNESS, ui.panelItem)
        assertEquals("Яркость", ui.panelTitle)
        assertEquals("100%", ui.panelValue)
        assertEquals(null, ui.panelHint)
        assertEquals(61, ui.gainDb10)
    }

    @Test
    fun holdingRightFromPlusFivePointNineAtPlusSixShowsOkConfirmationWithoutOvershoot() {
        val engine = BrightnessGestureEngine(initialEnabled = true, initialGainDb10 = 59)
        val t = 20_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 100
        val holdAt = at
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(right, holdAt, 0))
        assertEquals(60, engine.gainDb10)
        assertFalse(engine.gainConfirmPending)
        assertTrue(engine.canStepNext())
        assertFalse(engine.onRepeatTick(holdAt + repeatDelay - 1))
        assertEquals(60, engine.gainDb10)

        // The repeat tick at +6.0 arms the OK prompt instead of stepping over the boundary.
        assertFalse(engine.onRepeatTick(holdAt + repeatDelay))
        assertEquals(60, engine.gainDb10)
        assertTrue(engine.gainConfirmPending)
        assertEquals("+6.0 дБ", engine.toUi().panelValue)
        assertTrue(engine.toUi().panelHint!!.isNotBlank())
        assertFalse(engine.canStepNext())
        for (tick in listOf(holdAt + repeatDelay + 50, holdAt + 2_000, holdAt + 10_000)) {
            assertFalse(engine.onRepeatTick(tick))
            assertEquals(60, engine.gainDb10)
            assertTrue(engine.gainConfirmPending)
        }
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(right, holdAt + 10_100))
        assertEquals(60, engine.gainDb10)
        assertTrue(engine.gainConfirmPending)
    }

    @Test
    fun okResetStopsHeldRepeatSoDeferredTicksCannotReapplyGain() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 21_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 100
        val holdAt = at
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(left, holdAt, 0))
        assertEquals(-1, engine.gainDb10)
        assertTrue(engine.isRepeating)
        assertTrue(engine.canStepNext())

        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyDown(center, holdAt + 100, 0))
        assertEquals(0, engine.gainDb10)
        assertFalse(engine.isRepeating)
        assertFalse(engine.canStepNext())
        assertFalse(engine.onRepeatTick(holdAt + 500))
        assertFalse(engine.onRepeatTick(holdAt + 5_000))
        assertEquals(0, engine.gainDb10)
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(center, holdAt + 150))
        assertEquals(GestureKeyDecision.CONSUME, engine.onKeyUp(left, holdAt + 200))
        assertEquals(0, engine.gainDb10)
        assertTrue(engine.sliderVisible)
    }

    @Test
    fun closingPanelKeepsAppliedGainInProcess() {
        val engine = BrightnessGestureEngine(initialEnabled = true)
        val t = 22_000_000L
        openWithMute(engine, t)
        var at = t + longPress + 200
        openGain(engine, at)
        at += 100
        press(engine, right, at)
        at += 100
        press(engine, right, at)
        at += 100
        assertEquals(2, engine.gainDb10)
        press(engine, back, at)
        at += 100
        assertFalse(engine.sliderVisible)
        assertEquals(2, engine.gainDb10)

        openWithMute(engine, at)
        at += longPress + 200
        assertEquals(ControlPanelItem.BRIGHTNESS, engine.panelItem)
        openGain(engine, at)
        at += 100
        assertEquals("+0.2 дБ", engine.toUi().panelValue)
        assertTrue(engine.onSliderIdleTimeout(engine.sliderIdleAtMs))
        assertFalse(engine.sliderVisible)
        assertEquals(2, engine.gainDb10)
    }

    @Test
    fun gainTrackerSeparatesRampTargetFromConfirmedValue() {
        val tracker = GainControlTracker()
        assertTrue(tracker.shouldApply(120, explicit = true))
        assertTrue(tracker.shouldApply(120, explicit = false))
        tracker.beginApply(120, explicit = true)
        assertEquals(120, tracker.rampTargetDb10)
        assertEquals(0, tracker.confirmedDb10)
        assertFalse(tracker.shouldApply(120, explicit = true))

        tracker.onRamping(5)
        assertEquals(120, tracker.rampTargetDb10)
        assertEquals(5, tracker.confirmedDb10)
        tracker.onActive(120)
        assertEquals(120, tracker.confirmedDb10)

        // A new target during a ramp is separate from the last confirmed value.
        assertTrue(tracker.shouldApply(180, explicit = false))
        tracker.beginApply(180, explicit = false)
        assertEquals(180, tracker.rampTargetDb10)
        assertEquals(120, tracker.confirmedDb10)
        tracker.onActive(180)
        assertEquals(180, tracker.confirmedDb10)
    }

    @Test
    fun gainTrackerResetsOnRefusalAsyncErrorAndUnexpectedIdleWithoutAutoRetry() {
        val tracker = GainControlTracker()
        tracker.beginApply(180, explicit = true)
        tracker.onActive(180)

        // Async ERROR resets actual UI bookkeeping and refuses automatic re-apply.
        tracker.onError(GAIN_ERROR_HINT)
        assertEquals(0, tracker.rampTargetDb10)
        assertEquals(0, tracker.confirmedDb10)
        assertEquals(GAIN_ERROR_HINT, tracker.errorHint)
        assertFalse(tracker.shouldApply(180, explicit = false))
        assertFalse(tracker.shouldApply(180, explicit = false))
        assertTrue(tracker.shouldApply(180, explicit = true))
        tracker.beginApply(180, explicit = true)
        assertEquals(null, tracker.errorHint)

        // Synchronous refusal resets target and confirmed as well.
        tracker.beginApply(90, explicit = false)
        tracker.onActive(90)
        tracker.onError(GAIN_CONTROL_LOST_HINT)
        assertEquals(0, tracker.rampTargetDb10)
        assertEquals(0, tracker.confirmedDb10)
        assertEquals(GAIN_CONTROL_LOST_HINT, tracker.errorHint)

        // Unexpected IDLE while a target is active is an error, not a silent success.
        tracker.beginApply(30, explicit = true)
        assertTrue(tracker.onIdle())
        assertEquals(0, tracker.rampTargetDb10)
        assertEquals(0, tracker.confirmedDb10)
        assertEquals(GAIN_ERROR_HINT, tracker.errorHint)

        tracker.reset()
        assertEquals(0, tracker.rampTargetDb10)
        assertEquals(0, tracker.confirmedDb10)
        assertEquals(null, tracker.errorHint)
        assertFalse(tracker.onIdle())
    }

    @Test
    fun gainAttachGuardIsScopedToExplicitNonZeroCallAndRestored() {
        var guard: (() -> Boolean)? = null
        var seen: (() -> Boolean)? = null
        var seenTarget = -1
        val accepted = applyGainWithAttachGuard(
            targetDb10 = 50,
            allowAttach = true,
            getGuard = { guard },
            setGuard = { guard = it },
            apply = { target ->
                seenTarget = target
                seen = guard
                true
            },
        )
        assertTrue(accepted)
        assertEquals(50, seenTarget)
        assertTrue(seen != null)
        assertTrue(seen!!.invoke())
        assertEquals(null, guard)

        val previous: () -> Boolean = { false }
        guard = previous
        var seenDuringCall: (() -> Boolean)? = null
        val second = applyGainWithAttachGuard(
            targetDb10 = 40,
            allowAttach = true,
            getGuard = { guard },
            setGuard = { guard = it },
            apply = {
                seenDuringCall = guard
                guard!!.invoke()
                true
            },
        )
        assertTrue(second)
        assertTrue(guard === previous)
        assertTrue(seenDuringCall != null && seenDuringCall !== previous)
        assertTrue(seenDuringCall!!.invoke())

        runCatching {
            applyGainWithAttachGuard(
                targetDb10 = 40,
                allowAttach = true,
                getGuard = { guard },
                setGuard = { guard = it },
                apply = { throw IllegalStateException("apply failed") },
            )
        }
        assertTrue(guard === previous)

        seen = null
        guard = previous
        applyGainWithAttachGuard(
            targetDb10 = 40,
            allowAttach = false,
            getGuard = { guard },
            setGuard = { guard = it },
            apply = {
                seen = guard
                true
            },
        )
        assertTrue(seen === previous)
        applyGainWithAttachGuard(
            targetDb10 = 0,
            allowAttach = true,
            getGuard = { guard },
            setGuard = { guard = it },
            apply = {
                seen = guard
                true
            },
        )
        assertTrue(seen === previous)
        assertTrue(guard === previous)
    }

    @Test
    fun syncIdleDuringApplyZeroRecordsExpectedTargetAndDelayedIdleIsSafe() {
        val failures = mutableListOf<String>()
        val audio = FakeGainAudio()
        val coordinator = GainControlCoordinator(audio) { failures += it }
        audio.coordinator = coordinator
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(120, explicit = true))
        assertEquals(120, coordinator.rampTargetDb10)
        assertEquals(0, coordinator.confirmedDb10)
        assertTrue(audio.attached)

        // applyGain(0) emits IDLE on Main.immediate BEFORE returning true.
        assertTrue(coordinator.reconcile(0, explicit = true))
        val zeroStart = audio.events.indexOf("applyStart:0")
        val emitIdle = audio.events.indexOf("emitIdle")
        val zeroEnd = audio.events.indexOf("applyEnd:0")
        assertTrue(zeroStart >= 0 && emitIdle == zeroStart + 1 && zeroEnd == emitIdle + 1)
        assertEquals(0, coordinator.rampTargetDb10)
        assertEquals(0, coordinator.confirmedDb10)
        assertEquals(null, coordinator.errorHint)
        assertTrue(failures.isEmpty())
        assertFalse(audio.attached)

        // Delayed IDLE for target 0 also must not be treated as an unexpected loss.
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(50, explicit = true))
        assertTrue(audio.attached)
        audio.syncIdleOnZero = false
        assertTrue(coordinator.reconcile(0, explicit = true))
        assertEquals(0, coordinator.rampTargetDb10)
        assertEquals(null, coordinator.errorHint)
        assertFalse(coordinator.onAudioIdle())
        assertEquals(null, coordinator.errorHint)
        assertTrue(failures.isEmpty())

        // A delayed IDLE while a nonzero target is expected is an error and stops auto-retry.
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(40, explicit = true))
        audio.attached = false
        assertTrue(coordinator.onAudioIdle())
        assertEquals(GAIN_ERROR_HINT, coordinator.errorHint)
        assertEquals(1, failures.size)
        assertEquals(0, coordinator.rampTargetDb10)
        assertEquals(0, coordinator.confirmedDb10)
        val callsBeforeRetry = audio.calls.size
        assertFalse(coordinator.reconcile(40, explicit = false))
        assertEquals(callsBeforeRetry, audio.calls.size)
    }

    @Test
    fun syncRefusalAndSynchronousErrorResetZeroWithoutOverwritingError() {
        val failures = mutableListOf<String>()
        val audio = FakeGainAudio()
        val coordinator = GainControlCoordinator(audio) { failures += it }
        audio.coordinator = coordinator

        // Refusal without a hold/guard resets target to 0, records error, no auto-retry.
        assertFalse(coordinator.reconcile(40, explicit = false))
        assertEquals(0, coordinator.rampTargetDb10)
        assertEquals(0, coordinator.confirmedDb10)
        assertEquals(GAIN_ERROR_HINT, coordinator.errorHint)
        assertEquals(listOf("applyStart:40", "applyEnd:40"), audio.events)
        assertEquals(1, failures.size)
        assertTrue(audio.guardDuringCall == null)
        val callsAfterRefusal = audio.calls.size
        assertFalse(coordinator.reconcile(40, explicit = false))
        assertEquals(callsAfterRefusal, audio.calls.size)

        // Explicit retry clears the error and applies with a temporary guard.
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(40, explicit = true))
        assertEquals(null, coordinator.errorHint)
        assertTrue(audio.attached)
        assertTrue(audio.guard == null)

        // A synchronous ERROR raised during applyGain must survive the true return and restore.
        audio.syncErrorDuringApply = GAIN_CONTROL_LOST_HINT
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertFalse(coordinator.reconcile(80, explicit = true))
        assertEquals(GAIN_CONTROL_LOST_HINT, coordinator.errorHint)
        assertEquals(2, failures.size)
        assertEquals(GAIN_CONTROL_LOST_HINT, failures.last())
        assertEquals(0, coordinator.rampTargetDb10)
        assertEquals(0, coordinator.confirmedDb10)
        assertTrue(audio.guard == null)
    }

    @Test
    fun repeatReattachesThroughZeroOnlyDuringSameExplicitHoldBothDirections() {
        for (direction in listOf(1, -1)) {
            val failures = mutableListOf<String>()
            val audio = FakeGainAudio()
            val coordinator = GainControlCoordinator(audio) { failures += it }
            audio.coordinator = coordinator
            coordinator.onExplicitAdjustmentStarted()
            coordinator.updateAdjustmentActive(true)
            assertTrue(coordinator.reconcile(direction, explicit = true))
            assertTrue(audio.attached)
            assertTrue(audio.guard == null)

            // Repeat hits 0: applyGain(0) releases the backend and emits IDLE synchronously.
            assertTrue(coordinator.reconcile(0, explicit = false))
            assertFalse(audio.attached)
            assertEquals(null, coordinator.errorHint)
            assertEquals(0, coordinator.rampTargetDb10)

            // The next repeat in the SAME continued hold may re-attach, with guard scoped to call.
            assertTrue(coordinator.reconcile(direction, explicit = false))
            assertTrue(audio.guardDuringCall != null)
            assertTrue(audio.lastGuardAllowed)
            assertTrue(audio.attached)
            assertTrue(audio.guard == null)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun repeatNeverReattachesAfterErrorReleaseOkCloseSwitchOrDisconnect() {
        // Error during the hold disarms re-attachment even if the key still looks held.
        run {
            val failures = mutableListOf<String>()
            val audio = FakeGainAudio()
            val coordinator = GainControlCoordinator(audio) { failures += it }
            audio.coordinator = coordinator
            coordinator.onExplicitAdjustmentStarted()
            coordinator.updateAdjustmentActive(true)
            assertTrue(coordinator.reconcile(1, explicit = true))
            audio.attached = false
            coordinator.onAudioError(GAIN_ERROR_HINT)
            assertEquals(GAIN_ERROR_HINT, coordinator.errorHint)
            coordinator.updateAdjustmentActive(true)
            val callsBefore = audio.calls.size
            assertFalse(coordinator.reconcile(2, explicit = false))
            assertEquals(callsBefore, audio.calls.size)
            assertFalse(audio.attached)
        }

        for (interruption in listOf("release", "ok", "close", "switch", "disconnect")) {
            val failures = mutableListOf<String>()
            val audio = FakeGainAudio()
            val coordinator = GainControlCoordinator(audio) { failures += it }
            audio.coordinator = coordinator
            coordinator.onExplicitAdjustmentStarted()
            coordinator.updateAdjustmentActive(true)
            assertTrue(coordinator.reconcile(1, explicit = true))
            assertTrue(audio.attached)
            audio.attached = false
            when (interruption) {
                "release", "ok", "close", "switch" -> coordinator.updateAdjustmentActive(false)
                "disconnect" -> coordinator.release()
            }
            val callsBefore = audio.calls.size
            assertFalse(coordinator.reconcile(2, explicit = false))
            assertEquals(callsBefore + 1, audio.calls.size)
            assertTrue(audio.guardDuringCall == null)
            assertFalse(audio.lastGuardAllowed)
            assertFalse(audio.attached)
            assertTrue(coordinator.errorHint != null)
            assertTrue(failures.isNotEmpty())
        }
    }

    @Test
    fun gainErrorHintOnlyShownOnGainAndClearedByCloseOrReset() {
        val gainUi = BrightnessGestureUiState(
            panelItem = ControlPanelItem.GAIN,
            panelHint = "normal",
            sliderVisible = true,
        )
        val brightnessUi = BrightnessGestureUiState(
            panelItem = ControlPanelItem.BRIGHTNESS,
            panelHint = "normal",
            sliderVisible = true,
        )
        assertEquals(GAIN_ERROR_HINT, controlPanelHintFor(gainUi, GAIN_ERROR_HINT))
        assertEquals("normal", controlPanelHintFor(brightnessUi, GAIN_ERROR_HINT))
        assertEquals("normal", controlPanelHintFor(gainUi, null))
        assertEquals("normal", controlPanelHintFor(gainUi.copy(sliderVisible = false), GAIN_ERROR_HINT))

        val failures = mutableListOf<String>()
        val audio = FakeGainAudio()
        val coordinator = GainControlCoordinator(audio) { failures += it }
        audio.coordinator = coordinator
        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(20, explicit = true))
        coordinator.onAudioError(GAIN_ERROR_HINT)
        assertTrue(coordinator.errorHint != null)
        coordinator.onPanelClosed()
        assertEquals(null, coordinator.errorHint)
        audio.attached = false
        val callsBefore = audio.calls.size
        assertFalse(coordinator.reconcile(40, explicit = false))
        assertEquals(callsBefore + 1, audio.calls.size)
        assertTrue(audio.guardDuringCall == null)
        assertFalse(audio.attached)

        coordinator.onExplicitAdjustmentStarted()
        coordinator.updateAdjustmentActive(true)
        assertTrue(coordinator.reconcile(20, explicit = true))
        coordinator.onAudioError(GAIN_ERROR_HINT)
        coordinator.clearError()
        assertEquals(null, coordinator.errorHint)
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
