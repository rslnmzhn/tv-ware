package com.tvware.launcher.data

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Routes filtered VOLUME_UP/DOWN events into the brightness engine. MUTE is never handled here:
 * the system toggles mute normally. When the option is enabled and the system reports the media
 * stream muted, a fresh rocker press is consumed for brightness; otherwise it returns false and
 * volume works normally. Audio state is only read, never changed. No key codes are logged.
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

    private var diagnosticVolumeEvents: Int = 0
    private var diagnosticBrightnessEvents: Int = 0
    private var diagnosticVolumePassedEvents: Int = 0
    private var diagnosticSystemMuted: Boolean = false

    private val repeatRunnable = object : Runnable {
        override fun run() {
            if (!engine.enabled || !engine.isRepeating) return
            val now = SystemClock.uptimeMillis()
            val muted = readSystemMuted()
            diagnosticSystemMuted = muted
            if (!muted) {
                engine.stopRepeating(now)
                publishOverlay()
                scheduleIndicatorHide()
                return
            }
            engine.onRepeatTick(now)
            publishOverlay()
            if (engine.canStepNext()) {
                mainHandler.postDelayed(this, BRIGHTNESS_STEP_INTERVAL_MS)
            } else {
                scheduleIndicatorHide()
            }
        }
    }

    private val captureTimeoutRunnable = Runnable {
        if (engine.enabled && engine.onCaptureTimeout(SystemClock.uptimeMillis())) {
            syncAfterEvent()
        }
    }

    private val indicatorHideRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (engine.onIndicatorTimeout(now)) {
                publishOverlay()
            }
            if (engine.indicatorVisible && !engine.isRepeating) {
                val remaining = engine.indicatorHideAtMs - now
                if (remaining > 0L) {
                    mainHandler.postDelayed(this, remaining + 10L)
                }
            }
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (!isBrightnessRockerKeyCode(keyCode)) return false
        diagnosticVolumeEvents++
        val now = SystemClock.uptimeMillis()
        val muted = readSystemMuted()
        diagnosticSystemMuted = muted
        val decision = when (event.action) {
            KeyEvent.ACTION_DOWN -> engine.onVolumeDown(keyCode, now, event.repeatCount, muted)
            KeyEvent.ACTION_UP -> engine.onVolumeUp(keyCode, now)
            else -> VolumeKeyDecision.IGNORE
        }
        if (decision == VolumeKeyDecision.IGNORE) {
            diagnosticVolumePassedEvents++
            syncState()
            return false
        }
        diagnosticBrightnessEvents++
        syncAfterEvent()
        return true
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

    private fun syncAfterEvent() {
        val now = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(repeatRunnable)
        if (engine.canStepNext()) {
            val remaining = engine.repeatStartAtMs - now
            mainHandler.postDelayed(
                repeatRunnable,
                if (remaining > 0L) remaining else BRIGHTNESS_STEP_INTERVAL_MS,
            )
        }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        val expiry = engine.nextCaptureTimeoutAtMs()
        if (expiry > 0L) {
            mainHandler.postDelayed(captureTimeoutRunnable, (expiry - now).coerceAtLeast(1L))
        }
        scheduleIndicatorHide()
        publishOverlay()
    }

    private fun scheduleIndicatorHide() {
        mainHandler.removeCallbacks(indicatorHideRunnable)
        if (!engine.indicatorVisible || engine.isRepeating) return
        val delay = (engine.indicatorHideAtMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(indicatorHideRunnable, delay + 10L)
    }

    private fun cancelAllTimers() {
        mainHandler.removeCallbacks(repeatRunnable)
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        mainHandler.removeCallbacks(indicatorHideRunnable)
    }

    private fun currentUi(): BrightnessGestureUiState = engine.toUi().copy(
        diagnosticVolumeEvents = diagnosticVolumeEvents,
        diagnosticBrightnessEvents = diagnosticBrightnessEvents,
        diagnosticVolumePassedEvents = diagnosticVolumePassedEvents,
        diagnosticSystemMuted = diagnosticSystemMuted,
    )

    private fun syncState() {
        _state.value = currentUi()
    }

    private fun publishOverlay() {
        val ui = currentUi()
        _state.value = ui
        if (ui.brightnessPercent < BRIGHTNESS_MAX_PERCENT || ui.indicatorVisible) {
            SleepTimerAccessibilityService.updateBrightnessOverlay(
                percent = ui.brightnessPercent,
                showIndicator = ui.indicatorVisible,
            )
        } else {
            SleepTimerAccessibilityService.hideBrightnessOverlay()
        }
    }

    private companion object {
        const val PREFS_NAME = "brightness_mute"
        const val KEY_ENABLED = "enabled"
    }
}
