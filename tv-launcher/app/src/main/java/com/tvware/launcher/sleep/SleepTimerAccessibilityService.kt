package com.tvware.launcher.sleep

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.data.BRIGHTNESS_MAX_PERCENT
import com.tvware.launcher.data.brightnessOverlayAlpha
import com.tvware.launcher.data.formatSleepWarning
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlin.math.roundToInt

/**
 * User-enabled automation service. It never retrieves window content, never registers a
 * window-content capability and ignores all accessibility events. With key-event filtering
 * enabled it handles VOLUME_MUTE (short = one system mute on release, ~1 s hold = brightness
 * slider) and, only while the slider is open, DPAD/Enter/Back and other keys are consumed so
 * nothing leaks through; VOL is never intercepted and all keys outside the slider stay system
 * keys. Nothing is logged. HOME/LOCK_SCREEN run on sleep-timer expiry. Overlays are
 * non-interactive accessibility layers for pre-sleep warnings, soft dimming, the brightness
 * percentage indicator and the compact brightness slider.
 */
class SleepTimerAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var warningView: TextView? = null
    private var lastText: String? = null
    private var dimView: View? = null
    private var dimAlpha: Int = -1
    private var indicatorView: TextView? = null
    private var lastIndicatorText: String? = null
    private var sliderView: BrightnessSliderView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val app = applicationContext as? LauncherApp
        app?.sleepTimer?.onAccessibilityConnected()
        app?.brightnessMute?.onAccessibilityConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        if (writer == null) return
        val controller = (applicationContext as? LauncherApp)?.brightnessMute
        if (controller == null) {
            writer.println("brightness_mute: controller=unavailable")
            return
        }
        controller.dumpDiagnostics(writer)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return (applicationContext as? LauncherApp)?.brightnessMute?.onKeyEvent(event) == true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    private fun detach() {
        hideWarningOverlayInternal()
        removeBrightnessOverlaysNow()
        if (instance === this) instance = null
        val app = applicationContext as? LauncherApp
        app?.sleepTimer?.onAccessibilityDisconnected()
        app?.brightnessMute?.onServiceDisconnected()
    }

    fun performHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun performLockScreenAction(): Boolean = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)

    fun performRemoteGlobalAction(action: Int): Boolean = runCatching { performGlobalAction(action) }.getOrDefault(false)

    fun showWarningOverlay(remainingMs: Long) {
        val text = formatSleepWarning(remainingMs)
        mainHandler.post {
            if (instance !== this) return@post
            val windowManager = getSystemService(WindowManager::class.java) ?: return@post
            val view = warningView ?: createWarningView().also { created ->
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(24)
                }
                runCatching { windowManager.addView(created, params) }
                    .onSuccess { warningView = created }
            }
            if (warningView === view && lastText != text) {
                lastText = text
                view.text = text
            }
        }
    }

    fun hideWarningOverlayInternal() {
        mainHandler.post {
            warningView?.let { view ->
                runCatching {
                    (getSystemService(WindowManager::class.java))?.removeView(view)
                }
            }
            warningView = null
            lastText = null
        }
    }

    fun updateBrightnessOverlayInternal(percent: Int, showIndicator: Boolean, showSlider: Boolean) {
        mainHandler.post {
            if (instance !== this) return@post
            val windowManager = getSystemService(WindowManager::class.java) ?: return@post
            if (percent < BRIGHTNESS_MAX_PERCENT) {
                val alphaByte = (brightnessOverlayAlpha(percent) * 255f)
                    .roundToInt()
                    .coerceIn(0, 255)
                val view = dimView ?: View(this).also { created ->
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                    }
                    runCatching { windowManager.addView(created, params) }
                        .onSuccess {
                            dimView = created
                            dimAlpha = -1
                        }
                }
                if (dimView === view && dimAlpha != alphaByte) {
                    dimAlpha = alphaByte
                    view.setBackgroundColor(Color.argb(alphaByte, 0, 0, 0))
                }
            } else {
                removeDimView(windowManager)
            }

            if (showSlider) {
                val view = sliderView ?: BrightnessSliderView(this).also { created ->
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        y = dp(120)
                    }
                    runCatching { windowManager.addView(created, params) }
                        .onSuccess {
                            sliderView = created
                        }
                }
                if (sliderView === view) {
                    view.setPercent(percent)
                }
                removeIndicatorView(windowManager)
            } else {
                removeSliderView(windowManager)
                if (showIndicator) {
                    val text = "Яркость $percent%"
                    val view = indicatorView ?: createIndicatorView().also { created ->
                        val params = WindowManager.LayoutParams(
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT,
                        ).apply {
                            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                            y = dp(96)
                        }
                        runCatching { windowManager.addView(created, params) }
                            .onSuccess {
                                indicatorView = created
                                lastIndicatorText = null
                            }
                    }
                    if (indicatorView === view && lastIndicatorText != text) {
                        lastIndicatorText = text
                        view.text = text
                    }
                } else {
                    removeIndicatorView(windowManager)
                }
            }
        }
    }

    fun removeBrightnessOverlaysInternal() {
        mainHandler.post { removeBrightnessOverlaysNow() }
    }

    private fun removeBrightnessOverlaysNow() {
        val windowManager = getSystemService(WindowManager::class.java)
        if (windowManager != null) {
            removeDimView(windowManager)
            removeIndicatorView(windowManager)
            removeSliderView(windowManager)
        } else {
            dimView = null
            dimAlpha = -1
            indicatorView = null
            lastIndicatorText = null
            sliderView = null
        }
    }

    private fun removeDimView(windowManager: WindowManager) {
        dimView?.let { view -> runCatching { windowManager.removeView(view) } }
        dimView = null
        dimAlpha = -1
    }

    private fun removeIndicatorView(windowManager: WindowManager) {
        indicatorView?.let { view -> runCatching { windowManager.removeView(view) } }
        indicatorView = null
        lastIndicatorText = null
    }

    private fun removeSliderView(windowManager: WindowManager) {
        sliderView?.let { view -> runCatching { windowManager.removeView(view) } }
        sliderView = null
    }

    private fun createIndicatorView(): TextView = TextView(this).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(26), dp(10), dp(26), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.argb(205, 0, 0, 0))
        }
    }

    private fun createWarningView(): TextView = TextView(this).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(32), dp(14), dp(32), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.argb(205, 0, 0, 0))
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    companion object {
        @Volatile
        var instance: SleepTimerAccessibilityService? = null
            private set

        fun updateWarningOverlay(remainingMs: Long) {
            instance?.showWarningOverlay(remainingMs)
        }

        fun hideWarningOverlay() {
            instance?.hideWarningOverlayInternal()
        }

        fun performHome(): Boolean = instance?.performHomeAction() == true

        fun performLockScreen(): Boolean = instance?.performLockScreenAction() == true

        fun updateBrightnessOverlay(percent: Int, showIndicator: Boolean, showSlider: Boolean) {
            instance?.updateBrightnessOverlayInternal(percent, showIndicator, showSlider)
        }

        fun hideBrightnessOverlay() {
            instance?.removeBrightnessOverlaysInternal()
        }
    }
}
