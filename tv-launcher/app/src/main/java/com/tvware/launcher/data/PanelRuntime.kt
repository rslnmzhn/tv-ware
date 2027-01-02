package com.tvware.launcher.data

/** Adapter over the persisted background blur so the gesture engine does not duplicate it. */
internal interface BlurControlSource {
    fun get(): Int
    fun set(percent: Int)
}

internal object BrightnessMutePrefs {
    const val NAME = "brightness_mute"
    const val LAST_PANEL_ITEM = "last_panel_item"
    const val LAST_QUALITY_SCALE = "last_quality_scale"
    const val QUALITY_SCALE_RESOLUTION = "resolution"
    const val QUALITY_SCALE_BLUR = "blur"
}

internal data class RestoredPanelSelection(
    val panelItem: ControlPanelItem,
    val qualityScale: QualityScale,
)

internal fun qualityScalePreferenceValue(scale: QualityScale): String = when (scale) {
    QualityScale.RESOLUTION -> BrightnessMutePrefs.QUALITY_SCALE_RESOLUTION
    QualityScale.BLUR -> BrightnessMutePrefs.QUALITY_SCALE_BLUR
}

internal fun qualityScaleFromPreference(value: String?): QualityScale? = when (value) {
    BrightnessMutePrefs.QUALITY_SCALE_RESOLUTION -> QualityScale.RESOLUTION
    BrightnessMutePrefs.QUALITY_SCALE_BLUR -> QualityScale.BLUR
    else -> null
}

internal fun restorePanelSelection(
    lastPanelItem: String?,
    lastQualityScale: String?,
): RestoredPanelSelection = RestoredPanelSelection(
    panelItem = restoredPanelItem(lastPanelItem),
    qualityScale = restoredQualityScale(
        lastPanelItem,
        qualityScaleFromPreference(lastQualityScale),
    ),
)

/** Writes needed to migrate a legacy resolution/blur last-panel key; null when nothing to do. */
internal fun migrateLegacyLastPanelWrites(lastPanelItem: String?): Map<String, String>? {
    val legacyScale = qualityScaleForLegacyKey(lastPanelItem) ?: return null
    return mapOf(
        BrightnessMutePrefs.LAST_PANEL_ITEM to ControlPanelItem.QUALITY.key,
        BrightnessMutePrefs.LAST_QUALITY_SCALE to qualityScalePreferenceValue(legacyScale),
    )
}

internal fun persistLastPanelSelection(
    panelItem: ControlPanelItem,
    qualityScale: QualityScale,
): Map<String, String> {
    val writes = mutableMapOf(BrightnessMutePrefs.LAST_PANEL_ITEM to panelItem.key)
    if (panelItem == ControlPanelItem.QUALITY) {
        writes[BrightnessMutePrefs.LAST_QUALITY_SCALE] = qualityScalePreferenceValue(qualityScale)
    }
    return writes
}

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
