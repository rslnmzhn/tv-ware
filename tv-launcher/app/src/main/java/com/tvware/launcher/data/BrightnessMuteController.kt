package com.tvware.launcher.data

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import com.tvware.launcher.BluetoothPermissionActivity
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import java.io.IOException
import java.io.PrintWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Handles MUTE (short = one system mute on release, ~1 s hold = brightness slider) and routes
 * DPAD/Back/Enter while the slider is open. VOL is never handled and always stays system volume.
 * Audio is only read for mute diagnostics; the one system mute call happens only on a short MUTE
 * release. No unrelated key codes are logged or counted.
 */
class BrightnessMuteController(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(BrightnessMutePrefs.NAME, Context.MODE_PRIVATE)
    private val launcherPreferences = LauncherPreferences(appContext)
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
    private val savedLastPanelKey = preferences.getString(BrightnessMutePrefs.LAST_PANEL_ITEM, null)
    private val restoredSelection = restorePanelSelection(
        savedLastPanelKey,
        preferences.getString(BrightnessMutePrefs.LAST_QUALITY_SCALE, null),
    )
    private var localBlurPercent = 0
    private val blurSource = object : BlurControlSource {
        override fun get(): Int = localBlurPercent

        override fun set(percent: Int) {
            localBlurPercent = percent.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
        }
    }
    private var bluetoothPermissionBlocked: Boolean =
        preferences.getBoolean(KEY_BLUETOOTH_PERMISSION_BLOCKED, false)
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val bluetoothSource: BluetoothPanelSource = object : BluetoothPanelSource {
        override fun hasPermission(): Boolean {
            val granted = appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            if (granted && bluetoothPermissionBlocked) setBluetoothPermissionBlocked(false)
            return granted
        }

        override fun isPermissionBlocked(): Boolean =
            bluetoothPermissionBlocked && !hasPermission()

        override fun isAdapterEnabled(): Boolean {
            if (!hasPermission()) return false
            return runCatching { bluetoothAdapter()?.isEnabled == true }.getOrDefault(false)
        }

        override fun bondedDevices(): List<BluetoothDeviceOption> {
            if (!hasPermission()) return emptyList()
            val adapter = bluetoothAdapter() ?: return emptyList()
            if (runCatching { adapter.isEnabled }.getOrDefault(false) != true) return emptyList()
            val bonded = runCatching { adapter.bondedDevices }.getOrDefault(emptySet())
            return bonded.map { device ->
                BluetoothDeviceOption(
                    address = runCatching { device.address }.getOrNull().orEmpty(),
                    label = runCatching { device.name }.getOrNull().orEmpty(),
                )
            }
        }

        override fun requestPermission() {
            BluetoothPermissionResult.setListener { outcome ->
                setBluetoothPermissionBlocked(outcome == BluetoothPermissionOutcome.BLOCKED)
                engine.onBluetoothPermissionResult()
                val now = SystemClock.uptimeMillis()
                when (outcome) {
                    BluetoothPermissionOutcome.GRANTED -> Unit
                    BluetoothPermissionOutcome.DENIED -> {
                        engine.showStatus(BLUETOOTH_PERMISSION_DENIED_HINT, now)
                        showShortToast(BLUETOOTH_PERMISSION_DENIED_HINT)
                    }
                    BluetoothPermissionOutcome.BLOCKED -> {
                        engine.showStatus(BLUETOOTH_PERMISSION_BLOCKED_HINT, now)
                        showShortToast(BLUETOOTH_PERMISSION_BLOCKED_HINT)
                    }
                }
                publishOverlay()
                if (outcome != BluetoothPermissionOutcome.GRANTED) scheduleStatusHide()
            }
            val launched = runCatching {
                appContext.startActivity(
                    Intent(appContext, BluetoothPermissionActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    },
                )
            }.isSuccess
            if (!launched) {
                BluetoothPermissionResult.clear()
                val now = SystemClock.uptimeMillis()
                engine.showStatus(BLUETOOTH_PERMISSION_DENIED_HINT, now)
                showShortToast(BLUETOOTH_PERMISSION_DENIED_HINT)
                publishOverlay()
                scheduleStatusHide()
            }
        }

        override fun openSystemSettings(): Boolean {
            val opened = launchBluetoothSettings()
            if (!opened) showShortToast(BLUETOOTH_OPEN_FAILED_HINT)
            return opened
        }
    }
    private fun bluetoothAdapter(): BluetoothAdapter? = runCatching { bluetoothManager?.adapter }.getOrNull()

    private fun setBluetoothPermissionBlocked(blocked: Boolean) {
        if (bluetoothPermissionBlocked == blocked) return
        bluetoothPermissionBlocked = blocked
        preferences.edit().putBoolean(KEY_BLUETOOTH_PERMISSION_BLOCKED, blocked).apply()
    }
    private val engine: BrightnessGestureEngine = BrightnessGestureEngine(
        initialEnabled = preferences.getBoolean(KEY_ENABLED, true),
        initialGainDb10 = 0,
        initialPanelItem = restoredSelection.panelItem,
        initialQualityScale = restoredSelection.qualityScale,
        wallpaper = wallpaperSource,
        blur = blurSource,
        bluetooth = bluetoothSource,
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
    private val gainAudio = object : GainAudioBridge {
        override fun applyGain(db10: Int): Boolean = AudioGainController.applyGain(db10)

        override fun release() {
            AudioGainController.release()
        }

        override fun isError(): Boolean =
            AudioGainController.state.value.phase == AudioGainPhase.ERROR

        override fun errorHint(): String = gainErrorHint(AudioGainController.state.value)

        override fun getAttachGuard(): (() -> Boolean)? = AudioGainController.canAttachEffect

        override fun setAttachGuard(guard: (() -> Boolean)?) {
            AudioGainController.canAttachEffect = guard
        }
    }
    private val gainCoordinator = GainControlCoordinator(gainAudio) { hint -> handleGainFailure(hint) }
    private val gainLostCallback: () -> Unit = { onGainControlLost() }
    private val gainStateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var gainStateJob: Job? = null
    private var timerStateJob: Job? = null
    private var sessionGeneration: Int = 0
    private var lastPersistedPanelItemKey: String = engine.panelItem.key
    private var lastPersistedQualityScale: QualityScale = engine.qualityScale
    private var lastHandledBlurPercent: Int = engine.blurPercent
    private var observedPersistedBlurPercent: Int? = null
    private var pendingBlurWrite: Int? = null
    private var blurWriteActive: Boolean = false
    private var repeatScheduled: Boolean = false
    private var repeatScheduledKey: Int? = null
    private var repeatScheduledStartAtMs: Long = 0L

    private val sleepTimer: SleepTimerController?
        get() = (appContext as? LauncherApp)?.sleepTimer

    init {
        migrateLegacyLastPanelKey()
        AudioGainController.onControlLost = gainLostCallback
        observeBackgroundBlur()
        startTimerStateObserver()
    }

    private val muteLongPressRunnable = Runnable {
        syncTimerFromController()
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
            repeatScheduled = false
            repeatScheduledKey = null
            repeatScheduledStartAtMs = 0L
            if (!engine.sliderVisible || !engine.canStepNext()) {
                scheduleSliderIdle()
                return
            }
            val now = SystemClock.uptimeMillis()
            engine.onRepeatTick(now)
            persistBlurIfAdjusted()
            reconcileGain(explicit = false)
            publishOverlay()
            scheduleSliderIdle()
            scheduleRepeatIfNeeded(now)
        }
    }

    private val sliderIdleRunnable = Runnable {
        if (engine.onSliderIdleTimeout(SystemClock.uptimeMillis())) {
            gainCoordinator.onPanelClosed()
            syncAfterEvent()
        }
    }

    private val statusHideRunnable = Runnable {
        if (engine.onStatusTimeout(SystemClock.uptimeMillis())) {
            publishOverlay()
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
        syncTimerFromController()
        val wasSliderOpen = engine.sliderVisible
        val gainAdjustDown = event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            (keyCode == KEYCODE_DPAD_LEFT || keyCode == KEYCODE_DPAD_RIGHT) &&
            wasSliderOpen &&
            engine.panelItem == ControlPanelItem.GAIN
        val decision = when (event.action) {
            KeyEvent.ACTION_DOWN -> engine.onKeyDown(keyCode, now, event.repeatCount)
            KeyEvent.ACTION_UP -> engine.onKeyUp(keyCode, now)
            else -> GestureKeyDecision.IGNORE
        }
        if (gainAdjustDown) gainCoordinator.onExplicitAdjustmentStarted()
        if (wasSliderOpen && !engine.sliderVisible) gainCoordinator.onPanelClosed()
        if (isMuteKey && !wasSliderOpen && engine.sliderVisible) {
            diagnosticMuteSliderOpens++
            persistDiagnosticCounters()
        }
        val freshDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (freshDown) applyPendingPanelActions()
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
                syncAfterEvent(explicitGain = gainAdjustDown)
                return true
            }
        }
    }

    private fun applyPendingPanelActions() {
        val timerAction = engine.consumeTimerAction()
        if (timerAction != null) {
            val timer = sleepTimer
            when (timerAction) {
                TimerAction.Cancel -> {
                    timer?.cancelTimer()
                    syncTimerFromController()
                }
                is TimerAction.Start -> {
                    val started = timer != null && timer.startTimer(timerAction.minutes)
                    if (!started) {
                        engine.showStatus(TIMER_START_FAILED_HINT, SystemClock.uptimeMillis())
                        showShortToast(TIMER_START_FAILED_HINT)
                    }
                    syncTimerFromController()
                }
            }
        }
    }

    private fun showShortToast(message: String) {
        runCatching {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchBluetoothSettings(): Boolean {
        val actions = listOf(Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS)
        return launchFirstSystemSettingsHandler(
            actions = actions,
            findHandler = { action -> findSystemSettingsHandler(action) },
            launch = { action, handler ->
                appContext.startActivity(
                    Intent(action).apply {
                        component = ComponentName(handler.packageName, handler.className)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            },
        )
    }

    private fun findSystemSettingsHandler(action: String): SystemSettingsHandler? {
        val resolved = runCatching {
            appContext.packageManager.queryIntentActivities(
                Intent(action),
                PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
            )
        }.getOrDefault(emptyList())
        return selectSystemSettingsHandler(
            resolved.mapNotNull { resolveInfo ->
                val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
                val appInfo = activityInfo.applicationInfo ?: return@mapNotNull null
                SystemSettingsHandler(
                    packageName = activityInfo.packageName.orEmpty(),
                    className = activityInfo.name.orEmpty(),
                    exported = activityInfo.exported,
                    enabled = activityInfo.enabled && appInfo.enabled,
                    system = (appInfo.flags and
                        (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0,
                )
            },
        )
    }

    private fun syncTimerFromController() {
        val state = sleepTimer?.state?.value ?: return
        engine.syncTimerState(state.active, state.remainingMs, state.endAtMs)
    }

    private fun startTimerStateObserver() {
        if (timerStateJob?.isActive == true) return
        val timer = sleepTimer ?: return
        timerStateJob = persistenceScope.launch {
            timer.state.collect { state ->
                val timerVisible = engine.sliderVisible && engine.panelItem == ControlPanelItem.TIMER
                engine.syncTimerState(state.active, state.remainingMs, state.endAtMs)
                if (timerVisible) publishOverlay()
            }
        }
    }

    private fun observeBackgroundBlur() {
        persistenceScope.launch {
            while (true) {
                try {
                    launcherPreferences.settingsFlow
                        .map { it.backgroundBlurPercent }
                        .distinctUntilChanged()
                        .collect { percent -> onBackgroundBlurObserved(percent) }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    delay(BLUR_OBSERVE_RETRY_MS)
                }
            }
        }
    }

    private fun onBackgroundBlurObserved(percent: Int) {
        val clamped = percent.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
        observedPersistedBlurPercent = clamped
        if (!shouldAcceptBlurObservation(blurWriteActive, pendingBlurWrite != null)) return
        lastHandledBlurPercent = clamped
        if (engine.blurPercent == clamped) return
        engine.syncBlurPercent(clamped)
        publishOverlay()
    }

    private fun persistBlurIfAdjusted() {
        val current = engine.blurPercent
        if (current == lastHandledBlurPercent) return
        lastHandledBlurPercent = current
        pendingBlurWrite = current
        if (blurWriteActive) return
        blurWriteActive = true
        persistenceScope.launch {
            try {
                while (true) {
                    var failed = false
                    while (true) {
                        val next = pendingBlurWrite ?: break
                        pendingBlurWrite = null
                        val written = try {
                            launcherPreferences.setBackgroundBlurPercent(next)
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: IOException) {
                            false
                        } catch (_: Throwable) {
                            false
                        }
                        if (!written) failed = true
                    }
                    reconcileBlurAfterWrites(failed)
                    if (pendingBlurWrite == null) break
                }
            } finally {
                blurWriteActive = false
            }
        }
    }

    private suspend fun reconcileBlurAfterWrites(failed: Boolean) {
        val actual = try {
            launcherPreferences.settingsFlow
                .map { it.backgroundBlurPercent }
                .first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            blurFallbackAfterWriteFailure(
                observedPersistedPercent = observedPersistedBlurPercent,
                localPercent = engine.blurPercent,
                failed = failed,
            )
        }
        if (actual == null) return
        val update = reconcileBlurWithPersisted(
            localPercent = engine.blurPercent,
            actualPersistedPercent = actual,
            hasPendingWrite = pendingBlurWrite != null,
        ) ?: return
        observedPersistedBlurPercent = actual.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
        lastHandledBlurPercent = update.localPercent
        if (update.changed) {
            engine.syncBlurPercent(update.localPercent)
            publishOverlay()
        }
    }

    private fun migrateLegacyLastPanelKey() {
        val writes = migrateLegacyLastPanelWrites(savedLastPanelKey) ?: return
        val editor = preferences.edit()
        writes.forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }

    private fun persistPanelItemIfChanged() {
        val key = engine.panelItem.key
        val scale = engine.qualityScale
        val scaleChanged = key == ControlPanelItem.QUALITY.key && scale != lastPersistedQualityScale
        if (key == lastPersistedPanelItemKey && !scaleChanged) return
        lastPersistedPanelItemKey = key
        lastPersistedQualityScale = scale
        val editor = preferences.edit()
        persistLastPanelSelection(engine.panelItem, scale)
            .forEach { (prefKey, value) -> editor.putString(prefKey, value) }
        editor.apply()
    }

    fun setEnabled(enabled: Boolean) {
        if (engine.enabled == enabled) return
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        cancelAllTimers()
        engine.setEnabled(enabled, SystemClock.uptimeMillis())
        if (!enabled) gainCoordinator.onPanelClosed()
        reconcileGain(explicit = false)
        publishOverlay()
        if (engine.indicatorVisible) scheduleIndicatorHide()
    }

    fun resetToFull() {
        cancelAllTimers()
        engine.resetToFull(SystemClock.uptimeMillis(), showIndicator = true)
        gainCoordinator.onPanelClosed()
        reconcileGain(explicit = false)
        publishOverlay()
        scheduleIndicatorHide()
    }

    fun adjustBrightnessBy(delta: Int) {
        if (delta == 0) return
        val now = SystemClock.uptimeMillis()
        clearRepeatSchedule()
        engine.stopRepeating(now)
        engine.adjustBrightness(delta, now)
        syncAfterEvent()
    }

    fun openBrightnessSlider() {
        syncTimerFromController()
        engine.openSliderManually(SystemClock.uptimeMillis())
        syncAfterEvent()
    }

    fun setBrightnessPercent(percent: Int) {
        val target = percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)
        val delta = target - engine.brightnessPercent
        if (delta == 0) return
        val now = SystemClock.uptimeMillis()
        clearRepeatSchedule()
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
        writer.println("  gain_ramp_target_db10=${gainCoordinator.rampTargetDb10}")
        writer.println("  gain_confirmed_db10=${gainCoordinator.confirmedDb10}")
        writer.println("  gain_error=${gainCoordinator.errorHint ?: "none"}")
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
                    gainCoordinator.onAudioError(gainErrorHint(current))
                }
            }
            AudioGainPhase.RAMPING -> gainCoordinator.onAudioRamping(state.appliedDb10)
            AudioGainPhase.ACTIVE -> gainCoordinator.onAudioActive(state.appliedDb10)
            AudioGainPhase.IDLE -> gainCoordinator.onAudioIdle()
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
        gainCoordinator.onControlLost()
    }

    private fun handleGainFailure(@Suppress("UNUSED_PARAMETER") hint: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleGainFailure(hint) }
            return
        }
        gainCoordinator.updateAdjustmentActive(false)
        val now = SystemClock.uptimeMillis()
        if (engine.panelItem == ControlPanelItem.GAIN) {
            clearRepeatSchedule()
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

    private fun reconcileGain(explicit: Boolean) {
        val holdActive = engine.sliderVisible &&
            engine.panelItem == ControlPanelItem.GAIN &&
            engine.activeSliderKey != null
        gainCoordinator.updateAdjustmentActive(holdActive)
        gainCoordinator.reconcile(engine.gainDb10, explicit)
    }

    private fun releaseGain() {
        if (AudioGainController.onControlLost == gainLostCallback) {
            AudioGainController.onControlLost = null
        }
        gainCoordinator.release()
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
        persistPanelItemIfChanged()
        persistBlurIfAdjusted()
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
        scheduleRepeatIfNeeded(now)
        scheduleSliderIdle()
        scheduleIndicatorHide()
        scheduleStatusHide()
        publishOverlay()
    }

    private fun clearRepeatSchedule() {
        mainHandler.removeCallbacks(repeatRunnable)
        repeatScheduled = false
        repeatScheduledKey = null
        repeatScheduledStartAtMs = 0L
    }

    private fun scheduleRepeatIfNeeded(now: Long) {
        val update = planRepeatTick(
            canStepNext = engine.canStepNext(),
            activeKey = engine.activeSliderKey,
            repeatStartAtMs = engine.repeatStartAtMs,
            scheduled = repeatScheduled,
            scheduledKey = repeatScheduledKey,
            scheduledStartAtMs = repeatScheduledStartAtMs,
            nowMs = now,
            intervalMs = SLIDER_STEP_INTERVAL_MS,
        )
        when (update.action) {
            RepeatTickAction.CANCEL -> clearRepeatSchedule()
            RepeatTickAction.KEEP -> Unit
            RepeatTickAction.RESCHEDULE -> {
                mainHandler.removeCallbacks(repeatRunnable)
                mainHandler.postDelayed(repeatRunnable, update.delayMs)
                repeatScheduled = true
                repeatScheduledKey = engine.activeSliderKey
                repeatScheduledStartAtMs = engine.repeatStartAtMs
            }
        }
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

    private fun scheduleStatusHide() {
        mainHandler.removeCallbacks(statusHideRunnable)
        if (engine.statusMessage == null) return
        val delay = (engine.statusHideAtMs - SystemClock.uptimeMillis()).coerceAtLeast(1L)
        mainHandler.postDelayed(statusHideRunnable, delay)
    }

    private fun cancelAllTimers() {
        mainHandler.removeCallbacks(muteLongPressRunnable)
        mainHandler.removeCallbacks(muteMaxHoldRunnable)
        clearRepeatSchedule()
        mainHandler.removeCallbacks(sliderIdleRunnable)
        mainHandler.removeCallbacks(indicatorHideRunnable)
        mainHandler.removeCallbacks(statusHideRunnable)
    }

    private fun currentUi(): BrightnessGestureUiState {
        val ui = engine.toUi()
        return ui.copy(
            diagnosticMuteEvents = diagnosticMuteEvents,
            diagnosticMuteShortMutes = diagnosticMuteShortMutes,
            diagnosticMuteSliderOpens = diagnosticMuteSliderOpens,
            diagnosticSystemMuted = diagnosticSystemMuted,
            panelHint = controlPanelHintFor(ui, gainCoordinator.errorHint),
        )
    }

    private fun syncState() {
        _state.value = currentUi()
    }

    private fun publishOverlay() {
        val ui = currentUi()
        _state.value = ui
        if (ui.brightnessPercent < BRIGHTNESS_MAX_PERCENT ||
            ui.indicatorVisible ||
            ui.sliderVisible ||
            ui.statusMessage != null
        ) {
            SleepTimerAccessibilityService.updateControlPanel(
                percent = ui.brightnessPercent,
                showIndicator = ui.indicatorVisible,
                panelVisible = ui.sliderVisible,
                panelTitle = ui.panelTitle,
                panelValue = ui.panelValue,
                panelHint = ui.panelHint,
                panelProgress = if (ui.sliderVisible) ui.panelProgress else null,
                panelItem = ui.panelItem,
                quality = if (ui.sliderVisible) ui.quality else null,
            )
        } else {
            SleepTimerAccessibilityService.hideBrightnessOverlay()
        }
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_DIAG_MUTE_EVENTS = "diag_mute_events"
        const val KEY_DIAG_MUTE_SHORT_MUTES = "diag_mute_short_mutes"
        const val KEY_DIAG_MUTE_SLIDER_OPENS = "diag_mute_slider_opens"
        const val KEY_BLUETOOTH_PERMISSION_BLOCKED = "bluetooth_permission_blocked"
        const val BLUR_OBSERVE_RETRY_MS = 250L
    }
}
