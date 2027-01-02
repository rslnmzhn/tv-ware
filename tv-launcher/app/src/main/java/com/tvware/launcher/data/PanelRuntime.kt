package com.tvware.launcher.data

internal enum class RepeatTickAction {
    KEEP,
    RESCHEDULE,
    CANCEL,
}

internal data class RepeatScheduleUpdate(
    val action: RepeatTickAction,
    val delayMs: Long = 0L,
)

internal fun planRepeatTick(
    canStepNext: Boolean,
    activeKey: Int?,
    repeatStartAtMs: Long,
    scheduled: Boolean,
    scheduledKey: Int?,
    scheduledStartAtMs: Long,
    nowMs: Long,
    intervalMs: Long,
): RepeatScheduleUpdate {
    if (!canStepNext || activeKey == null) return RepeatScheduleUpdate(RepeatTickAction.CANCEL)
    if (scheduled && scheduledKey == activeKey && scheduledStartAtMs == repeatStartAtMs) {
        return RepeatScheduleUpdate(RepeatTickAction.KEEP)
    }
    val remaining = repeatStartAtMs - nowMs
    val delay = if (remaining > 0L) remaining else intervalMs
    return RepeatScheduleUpdate(RepeatTickAction.RESCHEDULE, delay.coerceAtLeast(1L))
}

internal fun shouldAcceptBlurObservation(writeActive: Boolean, hasPendingWrite: Boolean): Boolean =
    !writeActive && !hasPendingWrite

internal data class BlurReconcileUpdate(
    val localPercent: Int,
    val changed: Boolean,
)

internal fun reconcileBlurWithPersisted(
    localPercent: Int,
    actualPersistedPercent: Int,
    hasPendingWrite: Boolean,
): BlurReconcileUpdate? {
    if (hasPendingWrite) return null
    val clamped = actualPersistedPercent.coerceIn(BLUR_MIN_PERCENT, BLUR_MAX_PERCENT)
    return BlurReconcileUpdate(localPercent = clamped, changed = clamped != localPercent)
}

internal fun blurFallbackAfterWriteFailure(
    observedPersistedPercent: Int?,
    localPercent: Int,
    failed: Boolean,
): Int? = if (failed) observedPersistedPercent else localPercent
