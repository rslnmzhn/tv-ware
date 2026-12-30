package com.tvware.launcher.data

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import java.io.PrintWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private val engine = BrightnessGestureEngine(
        initialEnabled = preferences.getBoolean(KEY_ENABLED, true),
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
                syncAfterEvent()
                performNormalMuteOnce()
                return true
            }
            GestureKeyDecision.CONSUME -> {
                syncAfterEvent()
                return true
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (engine.enabled == enabled) return
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        cancelAllTimers()
        engine.setEnabled(enabled, SystemClock.uptimeMillis())
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun resetToFull() {
        cancelAllTimers()
        engine.resetToFull(SystemClock.uptimeMillis(), showIndicator = true)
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
        diagnosticSystemMuted = readSystemMuted()
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun onServiceDisconnected() {
        cancelAllTimers()
        engine.onServiceDisconnected(SystemClock.uptimeMillis())
        publishOverlay()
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

    private fun syncAfterEvent() {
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

    private fun currentUi(): BrightnessGestureUiState = engine.toUi().copy(
        diagnosticMuteEvents = diagnosticMuteEvents,
        diagnosticMuteShortMutes = diagnosticMuteShortMutes,
        diagnosticMuteSliderOpens = diagnosticMuteSliderOpens,
        diagnosticSystemMuted = diagnosticSystemMuted,
    )

    private fun syncState() {
        _state.value = currentUi()
    }

    private fun publishOverlay() {
        val ui = currentUi()
        _state.value = ui
        if (ui.brightnessPercent < BRIGHTNESS_MAX_PERCENT || ui.indicatorVisible || ui.sliderVisible) {
            SleepTimerAccessibilityService.updateBrightnessOverlay(
                percent = ui.brightnessPercent,
                showIndicator = ui.indicatorVisible,
                showSlider = ui.sliderVisible,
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
