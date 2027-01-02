package com.tvware.launcher.data

import androidx.compose.runtime.Immutable
import kotlin.math.abs

internal const val BRIGHTNESS_MIN_PERCENT = 15
internal const val BRIGHTNESS_MAX_PERCENT = 100
internal const val BLUR_MIN_PERCENT = 0
internal const val BLUR_MAX_PERCENT = 100
internal const val BRIGHTNESS_INDICATOR_HIDE_MS = 1_500L
internal const val MUTE_LONG_PRESS_MS = 1_000L
internal const val MUTE_MAX_HOLD_MS = 12_000L
internal const val SLIDER_STEP_INTERVAL_MS = 50L
internal const val SLIDER_REPEAT_START_DELAY_MS = 400L
internal const val SLIDER_REPEAT_ACCEL_1_AT_MS = 1_000L
internal const val SLIDER_REPEAT_ACCEL_2_AT_MS = 2_000L
internal const val SLIDER_REPEAT_ACCEL_3_AT_MS = 3_000L
internal const val SLIDER_IDLE_TIMEOUT_MS = 5_000L
internal const val MUTE_KEY_DEBOUNCE_MS = 40L
internal const val MUTE_BOUNCE_TIMEOUT_MS = 500L

internal const val GAIN_MIN_DB10 = -600
internal const val GAIN_MAX_DB10 = 180
internal const val GAIN_CONFIRM_THRESHOLD_DB10 = 60
internal const val GAIN_CONFIRM_HINT = "Отпустите и нажмите вправо"
internal const val GAIN_ERROR_HINT = "Ошибка усиления"
internal const val GAIN_CONTROL_LOST_HINT = "Нет управления усилением"

internal const val TIMER_DRAFT_OFF_MINUTES = 0
internal const val TIMER_DRAFT_MIN_MINUTES = 10
internal const val TIMER_DRAFT_MAX_MINUTES = 240
internal const val TIMER_DRAFT_STEP_MINUTES = 10
internal const val TIMER_START_FAILED_HINT = "Не удалось: служба сна недоступна"
internal const val BLUETOOTH_OPEN_FAILED_HINT = "Не удалось открыть настройки"
internal const val PANEL_STATUS_DURATION_MS = 2_000L

internal const val KEYCODE_VOLUME_MUTE = 164
internal const val KEYCODE_VOLUME_UP = 24
internal const val KEYCODE_VOLUME_DOWN = 25
internal const val KEYCODE_DPAD_LEFT = 21
internal const val KEYCODE_DPAD_RIGHT = 22
internal const val KEYCODE_DPAD_CENTER = 23
internal const val KEYCODE_DPAD_UP = 19
internal const val KEYCODE_DPAD_DOWN = 20
internal const val KEYCODE_ENTER = 66
internal const val KEYCODE_NUMPAD_ENTER = 160
internal const val KEYCODE_BACK = 4
private const val NO_KEY_TIME_MS = -1_000_000_000_000L

enum class ControlPanelItem(val key: String, val title: String) {
    BRIGHTNESS("brightness", "Яркость"),
    GAIN("gain", "Усиление"),
    TIMER("sleep_timer", "Таймер сна"),
    BLUETOOTH("bluetooth", "Bluetooth"),
    QUALITY("quality", "Качество обоев"),
    VIDEO("video", "Видеообои"),
    SVG("svg", "SVG-анимации"),
}

enum class QualityScale { RESOLUTION, BLUR }

@Immutable
data class QualityPanelUi(
    val resolutionLabel: String,
    val resolutionProgress: Float,
    val blurLabel: String,
    val blurProgress: Float,
    val focused: QualityScale,
)

/** Stable-key lookup with legacy resolution/blur aliases; unknown keys fall back to brightness. */
internal fun controlPanelItemForKey(key: String?): ControlPanelItem = when (key) {
    ControlPanelItem.QUALITY.key, "resolution", "blur" -> ControlPanelItem.QUALITY
    else -> ControlPanelItem.entries.firstOrNull { it.key == key } ?: ControlPanelItem.BRIGHTNESS
}

internal fun qualityScaleForLegacyKey(key: String?): QualityScale? = when (key) {
    "resolution" -> QualityScale.RESOLUTION
    "blur" -> QualityScale.BLUR
    else -> null
}

internal fun restoredPanelItem(lastKey: String?): ControlPanelItem = controlPanelItemForKey(lastKey)

internal fun restoredQualityScale(lastKey: String?, savedScale: QualityScale?): QualityScale =
    qualityScaleForLegacyKey(lastKey) ?: savedScale ?: QualityScale.RESOLUTION

internal sealed interface TimerAction {
    data object Cancel : TimerAction
    data class Start(val minutes: Int) : TimerAction
}

internal fun formatTimerDraft(minutes: Int): String {
    val clamped = ((minutes.coerceIn(0, TIMER_DRAFT_MAX_MINUTES) + TIMER_DRAFT_STEP_MINUTES / 2) /
        TIMER_DRAFT_STEP_MINUTES) * TIMER_DRAFT_STEP_MINUTES
    return if (clamped == TIMER_DRAFT_OFF_MINUTES) "Выкл." else "$clamped мин"
}

internal fun timerDraftMinutesForState(active: Boolean, remainingMs: Long): Int {
    if (!active) return TIMER_DRAFT_OFF_MINUTES
    val minutes = (remainingMs.coerceAtLeast(0L) + 59_999L) / 60_000L
    val roundedUp = ((minutes + TIMER_DRAFT_STEP_MINUTES - 1) / TIMER_DRAFT_STEP_MINUTES) *
        TIMER_DRAFT_STEP_MINUTES
    return roundedUp.coerceIn(
        TIMER_DRAFT_MIN_MINUTES.toLong(),
        TIMER_DRAFT_MAX_MINUTES.toLong(),
    ).toInt()
}

/** Adapter over WallpaperControls so the gesture engine stays pure and unit-testable. */
internal interface WallpaperSelectionSource {
    fun labels(item: String): List<String>
    fun index(item: String): Int
    fun select(item: String, index: Int)
}

internal fun formatGainDb(db10: Int): String {
    val sign = when {
        db10 > 0 -> "+"
        db10 < 0 -> "-"
        else -> ""
    }
    val magnitude = abs(db10)
    return "$sign${magnitude / 10}.${magnitude % 10} дБ"
}

/**
 * Pure bookkeeping for the global audio gain. [rampTargetDb10] is the expected/last target
 * requested from AudioGainController, while [confirmedDb10] is the actual applied value reported
 * by its state. Any refusal/error clears both and records a sticky error until an explicit retry.
 */
internal class GainControlTracker {
    var rampTargetDb10: Int = 0
        private set
    var confirmedDb10: Int = 0
        private set
    var errorHint: String? = null
        private set

    fun shouldApply(targetDb10: Int, explicit: Boolean): Boolean {
        if (targetDb10 == rampTargetDb10) return false
        if (!explicit && errorHint != null) return false
        return true
    }

    /** Must run BEFORE applyGain: Main.immediate can deliver a synchronous state callback first. */
    fun beginApply(targetDb10: Int, explicit: Boolean) {
        if (explicit) errorHint = null
        rampTargetDb10 = targetDb10
    }

    fun clearError() {
        errorHint = null
    }

    fun onRamping(appliedDb10: Int) {
        confirmedDb10 = appliedDb10
    }

    fun onActive(appliedDb10: Int) {
        confirmedDb10 = appliedDb10
    }

    fun onIdle(): Boolean {
        confirmedDb10 = 0
        if (rampTargetDb10 != 0) {
            fail(GAIN_ERROR_HINT)
            return true
        }
        return false
    }

    fun onError(hint: String) {
        fail(hint)
    }

    fun reset() {
        rampTargetDb10 = 0
        confirmedDb10 = 0
        errorHint = null
    }

    private fun fail(hint: String) {
        rampTargetDb10 = 0
        confirmedDb10 = 0
        val existing = errorHint
        errorHint = when {
            existing == null -> hint
            hint == GAIN_CONTROL_LOST_HINT -> hint
            else -> existing
        }
    }
}

internal interface GainAudioBridge {
    fun applyGain(db10: Int): Boolean
    fun release()
    fun isError(): Boolean
    fun errorHint(): String
    fun getAttachGuard(): (() -> Boolean)?
    fun setAttachGuard(guard: (() -> Boolean)?)
}

/**
 * Pure gain coordination used by BrightnessMuteController and testable with a fake audio bridge.
 * Re-attachment during repeats is allowed only while the same explicit adjustment hold is active
 * and no error occurred; release, OK, close, item change and disconnect all clear that hold.
 */
internal class GainControlCoordinator(
    private val audio: GainAudioBridge,
    private val onFailure: (String) -> Unit,
) {
    private val tracker = GainControlTracker()
    private var holdAttachArmed = false
    private var adjustmentActive = false

    val rampTargetDb10: Int get() = tracker.rampTargetDb10
    val confirmedDb10: Int get() = tracker.confirmedDb10
    val errorHint: String? get() = tracker.errorHint

    fun onExplicitAdjustmentStarted() {
        holdAttachArmed = true
        adjustmentActive = true
    }

    fun updateAdjustmentActive(active: Boolean) {
        adjustmentActive = active
        if (!active) holdAttachArmed = false
    }

    fun clearError() {
        tracker.clearError()
    }

    fun reconcile(targetDb10: Int, explicit: Boolean): Boolean {
        if (!tracker.shouldApply(targetDb10, explicit)) return false
        if (!explicit && audio.isError()) {
            fail(tracker.errorHint ?: audio.errorHint())
            return false
        }
        val allowAttach = explicit ||
            (holdAttachArmed && adjustmentActive && tracker.errorHint == null)
        // Record the expected target before the call: synchronous IDLE for 0 must see target 0.
        tracker.beginApply(targetDb10, explicit)
        val accepted = applyGainWithAttachGuard(
            targetDb10 = targetDb10,
            allowAttach = allowAttach,
            getGuard = audio::getAttachGuard,
            setGuard = audio::setAttachGuard,
            apply = audio::applyGain,
        )
        val synchronousError = tracker.errorHint
        if (!accepted) {
            if (synchronousError != null) return false
            fail(audio.errorHint())
            return false
        }
        // Never overwrite an error raised by a synchronous state/control-lost callback.
        if (synchronousError != null) return false
        return true
    }

    fun onAudioRamping(appliedDb10: Int) {
        tracker.onRamping(appliedDb10)
    }

    fun onAudioActive(appliedDb10: Int) {
        tracker.onActive(appliedDb10)
    }

    fun onAudioIdle(): Boolean {
        val unexpected = tracker.onIdle()
        if (unexpected) fail(tracker.errorHint ?: GAIN_ERROR_HINT)
        return unexpected
    }

    fun onAudioError(hint: String) {
        fail(tracker.errorHint ?: hint)
    }

    fun onControlLost() {
        fail(tracker.errorHint ?: GAIN_CONTROL_LOST_HINT)
    }

    fun onPanelClosed() {
        holdAttachArmed = false
        adjustmentActive = false
        tracker.clearError()
    }

    fun release() {
        tracker.reset()
        holdAttachArmed = false
        adjustmentActive = false
        // AudioGainController already aborted/released on ERROR; release() would wipe ERROR.
        if (!audio.isError()) runCatching { audio.release() }
    }

    private fun fail(hint: String) {
        tracker.onError(hint)
        holdAttachArmed = false
        onFailure(tracker.errorHint ?: hint)
    }
}

/** Grants AudioGainController attach permission only around one explicit user call. */
internal fun applyGainWithAttachGuard(
    targetDb10: Int,
    allowAttach: Boolean,
    getGuard: () -> (() -> Boolean)?,
    setGuard: ((() -> Boolean)?) -> Unit,
    apply: (Int) -> Boolean,
): Boolean {
    if (!allowAttach || targetDb10 == 0) return apply(targetDb10)
    val previous = getGuard()
    setGuard { true }
    return try {
        apply(targetDb10)
    } finally {
        setGuard(previous)
    }
}

internal fun controlPanelHintFor(
    ui: BrightnessGestureUiState,
    gainErrorHint: String?,
): String? = if (ui.sliderVisible && ui.panelItem == ControlPanelItem.GAIN && gainErrorHint != null) {
    gainErrorHint
} else {
    ui.panelHint
}

internal fun isBrightnessSliderAdjustKey(keyCode: Int): Boolean =
    keyCode == KEYCODE_DPAD_LEFT || keyCode == KEYCODE_DPAD_RIGHT

internal fun isControlPanelCloseKey(keyCode: Int): Boolean =
    keyCode == KEYCODE_BACK ||
        keyCode == KEYCODE_DPAD_CENTER ||
        keyCode == KEYCODE_ENTER ||
        keyCode == KEYCODE_NUMPAD_ENTER

/** Black overlay opacity for a brightness percentage: 100% -> 0, 15% -> 0.85. */
internal fun brightnessOverlayAlpha(percent: Int): Float =
    (BRIGHTNESS_MAX_PERCENT - percent.coerceIn(BRIGHTNESS_MIN_PERCENT, BRIGHTNESS_MAX_PERCENT)) / 100f

internal enum class GestureKeyDecision {
    IGNORE,
    CONSUME,
    SHORT_MUTE,
}

@Immutable
data class BrightnessGestureUiState(
    val enabled: Boolean = true,
    val brightnessPercent: Int = BRIGHTNESS_MAX_PERCENT,
    val holding: Boolean = false,
    val indicatorVisible: Boolean = false,
    val sliderVisible: Boolean = false,
    val diagnosticMuteEvents: Int = 0,
    val diagnosticMuteShortMutes: Int = 0,
    val diagnosticMuteSliderOpens: Int = 0,
    val diagnosticSystemMuted: Boolean = false,
    val panelItem: ControlPanelItem = ControlPanelItem.BRIGHTNESS,
    val gainDb10: Int = 0,
    val gainConfirmPending: Boolean = false,
    val blurPercent: Int = BLUR_MIN_PERCENT,
    val timerActive: Boolean = false,
    val timerRemainingMs: Long = 0L,
    val timerDraftMinutes: Int = TIMER_DRAFT_OFF_MINUTES,
    val statusMessage: String? = null,
    val panelTitle: String = ControlPanelItem.BRIGHTNESS.title,
    val panelValue: String = "$BRIGHTNESS_MAX_PERCENT%",
    val panelHint: String? = null,
    val panelProgress: Float? = null,
    val quality: QualityPanelUi? = null,
)

/**
 * Pure MUTE cyclic control-panel state machine. VOL is never handled here or in the service.
 *
 * - Option enabled + short VOLUME_MUTE (<1 s): SHORT_MUTE once on release.
 * - Option enabled + held VOLUME_MUTE (~1 s): opens the panel on the last selected item without
 *   touching audio; the panel stays open after MUTE release.
 * - Panel open: DPAD up/down cycle eight items: Яркость → Усиление → Таймер сна → Bluetooth →
 *   Разрешение видео → Размытие обоев → Видеообои → SVG-анимации; left/right step/repeat numeric
 *   numeric items (brightness, gain, blur, timer draft) and cycle wallpaper items only on explicit
 *   presses; the merged quality item switches between its resolution and blur scales.
 *   OK/Enter/NumpadEnter/Back close on fresh DOWN; OK applies the edited timer choice or asks the
 *   controller to open Bluetooth settings before closing; Back closes without applying; ~5 s idle
 *   closes. Every key event while open (and its repeats/UP tail) is consumed so nothing leaks.
 * - Outside the panel arrows/center and VOL pass through untouched. MUTE is never intercepted
 *   when the option is disabled.
 * - Manual fallback open and direct brightness adjustments work regardless of mute/option.
 */
internal class BrightnessGestureEngine(
    initialEnabled: Boolean = true,
    initialBrightnessPercent: Int = BRIGHTNESS_MAX_PERCENT,
    initialGainDb10: Int = 0,
    initialBlurPercent: Int = BLUR_MIN_PERCENT,
    initialPanelItem: ControlPanelItem = ControlPanelItem.BRIGHTNESS,
    initialQualityScale: QualityScale = QualityScale.RESOLUTION,
    private val wallpaper: WallpaperSelectionSource? = null,
    private val blur: BlurControlSource? = null,
    private val bluetooth: BluetoothPanelSource? = null,
) {
    var enabled: Boolean = initialEnabled
        private set
    var brightnessPercent: Int = initialBrightnessPercent.coerceIn(
        BRIGHTNESS_MIN_PERCENT,
        BRIGHTNESS_MAX_PERCENT,
    )
        private set
    var panelItem: ControlPanelItem = initialPanelItem
        private set
    var qualityScale: QualityScale = initialQualityScale
        private set
    var gainDb10: Int = initialGainDb10.coerceIn(GAIN_MIN_DB10, GAIN_MAX_DB10)
        private set
    var gainConfirmPending: Boolean = false
        private set
    var gainConfirmedAboveLimit: Boolean = gainDb10 > GAIN_CONFIRM_THRESHOLD_DB10
        private set
    private var localBlurPercent: Int =
        initialBlurPercent.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
    var blurPercent: Int
        get() = (blur?.get() ?: localBlurPercent)
            .coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
        private set(value) {
            val clamped = value.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
            if (blur != null) blur.set(clamped) else localBlurPercent = clamped
        }
    var timerActive: Boolean = false
        private set
    var timerRemainingMs: Long = 0L
        private set
    var timerEndAtMs: Long = 0L
        private set
    var timerDraftMinutes: Int = TIMER_DRAFT_OFF_MINUTES
        private set
    var statusMessage: String? = null
        private set
    var statusHideAtMs: Long = 0L
        private set
    var indicatorVisible: Boolean = false
        private set
    var indicatorHideAtMs: Long = 0L
        private set
    var sliderVisible: Boolean = false
        private set
    var sliderIdleAtMs: Long = 0L
        private set
    var muteHeld: Boolean = false
        private set
    var muteLongPressAtMs: Long = 0L
        private set
    var muteMaxHoldAtMs: Long = 0L
        private set
    var activeSliderKey: Int? = null
        private set
    var repeatStartAtMs: Long = 0L
        private set

    private var longPressTriggered = false
    private var muteDownAtMs = 0L
    private var muteAwaitingLostUp = false
    private var muteBounceIgnored = false
    private var muteBounceAtMs = NO_KEY_TIME_MS
    private var lastMuteUpAtMs = NO_KEY_TIME_MS
    private var closeGuardUntilMs = 0L
    private var timerDraftBaselineMinutes = TIMER_DRAFT_OFF_MINUTES
    private var pendingTimerAction: TimerAction? = null
    private var bluetoothPermission = false
    private var bluetoothPermissionBlocked = false
    private var bluetoothAdapterEnabled = false
    private var bluetoothDevices: List<BluetoothDeviceOption> = emptyList()
    private var bluetoothSelectedAddress: String? = null
    private val suppressedKeys = HashSet<Int>(4)
    private val lastSliderKeyUpAtMs = HashMap<Int, Long>(4)

    val isMuteLongPressPending: Boolean
        get() = muteHeld && !longPressTriggered

    val isRepeating: Boolean
        get() = sliderVisible && activeSliderKey != null

    fun shouldInspectKey(keyCode: Int): Boolean =
        sliderVisible || suppressedKeys.contains(keyCode)

    fun isSuppressed(keyCode: Int): Boolean = suppressedKeys.contains(keyCode)

    fun canStepNext(): Boolean {
        if (!sliderVisible) return false
        val key = activeSliderKey ?: return false
        val direction = if (key == KEYCODE_DPAD_RIGHT) 1 else -1
        return when (panelItem) {
            ControlPanelItem.BRIGHTNESS -> if (direction > 0) {
                brightnessPercent < BRIGHTNESS_MAX_PERCENT
            } else {
                brightnessPercent > BRIGHTNESS_MIN_PERCENT
            }
            ControlPanelItem.GAIN -> if (direction > 0) {
                canIncreaseGain()
            } else {
                gainDb10 > GAIN_MIN_DB10
            }
            ControlPanelItem.QUALITY -> if (qualityScale == QualityScale.BLUR) {
                if (direction > 0) {
                    blurPercent < BLUR_MAX_PERCENT
                } else {
                    blurPercent > BLUR_MIN_PERCENT
                }
            } else {
                false
            }
            ControlPanelItem.TIMER -> if (direction > 0) {
                timerDraftMinutes < TIMER_DRAFT_MAX_MINUTES
            } else {
                timerDraftMinutes > TIMER_DRAFT_OFF_MINUTES
            }
            else -> false
        }
    }

    private fun canIncreaseGain(): Boolean {
        if (gainDb10 >= GAIN_MAX_DB10) return false
        if (!gainConfirmedAboveLimit && gainDb10 >= GAIN_CONFIRM_THRESHOLD_DB10) return false
        return true
    }

    private fun showIndicator(nowMs: Long) {
        indicatorVisible = true
        indicatorHideAtMs = nowMs + BRIGHTNESS_INDICATOR_HIDE_MS
    }

    private fun resetTimerDraft() {
        timerDraftMinutes = TIMER_DRAFT_OFF_MINUTES
        timerDraftBaselineMinutes = TIMER_DRAFT_OFF_MINUTES
    }

    private fun initTimerDraftFromState() {
        val candidate = timerDraftMinutesForState(timerActive, timerRemainingMs)
        timerDraftMinutes = candidate
        timerDraftBaselineMinutes = candidate
    }

    private fun openSlider(nowMs: Long) {
        sliderVisible = true
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        indicatorVisible = false
        indicatorHideAtMs = 0L
        gainConfirmPending = false
        activeSliderKey = null
        repeatStartAtMs = 0L
        closeGuardUntilMs = 0L
        if (panelItem == ControlPanelItem.TIMER) initTimerDraftFromState() else resetTimerDraft()
        if (panelItem == ControlPanelItem.BLUETOOTH) refreshBluetoothPanel()
    }

    private fun refreshBluetoothPanel() {
        val source = bluetooth
        if (source == null) {
            bluetoothPermission = false
            bluetoothPermissionBlocked = false
            bluetoothAdapterEnabled = false
            bluetoothDevices = emptyList()
            bluetoothSelectedAddress = null
            return
        }
        val granted = runCatching { source.hasPermission() }.getOrDefault(false)
        bluetoothPermission = granted
        if (!granted) {
            bluetoothPermissionBlocked = runCatching { source.isPermissionBlocked() }.getOrDefault(false)
            bluetoothAdapterEnabled = false
            bluetoothDevices = emptyList()
            bluetoothSelectedAddress = null
            return
        }
        bluetoothPermissionBlocked = false
        val adapterEnabled = runCatching { source.isAdapterEnabled() }.getOrDefault(false)
        bluetoothAdapterEnabled = adapterEnabled
        val raw = if (adapterEnabled) {
            runCatching { source.bondedDevices() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val devices = bluetoothPanelDevices(permissionGranted = true, bonded = raw)
        bluetoothDevices = devices
        val previous = bluetoothSelectedAddress
        bluetoothSelectedAddress = if (previous != null && devices.any { it.address == previous }) {
            previous
        } else {
            devices.firstOrNull()?.address
        }
    }

    /** Result of the permission Activity only refreshes the cached list availability. */
    fun onBluetoothPermissionResult() {
        if (panelItem != ControlPanelItem.BLUETOOTH) return
        refreshBluetoothPanel()
    }

    private fun cycleBluetoothSelection(direction: Int, nowMs: Long) {
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        if (!bluetoothPermission || !bluetoothAdapterEnabled || bluetoothDevices.isEmpty()) return
        val current = bluetoothDevices.indexOfFirst { it.address == bluetoothSelectedAddress }
        val next = if (current !in bluetoothDevices.indices) {
            if (direction > 0) 0 else bluetoothDevices.lastIndex
        } else {
            Math.floorMod(current + direction, bluetoothDevices.size)
        }
        bluetoothSelectedAddress = bluetoothDevices[next].address
    }

    private fun bluetoothPanelValue(): String = when {
        !bluetoothPermission -> BLUETOOTH_NO_ACCESS_VALUE
        !bluetoothAdapterEnabled -> BLUETOOTH_DISABLED_VALUE
        bluetoothDevices.isEmpty() -> BLUETOOTH_EMPTY_VALUE
        else -> {
            val index = bluetoothDevices
                .indexOfFirst { it.address == bluetoothSelectedAddress }
                .let { if (it >= 0) it else 0 }
            bluetoothPanelValue(bluetoothDevices[index], index, bluetoothDevices.size)
        }
    }

    private fun bluetoothPanelHint(): String = when {
        bluetoothPermission -> BLUETOOTH_OPEN_HINT
        bluetoothPermissionBlocked -> BLUETOOTH_PERMISSION_BLOCKED_HINT
        else -> BLUETOOTH_NO_ACCESS_HINT
    }

    private fun handleBluetoothOk(nowMs: Long) {
        val source = bluetooth
        val granted = source != null &&
            runCatching { source.hasPermission() }.getOrDefault(false)
        val blockedNow = source != null && !granted &&
            runCatching { source.isPermissionBlocked() }.getOrDefault(false)
        if (granted != bluetoothPermission || blockedNow != bluetoothPermissionBlocked) {
            refreshBluetoothPanel()
        }
        if (blockedNow) {
            // Permanently denied: the hint already instructs app settings; never loop requests.
            return
        }
        when (bluetoothPanelOkAction(granted)) {
            BluetoothPanelAction.REQUEST_PERMISSION -> source?.requestPermission()
            BluetoothPanelAction.OPEN_SETTINGS -> {
                val opened = source?.openSystemSettings() == true
                if (!opened) showStatus(BLUETOOTH_OPEN_FAILED_HINT, nowMs)
            }
        }
    }

    private fun closeSlider(nowMs: Long) {
        sliderVisible = false
        sliderIdleAtMs = 0L
        activeSliderKey = null
        repeatStartAtMs = 0L
        gainConfirmPending = false
        resetTimerDraft()
        closeGuardUntilMs = nowMs + MUTE_KEY_DEBOUNCE_MS
    }

    private fun stopRepeat() {
        activeSliderKey = null
        repeatStartAtMs = 0L
    }

    private fun movePanelItem(direction: Int, nowMs: Long) {
        if (panelItem == ControlPanelItem.QUALITY) {
            if (direction > 0 && qualityScale == QualityScale.RESOLUTION) {
                qualityScale = QualityScale.BLUR
                stopRepeat()
                sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
                return
            }
            if (direction < 0 && qualityScale == QualityScale.BLUR) {
                qualityScale = QualityScale.RESOLUTION
                stopRepeat()
                sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
                return
            }
        }
        cyclePanelItem(direction, nowMs)
    }

    private fun cyclePanelItem(direction: Int, nowMs: Long) {
        val items = ControlPanelItem.entries
        if (panelItem == ControlPanelItem.TIMER) resetTimerDraft()
        panelItem = items[Math.floorMod(panelItem.ordinal + direction, items.size)]
        if (panelItem == ControlPanelItem.QUALITY) {
            qualityScale = if (direction > 0) QualityScale.RESOLUTION else QualityScale.BLUR
        }
        gainConfirmPending = false
        if (panelItem == ControlPanelItem.TIMER) initTimerDraftFromState() else resetTimerDraft()
        if (panelItem == ControlPanelItem.BLUETOOTH) refreshBluetoothPanel()
        stopRepeat()
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
    }

    private fun changeTimerDraft(direction: Int, step: Int, nowMs: Long): Boolean {
        val optionCount = TIMER_DRAFT_MAX_MINUTES / TIMER_DRAFT_STEP_MINUTES + 1
        val current = (timerDraftMinutes / TIMER_DRAFT_STEP_MINUTES).coerceIn(0, optionCount - 1)
        // Clamp at the ends: Off and 240 never wrap into accidental cancel/restart.
        val next = (current + direction * step).coerceIn(0, optionCount - 1)
        timerDraftMinutes = next * TIMER_DRAFT_STEP_MINUTES
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        return next != current
    }

    private fun cycleWallpaper(item: String, direction: Int, nowMs: Long): Boolean {
        val source = wallpaper ?: return false
        val labels = source.labels(item)
        if (labels.isEmpty()) return false
        val current = source.index(item)
        val next = if (current !in labels.indices) {
            // No active option (index < 0, e.g. SVG while video is showing): start at the first one.
            0
        } else {
            Math.floorMod(current + direction, labels.size)
        }
        // Single-option items (e.g. the current video) still apply on an explicit press.
        source.select(item, next)
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        return true
    }

    private fun repeatMultiplier(nowMs: Long): Int {
        val downAtMs = repeatStartAtMs - SLIDER_REPEAT_START_DELAY_MS
        val heldMs = (nowMs - downAtMs).coerceAtLeast(0L)
        return when {
            heldMs >= SLIDER_REPEAT_ACCEL_3_AT_MS -> 8
            heldMs >= SLIDER_REPEAT_ACCEL_2_AT_MS -> 4
            heldMs >= SLIDER_REPEAT_ACCEL_1_AT_MS -> 2
            else -> 1
        }
    }

    private fun applyBrightnessStep(direction: Int, step: Int, nowMs: Long): Boolean {
        val next = (brightnessPercent + direction * step).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        if (next == brightnessPercent) return false
        brightnessPercent = next
        return true
    }

    private fun applyBlurStep(direction: Int, step: Int, nowMs: Long): Boolean {
        val next = (blurPercent + direction * step).coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        if (next == blurPercent) return false
        blurPercent = next
        return true
    }

    private fun applyGainStep(direction: Int, step: Int, nowMs: Long, explicit: Boolean): Boolean {
        var target = gainDb10 + direction * step
        if (direction > 0) {
            if (!gainConfirmedAboveLimit) {
                if (gainDb10 >= GAIN_CONFIRM_THRESHOLD_DB10) {
                    if (!explicit) {
                        gainConfirmPending = true
                        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
                        return false
                    }
                    if (!gainConfirmPending) {
                        gainConfirmPending = true
                        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
                        return false
                    }
                    gainConfirmedAboveLimit = true
                    gainConfirmPending = false
                } else if (target > GAIN_CONFIRM_THRESHOLD_DB10) {
                    target = GAIN_CONFIRM_THRESHOLD_DB10
                }
            }
            target = target.coerceAtMost(GAIN_MAX_DB10)
        } else {
            target = target.coerceAtLeast(GAIN_MIN_DB10).coerceAtMost(GAIN_MAX_DB10)
            gainConfirmPending = false
            if (target <= GAIN_CONFIRM_THRESHOLD_DB10) {
                gainConfirmedAboveLimit = false
            }
        }
        sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        if (target == gainDb10) return false
        gainDb10 = target
        if (direction > 0 && !gainConfirmedAboveLimit && gainDb10 == GAIN_CONFIRM_THRESHOLD_DB10) {
            gainConfirmPending = true
        }
        if (gainDb10 > GAIN_CONFIRM_THRESHOLD_DB10) gainConfirmPending = false
        return true
    }

    private fun applyHorizontalStep(
        direction: Int,
        step: Int,
        nowMs: Long,
        explicit: Boolean,
    ): Boolean = when (panelItem) {
        ControlPanelItem.BRIGHTNESS -> applyBrightnessStep(direction, step, nowMs)
        ControlPanelItem.GAIN -> applyGainStep(direction, step, nowMs, explicit)
        else -> false
    }

    /** Controller rollback/control-loss hook; never bypasses the +6 dB confirmation on edits. */
    fun restoreGainDb10(db10: Int) {
        gainDb10 = db10.coerceIn(GAIN_MIN_DB10, GAIN_MAX_DB10)
        gainConfirmedAboveLimit = gainDb10 > GAIN_CONFIRM_THRESHOLD_DB10
        gainConfirmPending = false
    }

    fun syncBlurPercent(percent: Int) {
        blurPercent = percent.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
    }

    fun syncTimerState(active: Boolean, remainingMs: Long, endAtMs: Long) {
        val wasActive = timerActive
        val oldEndAt = timerEndAtMs
        val oldRemaining = timerRemainingMs
        timerActive = active
        timerRemainingMs = remainingMs.coerceAtLeast(0L)
        timerEndAtMs = if (active) endAtMs.coerceAtLeast(0L) else 0L
        if (!sliderVisible || panelItem != ControlPanelItem.TIMER) return
        val structural = wasActive != active ||
            (active && oldEndAt != timerEndAtMs) ||
            (oldRemaining > 0L && timerRemainingMs == 0L)
        if (!structural) return
        val candidate = timerDraftMinutesForState(timerActive, timerRemainingMs)
        val unedited = timerDraftMinutes == timerDraftBaselineMinutes
        timerDraftBaselineMinutes = candidate
        if (unedited) timerDraftMinutes = candidate
    }

    fun showStatus(message: String, nowMs: Long) {
        statusMessage = message
        statusHideAtMs = nowMs + PANEL_STATUS_DURATION_MS
    }

    fun onStatusTimeout(nowMs: Long): Boolean {
        if (statusMessage == null || nowMs < statusHideAtMs) return false
        statusMessage = null
        statusHideAtMs = 0L
        return true
    }

    fun consumeTimerAction(): TimerAction? {
        val action = pendingTimerAction
        pendingTimerAction = null
        return action
    }

    private fun onMuteDown(nowMs: Long, repeatCount: Int): GestureKeyDecision {
        if (muteHeld) return GestureKeyDecision.CONSUME
        if (isSuppressed(KEYCODE_VOLUME_MUTE)) return GestureKeyDecision.CONSUME
        if (sliderVisible) {
            suppressedKeys.add(KEYCODE_VOLUME_MUTE)
            return GestureKeyDecision.CONSUME
        }
        if (!enabled) return GestureKeyDecision.IGNORE
        if (muteAwaitingLostUp) return GestureKeyDecision.CONSUME
        if (muteBounceIgnored) {
            if (nowMs - muteBounceAtMs <= MUTE_BOUNCE_TIMEOUT_MS) {
                return GestureKeyDecision.CONSUME
            }
            muteBounceIgnored = false
        }
        if (repeatCount > 0) return GestureKeyDecision.CONSUME
        if (nowMs - lastMuteUpAtMs < MUTE_KEY_DEBOUNCE_MS) {
            muteBounceIgnored = true
            muteBounceAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        muteHeld = true
        longPressTriggered = false
        muteDownAtMs = nowMs
        muteLongPressAtMs = nowMs + MUTE_LONG_PRESS_MS
        muteMaxHoldAtMs = nowMs + MUTE_MAX_HOLD_MS
        return GestureKeyDecision.CONSUME
    }

    private fun onMuteUp(nowMs: Long): GestureKeyDecision {
        if (muteHeld) {
            val heldMs = nowMs - muteDownAtMs
            val triggered = longPressTriggered
            muteHeld = false
            longPressTriggered = false
            muteLongPressAtMs = 0L
            muteMaxHoldAtMs = 0L
            lastMuteUpAtMs = nowMs
            if (!triggered && heldMs >= MUTE_LONG_PRESS_MS) {
                openSlider(nowMs)
                return GestureKeyDecision.CONSUME
            }
            return if (!triggered && heldMs < MUTE_LONG_PRESS_MS) {
                GestureKeyDecision.SHORT_MUTE
            } else {
                GestureKeyDecision.CONSUME
            }
        }
        if (muteAwaitingLostUp) {
            muteAwaitingLostUp = false
            lastMuteUpAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        if (isSuppressed(KEYCODE_VOLUME_MUTE)) {
            suppressedKeys.remove(KEYCODE_VOLUME_MUTE)
            return GestureKeyDecision.CONSUME
        }
        if (sliderVisible) return GestureKeyDecision.CONSUME
        if (!enabled) return GestureKeyDecision.IGNORE
        if (muteBounceIgnored) {
            muteBounceIgnored = false
            muteBounceAtMs = NO_KEY_TIME_MS
            lastMuteUpAtMs = nowMs
            return GestureKeyDecision.CONSUME
        }
        if (nowMs - lastMuteUpAtMs < MUTE_KEY_DEBOUNCE_MS) {
            return GestureKeyDecision.CONSUME
        }
        return GestureKeyDecision.IGNORE
    }

    fun onMuteLongPress(nowMs: Long): Boolean {
        if (!enabled || !muteHeld || longPressTriggered) return false
        longPressTriggered = true
        muteLongPressAtMs = 0L
        openSlider(nowMs)
        return true
    }

    fun onMuteMaxHold(nowMs: Long): Boolean {
        if (!enabled || !muteHeld) return false
        muteHeld = false
        longPressTriggered = false
        muteLongPressAtMs = 0L
        muteMaxHoldAtMs = 0L
        muteAwaitingLostUp = true
        return true
    }

    fun onKeyDown(keyCode: Int, nowMs: Long, repeatCount: Int): GestureKeyDecision {
        if (keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN) {
            return GestureKeyDecision.IGNORE
        }
        if (keyCode == KEYCODE_VOLUME_MUTE) return onMuteDown(nowMs, repeatCount)
        if (isSuppressed(keyCode)) return GestureKeyDecision.CONSUME
        if (!sliderVisible) {
            if (nowMs < closeGuardUntilMs) {
                suppressedKeys.add(keyCode)
                return GestureKeyDecision.CONSUME
            }
            return GestureKeyDecision.IGNORE
        }
        if (repeatCount > 0) {
            // Key was already held when the slider opened: consume its repeats, do not step.
            suppressedKeys.add(keyCode)
            return GestureKeyDecision.CONSUME
        }
        if (isControlPanelCloseKey(keyCode)) {
            suppressedKeys.add(keyCode)
            if (keyCode != KEYCODE_BACK) {
                when (panelItem) {
                    ControlPanelItem.TIMER -> {
                        val draft = timerDraftMinutes
                        if (draft != timerDraftBaselineMinutes) {
                            pendingTimerAction = if (draft == TIMER_DRAFT_OFF_MINUTES) {
                                TimerAction.Cancel
                            } else {
                                TimerAction.Start(draft)
                            }
                        }
                    }
                    ControlPanelItem.BLUETOOTH -> handleBluetoothOk(nowMs)
                    else -> Unit
                }
            }
            closeSlider(nowMs)
            return GestureKeyDecision.CONSUME
        }
        val lastUp = lastSliderKeyUpAtMs[keyCode]
        if (lastUp != null && nowMs - lastUp < MUTE_KEY_DEBOUNCE_MS) {
            suppressedKeys.add(keyCode)
            return GestureKeyDecision.CONSUME
        }
        suppressedKeys.add(keyCode)
        when {
            keyCode == KEYCODE_DPAD_UP || keyCode == KEYCODE_DPAD_DOWN -> {
                movePanelItem(if (keyCode == KEYCODE_DPAD_DOWN) 1 else -1, nowMs)
            }
            isBrightnessSliderAdjustKey(keyCode) -> {
                val direction = if (keyCode == KEYCODE_DPAD_RIGHT) 1 else -1
                when (panelItem) {
                    ControlPanelItem.BRIGHTNESS,
                    ControlPanelItem.GAIN -> {
                        activeSliderKey = keyCode
                        applyHorizontalStep(direction, 1, nowMs, explicit = true)
                        repeatStartAtMs = nowMs + SLIDER_REPEAT_START_DELAY_MS
                    }
                    ControlPanelItem.QUALITY -> {
                        if (qualityScale == QualityScale.BLUR) {
                            activeSliderKey = keyCode
                            applyBlurStep(direction, 1, nowMs)
                            repeatStartAtMs = nowMs + SLIDER_REPEAT_START_DELAY_MS
                        } else {
                            stopRepeat()
                            cycleWallpaper("resolution", direction, nowMs)
                        }
                    }
                    ControlPanelItem.TIMER -> {
                        activeSliderKey = keyCode
                        changeTimerDraft(direction, 1, nowMs)
                        repeatStartAtMs = nowMs + SLIDER_REPEAT_START_DELAY_MS
                    }
                    ControlPanelItem.BLUETOOTH -> {
                        stopRepeat()
                        cycleBluetoothSelection(direction, nowMs)
                    }
                    else -> {
                        stopRepeat()
                        cycleWallpaper(panelItem.key, direction, nowMs)
                    }
                }
            }
        }
        return GestureKeyDecision.CONSUME
    }

    fun onKeyUp(keyCode: Int, nowMs: Long): GestureKeyDecision {
        if (keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN) {
            return GestureKeyDecision.IGNORE
        }
        if (keyCode == KEYCODE_VOLUME_MUTE) return onMuteUp(nowMs)
        val wasSuppressed = suppressedKeys.remove(keyCode)
        if (activeSliderKey == keyCode) stopRepeat()
        if (wasSuppressed || sliderVisible) lastSliderKeyUpAtMs[keyCode] = nowMs
        if (sliderVisible) sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        return if (wasSuppressed || sliderVisible) {
            GestureKeyDecision.CONSUME
        } else {
            GestureKeyDecision.IGNORE
        }
    }

    /** One smooth auto-repeat step for the held DPAD left/right direction. */
    fun onRepeatTick(nowMs: Long): Boolean {
        if (!sliderVisible) return false
        if (nowMs < repeatStartAtMs) return false
        val key = activeSliderKey ?: return false
        val direction = if (key == KEYCODE_DPAD_RIGHT) 1 else -1
        return when (panelItem) {
            ControlPanelItem.BRIGHTNESS,
            ControlPanelItem.GAIN -> {
                val multiplier = repeatMultiplier(nowMs)
                applyHorizontalStep(direction, multiplier, nowMs, explicit = false)
            }
            ControlPanelItem.QUALITY -> {
                if (qualityScale == QualityScale.BLUR) {
                    val multiplier = repeatMultiplier(nowMs)
                    applyBlurStep(direction, multiplier, nowMs)
                } else {
                    false
                }
            }
            ControlPanelItem.TIMER -> changeTimerDraft(direction, 1, nowMs)
            else -> false
        }
    }

    fun onSliderIdleTimeout(nowMs: Long): Boolean {
        if (!sliderVisible || nowMs < sliderIdleAtMs) return false
        closeSlider(nowMs)
        return true
    }

    fun onIndicatorTimeout(nowMs: Long): Boolean {
        if (!indicatorVisible || sliderVisible) return false
        if (nowMs < indicatorHideAtMs) return false
        indicatorVisible = false
        return true
    }

    fun openSliderManually(nowMs: Long): Boolean {
        if (sliderVisible) {
            sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
            return false
        }
        openSlider(nowMs)
        return true
    }

    fun stopRepeating(nowMs: Long) {
        if (activeSliderKey == null) return
        stopRepeat()
        if (sliderVisible) sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
    }

    /** Direct remote/settings brightness control; works regardless of mute or option. */
    fun adjustBrightness(delta: Int, nowMs: Long): Int {
        brightnessPercent = (brightnessPercent + delta).coerceIn(
            BRIGHTNESS_MIN_PERCENT,
            BRIGHTNESS_MAX_PERCENT,
        )
        if (sliderVisible) {
            sliderIdleAtMs = nowMs + SLIDER_IDLE_TIMEOUT_MS
        } else {
            showIndicator(nowMs)
        }
        return brightnessPercent
    }

    fun setEnabled(enabled: Boolean, nowMs: Long) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        if (!enabled) resetState(nowMs, showIndicator = false)
    }

    fun resetToFull(nowMs: Long, showIndicator: Boolean = true) {
        resetState(nowMs, showIndicator)
    }

    fun onServiceDisconnected(nowMs: Long) {
        resetState(nowMs, showIndicator = false)
    }

    private fun resetState(nowMs: Long, showIndicator: Boolean) {
        muteHeld = false
        longPressTriggered = false
        muteDownAtMs = 0L
        muteLongPressAtMs = 0L
        muteMaxHoldAtMs = 0L
        muteAwaitingLostUp = false
        muteBounceIgnored = false
        muteBounceAtMs = NO_KEY_TIME_MS
        lastMuteUpAtMs = NO_KEY_TIME_MS
        closeGuardUntilMs = 0L
        suppressedKeys.clear()
        lastSliderKeyUpAtMs.clear()
        sliderVisible = false
        sliderIdleAtMs = 0L
        activeSliderKey = null
        repeatStartAtMs = 0L
        gainDb10 = 0
        gainConfirmPending = false
        gainConfirmedAboveLimit = false
        pendingTimerAction = null
        bluetoothPermission = false
        bluetoothPermissionBlocked = false
        bluetoothAdapterEnabled = false
        bluetoothDevices = emptyList()
        bluetoothSelectedAddress = null
        resetTimerDraft()
        statusMessage = null
        statusHideAtMs = 0L
        brightnessPercent = BRIGHTNESS_MAX_PERCENT
        indicatorVisible = showIndicator
        indicatorHideAtMs = if (showIndicator) nowMs + BRIGHTNESS_INDICATOR_HIDE_MS else 0L
    }

    private fun qualityUi(): QualityPanelUi? {
        if (panelItem != ControlPanelItem.QUALITY) return null
        val labels = wallpaper?.labels("resolution").orEmpty()
        val rawIndex = wallpaper?.index("resolution") ?: 0
        val index = if (labels.isEmpty()) 0 else rawIndex.coerceIn(0, labels.lastIndex)
        val resolutionProgress = if (labels.size <= 1) {
            0f
        } else {
            index.toFloat() / (labels.size - 1).toFloat()
        }
        return QualityPanelUi(
            resolutionLabel = labels.getOrNull(index) ?: "—",
            resolutionProgress = resolutionProgress.coerceIn(0f, 1f),
            blurLabel = "${blurPercent}%",
            blurProgress = blurPercent.toFloat() / BLUR_MAX_PERCENT.toFloat(),
            focused = qualityScale,
        )
    }

    private fun currentPanelValue(): String = when (panelItem) {
        ControlPanelItem.BRIGHTNESS -> "$brightnessPercent%"
        ControlPanelItem.GAIN -> formatGainDb(gainDb10)
        ControlPanelItem.TIMER -> formatTimerDraft(timerDraftMinutes)
        ControlPanelItem.BLUETOOTH -> bluetoothPanelValue()
        ControlPanelItem.QUALITY -> qualityUi()?.resolutionLabel ?: "—"
        ControlPanelItem.VIDEO,
        ControlPanelItem.SVG -> {
            val source = wallpaper
            val labels = source?.labels(panelItem.key).orEmpty()
            val index = source?.index(panelItem.key) ?: 0
            labels.getOrNull(index.coerceIn(0, labels.lastIndex.coerceAtLeast(0))) ?: "—"
        }
    }

    private fun currentPanelHint(): String? = when {
        panelItem == ControlPanelItem.GAIN && gainConfirmPending -> GAIN_CONFIRM_HINT
        statusMessage != null -> statusMessage
        panelItem == ControlPanelItem.BLUETOOTH -> bluetoothPanelHint()
        panelItem == ControlPanelItem.TIMER && sliderVisible && timerActive ->
            "Осталось ${formatSleepRemaining(timerRemainingMs)}"
        else -> null
    }

    private fun currentPanelProgress(): Float? {
        return when (panelItem) {
            ControlPanelItem.BRIGHTNESS ->
                (brightnessPercent - BRIGHTNESS_MIN_PERCENT).toFloat() /
                    (BRIGHTNESS_MAX_PERCENT - BRIGHTNESS_MIN_PERCENT).toFloat()
            ControlPanelItem.GAIN ->
                ((gainDb10 - GAIN_MIN_DB10).toFloat() /
                    (GAIN_MAX_DB10 - GAIN_MIN_DB10).toFloat()).coerceIn(0f, 1f)
            ControlPanelItem.QUALITY -> null
            ControlPanelItem.TIMER ->
                timerDraftMinutes.toFloat() / TIMER_DRAFT_MAX_MINUTES.toFloat()
            ControlPanelItem.BLUETOOTH -> null
            ControlPanelItem.VIDEO,
            ControlPanelItem.SVG -> {
                val source = wallpaper ?: return null
                val labels = source.labels(panelItem.key)
                if (labels.isEmpty()) return null
                val index = source.index(panelItem.key).coerceIn(0, labels.lastIndex)
                if (labels.size <= 1) 0f else index.toFloat() / (labels.size - 1).toFloat()
            }
        }
    }

    fun toUi(): BrightnessGestureUiState = BrightnessGestureUiState(
        enabled = enabled,
        brightnessPercent = brightnessPercent,
        holding = muteHeld || sliderVisible,
        indicatorVisible = indicatorVisible,
        sliderVisible = sliderVisible,
        panelItem = panelItem,
        gainDb10 = gainDb10,
        gainConfirmPending = gainConfirmPending,
        blurPercent = blurPercent,
        timerActive = timerActive,
        timerRemainingMs = timerRemainingMs,
        timerDraftMinutes = timerDraftMinutes,
        statusMessage = statusMessage,
        panelTitle = panelItem.title,
        panelValue = currentPanelValue(),
        panelHint = currentPanelHint(),
        panelProgress = currentPanelProgress(),
        quality = qualityUi(),
    )
}
