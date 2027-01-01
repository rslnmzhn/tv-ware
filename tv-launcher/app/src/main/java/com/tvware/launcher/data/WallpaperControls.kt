package com.tvware.launcher.data

import android.content.Context
import android.content.SharedPreferences
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.ui.components.auroraNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

internal val wallpaperResolutionLabels = listOf("Оригинал", "1/2", "1/4", "1/8")
internal val wallpaperResolutionDivisors = listOf(1, 2, 4, 8)
internal const val WALLPAPER_SVG_OFF_LABEL = "Выкл."

internal fun wallpaperSvgLabels(names: List<String>): List<String> =
    listOf(WALLPAPER_SVG_OFF_LABEL) + names

internal fun wallpaperSvgOptionIndex(active: Boolean, variant: Int, count: Int): Int =
    if (!active || count <= 0) 0 else 1 + normalizeWallpaperSvgIndex(variant, count)

internal fun wallpaperSvgVariantForOption(option: Int, count: Int): Int? =
    if (option <= 0 || count <= 0) null else normalizeWallpaperSvgIndex(option - 1, count)

internal fun normalizeWallpaperResolutionIndex(index: Int): Int =
    index.coerceIn(0, wallpaperResolutionDivisors.lastIndex)

internal fun wallpaperResolutionDivisor(index: Int): Int =
    wallpaperResolutionDivisors[normalizeWallpaperResolutionIndex(index)]

internal fun normalizeWallpaperSvgIndex(index: Int, count: Int): Int =
    if (count <= 0) 0 else index.coerceIn(0, count - 1)

internal fun normalizeWallpaperDivisor(divisor: Int): Int =
    if (divisor in wallpaperResolutionDivisors) divisor else 1

internal fun wallpaperVideoLabels(hasVideo: Boolean): List<String> =
    if (hasVideo) listOf("Видео") else listOf("Нет видео")

internal fun resolveCurrentVideoPath(
    path: String?,
    exists: Boolean,
    isVideo: Boolean,
): String? = path?.takeIf { it.isNotBlank() && exists && isVideo }

data class WallpaperControlsState(
    val resolutionIndex: Int = 0,
    val videoPath: String? = null,
    val svgIndex: Int = 0,
    val svgActive: Boolean = false,
    val videoToken: Int = 0,
)

data class WallpaperRenderState(
    val svgVariant: Int? = null,
    val videoPath: String? = null,
)

internal fun WallpaperControlsState.afterVideoSelection(): WallpaperControlsState =
    copy(svgActive = false, videoToken = videoToken + 1)

/** Mode and path always come from persisted launcher settings; SVG explicitly overrides them. */
internal fun resolveWallpaperRenderState(
    controls: WallpaperControlsState,
    mode: BackgroundMode,
    customBackgroundPath: String?,
    customKind: BackgroundMediaKind,
    customFileExists: Boolean,
    svgCount: Int,
): WallpaperRenderState {
    val svgVariant = if (controls.svgActive && svgCount > 0) {
        normalizeWallpaperSvgIndex(controls.svgIndex, svgCount)
    } else {
        null
    }
    if (svgVariant != null) return WallpaperRenderState(svgVariant = svgVariant)
    val videoPath = if (
        mode == BackgroundMode.CUSTOM_FILE &&
        customKind == BackgroundMediaKind.VIDEO &&
        customFileExists
    ) {
        customBackgroundPath?.takeIf { it.isNotBlank() }
    } else {
        null
    }
    return WallpaperRenderState(videoPath = videoPath)
}

/**
 * Synchronous, persisted controls for the MUTE menu. The current custom video
 * stays untouched while an SVG wallpaper is active and can be restored later.
 */
object WallpaperControls {
    private const val PREFS_NAME = "wallpaper_controls"
    private const val KEY_RESOLUTION = "resolution_index"
    private const val KEY_VIDEO_PATH = "video_path"
    private const val KEY_VIDEO_TOKEN = "video_token"
    private const val KEY_SVG_INDEX = "svg_index"
    private const val KEY_SVG_ACTIVE = "svg_active"

    private val lock = Any()
    private val stateFlow = MutableStateFlow(WallpaperControlsState())
    private var boundPreferences: SharedPreferences? = null

    fun state(context: Context): StateFlow<WallpaperControlsState> {
        ensureBound(context)
        return stateFlow
    }

    fun labels(context: Context, item: String): List<String> {
        ensureBound(context)
        return when (item.trim().lowercase()) {
            "resolution" -> wallpaperResolutionLabels
            "video" -> wallpaperVideoLabels(currentVideoPath(context) != null)
            "svg" -> wallpaperSvgLabels(auroraNames)
            else -> emptyList()
        }
    }

    fun index(context: Context, item: String): Int {
        ensureBound(context)
        val current = stateFlow.value
        return when (item.trim().lowercase()) {
            "resolution" -> normalizeWallpaperResolutionIndex(current.resolutionIndex)
            "video" -> 0
            "svg" -> wallpaperSvgOptionIndex(
                active = current.svgActive,
                variant = current.svgIndex,
                count = auroraNames.size,
            )
            else -> 0
        }
    }

    fun select(context: Context, item: String, index: Int) {
        ensureBound(context)
        when (item.trim().lowercase()) {
            "resolution" -> updateState(context) {
                it.copy(resolutionIndex = normalizeWallpaperResolutionIndex(index))
            }
            "video" -> selectVideo(context)
            "svg" -> selectSvg(context, index)
        }
    }

    /** Mirrors the existing custom background without changing the active source. */
    fun syncCurrentVideo(context: Context, path: String?, kind: BackgroundMediaKind) {
        ensureBound(context)
        val videoPath = resolveCurrentVideoPath(
            path = path,
            exists = path?.let { File(it).isFile } == true,
            isVideo = kind == BackgroundMediaKind.VIDEO,
        )
        val current = stateFlow.value
        if (current.videoPath == videoPath) return
        updateState(context) {
            it.copy(videoPath = videoPath)
        }
    }

    /** An explicit upload/clear becomes the visible wallpaper and leaves SVG mode. */
    fun onCustomBackgroundChanged(context: Context, path: String?, kind: BackgroundMediaKind) {
        ensureBound(context)
        val videoPath = resolveCurrentVideoPath(
            path = path,
            exists = path?.let { File(it).isFile } == true,
            isVideo = kind == BackgroundMediaKind.VIDEO,
        )
        updateState(context) {
            it.copy(
                videoPath = videoPath,
                svgActive = false,
                videoToken = if (videoPath != null) it.videoToken + 1 else it.videoToken,
            )
        }
    }

    fun onBackgroundModeChanged(context: Context, mode: BackgroundMode) {
        ensureBound(context)
        updateState(context) { it.copy(svgActive = false) }
    }

    private fun selectVideo(context: Context) {
        if (currentVideoPath(context) == null) return
        updateState(context) { it.afterVideoSelection() }
        val app = context.applicationContext as? LauncherApp ?: return
        val prefs = app.preferences
        app.appScope.launch {
            // Path is owned by LauncherPreferences; only switch the mode so a stale mirror is never written back.
            prefs.setBackgroundMode(BackgroundMode.CUSTOM_FILE)
        }
    }

    private fun selectSvg(context: Context, index: Int) {
        if (index <= 0) {
            updateState(context) { it.copy(svgActive = false) }
            return
        }
        val variant = wallpaperSvgVariantForOption(index, auroraNames.size) ?: return
        updateState(context) {
            it.copy(svgIndex = variant, svgActive = true)
        }
    }

    private fun currentVideoPath(context: Context): String? {
        val path = stateFlow.value.videoPath
        val exists = path?.let { File(it).isFile } == true
        val isVideo = exists && detectBackgroundMediaKind(File(path!!)) == BackgroundMediaKind.VIDEO
        return resolveCurrentVideoPath(path, exists, isVideo)
    }

    private fun ensureBound(context: Context) {
        val prefs = preferences(context)
        synchronized(lock) {
            if (boundPreferences === prefs) return
            boundPreferences = prefs
            stateFlow.value = readState(prefs)
            prefs.registerOnSharedPreferenceChangeListener { changed, _ ->
                if (changed === prefs) {
                    synchronized(lock) { stateFlow.value = readState(prefs) }
                }
            }
        }
    }

    private fun readState(prefs: SharedPreferences): WallpaperControlsState {
        val videoPath = prefs.getString(KEY_VIDEO_PATH, null)
        return WallpaperControlsState(
            resolutionIndex = normalizeWallpaperResolutionIndex(prefs.getInt(KEY_RESOLUTION, 0)),
            videoPath = videoPath,
            svgIndex = prefs.getInt(KEY_SVG_INDEX, 0),
            svgActive = prefs.getBoolean(KEY_SVG_ACTIVE, false),
            videoToken = prefs.getInt(KEY_VIDEO_TOKEN, 0),
        )
    }

    private inline fun updateState(
        context: Context,
        transform: (WallpaperControlsState) -> WallpaperControlsState,
    ) {
        val prefs = preferences(context)
        ensureBound(context)
        synchronized(lock) {
            val next = transform(stateFlow.value)
            stateFlow.value = next
            prefs.edit()
                .putInt(KEY_RESOLUTION, next.resolutionIndex)
                .putString(KEY_VIDEO_PATH, next.videoPath)
                .putInt(KEY_VIDEO_TOKEN, next.videoToken)
                .putInt(KEY_SVG_INDEX, next.svgIndex)
                .putBoolean(KEY_SVG_ACTIVE, next.svgActive)
                .apply()
        }
    }

    private fun preferences(context: Context): SharedPreferences =
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
