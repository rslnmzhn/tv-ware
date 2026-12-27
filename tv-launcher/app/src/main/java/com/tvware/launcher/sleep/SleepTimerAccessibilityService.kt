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
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.data.formatSleepWarning

/**
 * User-enabled automation service. It never retrieves window content, never registers a
 * window-content capability and ignores all accessibility events; it only performs HOME
 * and LOCK_SCREEN global actions on timer expiry and displays a small pre-sleep banner.
 */
class SleepTimerAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var warningView: TextView? = null
    private var lastText: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        (applicationContext as? LauncherApp)?.sleepTimer?.onAccessibilityConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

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
        if (instance === this) instance = null
        (applicationContext as? LauncherApp)?.sleepTimer?.onAccessibilityDisconnected()
    }

    fun performHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun performLockScreenAction(): Boolean = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)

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
    }
}
