package com.tvware.launcher.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudioGainControllerTest {
    private lateinit var scheduler: FakeScheduler
    private lateinit var effect: FakeEffect
    private lateinit var factory: FakeFactory

    @Before
    fun setUp() {
        freshSetup()
    }

    @After
    fun tearDown() {
        AudioGainController.configureForTest(FakeScheduler(), FakeFactory(FakeEffect()))
    }

    private fun freshSetup(configure: FakeEffect.() -> Unit = {}): FakeEffect {
        scheduler = FakeScheduler()
        effect = FakeEffect().apply(configure)
        factory = FakeFactory(effect)
        AudioGainController.configureForTest(scheduler, factory)
        return effect
    }

    private fun advanceRamp() {
        var guard = 0
        while (scheduler.pendingCount() > 0) {
            scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)
            guard++
            check(guard < 1000) { "ramp did not finish" }
        }
    }

    private fun assertNoGainJump(writes: List<Float>, maxStepDb: Float = 0.5f) {
        var previous = 0.0f
        for (value in writes) {
            assertTrue("gain step too large: $previous -> $value", kotlin.math.abs(value - previous) <= maxStepDb + 0.0001f)
            assertTrue("gain outside range: $value", value in -60.0f..18.0f)
            previous = value
        }
    }

    private fun limiterMismatches(): List<Pair<String, (FakeEffect, Int) -> Unit>> = listOf(
        "attackTime" to { e, ch -> e.limiterAttackMs[ch] = 1.5f },
        "releaseTime" to { e, ch -> e.limiterReleaseMs[ch] = 61.0f },
        "linkGroup" to { e, ch -> e.limiterLinkGroup[ch] = 1 },
    )

    @Test
    fun limiterReadbackPolicyCoversAllFieldsPrecisionAndMismatches() {
        assertTrue(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 20.0f, -1.0f, 0.0f))
        // Float readback tolerance 0.01: tiny float transport error is accepted.
        assertTrue(isLimiterReadbackValid(true, true, 0, 1.009f, 60.009f, 20.009f, -0.991f, 0.009f))
        assertFalse(isLimiterReadbackValid(false, true, 0, 1.0f, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, false, 0, 1.0f, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 1, 1.0f, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, -1, 1.0f, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.02f, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.02f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 10.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 20.0f, -2.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 20.0f, -1.0f, 0.1f))
        assertFalse(isLimiterReadbackValid(true, true, 0, Float.NaN, 60.0f, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, Float.POSITIVE_INFINITY, 20.0f, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, Float.NaN, -1.0f, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 20.0f, Float.NaN, 0.0f))
        assertFalse(isLimiterReadbackValid(true, true, 0, 1.0f, 60.0f, 20.0f, -1.0f, Float.NaN))
    }

    @Test
    fun idleZeroAndOutOfRangeNeverCreateEffect() {
        assertTrue(AudioGainController.applyGain(0))
        assertEquals(0, factory.created)
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertEquals(0, AudioGainController.state.value.appliedDb10)
        assertEquals(0, scheduler.pendingCount())

        assertFalse(AudioGainController.applyGain(-601))
        assertFalse(AudioGainController.applyGain(181))
        assertEquals(0, factory.created)
        assertEquals(0, effect.gainWrites.size)
        assertEquals(AudioGainError.OUT_OF_RANGE, AudioGainController.state.value.lastError)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)

        assertTrue(AudioGainController.applyGain(0))
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertNull(AudioGainController.state.value.lastError)
        assertEquals(0, factory.created)
    }

    @Test
    fun applyGainRequiresMainThread() {
        scheduler.mainThread = false
        assertFalse(AudioGainController.applyGain(-100))
        assertEquals(0, factory.created)
        assertEquals(0, effect.gainWrites.size)
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertNull(AudioGainController.state.value.lastError)
    }

    @Test
    fun negativeFullRangeRampsSmoothlyAndReadsBack() {
        assertTrue(AudioGainController.applyGain(AUDIO_GAIN_MIN_DB10))
        assertEquals(1, factory.created)
        assertEquals(1, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.enabledState)
        assertEquals(1, effect.gainWrites.size)
        assertEquals(-0.5, effect.lastGainDb.toDouble(), 0.001)
        assertEquals(AudioGainPhase.RAMPING, AudioGainController.state.value.phase)
        assertEquals(-5, AudioGainController.state.value.appliedDb10)
        assertEquals(-600, AudioGainController.state.value.targetDb10)

        advanceRamp()

        assertEquals(AudioGainPhase.ACTIVE, AudioGainController.state.value.phase)
        assertEquals(-600, AudioGainController.state.value.appliedDb10)
        assertEquals(-600, AudioGainController.state.value.targetDb10)
        assertEquals(120, effect.gainWrites.size)
        assertEquals(-60.0, effect.lastGainDb.toDouble(), 0.001)
        assertNoGainJump(effect.gainWrites)
        assertTrue(effect.gainWrites.zipWithNext().all { (a, b) -> b <= a })
        assertEquals(0, scheduler.pendingCount())
        assertTrue(effect.limiterChecks > 0)
    }

    @Test
    fun positiveFullRangeRequiresLimiterAndStopsAtMaximum() {
        assertTrue(AudioGainController.applyGain(AUDIO_GAIN_MAX_DB10))
        assertEquals(1, effect.enableCalls)
        assertTrue(effect.enabledState)

        advanceRamp()

        assertEquals(AudioGainPhase.ACTIVE, AudioGainController.state.value.phase)
        assertEquals(180, AudioGainController.state.value.appliedDb10)
        assertEquals(36, effect.gainWrites.size)
        assertEquals(18.0, effect.lastGainDb.toDouble(), 0.001)
        assertNoGainJump(effect.gainWrites)
        assertTrue(effect.gainWrites.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("limiter must be checked for creation, pre-check and every positive step", effect.limiterChecks >= 38)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun retargetMidRampContinuesFromCurrentGainWithoutJump() {
        assertTrue(AudioGainController.applyGain(-600))
        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS * 3)
        val before = AudioGainController.state.value.appliedDb10
        assertEquals(-20, before)
        val writesBefore = effect.gainWrites.size
        assertEquals(4, writesBefore)

        assertTrue(AudioGainController.applyGain(180))
        assertEquals(before + AUDIO_GAIN_STEP_DB10, AudioGainController.state.value.appliedDb10)
        assertEquals((before + AUDIO_GAIN_STEP_DB10) / 10.0, effect.gainWrites[writesBefore].toDouble(), 0.001)

        advanceRamp()

        assertEquals(AudioGainPhase.ACTIVE, AudioGainController.state.value.phase)
        assertEquals(180, AudioGainController.state.value.appliedDb10)
        assertEquals(18.0, effect.lastGainDb.toDouble(), 0.001)
        assertNoGainJump(effect.gainWrites)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun zeroRampsToZeroThenDisablesAndReleases() {
        assertTrue(AudioGainController.applyGain(-100))
        advanceRamp()
        assertEquals(AudioGainPhase.ACTIVE, AudioGainController.state.value.phase)
        assertEquals(-100, AudioGainController.state.value.appliedDb10)

        assertTrue(AudioGainController.applyGain(0))
        assertEquals(AudioGainPhase.RAMPING, AudioGainController.state.value.phase)
        assertEquals(-95, AudioGainController.state.value.appliedDb10)
        assertTrue(effect.enabledState)
        assertFalse(effect.released)

        advanceRamp()

        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertEquals(0, AudioGainController.state.value.appliedDb10)
        assertEquals(0, AudioGainController.state.value.targetDb10)
        assertNull(AudioGainController.state.value.lastError)
        assertFalse(effect.enabledState)
        assertTrue(effect.released)
        assertEquals(1, effect.releaseCount)
        assertEquals(0.0, effect.lastGainDb.toDouble(), 0.0001)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun releaseCancelsRampAndCleansUp() {
        assertTrue(AudioGainController.applyGain(-200))
        assertEquals(AudioGainPhase.RAMPING, AudioGainController.state.value.phase)
        val writesBeforeRelease = effect.gainWrites.size

        AudioGainController.release()

        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertEquals(0, AudioGainController.state.value.appliedDb10)
        assertFalse(effect.enabledState)
        assertTrue(effect.released)
        assertEquals(0.0, effect.lastGainDb.toDouble(), 0.0001)
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(1_000)
        assertEquals(writesBeforeRelease + 1, effect.gainWrites.size)
        assertEquals(0.0, effect.lastGainDb.toDouble(), 0.0001)
    }

    @Test
    fun releaseOffMainPostsCleanupToMain() {
        assertTrue(AudioGainController.applyGain(-100))
        advanceRamp()
        scheduler.mainThread = false
        AudioGainController.release()
        assertEquals(1, scheduler.pendingCount())
        assertFalse(effect.released)

        scheduler.mainThread = true
        scheduler.advanceBy(0)

        assertEquals(0, scheduler.pendingCount())
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertTrue(effect.released)
        assertFalse(effect.enabledState)
    }

    @Test
    fun attachGateFailsClosedWithoutExplicitConfirmation() {
        freshSetup()
        AudioGainController.canAttachEffect = null
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(0, factory.created)
        assertEquals(0, effect.gainWrites.size)
        assertFalse(effect.released)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.EFFECT_ATTACH_NOT_CONFIRMED, AudioGainController.state.value.lastError)
        assertFalse(AudioGainController.state.value.controlLost)

        assertTrue(AudioGainController.applyGain(0))
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertNull(AudioGainController.state.value.lastError)

        AudioGainController.canAttachEffect = { false }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(0, factory.created)

        AudioGainController.canAttachEffect = { throw IllegalStateException("guard failed") }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(0, factory.created)
        assertEquals(AudioGainError.EFFECT_ATTACH_NOT_CONFIRMED, AudioGainController.state.value.lastError)

        AudioGainController.canAttachEffect = { true }
        assertTrue(AudioGainController.applyGain(-50))
        assertEquals(1, factory.created)
    }

    @Test
    fun creationRejectsInitiallyEnabledWithoutModifyingPreExistingEffect() {
        freshSetup { enabledState = true }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertTrue(effect.released)
        assertTrue(effect.enabledState)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.EFFECT_NOT_INITIALLY_DISABLED, AudioGainController.state.value.lastError)
        assertFalse(AudioGainController.state.value.controlLost)
    }

    @Test
    fun creationRejectsControlNotGrantedAndInvokesCallbackOnce() {
        freshSetup { control = false }
        var lostCallbacks = 0
        AudioGainController.onControlLost = { lostCallbacks++ }

        assertFalse(AudioGainController.applyGain(-50))

        assertEquals(1, lostCallbacks)
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.gainWrites.size)
        assertTrue(effect.released)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.CONTROL_NOT_GRANTED, AudioGainController.state.value.lastError)
        assertTrue(AudioGainController.state.value.controlLost)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun creationRejectsLimiterNotReadyAndZeroCanResetError() {
        freshSetup { limiterReady = false }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertTrue(effect.released)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.LIMITER_NOT_READY, AudioGainController.state.value.lastError)

        assertTrue(AudioGainController.applyGain(0))
        assertEquals(AudioGainPhase.IDLE, AudioGainController.state.value.phase)
        assertNull(AudioGainController.state.value.lastError)
    }

    @Test
    fun creationRejectsWrongArchitectureChannelCountAndNonZeroInitialGain() {
        freshSetup { neutralStages = false }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.INVALID_ARCHITECTURE, AudioGainController.state.value.lastError)
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertTrue(effect.released)

        freshSetup { channelCountValue = 1 }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.INVALID_ARCHITECTURE, AudioGainController.state.value.lastError)
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertTrue(effect.released)

        freshSetup { setStoredGain(0.5f) }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.INITIAL_GAIN_NONZERO, AudioGainController.state.value.lastError)
        assertEquals(0, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertTrue(effect.released)
    }

    @Test
    fun creationEnableFailureCleansUp() {
        freshSetup { enableResult = -5 }
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.ENABLE_FAILED, AudioGainController.state.value.lastError)
        assertEquals(1, effect.enableCalls)
        assertEquals(0, effect.disableCalls)
        assertTrue(effect.gainWrites.isEmpty())
        assertFalse(effect.enabledState)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun factoryFailuresAreMappedAndDoNotCreateActiveEffect() {
        factory.failure = GainEffectException(AudioGainError.EFFECT_UNAVAILABLE)
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.EFFECT_UNAVAILABLE, AudioGainController.state.value.lastError)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertFalse(AudioGainController.state.value.controlLost)
        assertEquals(1, factory.created)

        freshSetup()
        factory.failure = IllegalStateException("boom")
        assertFalse(AudioGainController.applyGain(-50))
        assertEquals(AudioGainError.EFFECT_CREATE_FAILED, AudioGainController.state.value.lastError)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(0, effect.gainWrites.size)
        assertFalse(effect.released)
    }

    @Test
    fun controlLostEventDuringRampReleasesAndInvokesCallbackOnce() {
        var lostCallbacks = 0
        AudioGainController.onControlLost = { lostCallbacks++ }
        assertTrue(AudioGainController.applyGain(-100))
        assertEquals(AudioGainPhase.RAMPING, AudioGainController.state.value.phase)

        effect.control = false
        effect.fireControl(false)

        assertEquals(1, lostCallbacks)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.CONTROL_LOST, AudioGainController.state.value.lastError)
        assertTrue(AudioGainController.state.value.controlLost)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
        val writesAfterLoss = effect.gainWrites.size
        scheduler.advanceBy(1_000)
        assertEquals(writesAfterLoss, effect.gainWrites.size)

        effect.fireControl(false)
        assertEquals(1, lostCallbacks)
    }

    @Test
    fun controlLossDetectedOnApplyWhileActive() {
        assertTrue(AudioGainController.applyGain(-50))
        advanceRamp()
        var lostCallbacks = 0
        AudioGainController.onControlLost = { lostCallbacks++ }
        effect.control = false

        assertFalse(AudioGainController.applyGain(-100))

        assertEquals(1, lostCallbacks)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.CONTROL_LOST, AudioGainController.state.value.lastError)
        assertTrue(AudioGainController.state.value.controlLost)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun controlLossDetectedDuringScheduledStepWithoutListenerEvent() {
        var lostCallbacks = 0
        AudioGainController.onControlLost = { lostCallbacks++ }
        assertTrue(AudioGainController.applyGain(-100))
        effect.control = false

        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)

        assertEquals(1, lostCallbacks)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.CONTROL_LOST, AudioGainController.state.value.lastError)
        assertTrue(AudioGainController.state.value.controlLost)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun positiveGainRejectedWhenLimiterNotReadyBeforeRamp() {
        assertTrue(AudioGainController.applyGain(-50))
        advanceRamp()
        effect.limiterReady = false

        assertFalse(AudioGainController.applyGain(50))

        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.LIMITER_NOT_READY, AudioGainController.state.value.lastError)
        assertFalse(AudioGainController.state.value.controlLost)
        assertTrue(effect.released)
        assertFalse(effect.enabledState)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun positiveGainStopsOnNextStepWhenLimiterReadbackBecomesUnready() {
        assertTrue(AudioGainController.applyGain(20))
        assertEquals(5, AudioGainController.state.value.appliedDb10)
        effect.limiterReady = false

        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)

        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.LIMITER_NOT_READY, AudioGainController.state.value.lastError)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
        assertTrue(effect.gainWrites.none { it > 0.5f })
    }

    @Test
    fun positiveGainCreationRejectsAttackReleaseAndLinkGroupMismatchOnBothChannels() {
        for ((name, mutate) in limiterMismatches()) {
            for (channel in 0..1) {
                freshSetup { mutate(this, channel) }
                var controlLostCallbacks = 0
                AudioGainController.onControlLost = { controlLostCallbacks++ }

                assertFalse("$name mismatch on channel $channel must reject positive gain", AudioGainController.applyGain(10))

                assertEquals(0, effect.enableCalls)
                assertEquals(0, effect.disableCalls)
                assertTrue("no gain writes before limiter validation", effect.gainWrites.isEmpty())
                assertTrue(effect.released)
                assertFalse(effect.enabledState)
                assertEquals(0, controlLostCallbacks)
                assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
                assertEquals(AudioGainError.LIMITER_NOT_READY, AudioGainController.state.value.lastError)
                assertFalse(AudioGainController.state.value.controlLost)
                assertEquals(0, scheduler.pendingCount())

                scheduler.advanceBy(1_000)
                assertEquals("ERROR state must persist", AudioGainPhase.ERROR, AudioGainController.state.value.phase)
            }
        }
    }

    @Test
    fun positiveGainRampStopsWhenAttackReleaseOrLinkGroupChangesOnEitherChannel() {
        for ((name, mutate) in limiterMismatches()) {
            for (channel in 0..1) {
                freshSetup()
                var controlLostCallbacks = 0
                AudioGainController.onControlLost = { controlLostCallbacks++ }
                assertTrue("$name channel $channel initial positive step", AudioGainController.applyGain(20))
                assertEquals(AudioGainPhase.RAMPING, AudioGainController.state.value.phase)
                assertEquals(5, AudioGainController.state.value.appliedDb10)
                assertTrue("limiter checked for first positive step", effect.limiterChecks > 0)

                mutate(effect, channel)
                scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)

                assertEquals("$name mismatch on channel $channel must stop positive ramp", AudioGainPhase.ERROR, AudioGainController.state.value.phase)
                assertEquals(AudioGainError.LIMITER_NOT_READY, AudioGainController.state.value.lastError)
                assertFalse(AudioGainController.state.value.controlLost)
                assertEquals(0, controlLostCallbacks)
                assertFalse(effect.enabledState)
                assertTrue(effect.released)
                assertEquals(0, scheduler.pendingCount())
                assertTrue("no further positive step after mismatch", effect.gainWrites.none { it > 0.5f })
                assertEquals(0, AudioGainController.state.value.appliedDb10)

                val writesAfterError = effect.gainWrites.size
                scheduler.advanceBy(1_000)
                assertEquals(writesAfterError, effect.gainWrites.size)
                assertEquals("ERROR state must persist after ramp failure", AudioGainPhase.ERROR, AudioGainController.state.value.phase)
            }
        }
    }

    @Test
    fun readbackMismatchAbortsAndCleansUpWithoutControlLostCallback() {
        var lostCallbacks = 0
        AudioGainController.onControlLost = { lostCallbacks++ }
        assertTrue(AudioGainController.applyGain(-100))
        effect.readbackOffset = 0.5f

        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)

        assertEquals(0, lostCallbacks)
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.READBACK_MISMATCH, AudioGainController.state.value.lastError)
        assertFalse(AudioGainController.state.value.controlLost)
        assertFalse(effect.enabledState)
        assertTrue(effect.released)
        assertEquals(0.0, effect.lastGainDb.toDouble(), 0.0001)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun unexpectedDisableDuringRampAborts() {
        assertTrue(AudioGainController.applyGain(-50))
        effect.enabledState = false

        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)

        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.EFFECT_DISABLED_UNEXPECTEDLY, AudioGainController.state.value.lastError)
        assertFalse(AudioGainController.state.value.controlLost)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun throwingGainWriteIsMappedToRuntimeFailure() {
        assertTrue(AudioGainController.applyGain(-100))
        effect.throwOnSetGain = IllegalStateException("binder died")
        scheduler.advanceBy(AUDIO_GAIN_STEP_DELAY_MS)
        // The cleanup write also throws, but release must still happen.
        assertEquals(AudioGainPhase.ERROR, AudioGainController.state.value.phase)
        assertEquals(AudioGainError.RUNTIME_FAILURE, AudioGainController.state.value.lastError)
        assertTrue(effect.released)
        assertEquals(0, scheduler.pendingCount())
    }

    private class FakeScheduler : GainScheduler {
        var mainThread: Boolean = true
        private data class Task(
            val atMs: Long,
            val order: Long,
            val action: () -> Unit,
            val handle: FakeHandle,
        )
        private class FakeHandle : CancelHandle {
            var cancelled: Boolean = false
            override fun cancel() {
                cancelled = true
            }
        }

        private var nowMs: Long = 0L
        private var nextOrder: Long = 0L
        private val tasks = mutableListOf<Task>()

        override fun isMainThread(): Boolean = mainThread

        override fun postDelayed(delayMs: Long, action: () -> Unit): CancelHandle {
            val handle = FakeHandle()
            tasks.add(Task(nowMs + delayMs.coerceAtLeast(0L), nextOrder++, action, handle))
            return handle
        }

        fun advanceBy(ms: Long) {
            val end = nowMs + ms
            while (true) {
                val next = tasks
                    .filter { !it.handle.cancelled && it.atMs <= end }
                    .minWithOrNull(compareBy<Task> { it.atMs }.thenBy { it.order })
                    ?: break
                tasks.remove(next)
                nowMs = next.atMs
                next.action()
            }
            nowMs = end
        }

        fun pendingCount(): Int = tasks.count { !it.handle.cancelled }
    }

    private class FakeFactory(
        private val effect: FakeEffect,
        var failure: Throwable? = null,
    ) : EffectBackendFactory {
        var created: Int = 0

        override fun create(): EffectBackend {
            created++
            failure?.let { throw it }
            return effect
        }
    }

    private class FakeEffect : EffectBackend {
        var control: Boolean = true
        var enabledState: Boolean = false
        var enableResult: Int = 0
        var channelCountValue: Int = 2
        var neutralStages: Boolean = true
        var limiterReady: Boolean = true
        var limiterChecks: Int = 0
        val limiterInUse = booleanArrayOf(true, true)
        val limiterEnabled = booleanArrayOf(true, true)
        val limiterLinkGroup = intArrayOf(0, 0)
        val limiterAttackMs = floatArrayOf(1.0f, 1.0f)
        val limiterReleaseMs = floatArrayOf(60.0f, 60.0f)
        val limiterRatio = floatArrayOf(20.0f, 20.0f)
        val limiterThresholdDb = floatArrayOf(-1.0f, -1.0f)
        val limiterPostGainDb = floatArrayOf(0.0f, 0.0f)
        var readbackOffset: Float = 0.0f
        var throwOnSetGain: Throwable? = null
        var enableCalls: Int = 0
        var disableCalls: Int = 0
        var releaseCount: Int = 0
        var released: Boolean = false
        var lastGainDb: Float = 0.0f
        val gainWrites = mutableListOf<Float>()
        private val readbacks = floatArrayOf(0.0f, 0.0f)
        private var controlListener: ((Boolean) -> Unit)? = null

        fun setStoredGain(db: Float) {
            readbacks[0] = db
            readbacks[1] = db
        }

        fun fireControl(granted: Boolean) {
            controlListener?.invoke(granted)
        }

        override fun hasControl(): Boolean = control

        override fun getEnabled(): Boolean = enabledState

        override fun setEnabled(enabled: Boolean): Int {
            if (enabled) {
                enableCalls++
                if (enableResult != 0) return enableResult
            } else {
                disableCalls++
            }
            enabledState = enabled
            return 0
        }

        override fun setInputGainDb(gainDb: Float) {
            throwOnSetGain?.let { throw it }
            gainWrites.add(gainDb)
            lastGainDb = gainDb
            readbacks[0] = gainDb + readbackOffset
            readbacks[1] = gainDb
        }

        override fun getInputGainDb(channel: Int): Float = readbacks[channel]

        override fun getChannelCount(): Int = channelCountValue

        override fun hasNeutralStages(): Boolean = neutralStages

        override fun isLimiterReady(): Boolean {
            limiterChecks++
            if (!limiterReady) return false
            for (channel in 0..1) {
                val valid = isLimiterReadbackValid(
                    inUse = limiterInUse[channel],
                    enabled = limiterEnabled[channel],
                    linkGroup = limiterLinkGroup[channel],
                    attackTimeMs = limiterAttackMs[channel],
                    releaseTimeMs = limiterReleaseMs[channel],
                    ratio = limiterRatio[channel],
                    thresholdDb = limiterThresholdDb[channel],
                    postGainDb = limiterPostGainDb[channel],
                )
                if (!valid) return false
            }
            return true
        }

        override fun setControlStatusListener(listener: (Boolean) -> Unit) {
            controlListener = listener
        }

        override fun release() {
            releaseCount++
            released = true
        }
    }
}
