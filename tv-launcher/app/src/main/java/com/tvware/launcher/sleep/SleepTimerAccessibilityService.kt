package com.tvware.launcher.sleep

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.tvware.launcher.remote.RemoteDpadFallback
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlin.math.abs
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

    private data class RemoteTouchStroke(
        val startX: Float,
        val startY: Float,
        val startTimeMs: Long,
        val points: MutableList<Pair<Float, Float>>,
    )

    private var remoteTouch: RemoteTouchStroke? = null
    @Volatile
    private var remoteGestureCount: Int = 0
    @Volatile
    private var remoteGestureFailures: Int = 0
    @Volatile
    private var remoteLastGestureResult: String = "none"
    @Volatile
    private var remoteDpadActions: Int = 0
    private val remoteDpadQueue = ArrayDeque<Int>()
    private var remoteDpadPumpRunning = false
    private val remoteDpadRunnable = object : Runnable {
        override fun run() {
            if (remoteDpadQueue.isEmpty()) {
                remoteDpadPumpRunning = false
                return
            }
            val action = remoteDpadQueue.removeFirst()
            val accepted = runCatching { performGlobalAction(action) }.getOrDefault(false)
            if (accepted) {
                remoteDpadActions++
            } else {
                remoteGestureFailures++
                remoteLastGestureResult = "dpad_failed"
            }
            if (remoteDpadQueue.isNotEmpty()) {
                mainHandler.postDelayed(this, DPAD_STEP_INTERVAL_MS)
            } else {
                remoteDpadPumpRunning = false
            }
        }
    }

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
        } else {
            controller.dumpDiagnostics(writer)
        }
        writer.println("remote_control:")
        writer.println("  touch_mode=${touchInputMode()}")
        writer.println("  fake_touch_device=${hasFakeTouchFeature()}")
        writer.println("  gesture_capability=${hasRemoteGestureCapability()}")
        writer.println("  touch_active=${remoteTouch != null}")
        writer.println("  gestures_dispatched=$remoteGestureCount")
        writer.println("  gesture_failures=$remoteGestureFailures")
        writer.println("  dpad_actions=$remoteDpadActions")
        writer.println("  last_gesture=$remoteLastGestureResult")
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
        cancelRemoteTouch()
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

    fun hasRemoteGestureCapability(): Boolean = runCatching {
        val capabilities = serviceInfo?.capabilities ?: return false
        (capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
    }.getOrDefault(false)

    private fun hasFakeTouchFeature(): Boolean = runCatching {
        packageManager.hasSystemFeature(PackageManager.FEATURE_FAKETOUCH)
    }.getOrDefault(false)

    /**
     * System server gates dispatchGesture() on WindowManagerService.isTouchOrFaketouchDevice(),
     * which is just PackageManager.FEATURE_FAKETOUCH. Without it every dispatched gesture is
     * cancelled before injection; use D-pad global actions as a working TV fallback.
     */
    fun touchInputMode(): String = if (hasFakeTouchFeature()) "gesture" else "dpad"

    fun isRemoteTouchAvailable(): Boolean =
        if (hasFakeTouchFeature()) hasRemoteGestureCapability() else true

    fun cancelRemoteTouch() {
        remoteTouch = null
        remoteDpadQueue.clear()
        mainHandler.removeCallbacks(remoteDpadRunnable)
        remoteDpadPumpRunning = false
        remoteLastGestureResult = "cancelled"
    }

    private fun scheduleRemoteDpadActions(actions: List<Int>): String? {
        if (actions.isEmpty()) return null
        if (hasFakeTouchFeature()) return "unsupported"
        if (!remoteDpadPumpRunning) {
            val first = actions.first()
            val accepted = runCatching { performGlobalAction(first) }.getOrDefault(false)
            if (!accepted) {
                remoteGestureFailures++
                remoteLastGestureResult = "dpad_failed"
                return "unsupported"
            }
            remoteDpadActions++
            for (index in 1 until actions.size) {
                remoteDpadQueue.addLast(actions[index])
            }
            if (remoteDpadQueue.isNotEmpty()) {
                remoteDpadPumpRunning = true
                mainHandler.postDelayed(remoteDpadRunnable, DPAD_STEP_INTERVAL_MS)
            }
        } else {
            actions.forEach { remoteDpadQueue.addLast(it) }
        }
        remoteLastGestureResult = "dpad"
        return null
    }

    private fun performRemoteTouchDpad(action: String, normalizedX: Float, normalizedY: Float): String? {
        val (width, height) = remoteDisplaySize()
        if (width <= 0 || height <= 0) return "unsupported"
        val x = normalizedX.coerceIn(0f, 1f) * width
        val y = normalizedY.coerceIn(0f, 1f) * height
        val now = SystemClock.uptimeMillis()
        return when (action) {
            "down" -> {
                remoteTouch = RemoteTouchStroke(
                    startX = x,
                    startY = y,
                    startTimeMs = now,
                    points = mutableListOf(x to y),
                )
                remoteLastGestureResult = "dpad_down"
                null
            }
            "move" -> {
                val stroke = remoteTouch ?: return "invalid_request"
                val last = stroke.points.last()
                if (abs(x - last.first) + abs(y - last.second) >= MOVE_MIN_STEP_PX ||
                    stroke.points.size == 1
                ) {
                    if (stroke.points.size >= MAX_TOUCH_POINTS) {
                        stroke.points[stroke.points.lastIndex] = x to y
                    } else {
                        stroke.points.add(x to y)
                    }
                }
                null
            }
            "up" -> {
                val stroke = remoteTouch ?: return "invalid_request"
                remoteTouch = null
                val last = stroke.points.last()
                if (abs(x - last.first) + abs(y - last.second) >= MOVE_MIN_STEP_PX) {
                    if (stroke.points.size >= MAX_TOUCH_POINTS) {
                        stroke.points[stroke.points.lastIndex] = x to y
                    } else {
                        stroke.points.add(x to y)
                    }
                }
                val moved = stroke.points.any {
                    abs(it.first - stroke.startX) > MOVE_SLOP_PX ||
                        abs(it.second - stroke.startY) > MOVE_SLOP_PX
                }
                val actions = RemoteDpadFallback.touchActions(
                    points = stroke.points,
                    startX = stroke.startX,
                    startY = stroke.startY,
                    width = width,
                    height = height,
                    moved = moved,
                )
                scheduleRemoteDpadActions(actions)
            }
            "cancel" -> {
                cancelRemoteTouch()
                null
            }
            else -> "invalid_request"
        }
    }

    /**
     * Normalized touch sequence (0..1) mapped to one dispatchGesture on up: short press = tap,
     * stationary long hold = long press, movement = swipe/drag. Coordinates are display pixels.
     */
    fun performRemoteTouch(action: String, normalizedX: Float, normalizedY: Float): String? {
        if (!hasFakeTouchFeature()) return performRemoteTouchDpad(action, normalizedX, normalizedY)
        if (!hasRemoteGestureCapability()) return "unsupported"
        val (width, height) = remoteDisplaySize()
        if (width <= 0 || height <= 0) return "unsupported"
        val x = normalizedX.coerceIn(0f, 1f) * width
        val y = normalizedY.coerceIn(0f, 1f) * height
        val now = SystemClock.uptimeMillis()
        return when (action) {
            "down" -> {
                remoteTouch = RemoteTouchStroke(
                    startX = x,
                    startY = y,
                    startTimeMs = now,
                    points = mutableListOf(x to y),
                )
                remoteLastGestureResult = "down"
                null
            }
            "move" -> {
                val stroke = remoteTouch ?: return "invalid_request"
                val last = stroke.points.last()
                if (abs(x - last.first) + abs(y - last.second) >= MOVE_MIN_STEP_PX ||
                    stroke.points.size == 1
                ) {
                    if (stroke.points.size >= MAX_TOUCH_POINTS) {
                        stroke.points[stroke.points.lastIndex] = x to y
                    } else {
                        stroke.points.add(x to y)
                    }
                }
                null
            }
            "up" -> {
                val stroke = remoteTouch ?: return "invalid_request"
                remoteTouch = null
                val last = stroke.points.last()
                if (abs(x - last.first) + abs(y - last.second) >= MOVE_MIN_STEP_PX) {
                    if (stroke.points.size >= MAX_TOUCH_POINTS) {
                        stroke.points[stroke.points.lastIndex] = x to y
                    } else {
                        stroke.points.add(x to y)
                    }
                }
                dispatchTouchStroke(stroke, now)
            }
            "cancel" -> {
                cancelRemoteTouch()
                null
            }
            else -> "invalid_request"
        }
    }

    private fun dispatchTouchStroke(stroke: RemoteTouchStroke, nowMs: Long): String? {
        val moved = stroke.points.any {
            abs(it.first - stroke.startX) > MOVE_SLOP_PX || abs(it.second - stroke.startY) > MOVE_SLOP_PX
        }
        val path = Path()
        val elapsed = (nowMs - stroke.startTimeMs).coerceAtLeast(0L)
        val durationMs: Long
        if (!moved) {
            path.moveTo(stroke.startX, stroke.startY)
            durationMs = if (elapsed >= LONG_PRESS_MS) {
                elapsed.coerceIn(LONG_PRESS_MS, MAX_GESTURE_MS)
            } else {
                TAP_DURATION_MS
            }
        } else {
            stroke.points.forEachIndexed { index, point ->
                if (index == 0) path.moveTo(point.first, point.second) else path.lineTo(point.first, point.second)
            }
            durationMs = elapsed.coerceIn(MIN_SWIPE_MS, MAX_GESTURE_MS)
        }
        return dispatchRemotePath(path, durationMs)
    }

    /** Positive delta scrolls content down (finger swipes up); 1 unit = 18% of screen height. */
    fun performRemoteScroll(normalizedX: Float, normalizedY: Float, delta: Float): String? {
        if (!delta.isFinite()) return "invalid_request"
        if (delta == 0f) return null
        if (!hasFakeTouchFeature()) {
            return scheduleRemoteDpadActions(RemoteDpadFallback.scrollActions(delta))
        }
        if (!hasRemoteGestureCapability()) return "unsupported"
        val (width, height) = remoteDisplaySize()
        if (width <= 0 || height <= 0) return "unsupported"
        val x = normalizedX.coerceIn(0f, 1f) * width
        val y = normalizedY.coerceIn(0f, 1f) * height
        val distance = (abs(delta) * height * SCROLL_UNIT_SCREEN_FRACTION)
            .coerceIn(2f, height * MAX_SCROLL_FRACTION)
        val half = distance / 2f
        var startY = if (delta > 0f) y + half else y - half
        var endY = if (delta > 0f) y - half else y + half
        var shift = 0f
        if (startY < 0f) shift = -startY
        if (startY > height) shift = height - startY
        if (endY > height) shift -= endY - height
        if (endY < 0f) shift += -endY
        startY = (startY + shift).coerceIn(0f, height.toFloat())
        endY = (endY + shift).coerceIn(0f, height.toFloat())
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val durationMs = (180f + 120f * abs(delta)).roundToInt().toLong().coerceIn(100L, 1000L)
        return dispatchRemotePath(path, durationMs)
    }

    private fun dispatchRemotePath(path: Path, durationMs: Long): String? {
        if (!hasRemoteGestureCapability()) return "unsupported"
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceIn(1L, MAX_GESTURE_MS),
        )
        val description = GestureDescription.Builder().addStroke(stroke).build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                remoteGestureCount++
                remoteLastGestureResult = "completed"
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                remoteGestureFailures++
                remoteLastGestureResult = "cancelled_by_system"
            }
        }
        val accepted = runCatching { dispatchGesture(description, callback, null) }.getOrDefault(false)
        if (!accepted) {
            remoteGestureFailures++
            remoteLastGestureResult = "dispatch_failed"
            return "unsupported"
        }
        remoteLastGestureResult = "dispatched"
        return null
    }

    private fun remoteDisplaySize(): Pair<Int, Int> {
        val bounds = runCatching {
            getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return bounds.width() to bounds.height()
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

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

        private const val LONG_PRESS_MS = 500L
        private const val TAP_DURATION_MS = 50L
        private const val MIN_SWIPE_MS = 16L
        private const val MAX_GESTURE_MS = 10_000L
        private const val MOVE_SLOP_PX = 12f
        private const val MOVE_MIN_STEP_PX = 2f
        private const val MAX_TOUCH_POINTS = 64
        private const val SCROLL_UNIT_SCREEN_FRACTION = 0.18f
        private const val MAX_SCROLL_FRACTION = 0.8f
        private const val DPAD_STEP_INTERVAL_MS = 70L
    }
}
