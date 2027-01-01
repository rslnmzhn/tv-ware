package com.tvware.launcher.data

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import java.io.PrintWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Handles MUTE (short = one system mute on release, ~1 s hold = brightness slider) and routes
 * DPAD/Back/Enter while the slider is open. VOL is never handled and always stays system volume.
 * Audio is only read for mute diagnostics; the one system mute call happens only on a short MUTE
 * release. No unrelated key codes are logged or counted.
 */
class BrightnessMuteController(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wallpaperSource = object : WallpaperSelectionSource {
        override fun labels(item: String): List<String> =
            runCatching { WallpaperControls.labels(appContext, item) }.getOrDefault(emptyList())

        override fun index(item: String): Int =
            runCatching { WallpaperControls.index(appContext, item) }.getOrDefault(0)

        override fun select(item: String, index: Int) {
            runCatching { WallpaperControls.select(appContext, item, index) }
        }
    }
    private val engine = BrightnessGestureEngine(
        initialEnabled = preferences.getBoolean(KEY_ENABLED, true),
        initialGainDb10 = 0,
        wallpapers = wallpaperSource,
    )
    private val _state = MutableStateFlow(engine.toUi())
    val state: StateFlow<BrightnessGestureUiState> = _state.asStateFlow()

    private var diagnosticMuteEvents: Int =
        preferences.getInt(KEY_DIAG_MUTE_EVENTS, 0)
    private var diagnosticMuteShortMutes: Int =
        preferences.getInt(KEY_DIAG_MUTE_SHORT_MUTES, 0)
    private var diagnosticMuteSliderOpens: Int =
        preferences.getInt(KEY_DIAG_MUTE_SLIDER_OPENS, 0)
    private var diagnosticSystemMuted: Boolean = readSystemMuted()
    private val gainTracker = GainControlTracker()
    private val gainLostCallback: () -> Unit = { onGainControlLost() }
    private val gainStateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var gainStateJob: Job? = null
    private var sessionGeneration: Int = 0

    init {
        AudioGainController.onControlLost = gainLostCallback
    }

    private val muteLongPressRunnable = Runnable {
        if (engine.onMuteLongPress(SystemClock.uptimeMillis())) {
            diagnosticMuteSliderOpens++
            persistDiagnosticCounters()
            syncAfterEvent()
        }
    }

    private val muteMaxHoldRunnable = Runnable {
        if (engine.onMuteMaxHold(SystemClock.uptimeMillis())) {
            syncAfterEvent()
        }
    }

    private val repeatRunnable = object : Runnable {
        override fun run() {
            if (!engine.sliderVisible || !engine.canStepNext()) {
                scheduleSliderIdle()
                return
            }
            val now = SystemClock.uptimeMillis()
            engine.onRepeatTick(now)
            reconcileGain(explicit = false)
            publishOverlay()
            scheduleSliderIdle()
            if (engine.canStepNext()) {
                mainHandler.postDelayed(this, SLIDER_STEP_INTERVAL_MS)
            }
        }
    }

    private val sliderIdleRunnable = Runnable {
        if (engine.onSliderIdleTimeout(SystemClock.uptimeMillis())) {
            syncAfterEvent()
        }
    }

    private val indicatorHideRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (engine.onIndicatorTimeout(now)) {
                publishOverlay()
            }
            if (engine.indicatorVisible && !engine.sliderVisible) {
                val remaining = engine.indicatorHideAtMs - now
                if (remaining > 0L) {
                    mainHandler.postDelayed(this, remaining + 10L)
                }
            }
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN) return false
        val isMuteKey = keyCode == KEYCODE_VOLUME_MUTE
        if (isMuteKey) {
            diagnosticMuteEvents++
            diagnosticSystemMuted = readSystemMuted()
            persistDiagnosticCounters()
        } else if (!engine.shouldInspectKey(keyCode)) {
            return false
        }
        val now = SystemClock.uptimeMillis()
        val wasSliderOpen = engine.sliderVisible
        val decision = when (event.action) {
            KeyEvent.ACTION_DOWN -> engine.onKeyDown(keyCode, now, event.repeatCount)
            KeyEvent.ACTION_UP -> engine.onKeyUp(keyCode, now)
            else -> GestureKeyDecision.IGNORE
        }
        if (isMuteKey && !wasSliderOpen && engine.sliderVisible) {
            diagnosticMuteSliderOpens++
            persistDiagnosticCounters()
        }
        when (decision) {
            GestureKeyDecision.IGNORE -> {
                syncState()
                return false
            }
            GestureKeyDecision.SHORT_MUTE -> {
                diagnosticMuteShortMutes++
                persistDiagnosticCounters()
                syncAfterEvent(explicitGain = false)
                performNormalMuteOnce()
                return true
            }
            GestureKeyDecision.CONSUME -> {
                syncAfterEvent(explicitGain = event.action == KeyEvent.ACTION_DOWN)
                return true
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (engine.enabled == enabled) return
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        cancelAllTimers()
        engine.setEnabled(enabled, SystemClock.uptimeMillis())
        reconcileGain(explicit = false)
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun resetToFull() {
        cancelAllTimers()
        engine.resetToFull(SystemClock.uptimeMillis(), showIndicator = true)
        reconcileGain(explicit = false)
        publishOverlay()
        scheduleIndicatorHide()
    }

    fun adjustBrightnessBy(delta: Int) {
        if (delta == 0) return
        val now = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(repeatRunnable)
        engine.stopRepeating(now)
        engine.adjustBrightness(delta, now)
        syncAfterEvent()
    }

    fun openBrightnessSlider() {
        engine.openSliderManually(SystemClock.uptimeMillis())
        syncAfterEvent()
    }

    fun setBrightnessPercent(percent: Int) {
        val target = percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)
        val delta = target - engine.brightnessPercent
        if (delta == 0) return
        val now = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(repeatRunnable)
        engine.stopRepeating(now)
        engine.adjustBrightness(delta, now)
        syncAfterEvent()
    }

    fun dumpDiagnostics(writer: PrintWriter) {
        val ui = state.value
        val volume = runCatching { audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) }
            .getOrNull()
        writer.println("brightness_mute:")
        writer.println("  option_enabled=${ui.enabled}")
        writer.println("  brightness_percent=${ui.brightnessPercent}")
        writer.println("  slider_open=${ui.sliderVisible}")
        writer.println("  system_muted=${readSystemMuted()}")
        writer.println("  stream_music_volume=${volume?.toString() ?: "unavailable"}")
        writer.println("  mute_events=${ui.diagnosticMuteEvents}")
        writer.println("  mute_short_mutes=${ui.diagnosticMuteShortMutes}")
        writer.println("  mute_slider_opens=${ui.diagnosticMuteSliderOpens}")
        writer.println("  panel_item=${ui.panelItem.key}")
        writer.println("  gain_db10=${ui.gainDb10}")
        writer.println("  gain_ramp_target_db10=${gainTracker.rampTargetDb10}")
        writer.println("  gain_confirmed_db10=${gainTracker.confirmedDb10}")
        writer.println("  gain_error=${gainTracker.errorHint ?: "none"}")
    }

    private fun persistDiagnosticCounters() {
        preferences.edit()
            .putInt(KEY_DIAG_MUTE_EVENTS, diagnosticMuteEvents)
            .putInt(KEY_DIAG_MUTE_SHORT_MUTES, diagnosticMuteShortMutes)
            .putInt(KEY_DIAG_MUTE_SLIDER_OPENS, diagnosticMuteSliderOpens)
            .apply()
    }

    fun refreshMuteDiagnostic() {
        diagnosticSystemMuted = readSystemMuted()
        syncState()
    }

    fun onAccessibilityConnected() {
        sessionGeneration++
        AudioGainController.onControlLost = gainLostCallback
        startGainStateObserver()
        diagnosticSystemMuted = readSystemMuted()
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun onServiceDisconnected() {
        sessionGeneration++
        cancelAllTimers()
        engine.onServiceDisconnected(SystemClock.uptimeMillis())
        releaseGain()
        publishOverlay()
    }

    private fun startGainStateObserver() {
        if (gainStateJob?.isActive == true) return
        gainStateJob = gainStateScope.launch {
            AudioGainController.state.collect { state -> handleGainState(state) }
        }
    }

    private fun handleGainState(state: AudioGainState) {
        when (state.phase) {
            AudioGainPhase.ERROR -> {
                val current = AudioGainController.state.value
                if (current.phase == AudioGainPhase.ERROR) {
                    handleGainFailure(gainErrorHint(current))
                }
            }
            AudioGainPhase.RAMPING -> gainTracker.onRamping(state.appliedDb10)
            AudioGainPhase.ACTIVE -> gainTracker.onActive(state.appliedDb10)
            AudioGainPhase.IDLE -> {
                if (gainTracker.onIdle()) handleGainFailure(GAIN_ERROR_HINT)
            }
        }
    }

    private fun onGainControlLost() {
        val generation = sessionGeneration
        if (Looper.myLooper() == Looper.getMainLooper()) {
            handleGainControlLost(generation)
        } else {
            mainHandler.post { handleGainControlLost(generation) }
        }
    }

    private fun handleGainControlLost(generation: Int) {
        if (generation != sessionGeneration) return
        handleGainFailure(GAIN_CONTROL_LOST_HINT)
    }

    private fun handleGainFailure(hint: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleGainFailure(hint) }
            return
        }
        gainTracker.onError(hint)
        val now = SystemClock.uptimeMillis()
        if (engine.panelItem == ControlPanelItem.GAIN) {
            mainHandler.removeCallbacks(repeatRunnable)
            engine.stopRepeating(now)
        }
        engine.restoreGainDb10(0)
        scheduleSliderIdle()
        scheduleIndicatorHide()
        publishOverlay()
    }

    private fun gainErrorHint(state: AudioGainState): String {
        val controlLost = state.controlLost ||
            state.lastError == AudioGainError.CONTROL_LOST ||
            state.lastError == AudioGainError.CONTROL_NOT_GRANTED
        return if (controlLost) GAIN_CONTROL_LOST_HINT else GAIN_ERROR_HINT
    }

    private fun applyAudioGain(targetDb10: Int, explicit: Boolean): Boolean =
        applyGainWithAttachGuard(
            targetDb10 = targetDb10,
            allowAttach = explicit,
            getGuard = { AudioGainController.canAttachEffect },
            setGuard = { AudioGainController.canAttachEffect = it },
            apply = { db10 ->
                runCatching { AudioGainController.applyGain(db10) }.getOrDefault(false)
            },
        )

    private fun reconcileGain(explicit: Boolean) {
        val target = engine.gainDb10
        if (!gainTracker.shouldApply(target, explicit)) return
        if (explicit) gainTracker.beginExplicitAttempt()
        val audioState = AudioGainController.state.value
        if (!explicit && audioState.phase == AudioGainPhase.ERROR) {
            handleGainFailure(gainErrorHint(audioState))
            return
        }
        if (applyAudioGain(target, explicit)) {
            gainTracker.onApplyAccepted(target)
        } else {
            handleGainFailure(gainErrorHint(AudioGainController.state.value))
        }
    }

    private fun releaseGain() {
        if (AudioGainController.onControlLost == gainLostCallback) {
            AudioGainController.onControlLost = null
        }
        gainTracker.reset()
        // AudioGainController already aborted/released its own effect on ERROR; release() would wipe it.
        if (AudioGainController.state.value.phase != AudioGainPhase.ERROR) {
            runCatching { AudioGainController.release() }
        }
    }

    private fun readSystemMuted(): Boolean {
        val manager = audioManager ?: return false
        return runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
    }

    private fun performNormalMuteOnce() {
        val manager = audioManager ?: return
        runCatching {
            manager.adjustSuggestedStreamVolume(
                AudioManager.ADJUST_TOGGLE_MUTE,
                AudioManager.USE_DEFAULT_STREAM_TYPE,
                AudioManager.FLAG_SHOW_UI,
            )
        }
    }

    private fun syncAfterEvent(explicitGain: Boolean = false) {
        reconcileGain(explicit = explicitGain)
        val now = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(muteLongPressRunnable)
        if (engine.isMuteLongPressPending) {
            val remaining = engine.muteLongPressAtMs - now
            mainHandler.postDelayed(muteLongPressRunnable, remaining.coerceAtLeast(1L))
        }
        mainHandler.removeCallbacks(muteMaxHoldRunnable)
        if (engine.muteHeld) {
            val remaining = engine.muteMaxHoldAtMs - now
            mainHandler.postDelayed(muteMaxHoldRunnable, remaining.coerceAtLeast(1L))
        }
        mainHandler.removeCallbacks(repeatRunnable)
        if (engine.canStepNext()) {
            val remaining = engine.repeatStartAtMs - now
            mainHandler.postDelayed(
                repeatRunnable,
                if (remaining > 0L) remaining else SLIDER_STEP_INTERVAL_MS,
            )
        }
        scheduleSliderIdle()
        scheduleIndicatorHide()
        publishOverlay()
    }

    private fun scheduleSliderIdle() {
        mainHandler.removeCallbacks(sliderIdleRunnable)
        if (!engine.sliderVisible) return
        val delay = (engine.sliderIdleAtMs - SystemClock.uptimeMillis()).coerceAtLeast(1L)
        mainHandler.postDelayed(sliderIdleRunnable, delay)
    }

    private fun scheduleIndicatorHide() {
        mainHandler.removeCallbacks(indicatorHideRunnable)
        if (!engine.indicatorVisible || engine.sliderVisible) return
        val delay = (engine.indicatorHideAtMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(indicatorHideRunnable, delay + 10L)
    }

    private fun cancelAllTimers() {
        mainHandler.removeCallbacks(muteLongPressRunnable)
        mainHandler.removeCallbacks(muteMaxHoldRunnable)
        mainHandler.removeCallbacks(repeatRunnable)
        mainHandler.removeCallbacks(sliderIdleRunnable)
        mainHandler.removeCallbacks(indicatorHideRunnable)
    }

    private fun currentUi(): BrightnessGestureUiState {
        val ui = engine.toUi()
        return ui.copy(
            diagnosticMuteEvents = diagnosticMuteEvents,
            diagnosticMuteShortMutes = diagnosticMuteShortMutes,
            diagnosticMuteSliderOpens = diagnosticMuteSliderOpens,
            diagnosticSystemMuted = diagnosticSystemMuted,
            panelHint = gainTracker.errorHint ?: ui.panelHint,
        )
    }

    private fun syncState() {
        _state.value = currentUi()
    }

    private fun panelProgress(ui: BrightnessGestureUiState): Float? = when (ui.panelItem) {
        ControlPanelItem.BRIGHTNESS ->
            (ui.brightnessPercent - BRIGHTNESS_MIN_PERCENT).toFloat() /
                (BRIGHTNESS_MAX_PERCENT - BRIGHTNESS_MIN_PERCENT).toFloat()
        ControlPanelItem.GAIN -> ((ui.gainDb10 + 600).toFloat() / 780f).coerceIn(0f, 1f)
        else -> null
    }

    private fun publishOverlay() {
        val ui = currentUi()
        _state.value = ui
        if (ui.brightnessPercent < BRIGHTNESS_MAX_PERCENT || ui.indicatorVisible || ui.sliderVisible) {
            SleepTimerAccessibilityService.updateControlPanel(
                percent = ui.brightnessPercent,
                showIndicator = ui.indicatorVisible,
                panelVisible = ui.sliderVisible,
                panelTitle = ui.panelTitle,
                panelValue = ui.panelValue,
                panelHint = ui.panelHint,
                panelProgress = if (ui.sliderVisible) panelProgress(ui) else null,
            )
        } else {
            SleepTimerAccessibilityService.hideBrightnessOverlay()
        }
    }

    private companion object {
        const val PREFS_NAME = "brightness_mute"
        const val KEY_ENABLED = "enabled"
        const val KEY_DIAG_MUTE_EVENTS = "diag_mute_events"
        const val KEY_DIAG_MUTE_SHORT_MUTES = "diag_mute_short_mutes"
        const val KEY_DIAG_MUTE_SLIDER_OPENS = "diag_mute_slider_opens"
    }
}
