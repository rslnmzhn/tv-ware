package com.tvware.launcher.data

import androidx.compose.runtime.Immutable
import java.util.Locale

internal const val SLEEP_TIMER_WARNING_MS = 60_000L
internal const val SLEEP_TIMER_EXPIRY_GRACE_MS = 300_000L
internal const val SLEEP_TIMER_MIN_SELECT_MINUTES = 5
internal const val SLEEP_TIMER_MAX_SELECT_MINUTES = 240
internal const val SLEEP_TIMER_STEP_MINUTES = 5
internal const val SLEEP_TIMER_MIN_REMAINING_MS = 60_000L
internal val SLEEP_TIMER_PRESETS_MINUTES = listOf(15, 30, 45, 60, 90, 120)

enum class SleepTimerResult {
    NONE,
    CANCELLED,
    COMPLETED,
    ACCESSIBILITY_UNAVAILABLE,
    HOME_FAILED,
    LOCK_FAILED,
    MISSED,
}

@Immutable
data class SleepTimerUiState(
    val active: Boolean = false,
    val selectedMinutes: Int = 60,
    val endAtMs: Long = 0L,
    val remainingMs: Long = 0L,
    val warning: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val exactAlarmAllowed: Boolean = false,
    val lastResult: SleepTimerResult = SleepTimerResult.NONE,
)

internal fun normalizeSleepTimerMinutes(minutes: Int): Int =
    minutes.coerceIn(SLEEP_TIMER_MIN_SELECT_MINUTES, SLEEP_TIMER_MAX_SELECT_MINUTES)

internal fun formatSleepRemaining(remainingMs: Long): String {
    val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun formatSleepWarning(remainingMs: Long): String =
    "Сон через ${formatSleepRemaining(remainingMs)}"

internal fun sleepTimerResultMessage(result: SleepTimerResult): String? = when (result) {
    SleepTimerResult.NONE -> null
    SleepTimerResult.CANCELLED -> "Таймер отменён"
    SleepTimerResult.COMPLETED -> "Таймер выполнен: отправлены команды HOME и сна"
    SleepTimerResult.ACCESSIBILITY_UNAVAILABLE -> "Не удалось: служба сна недоступна"
    SleepTimerResult.HOME_FAILED -> "Команда сна отправлена, но вернуть HOME не удалось"
    SleepTimerResult.LOCK_FAILED -> "HOME выполнен, но система не приняла команду сна"
    SleepTimerResult.MISSED -> "Таймер пропущен (устройство было выключено)"
}

/**
 * Pure timer state machine; clock and Android side effects are owned by the controller,
 * so unit tests can simulate countdown, warning, extension, cancellation and expiry.
 */
internal class SleepTimerEngine(initialSelectedMinutes: Int = 60) {
    var active: Boolean = false
        private set
    var selectedMinutes: Int = normalizeSleepTimerMinutes(initialSelectedMinutes)
        private set
    var endAtMs: Long = 0L
        private set
    var lastResult: SleepTimerResult = SleepTimerResult.NONE
        private set

    fun selectMinutes(minutes: Int): Int {
        selectedMinutes = normalizeSleepTimerMinutes(minutes)
        return selectedMinutes
    }

    fun adjustSelected(deltaMinutes: Int): Int = selectMinutes(selectedMinutes + deltaMinutes)

    fun start(nowMs: Long, minutes: Int = selectedMinutes): Boolean {
        val chosen = selectMinutes(minutes)
        endAtMs = nowMs + chosen * 60_000L
        active = true
        lastResult = SleepTimerResult.NONE
        return true
    }

    /**
     * Restores persisted state. Returns true when the timer is active and should be observed
     * (including a timer that expired within the short grace window and must fire now).
     * Expired timers older than the grace window are marked MISSED and not executed.
     */
    fun restore(
        active: Boolean,
        endAtMs: Long,
        selectedMinutes: Int,
        lastResult: SleepTimerResult,
        nowMs: Long,
    ): Boolean {
        this.selectedMinutes = normalizeSleepTimerMinutes(selectedMinutes)
        this.lastResult = lastResult
        if (!active || endAtMs <= 0L) {
            this.active = false
            this.endAtMs = 0L
            return false
        }
        if (nowMs - endAtMs > SLEEP_TIMER_EXPIRY_GRACE_MS) {
            this.active = false
            this.endAtMs = 0L
            this.lastResult = SleepTimerResult.MISSED
            return false
        }
        this.active = true
        this.endAtMs = endAtMs
        return true
    }

    fun remainingMs(nowMs: Long): Long =
        if (!active) 0L else (endAtMs - nowMs).coerceAtLeast(0L)

    fun isWarning(nowMs: Long): Boolean {
        if (!active) return false
        val remaining = remainingMs(nowMs)
        return remaining in 1..SLEEP_TIMER_WARNING_MS
    }

    fun adjustActive(nowMs: Long, deltaMinutes: Int): Boolean {
        if (!active) return false
        val minimumEndAt = nowMs + SLEEP_TIMER_MIN_REMAINING_MS
        endAtMs = (endAtMs + deltaMinutes * 60_000L).coerceAtLeast(minimumEndAt)
        return true
    }

    fun cancel(): Boolean {
        if (!active) return false
        active = false
        endAtMs = 0L
        lastResult = SleepTimerResult.CANCELLED
        return true
    }

    fun expireIfDue(nowMs: Long): Boolean {
        if (!active || nowMs < endAtMs) return false
        active = false
        endAtMs = 0L
        return true
    }

    fun markResult(result: SleepTimerResult) {
        lastResult = result
    }

    fun toUi(
        nowMs: Long,
        accessibilityEnabled: Boolean,
        exactAlarmAllowed: Boolean,
    ): SleepTimerUiState = SleepTimerUiState(
        active = active,
        selectedMinutes = selectedMinutes,
        endAtMs = endAtMs,
        remainingMs = remainingMs(nowMs),
        warning = isWarning(nowMs),
        accessibilityEnabled = accessibilityEnabled,
        exactAlarmAllowed = exactAlarmAllowed,
        lastResult = lastResult,
    )
}
