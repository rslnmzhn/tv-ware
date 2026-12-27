package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {
    private val minute = 60_000L

    @Test
    fun startsCountsDownAndCancelsWithSimulatedClock() {
        val engine = SleepTimerEngine()
        val startAt = 10_000_000L
        assertEquals(60, engine.selectedMinutes)
        assertTrue(engine.start(startAt, 45))
        assertTrue(engine.active)
        assertEquals(startAt + 45 * minute, engine.endAtMs)
        assertEquals(45 * minute, engine.remainingMs(startAt))
        assertEquals(10 * minute, engine.remainingMs(startAt + 35 * minute))
        assertEquals(0L, engine.remainingMs(startAt + 50 * minute))

        assertTrue(engine.adjustActive(startAt + 35 * minute, 10))
        assertEquals(20 * minute, engine.remainingMs(startAt + 35 * minute))
        assertTrue(engine.adjustActive(startAt + 35 * minute, -1000))
        assertEquals(SLEEP_TIMER_MIN_REMAINING_MS, engine.remainingMs(startAt + 35 * minute))

        assertTrue(engine.cancel())
        assertFalse(engine.active)
        assertEquals(SleepTimerResult.CANCELLED, engine.lastResult)
        assertFalse(engine.cancel())
        assertEquals(0L, engine.remainingMs(startAt))
    }

    @Test
    fun warningWindowAndExpiryDoNotNeedRealSleep() {
        val engine = SleepTimerEngine(30)
        val startAt = 50_000_000L
        engine.start(startAt, 30)
        val endAt = startAt + 30 * minute

        assertFalse(engine.isWarning(endAt - SLEEP_TIMER_WARNING_MS - 1))
        assertTrue(engine.isWarning(endAt - SLEEP_TIMER_WARNING_MS))
        assertTrue(engine.isWarning(endAt - 1))
        assertFalse(engine.isWarning(endAt))
        assertEquals(60_000L, engine.remainingMs(endAt - SLEEP_TIMER_WARNING_MS))
        assertEquals(1L, engine.remainingMs(endAt - 1))

        assertFalse(engine.expireIfDue(endAt - 1))
        assertTrue(engine.active)
        assertTrue(engine.expireIfDue(endAt))
        assertFalse(engine.active)
        assertFalse(engine.expireIfDue(endAt + 1_000))
        assertFalse(engine.isWarning(endAt))
        val ui = engine.toUi(endAt, accessibilityEnabled = true, exactAlarmAllowed = false)
        assertFalse(ui.active)
        assertFalse(ui.warning)
        assertTrue(ui.accessibilityEnabled)
        assertFalse(ui.exactAlarmAllowed)
    }

    @Test
    fun selectedDurationIsBoundedAndAdjustable() {
        val engine = SleepTimerEngine(60)
        assertEquals(65, engine.adjustSelected(5))
        assertEquals(60, engine.adjustSelected(-5))
        assertEquals(SLEEP_TIMER_MIN_SELECT_MINUTES, engine.selectMinutes(-100))
        assertEquals(SLEEP_TIMER_MAX_SELECT_MINUTES, engine.selectMinutes(10_000))
        assertTrue(SLEEP_TIMER_PRESETS_MINUTES.contains(15))
        assertTrue(SLEEP_TIMER_PRESETS_MINUTES.contains(120))
        assertEquals(SLEEP_TIMER_PRESETS_MINUTES.sorted(), SLEEP_TIMER_PRESETS_MINUTES)
    }

    @Test
    fun restoreFiresRecentExpiryAndSkipsStaleTimer() {
        val startAt = 100_000_000L
        val endAt = startAt + 20 * minute
        val engine = SleepTimerEngine()

        assertTrue(engine.restore(true, endAt, 30, SleepTimerResult.NONE, endAt - minute))
        assertEquals(30, engine.selectedMinutes)
        assertEquals(minute, engine.remainingMs(endAt - minute))

        assertTrue(engine.restore(true, endAt, 30, SleepTimerResult.NONE, endAt + minute))
        assertTrue(engine.expireIfDue(endAt + minute))
        assertFalse(engine.active)

        assertFalse(
            engine.restore(
                active = true,
                endAtMs = endAt,
                selectedMinutes = 30,
                lastResult = SleepTimerResult.NONE,
                nowMs = endAt + SLEEP_TIMER_EXPIRY_GRACE_MS + 1,
            ),
        )
        assertFalse(engine.active)
        assertEquals(SleepTimerResult.MISSED, engine.lastResult)

        assertTrue(engine.restore(true, endAt, 25, SleepTimerResult.NONE, endAt - minute))
        assertFalse(
            engine.restore(
                active = false,
                endAtMs = endAt,
                selectedMinutes = 25,
                lastResult = SleepTimerResult.NONE,
                nowMs = endAt - minute,
            ),
        )
        assertFalse(engine.active)
    }

    @Test
    fun formatsRemainingTimeAndResultMessages() {
        assertEquals("00:00", formatSleepRemaining(-5_000))
        assertEquals("00:00", formatSleepRemaining(0))
        assertEquals("00:01", formatSleepRemaining(1))
        assertEquals("00:01", formatSleepRemaining(1_000))
        assertEquals("00:59", formatSleepRemaining(58_001))
        assertEquals("01:00", formatSleepRemaining(60_000))
        assertEquals("59:59", formatSleepRemaining(59 * minute + 59_000))
        assertEquals("1:00:00", formatSleepRemaining(60 * minute))
        assertEquals("1:01:01", formatSleepRemaining(61 * minute + 1_000))
        assertEquals("Сон через 01:00", formatSleepWarning(60_000))
        assertEquals(null, sleepTimerResultMessage(SleepTimerResult.NONE))
        assertTrue(sleepTimerResultMessage(SleepTimerResult.COMPLETED)!!.isNotBlank())
        assertTrue(sleepTimerResultMessage(SleepTimerResult.ACCESSIBILITY_UNAVAILABLE)!!.isNotBlank())
        assertTrue(sleepTimerResultMessage(SleepTimerResult.LOCK_FAILED)!!.isNotBlank())
        assertTrue(sleepTimerResultMessage(SleepTimerResult.HOME_FAILED)!!.isNotBlank())
    }
}
