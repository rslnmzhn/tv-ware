package com.tvware.launcher.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class RemoteMediaStatus(
    val title: String = "",
    val artist: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("artist", artist)
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("playing", playing)
}

data class RemoteStatus(
    val name: String,
    val volume: Int,
    val muted: Boolean,
    val brightness: Int,
    val sleepRemainingSec: Long,
    val media: RemoteMediaStatus = RemoteMediaStatus(),
    val favorites: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("volume", volume.coerceIn(0, 100))
        .put("muted", muted)
        .put("brightness", brightness.coerceIn(15, 100))
        .put("sleepRemainingSec", sleepRemainingSec.coerceAtLeast(0L))
        .put("media", media.toJson())
        .put("favorites", JSONArray(favorites))
}

data class RemoteApp(
    val packageName: String,
    val label: String,
    val iconPngBase64: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("package", packageName)
        .put("label", label)
        .put("icon", iconPngBase64)
}

/**
 * Device capabilities behind the protocol. Every command returns null on success or one of
 * the protocol error codes (`unsupported`, `no_media`, `accessibility_unavailable`, `failed`,
 * `not_found`, `invalid_media`, `too_large`, ...).
 */
interface RemoteBridge {
    suspend fun status(): RemoteStatus
    suspend fun apps(): List<RemoteApp>
    suspend fun launch(packageName: String): String?
    suspend fun setVolume(percent: Int): String?
    suspend fun setMuted(muted: Boolean): String?
    suspend fun setBrightness(percent: Int): String?
    suspend fun setSleepTimer(minutes: Int): String?
    suspend fun media(action: String, positionMs: Long?): String?
    suspend fun performGlobalAction(action: Int): String?
    suspend fun commitWallpaper(file: File, mime: String): String?
    suspend fun setWallpaperBlur(percent: Int): String?
    suspend fun setLyricsEnabled(enabled: Boolean): String?
}

/** Android key code to AccessibilityService.GLOBAL_ACTION_* mapping (no shell/intent fallback). */
object RemoteKeyActions {
    const val GLOBAL_ACTION_BACK = 1
    const val GLOBAL_ACTION_HOME = 2
    const val GLOBAL_ACTION_LOCK_SCREEN = 8
    const val GLOBAL_ACTION_DPAD_UP = 16
    const val GLOBAL_ACTION_DPAD_DOWN = 17
    const val GLOBAL_ACTION_DPAD_LEFT = 18
    const val GLOBAL_ACTION_DPAD_RIGHT = 19
    const val GLOBAL_ACTION_DPAD_CENTER = 20

    fun globalActionFor(keyCode: Int): Int? = when (keyCode) {
        3 -> GLOBAL_ACTION_HOME          // KEYCODE_HOME
        4 -> GLOBAL_ACTION_BACK          // KEYCODE_BACK
        223 -> GLOBAL_ACTION_LOCK_SCREEN // KEYCODE_SLEEP: closest public accessibility action
        19 -> GLOBAL_ACTION_DPAD_UP      // KEYCODE_DPAD_UP
        20 -> GLOBAL_ACTION_DPAD_DOWN    // KEYCODE_DPAD_DOWN
        21 -> GLOBAL_ACTION_DPAD_LEFT    // KEYCODE_DPAD_LEFT
        22 -> GLOBAL_ACTION_DPAD_RIGHT   // KEYCODE_DPAD_RIGHT
        23 -> GLOBAL_ACTION_DPAD_CENTER  // KEYCODE_DPAD_CENTER
        else -> null
    }
}
