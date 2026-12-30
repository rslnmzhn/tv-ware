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
 * Handles the accessibility service's filtered VOLUME_MUTE events. Short press performs one
 * normal system mute toggle; holding past the threshold only slows brightness via a black
 * accessibility overlay and never touches audio. No key codes are logged.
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

    private var thresholdScheduled = false

    private val thresholdRunnable: Runnable = Runnable {
        thresholdScheduled = false
        if (!engine.enabled) return@Runnable
        val now = SystemClock.uptimeMillis()
        if (!engine.onHoldThreshold(now)) {
            if (engine.enabled && !engine.dimming && engine.pendingShortPress) {
                val remaining = engine.downAtMs + BRIGHTNESS_HOLD_THRESHOLD_MS - now
                mainHandler.postDelayed(thresholdRunnable, remaining.coerceAtLeast(1L))
                thresholdScheduled = true
            }
            return@Runnable
        }
        scheduleIndicatorHide()
        scheduleStepIfNeeded()
        scheduleMaxHold()
        publishOverlay()
    }

    private val stepRunnable = object : Runnable {
        override fun run() {
            if (!engine.enabled || !engine.dimming) return
            if (engine.onStepTick(SystemClock.uptimeMillis())) {
                publishOverlay()
            }
            if (engine.dimming && engine.brightnessPercent > BRIGHTNESS_MIN_PERCENT) {
                mainHandler.postDelayed(this, BRIGHTNESS_STEP_INTERVAL_MS)
            }
        }
    }

    private val maxHoldRunnable = Runnable {
        if (!engine.enabled) return@Runnable
        if (engine.onMaxHold(SystemClock.uptimeMillis())) {
            mainHandler.removeCallbacks(stepRunnable)
            scheduleIndicatorHide()
            publishOverlay()
        }
    }

    private val indicatorHideRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (engine.onIndicatorTimeout(now)) {
                publishOverlay()
            }
            if (engine.indicatorVisible && !engine.dimming) {
                val remaining = engine.indicatorHideAtMs - now
                if (remaining > 0L) {
                    mainHandler.postDelayed(this, remaining + 10L)
                }
            }
        }
    }

    fun onMuteKeyEvent(event: KeyEvent): Boolean {
        if (!isBrightnessGestureKeyCode(event.keyCode)) return false
        if (!engine.enabled) return false
        val now = SystemClock.uptimeMillis()
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                val decision = engine.onKeyDown(now, event.downTime, event.repeatCount)
                if (decision == MuteKeyDecision.CONSUME) {
                    if (event.repeatCount == 0 && engine.pendingShortPress && !thresholdScheduled) {
                        mainHandler.removeCallbacks(thresholdRunnable)
                        mainHandler.postDelayed(thresholdRunnable, BRIGHTNESS_HOLD_THRESHOLD_MS)
                        thresholdScheduled = true
                    }
                    publishOverlay()
                }
                decision == MuteKeyDecision.CONSUME
            }

            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(thresholdRunnable)
                thresholdScheduled = false
                when (engine.onKeyUp(now)) {
                    MuteKeyDecision.CONSUME -> {
                        mainHandler.removeCallbacks(stepRunnable)
                        mainHandler.removeCallbacks(maxHoldRunnable)
                        scheduleIndicatorHide()
                        publishOverlay()
                        true
                    }

                    MuteKeyDecision.SHORT_MUTE -> {
                        mainHandler.removeCallbacks(stepRunnable)
                        mainHandler.removeCallbacks(maxHoldRunnable)
                        publishOverlay()
                        performNormalMuteOnce()
                        true
                    }

                    MuteKeyDecision.IGNORE -> false
                }
            }

            else -> false
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (engine.enabled == enabled) return
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        cancelGestureTimers()
        engine.setEnabled(enabled, SystemClock.uptimeMillis())
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun resetToFull() {
        cancelGestureTimers()
        engine.resetToFull(SystemClock.uptimeMillis(), showIndicator = true)
        publishOverlay()
        scheduleIndicatorHide()
    }

    fun onAccessibilityConnected() {
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun onServiceDisconnected() {
        cancelGestureTimers()
        engine.onServiceDisconnected(SystemClock.uptimeMillis())
        publishOverlay()
    }

    private fun scheduleStepIfNeeded() {
        mainHandler.removeCallbacks(stepRunnable)
        if (engine.dimming && engine.brightnessPercent > BRIGHTNESS_MIN_PERCENT) {
            mainHandler.postDelayed(stepRunnable, BRIGHTNESS_STEP_INTERVAL_MS)
        }
    }

    private fun scheduleMaxHold() {
        mainHandler.removeCallbacks(maxHoldRunnable)
        val delay = (engine.maxHoldAtMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(maxHoldRunnable, delay)
    }

    private fun scheduleIndicatorHide() {
        mainHandler.removeCallbacks(indicatorHideRunnable)
        if (!engine.indicatorVisible || engine.dimming) return
        val delay = (engine.indicatorHideAtMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(indicatorHideRunnable, delay + 10L)
    }

    private fun cancelGestureTimers() {
        mainHandler.removeCallbacks(thresholdRunnable)
        mainHandler.removeCallbacks(stepRunnable)
        mainHandler.removeCallbacks(maxHoldRunnable)
        mainHandler.removeCallbacks(indicatorHideRunnable)
        thresholdScheduled = false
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
