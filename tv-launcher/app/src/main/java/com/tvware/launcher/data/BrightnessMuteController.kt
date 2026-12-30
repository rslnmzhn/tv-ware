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
 * Routes the accessibility service's filtered key events into the MUTE-modifier engine.
 * Only VOLUME_MUTE and (while modified/captured) VOLUME_UP/DOWN are consumed; standalone
 * volume keys return false and pass through untouched. No key codes are logged.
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

    private val repeatRunnable = object : Runnable {
        override fun run() {
            if (!engine.enabled || !engine.isRepeating) return
            val now = SystemClock.uptimeMillis()
            engine.onRepeatTick(now)
            publishOverlay()
            if (engine.canStepNext()) {
                mainHandler.postDelayed(this, BRIGHTNESS_STEP_INTERVAL_MS)
            } else {
                scheduleIndicatorHide()
            }
        }
    }

    private val maxHoldRunnable = Runnable {
        if (engine.enabled && engine.onMaxHold(SystemClock.uptimeMillis())) {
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
        if (!isBrightnessGestureKeyCode(keyCode)) return false
        if (!engine.enabled) return false
        val now = SystemClock.uptimeMillis()
        val decision = when (keyCode) {
            BRIGHTNESS_MUTE_KEYCODE -> when (event.action) {
                KeyEvent.ACTION_DOWN -> engine.onMuteDown(now, event.repeatCount)
                KeyEvent.ACTION_UP -> engine.onMuteUp(now)
                else -> MuteKeyDecision.IGNORE
            }

            BRIGHTNESS_VOLUME_UP_KEYCODE,
            BRIGHTNESS_VOLUME_DOWN_KEYCODE -> when (event.action) {
                KeyEvent.ACTION_DOWN -> engine.onVolumeDown(keyCode, now, event.repeatCount)
                KeyEvent.ACTION_UP -> engine.onVolumeUp(keyCode, now)
                else -> MuteKeyDecision.IGNORE
            }

            else -> MuteKeyDecision.IGNORE
        }
        if (decision == MuteKeyDecision.IGNORE) return false
        syncAfterEvent()
        if (decision == MuteKeyDecision.SHORT_MUTE) {
            performNormalMuteOnce()
        }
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

    fun onAccessibilityConnected() {
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun onServiceDisconnected() {
        cancelAllTimers()
        engine.onServiceDisconnected(SystemClock.uptimeMillis())
        publishOverlay()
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
        mainHandler.removeCallbacks(maxHoldRunnable)
        if (engine.muteHeld) {
            val remaining = (engine.maxHoldAtMs - now).coerceAtLeast(1L)
            mainHandler.postDelayed(maxHoldRunnable, remaining)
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
        mainHandler.removeCallbacks(maxHoldRunnable)
        mainHandler.removeCallbacks(indicatorHideRunnable)
    }

    private fun publishOverlay() {
        val ui = engine.toUi()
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

    private companion object {
        const val PREFS_NAME = "brightness_mute"
        const val KEY_ENABLED = "enabled"
    }
}
