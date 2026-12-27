package com.tvware.launcher.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the sleep timer while the launcher is in the background: persists only the timer
 * deadline, schedules AlarmManager backup alarms and runs a main-thread countdown while
 * the process is alive. The actual HOME/sleep actions are performed only by the
 * explicitly enabled [SleepTimerAccessibilityService].
 */
class SleepTimerController(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engine = SleepTimerEngine(preferences.getInt(KEY_SELECTED_MINUTES, 60))
    private val _state = MutableStateFlow(
        SleepTimerUiState(selectedMinutes = engine.selectedMinutes),
    )
    val state: StateFlow<SleepTimerUiState> = _state.asStateFlow()

    private var initialized = false
    private var accessibilityEnabled = false
    private var exactAlarmAllowed = false
    private var executing = false
    private var expiryRetries = 0

    private val ticker = object : Runnable {
        override fun run() {
            if (!engine.active) {
                publish()
                return
            }
            val now = System.currentTimeMillis()
            if (engine.expireIfDue(now)) {
                handleExpiry()
                return
            }
            publish(now)
            if (engine.active) {
                mainHandler.postDelayed(this, TICK_MS)
            }
        }
    }

    private fun ensureInitialized() {
        if (initialized) return
        initialized = true
        val activePref = preferences.getBoolean(KEY_ACTIVE, false)
        val endAtPref = preferences.getLong(KEY_END_AT_MS, 0L)
        val selectedPref = preferences.getInt(KEY_SELECTED_MINUTES, 60)
        val resultPref = runCatching {
            SleepTimerResult.valueOf(
                preferences.getString(KEY_LAST_RESULT, SleepTimerResult.NONE.name)
                    ?: SleepTimerResult.NONE.name,
            )
        }.getOrDefault(SleepTimerResult.NONE)
        val now = System.currentTimeMillis()
        val active = engine.restore(activePref, endAtPref, selectedPref, resultPref, now)
        accessibilityEnabled = isSleepAccessibilityEnabled(appContext)
        exactAlarmAllowed = canScheduleExactAlarms()
        persist()
        if (active) {
            scheduleAlarms()
            startTicker()
        } else {
            cancelAlarms()
        }
        publish(now)
    }

    fun refreshStatus() {
        ensureInitialized()
        accessibilityEnabled = isSleepAccessibilityEnabled(appContext)
        exactAlarmAllowed = canScheduleExactAlarms()
        if (engine.active) scheduleAlarms()
        publish()
    }

    fun selectDuration(minutes: Int) {
        ensureInitialized()
        engine.selectMinutes(minutes)
        persist()
        publish()
    }

    fun adjustSelectedDuration(deltaMinutes: Int) {
        ensureInitialized()
        engine.adjustSelected(deltaMinutes)
        persist()
        publish()
    }

    fun startTimer(minutes: Int = engine.selectedMinutes): Boolean {
        ensureInitialized()
        accessibilityEnabled = isSleepAccessibilityEnabled(appContext)
        if (!accessibilityEnabled) {
            publish()
            return false
        }
        val now = System.currentTimeMillis()
        engine.start(now, minutes)
        persist()
        scheduleAlarms()
        publish(now)
        startTicker()
        return true
    }

    fun adjustActive(deltaMinutes: Int): Boolean {
        ensureInitialized()
        if (!engine.adjustActive(System.currentTimeMillis(), deltaMinutes)) return false
        persist()
        scheduleAlarms()
        publish()
        startTicker()
        return true
    }

    fun extendBy(minutes: Int): Boolean = adjustActive(minutes)

    fun cancelTimer(): Boolean {
        ensureInitialized()
        if (!engine.cancel()) return false
        persist()
        cancelAlarms()
        stopTicker()
        SleepTimerAccessibilityService.hideWarningOverlay()
        publish()
        return true
    }

    fun onAccessibilityConnected() {
        ensureInitialized()
        refreshStatus()
        if (engine.active) {
            publish()
            startTicker()
        }
    }

    fun onAccessibilityDisconnected() {
        ensureInitialized()
        refreshStatus()
        SleepTimerAccessibilityService.hideWarningOverlay()
    }

    fun onWarningAlarm() {
        ensureInitialized()
        if (!engine.active) return
        val now = System.currentTimeMillis()
        if (engine.expireIfDue(now)) {
            handleExpiry()
            return
        }
        publish(now)
        startTicker()
    }

    fun onExpiryAlarm() {
        ensureInitialized()
        if (!engine.active) return
        val now = System.currentTimeMillis()
        if (now >= engine.endAtMs) {
            handleExpiry()
        } else {
            publish(now)
            startTicker()
        }
    }

    private fun handleExpiry() {
        if (executing) return
        executing = true
        engine.expireIfDue(System.currentTimeMillis())
        persist()
        cancelAlarms()
        stopTicker()
        expiryRetries = 0
        publish()
        performExpirySequence()
    }

    private fun performExpirySequence() {
        if (!executing) return
        if (SleepTimerAccessibilityService.instance == null) {
            if (expiryRetries < MAX_EXPIRY_RETRIES) {
                expiryRetries++
                mainHandler.postDelayed({ performExpirySequence() }, EXPIRY_RETRY_MS)
            } else {
                finishExpiry(SleepTimerResult.ACCESSIBILITY_UNAVAILABLE)
            }
            return
        }
        expiryRetries = 0
        val app = appContext as? LauncherApp
        app?.mediaMonitor?.pauseActivePlaybackForSleep()
        val homeOk = SleepTimerAccessibilityService.performHome()
        mainHandler.postDelayed({
            val lockOk = SleepTimerAccessibilityService.performLockScreen()
            finishExpiry(
                when {
                    homeOk && lockOk -> SleepTimerResult.COMPLETED
                    lockOk -> SleepTimerResult.HOME_FAILED
                    else -> SleepTimerResult.LOCK_FAILED
                },
            )
        }, LOCK_AFTER_HOME_DELAY_MS)
    }

    private fun finishExpiry(result: SleepTimerResult) {
        engine.markResult(result)
        executing = false
        persist()
        SleepTimerAccessibilityService.hideWarningOverlay()
        publish()
    }

    private fun startTicker() {
        mainHandler.removeCallbacks(ticker)
        if (engine.active) mainHandler.post(ticker)
    }

    private fun stopTicker() {
        mainHandler.removeCallbacks(ticker)
    }

    private fun scheduleAlarms() {
        cancelAlarms()
        if (!engine.active) return
        val now = System.currentTimeMillis()
        val warningAt = engine.endAtMs - SLEEP_TIMER_WARNING_MS
        if (warningAt > now) {
            scheduleAlarm(warningAt, REQUEST_WARNING, ACTION_SLEEP_WARNING)
        }
        scheduleAlarm(engine.endAtMs, REQUEST_EXPIRE, ACTION_SLEEP_EXPIRE)
    }

    private fun scheduleAlarm(triggerAtWallMs: Long, requestCode: Int, action: String) {
        val manager = alarmManager ?: return
        val delay = (triggerAtWallMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val triggerAtElapsed = SystemClock.elapsedRealtime() + delay
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            Intent(appContext, SleepTimerReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        if (exact) {
            runCatching {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent,
                )
            }.onFailure {
                runCatching {
                    manager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtElapsed,
                        pendingIntent,
                    )
                }
            }
        } else {
            runCatching {
                manager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent,
                )
            }
        }
    }

    private fun cancelAlarms() {
        cancelAlarm(REQUEST_WARNING, ACTION_SLEEP_WARNING)
        cancelAlarm(REQUEST_EXPIRE, ACTION_SLEEP_EXPIRE)
    }

    private fun cancelAlarm(requestCode: Int, action: String) {
        val manager = alarmManager ?: return
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            Intent(appContext, SleepTimerReceiver::class.java).setAction(action),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { manager.cancel(pendingIntent) }
        pendingIntent.cancel()
    }

    private fun persist() {
        preferences.edit()
            .putBoolean(KEY_ACTIVE, engine.active)
            .putLong(KEY_END_AT_MS, engine.endAtMs)
            .putInt(KEY_SELECTED_MINUTES, engine.selectedMinutes)
            .putString(KEY_LAST_RESULT, engine.lastResult.name)
            .apply()
    }

    private fun publish(nowMs: Long = System.currentTimeMillis()) {
        _state.value = engine.toUi(
            nowMs = nowMs,
            accessibilityEnabled = accessibilityEnabled,
            exactAlarmAllowed = exactAlarmAllowed,
        )
        if (engine.isWarning(nowMs)) {
            SleepTimerAccessibilityService.updateWarningOverlay(engine.remainingMs(nowMs))
        } else {
            SleepTimerAccessibilityService.hideWarningOverlay()
        }
    }

    private fun canScheduleExactAlarms(): Boolean {
        val manager = alarmManager ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
    }

    companion object {
        const val ACTION_SLEEP_WARNING = "com.tvware.launcher.action.SLEEP_TIMER_WARNING"
        const val ACTION_SLEEP_EXPIRE = "com.tvware.launcher.action.SLEEP_TIMER_EXPIRE"
        private const val PREFS_NAME = "sleep_timer"
        private const val KEY_ACTIVE = "active"
        private const val KEY_END_AT_MS = "end_at_ms"
        private const val KEY_SELECTED_MINUTES = "selected_minutes"
        private const val KEY_LAST_RESULT = "last_result"
        private const val REQUEST_WARNING = 4101
        private const val REQUEST_EXPIRE = 4102
        private const val TICK_MS = 500L
        private const val LOCK_AFTER_HOME_DELAY_MS = 700L
        private const val EXPIRY_RETRY_MS = 500L
        private const val MAX_EXPIRY_RETRIES = 6

        internal fun isSleepAccessibilityEnabled(context: Context): Boolean {
            val resolver = context.contentResolver
            val enabledFlag = runCatching {
                Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (enabledFlag != 1) return false
            val enabledServices = runCatching {
                Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            if (enabledServices.isBlank()) return false
            val expected = ComponentName(context, SleepTimerAccessibilityService::class.java)
            return enabledServices.split(':').any { entry ->
                ComponentName.unflattenFromString(entry.trim()) == expected
            }
        }
    }
}

class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? LauncherApp ?: return
        when (intent.action) {
            SleepTimerController.ACTION_SLEEP_WARNING -> app.sleepTimer.onWarningAlarm()
            SleepTimerController.ACTION_SLEEP_EXPIRE -> app.sleepTimer.onExpiryAlarm()
        }
    }
}
