package com.tvware.launcher.data

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val AUDIO_GAIN_MIN_DB10 = -600
internal const val AUDIO_GAIN_MAX_DB10 = 180
internal const val AUDIO_GAIN_STEP_DB10 = 5
internal const val AUDIO_GAIN_STEP_DELAY_MS = 15L
internal const val AUDIO_GAIN_PRIORITY = Int.MIN_VALUE
internal const val AUDIO_GAIN_SESSION_ID = 0
internal const val AUDIO_GAIN_CHANNELS = 2
internal const val AUDIO_GAIN_LIMITER_THRESHOLD_DB = -1.0f
internal const val AUDIO_GAIN_LIMITER_RATIO = 20.0f
internal const val AUDIO_GAIN_LIMITER_ATTACK_MS = 1.0f
internal const val AUDIO_GAIN_LIMITER_RELEASE_MS = 60.0f
internal const val AUDIO_GAIN_LIMITER_LINK_GROUP = 0
internal const val AUDIO_GAIN_LIMITER_POST_GAIN_DB = 0.0f

private const val EFFECT_SUCCESS = 0
private const val GAIN_READBACK_TOLERANCE_DB = 0.06f
private const val INITIAL_GAIN_ZERO_TOLERANCE_DB = 0.01f
private const val LIMITER_PARAM_TOLERANCE = 0.01f
private const val LIMITER_TIME_TOLERANCE_MS = 0.01f

/**
 * Pure readback policy for one DynamicsProcessing.Limiter channel.
 * SDK units: attackTime/releaseTime in milliseconds (float), linkGroup exact int,
 * threshold/postGain in dBFS/dB, ratio N:1. Float parameters are transported as IEEE-754
 * floats and compared with the same 0.01 tolerance used by the diagnostic APK.
 */
internal fun isLimiterReadbackValid(
    inUse: Boolean,
    enabled: Boolean,
    linkGroup: Int,
    attackTimeMs: Float,
    releaseTimeMs: Float,
    ratio: Float,
    thresholdDb: Float,
    postGainDb: Float,
): Boolean {
    if (!inUse || !enabled) return false
    if (linkGroup != AUDIO_GAIN_LIMITER_LINK_GROUP) return false
    if (!attackTimeMs.isFinite() ||
        abs(attackTimeMs - AUDIO_GAIN_LIMITER_ATTACK_MS) > LIMITER_TIME_TOLERANCE_MS
    ) return false
    if (!releaseTimeMs.isFinite() ||
        abs(releaseTimeMs - AUDIO_GAIN_LIMITER_RELEASE_MS) > LIMITER_TIME_TOLERANCE_MS
    ) return false
    if (!ratio.isFinite() || abs(ratio - AUDIO_GAIN_LIMITER_RATIO) > LIMITER_PARAM_TOLERANCE) return false
    if (!thresholdDb.isFinite() ||
        abs(thresholdDb - AUDIO_GAIN_LIMITER_THRESHOLD_DB) > LIMITER_PARAM_TOLERANCE
    ) return false
    if (!postGainDb.isFinite() ||
        abs(postGainDb - AUDIO_GAIN_LIMITER_POST_GAIN_DB) > LIMITER_PARAM_TOLERANCE
    ) return false
    return true
}

enum class AudioGainPhase {
    IDLE,
    RAMPING,
    ACTIVE,
    ERROR,
}

enum class AudioGainError {
    OUT_OF_RANGE,
    EFFECT_ATTACH_NOT_CONFIRMED,
    EFFECT_UNAVAILABLE,
    EFFECT_CREATE_FAILED,
    CONTROL_NOT_GRANTED,
    EFFECT_NOT_INITIALLY_DISABLED,
    INVALID_ARCHITECTURE,
    INITIAL_GAIN_NONZERO,
    ENABLE_FAILED,
    READBACK_MISMATCH,
    LIMITER_NOT_READY,
    EFFECT_DISABLED_UNEXPECTEDLY,
    CONTROL_LOST,
    RUNTIME_FAILURE,
}

data class AudioGainState(
    val phase: AudioGainPhase = AudioGainPhase.IDLE,
    val appliedDb10: Int = 0,
    val targetDb10: Int = 0,
    val lastError: AudioGainError? = null,
    val controlLost: Boolean = false,
)

internal interface CancelHandle {
    fun cancel()
}

internal interface GainScheduler {
    fun isMainThread(): Boolean
    fun postDelayed(delayMs: Long, action: () -> Unit): CancelHandle
}

internal interface EffectBackend {
    fun hasControl(): Boolean
    fun getEnabled(): Boolean
    fun setEnabled(enabled: Boolean): Int
    fun setInputGainDb(gainDb: Float)
    fun getInputGainDb(channel: Int): Float
    fun getChannelCount(): Int
    fun hasNeutralStages(): Boolean
    fun isLimiterReady(): Boolean
    fun setControlStatusListener(listener: (Boolean) -> Unit)
    fun release()
}

internal interface EffectBackendFactory {
    fun create(): EffectBackend
}

internal class GainEffectException(
    val error: AudioGainError,
    cause: Throwable? = null,
) : Exception(error.name, cause)

/**
 * Global output-mix gain controller built on the verified DynamicsProcessing session-0 setup.
 *
 * - No effect is created for 0 dB while idle; explicit nonzero [applyGain] creates it.
 * - Public Android APIs have no safe pre-attach probe for another global controller. At equal
 *   [AUDIO_GAIN_PRIORITY] control ownership is not guaranteed and may transfer to the new client;
 *   the public DynamicsProcessing constructor also applies Config before post-construction checks.
 *   Attachment is therefore fail-closed until [canAttachEffect] explicitly confirms there is no
 *   other active controller.
 * - After construction, initialization only reads effect state and registers a control listener
 *   until all checks pass and setEnabled(true) succeeds; abort/release never writes gain or
 *   disables an effect this controller did not enable itself (it only releases its client handle).
 * - Gain range is -60.0..+18.0 dB in 0.1 dB units; ramp is 0.5 dB every 15 ms on the main thread.
 * - [applyGain] 0 ramps to 0 dB, disables and releases the effect.
 * - The safety limiter is verified before enable, before every positive step and on readback.
 * - Control loss/errors are kept in [state]; actual control loss also invokes [onControlLost].
 * - No stream volume, mute, focus, settings or wake APIs are touched.
 */
object AudioGainController {
    private val _state = MutableStateFlow(AudioGainState())
    val state: StateFlow<AudioGainState> = _state.asStateFlow()

    var onControlLost: (() -> Unit)? = null

    /**
     * Fail-closed migration guard. Before creating a new global session-0 effect the controller
     * calls this callback and attaches only when it returns true. Default null means "not
     * confirmed": the integration must set it only after the user has released any other global
     * controller. There is no priority below [AUDIO_GAIN_PRIORITY] and public SDK has no safe
     * pre-attach query for a foreign controller.
     */
    var canAttachEffect: (() -> Boolean)? = null

    private var schedulerOverride: GainScheduler? = null
    private var factoryOverride: EffectBackendFactory? = null
    private val defaultScheduler by lazy { AndroidMainThreadScheduler() }
    private val defaultFactory by lazy { AndroidEffectBackendFactory() }
    private val scheduler: GainScheduler
        get() = schedulerOverride ?: defaultScheduler
    private val factory: EffectBackendFactory
        get() = factoryOverride ?: defaultFactory

    private var backend: EffectBackend? = null
    private var ownsEnabledEffect = false
    private var backendGeneration = 0
    private var appliedDb10 = 0
    private var targetDb10 = 0
    private var rampHandle: CancelHandle? = null

    /**
     * Requests a gain in tenths of dB (-600..180). 0 disables and releases the effect.
     * Returns true when the request was accepted (ramp continues asynchronously on main).
     */
    @MainThread
    fun applyGain(db10: Int): Boolean {
        if (!scheduler.isMainThread()) return false
        if (db10 < AUDIO_GAIN_MIN_DB10 || db10 > AUDIO_GAIN_MAX_DB10) {
            rejectRequest(AudioGainError.OUT_OF_RANGE)
            return false
        }
        if (db10 == 0 && backend == null) {
            cancelRamp()
            ownsEnabledEffect = false
            appliedDb10 = 0
            targetDb10 = 0
            publish(AudioGainPhase.IDLE, 0, 0, lastError = null, controlLost = false)
            return true
        }
        if (backend == null) {
            if (!isAttachConfirmed()) {
                rejectRequest(AudioGainError.EFFECT_ATTACH_NOT_CONFIRMED)
                return false
            }
            if (!initializeBackend()) return false
        }
        val effect = backend ?: return false
        try {
            if (!effect.hasControl()) {
                handleControlLost()
                return false
            }
            if (db10 != 0) {
                if (!effect.isLimiterReady()) {
                    abortBackend(AudioGainError.LIMITER_NOT_READY, controlLost = false)
                    return false
                }
                if (!effect.getEnabled()) {
                    abortBackend(AudioGainError.EFFECT_DISABLED_UNEXPECTEDLY, controlLost = false)
                    return false
                }
            }
        } catch (ignored: Throwable) {
            abortBackend(AudioGainError.RUNTIME_FAILURE, controlLost = false)
            return false
        }
        cancelRamp()
        targetDb10 = db10
        publish(AudioGainPhase.RAMPING, appliedDb10, targetDb10, lastError = null, controlLost = false)
        return advanceRamp()
    }

    /** Immediately stops any ramp, returns own effect to 0 dB, disables if controlled and releases. */
    @MainThread
    fun release() {
        if (!scheduler.isMainThread()) {
            try {
                scheduler.postDelayed(0L) { releaseOnMain() }
            } catch (ignored: Throwable) {
                // No main looper available; nothing else can be safely done here.
            }
            return
        }
        releaseOnMain()
    }

    /** Test-only hook: installs fake scheduler/backend and resets singleton state. */
    internal fun configureForTest(scheduler: GainScheduler, factory: EffectBackendFactory) {
        cancelRamp()
        val previous = backend
        backend = null
        ownsEnabledEffect = false
        backendGeneration++
        if (previous != null) runCatching { previous.release() }
        schedulerOverride = scheduler
        factoryOverride = factory
        appliedDb10 = 0
        targetDb10 = 0
        onControlLost = null
        canAttachEffect = { true }
        _state.value = AudioGainState()
    }

    private fun isAttachConfirmed(): Boolean =
        canAttachEffect?.let { guard -> runCatching { guard.invoke() }.getOrDefault(false) } ?: false

    private fun initializeBackend(): Boolean {
        val created = try {
            factory.create()
        } catch (e: GainEffectException) {
            val lost = e.error == AudioGainError.CONTROL_NOT_GRANTED
            publish(AudioGainPhase.ERROR, 0, 0, e.error, controlLost = lost)
            if (lost) notifyControlLost()
            return false
        } catch (ignored: Throwable) {
            publish(AudioGainPhase.ERROR, 0, 0, AudioGainError.EFFECT_CREATE_FAILED, controlLost = false)
            return false
        }
        val generation = ++backendGeneration
        backend = created
        ownsEnabledEffect = false
        try {
            created.setControlStatusListener { granted ->
                dispatchToMain {
                    if (generation == backendGeneration && !granted) handleControlLost()
                }
            }
            if (!created.hasControl()) {
                abortBackend(AudioGainError.CONTROL_NOT_GRANTED, controlLost = true)
                return false
            }
            if (created.getEnabled()) {
                abortBackend(AudioGainError.EFFECT_NOT_INITIALLY_DISABLED, controlLost = false)
                return false
            }
            if (created.getChannelCount() != AUDIO_GAIN_CHANNELS) {
                abortBackend(AudioGainError.INVALID_ARCHITECTURE, controlLost = false)
                return false
            }
            if (!created.hasNeutralStages()) {
                abortBackend(AudioGainError.INVALID_ARCHITECTURE, controlLost = false)
                return false
            }
            for (channel in 0 until AUDIO_GAIN_CHANNELS) {
                val initial = created.getInputGainDb(channel)
                if (!initial.isFinite() || abs(initial) > INITIAL_GAIN_ZERO_TOLERANCE_DB) {
                    abortBackend(AudioGainError.INITIAL_GAIN_NONZERO, controlLost = false)
                    return false
                }
            }
            if (!created.isLimiterReady()) {
                abortBackend(AudioGainError.LIMITER_NOT_READY, controlLost = false)
                return false
            }
            if (created.setEnabled(true) != EFFECT_SUCCESS) {
                abortBackend(AudioGainError.ENABLE_FAILED, controlLost = false)
                return false
            }
            // From this point cleanup may return our own enabled effect to 0 dB and disable it.
            ownsEnabledEffect = true
            if (!created.hasControl()) {
                abortBackend(AudioGainError.CONTROL_NOT_GRANTED, controlLost = true)
                return false
            }
            if (!created.getEnabled()) {
                abortBackend(AudioGainError.ENABLE_FAILED, controlLost = false)
                return false
            }
            for (channel in 0 until AUDIO_GAIN_CHANNELS) {
                val active = created.getInputGainDb(channel)
                if (!active.isFinite() || abs(active) > INITIAL_GAIN_ZERO_TOLERANCE_DB) {
                    abortBackend(AudioGainError.READBACK_MISMATCH, controlLost = false)
                    return false
                }
            }
        } catch (e: GainEffectException) {
            abortBackend(
                e.error,
                controlLost = e.error == AudioGainError.CONTROL_LOST ||
                    e.error == AudioGainError.CONTROL_NOT_GRANTED,
            )
            return false
        } catch (ignored: Throwable) {
            abortBackend(AudioGainError.RUNTIME_FAILURE, controlLost = false)
            return false
        }
        appliedDb10 = 0
        targetDb10 = 0
        return true
    }

    private fun advanceRamp(): Boolean {
        val effect = backend ?: return false
        val current = appliedDb10
        val target = targetDb10
        if (current == target) {
            if (target == 0) {
                finishDisableToIdle()
            } else {
                publish(AudioGainPhase.ACTIVE, current, target, lastError = null, controlLost = false)
            }
            return true
        }
        val delta = target - current
        val step = if (delta > 0) minOf(AUDIO_GAIN_STEP_DB10, delta) else -minOf(AUDIO_GAIN_STEP_DB10, -delta)
        val next = current + step
        try {
            applyGainStepChecked(effect, next)
        } catch (e: GainEffectException) {
            abortBackend(
                e.error,
                controlLost = e.error == AudioGainError.CONTROL_LOST ||
                    e.error == AudioGainError.CONTROL_NOT_GRANTED,
            )
            return false
        } catch (ignored: Throwable) {
            abortBackend(AudioGainError.RUNTIME_FAILURE, controlLost = false)
            return false
        }
        appliedDb10 = next
        if (next == target) {
            if (target == 0) {
                finishDisableToIdle()
            } else {
                publish(AudioGainPhase.ACTIVE, next, target, lastError = null, controlLost = false)
            }
            return true
        }
        publish(AudioGainPhase.RAMPING, next, target, lastError = null, controlLost = false)
        val handle = try {
            scheduler.postDelayed(AUDIO_GAIN_STEP_DELAY_MS) {
                rampHandle = null
                if (backend != null && scheduler.isMainThread()) advanceRamp()
            }
        } catch (ignored: Throwable) {
            abortBackend(AudioGainError.RUNTIME_FAILURE, controlLost = false)
            return false
        }
        rampHandle = handle
        return true
    }

    private fun applyGainStepChecked(effect: EffectBackend, nextDb10: Int) {
        if (nextDb10 < AUDIO_GAIN_MIN_DB10 || nextDb10 > AUDIO_GAIN_MAX_DB10) {
            throw GainEffectException(AudioGainError.OUT_OF_RANGE)
        }
        if (!effect.hasControl()) throw GainEffectException(AudioGainError.CONTROL_LOST)
        if (!effect.getEnabled()) throw GainEffectException(AudioGainError.EFFECT_DISABLED_UNEXPECTEDLY)
        if (nextDb10 > 0 && !effect.isLimiterReady()) {
            throw GainEffectException(AudioGainError.LIMITER_NOT_READY)
        }
        val gainDb = nextDb10 / 10.0f
        effect.setInputGainDb(gainDb)
        for (channel in 0 until AUDIO_GAIN_CHANNELS) {
            val readBack = effect.getInputGainDb(channel)
            if (!readBack.isFinite() || abs(readBack - gainDb) > GAIN_READBACK_TOLERANCE_DB) {
                throw GainEffectException(AudioGainError.READBACK_MISMATCH)
            }
        }
    }

    private fun finishDisableToIdle() {
        val effect = backend ?: return
        val owned = ownsEnabledEffect
        val controlled = owned && runCatching { effect.hasControl() }.getOrDefault(false)
        backend = null
        ownsEnabledEffect = false
        backendGeneration++
        cancelRamp()
        if (controlled) {
            runCatching { effect.setInputGainDb(0.0f) }
            runCatching { effect.setEnabled(false) }
        }
        runCatching { effect.release() }
        appliedDb10 = 0
        targetDb10 = 0
        if (!owned || controlled) {
            publish(AudioGainPhase.IDLE, 0, 0, lastError = null, controlLost = false)
        } else {
            publish(AudioGainPhase.ERROR, 0, 0, AudioGainError.CONTROL_LOST, controlLost = true)
            notifyControlLost()
        }
    }

    private fun releaseOnMain() {
        val effect = backend
        val owned = ownsEnabledEffect
        backend = null
        ownsEnabledEffect = false
        backendGeneration++
        cancelRamp()
        if (effect != null) {
            if (owned) {
                runCatching {
                    if (effect.hasControl()) {
                        runCatching { effect.setInputGainDb(0.0f) }
                        runCatching { effect.setEnabled(false) }
                    }
                }
            }
            runCatching { effect.release() }
        }
        appliedDb10 = 0
        targetDb10 = 0
        publish(AudioGainPhase.IDLE, 0, 0, lastError = null, controlLost = false)
    }

    private fun handleControlLost() {
        if (backend == null) return
        abortBackend(AudioGainError.CONTROL_LOST, controlLost = true)
    }

    private fun abortBackend(error: AudioGainError, controlLost: Boolean) {
        val effect = backend
        val owned = ownsEnabledEffect
        backend = null
        ownsEnabledEffect = false
        backendGeneration++
        cancelRamp()
        if (effect != null) {
            // Never alter parameters/enabled state of an effect this controller did not enable:
            // it may belong to an already-running controller attached at the same min priority.
            if (!controlLost && owned) {
                runCatching {
                    if (effect.hasControl()) {
                        runCatching { effect.setInputGainDb(0.0f) }
                        runCatching { effect.setEnabled(false) }
                    }
                }
            }
            runCatching { effect.release() }
        }
        appliedDb10 = 0
        targetDb10 = 0
        publish(AudioGainPhase.ERROR, 0, 0, error, controlLost = controlLost)
        if (controlLost) notifyControlLost()
    }

    private fun rejectRequest(error: AudioGainError) {
        val current = _state.value
        _state.value = current.copy(
            phase = if (backend == null) AudioGainPhase.ERROR else current.phase,
            lastError = error,
        )
    }

    private fun cancelRamp() {
        rampHandle?.cancel()
        rampHandle = null
    }

    private fun publish(
        phase: AudioGainPhase,
        appliedDb10: Int,
        targetDb10: Int,
        lastError: AudioGainError?,
        controlLost: Boolean,
    ) {
        _state.value = AudioGainState(
            phase = phase,
            appliedDb10 = appliedDb10,
            targetDb10 = targetDb10,
            lastError = lastError,
            controlLost = controlLost,
        )
    }

    private fun notifyControlLost() {
        onControlLost?.let { callback -> runCatching { callback.invoke() } }
    }

    private fun dispatchToMain(block: () -> Unit) {
        if (scheduler.isMainThread()) {
            block()
        } else {
            try {
                scheduler.postDelayed(0L, block)
            } catch (ignored: Throwable) {
                // No main thread reachable; the next step/apply will re-check control.
            }
        }
    }
}

private class AndroidMainThreadScheduler : GainScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    override fun postDelayed(delayMs: Long, action: () -> Unit): CancelHandle {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        return object : CancelHandle {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}

private class AndroidEffectBackendFactory : EffectBackendFactory {
    override fun create(): EffectBackend {
        val available = runCatching {
            AudioEffect.queryEffects()?.any { it?.type == AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING } == true
        }.getOrDefault(false)
        if (!available) throw GainEffectException(AudioGainError.EFFECT_UNAVAILABLE)

        // Public SDK has no probe-only constructor retaining priority MIN_VALUE: passing cfg
        // applies architecture/limiter inside the constructor. Do not call this factory unless
        // canAttachEffect confirmed no other controller; post-constructor checks cannot undo
        // constructor-side config writes to an already engaged controller.
        val limiter = DynamicsProcessing.Limiter(
            true,
            true,
            AUDIO_GAIN_LIMITER_LINK_GROUP,
            AUDIO_GAIN_LIMITER_ATTACK_MS,
            AUDIO_GAIN_LIMITER_RELEASE_MS,
            AUDIO_GAIN_LIMITER_RATIO,
            AUDIO_GAIN_LIMITER_THRESHOLD_DB,
            AUDIO_GAIN_LIMITER_POST_GAIN_DB,
        )
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            AUDIO_GAIN_CHANNELS,
            false, 0,
            false, 0,
            false, 0,
            true,
        )
            .setInputGainAllChannelsTo(0.0f)
            .setLimiterAllChannelsTo(limiter)
            .build()
        val effect = try {
            DynamicsProcessing(AUDIO_GAIN_PRIORITY, AUDIO_GAIN_SESSION_ID, config)
        } catch (t: Throwable) {
            throw GainEffectException(AudioGainError.EFFECT_CREATE_FAILED, t)
        }
        val descriptorType = runCatching { effect.descriptor?.type }.getOrNull()
        if (descriptorType != AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING) {
            runCatching { effect.release() }
            throw GainEffectException(AudioGainError.EFFECT_UNAVAILABLE)
        }
        return AndroidEffectBackend(effect)
    }
}

private class AndroidEffectBackend(
    private val effect: DynamicsProcessing,
) : EffectBackend {
    override fun hasControl(): Boolean = effect.hasControl()

    override fun getEnabled(): Boolean = effect.getEnabled()

    override fun setEnabled(enabled: Boolean): Int = effect.setEnabled(enabled)

    override fun setInputGainDb(gainDb: Float) {
        effect.setInputGainAllChannelsTo(gainDb)
    }

    override fun getInputGainDb(channel: Int): Float = effect.getInputGainByChannelIndex(channel)

    override fun getChannelCount(): Int = effect.channelCount

    override fun hasNeutralStages(): Boolean {
        val config = effect.config
        return !config.isPreEqInUse &&
            !config.isMbcInUse &&
            !config.isPostEqInUse &&
            config.isLimiterInUse
    }

    override fun isLimiterReady(): Boolean {
        for (channel in 0 until AUDIO_GAIN_CHANNELS) {
            val limiter = effect.getLimiterByChannelIndex(channel)
            val valid = isLimiterReadbackValid(
                inUse = limiter.isInUse,
                enabled = limiter.isEnabled,
                linkGroup = limiter.linkGroup,
                attackTimeMs = limiter.attackTime,
                releaseTimeMs = limiter.releaseTime,
                ratio = limiter.ratio,
                thresholdDb = limiter.threshold,
                postGainDb = limiter.postGain,
            )
            if (!valid) return false
        }
        return true
    }

    override fun setControlStatusListener(listener: (Boolean) -> Unit) {
        effect.setControlStatusListener { _, controlGranted -> listener(controlGranted) }
    }

    override fun release() {
        effect.release()
    }
}
