package com.tvware.launcher.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.data.BackgroundMediaKind
import com.tvware.launcher.data.MAX_CUSTOM_IMAGE_BYTES
import com.tvware.launcher.data.MAX_CUSTOM_VIDEO_BYTES
import com.tvware.launcher.data.computePlaybackPositionMs
import com.tvware.launcher.data.detectBackgroundMediaKind
import com.tvware.launcher.data.WallpaperControls
import com.tvware.launcher.data.isSupportedVideoWallpaper
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

class RemoteAndroidBridge(
    private val app: LauncherApp,
    private val store: RemoteDeviceStore,
) : RemoteBridge {
    private val context: Context = app.applicationContext
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)

    override suspend fun status(): RemoteStatus {
        val settings = app.preferences.settingsFlow.first()
        val timer = app.sleepTimer.state.value
        val active = app.mediaMonitor.state.value.activeMedia
        val maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        val currentVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val volumePercent = if (maxVolume > 0) {
            ((currentVolume.toLong() * 100L + maxVolume / 2) / maxVolume).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val media = if (active == null) {
            RemoteMediaStatus()
        } else {
            RemoteMediaStatus(
                title = active.title,
                artist = active.artist,
                positionMs = computePlaybackPositionMs(
                    positionMs = active.positionMs,
                    durationMs = active.durationMs,
                    playbackSpeed = active.playbackSpeed,
                    lastUpdateElapsedMs = active.positionUpdateTimeMs,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    isPlaying = active.isPlaying,
                ),
                durationMs = active.durationMs,
                playing = active.isPlaying,
            )
        }
        return RemoteStatus(
            name = Build.MODEL?.trim().orEmpty().ifEmpty { "Android TV" },
            volume = volumePercent,
            muted = runCatching { audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) == true }.getOrDefault(false),
            brightness = app.brightnessMute.state.value.brightnessPercent,
            sleepRemainingSec = if (timer.active) (timer.remainingMs + 999L) / 1000L else 0L,
            media = media,
            favorites = settings.pinnedPackages,
        )
    }

    override suspend fun apps(): List<RemoteApp> = withContext(Dispatchers.IO) {
        val pm = app.packageManager
        app.appRepository.apps.value.map { info ->
            val icon = runCatching {
                val drawable = runCatching { pm.getActivityIcon(info.componentName) }.getOrNull()
                    ?: pm.getApplicationIcon(info.packageName)
                val bitmap = drawableToBitmap(drawable, ICON_SIZE, ICON_SIZE)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }.getOrDefault("")
            RemoteApp(info.packageName, info.label, icon)
        }
    }

    override suspend fun launch(packageName: String): String? {
        val known = app.appRepository.apps.value.any { it.packageName == packageName }
        if (!known) return "not_found"
        return if (app.appRepository.launchPackage(packageName)) null else "failed"
    }

    override suspend fun setVolume(percent: Int): String? {
        val manager = audioManager ?: return "failed"
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((percent.toLong() * max + 50L) / 100L).toInt().coerceIn(0, max)
        return runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            null
        }.getOrElse { "failed" }
    }

    override suspend fun setMuted(muted: Boolean): String? {
        val manager = audioManager ?: return "failed"
        return runCatching {
            manager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0,
            )
            null
        }.getOrElse { "failed" }
    }

    override suspend fun setBrightness(percent: Int): String? {
        app.brightnessMute.setBrightnessPercent(percent)
        return null
    }

    override suspend fun setSleepTimer(minutes: Int): String? {
        if (minutes == 0) {
            app.sleepTimer.cancelTimer()
            return null
        }
        return if (app.sleepTimer.startTimer(minutes)) null else "accessibility_unavailable"
    }

    override suspend fun media(action: String, positionMs: Long?): String? {
        val active = app.mediaMonitor.state.value.activeMedia ?: return "no_media"
        return when (action) {
            "play" -> {
                if (active.isPlaying) return null
                if (!active.canPlayPause) return "unsupported"
                app.mediaMonitor.togglePlayPause()
                null
            }
            "pause" -> {
                if (!active.isPlaying) return null
                if (!active.canPlayPause) return "unsupported"
                app.mediaMonitor.togglePlayPause()
                null
            }
            "next" -> {
                if (!active.canSkipNext) return "unsupported"
                app.mediaMonitor.skipToNext()
                null
            }
            "previous" -> {
                if (!active.canSkipPrevious) return "unsupported"
                app.mediaMonitor.skipToPrevious()
                null
            }
            "seek" -> {
                val target = positionMs ?: return "failed"
                if (!active.canSeek) return "unsupported"
                app.mediaMonitor.seekTo(target)
                null
            }
            else -> "unsupported"
        }
    }

    override suspend fun performGlobalAction(action: Int): String? {
        val service = SleepTimerAccessibilityService.instance ?: return "accessibility_unavailable"
        return if (service.performRemoteGlobalAction(action)) null else "unsupported"
    }

    override suspend fun commitWallpaper(file: File, mime: String): String? = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L) return@withContext "invalid_media"
        val declaredKind = when {
            mime.startsWith("image/") -> BackgroundMediaKind.IMAGE
            mime.startsWith("video/") -> BackgroundMediaKind.VIDEO
            else -> return@withContext "invalid_mime"
        }
        val actualKind = detectBackgroundMediaKind(file)
        if (actualKind != declaredKind) return@withContext "invalid_media"
        val limit = if (declaredKind == BackgroundMediaKind.IMAGE) {
            MAX_CUSTOM_IMAGE_BYTES
        } else {
            MAX_CUSTOM_VIDEO_BYTES
        }
        if (file.length() > limit) return@withContext "too_large"
        val valid = if (declaredKind == BackgroundMediaKind.IMAGE) {
            app.iconCache.loadCustomBackground(file.absolutePath) != null
        } else {
            isSupportedVideoWallpaper(file)
        }
        if (!valid) return@withContext "invalid_media"
        val oldPath = app.preferences.settingsFlow.first().customBackgroundPath
        val extension = if (declaredKind == BackgroundMediaKind.VIDEO) ".mp4" else ".img"
        val target = File(
            app.filesDir,
            "custom_bg_${System.currentTimeMillis()}_${System.nanoTime()}$extension",
        )
        val moved = runCatching {
            if (file.renameTo(target)) {
                true
            } else {
                file.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                }
                file.delete()
                true
            }
        }.getOrDefault(false)
        if (!moved) {
            target.delete()
            return@withContext "failed"
        }
        return@withContext try {
            app.preferences.setCustomBackgroundPath(target.absolutePath)
            WallpaperControls.onCustomBackgroundChanged(app, target.absolutePath, declaredKind)
            File(oldPath.orEmpty()).let { old ->
                if (old.parentFile == app.filesDir && old.name.startsWith("custom_bg")) old.delete()
            }
            null
        } catch (_: Throwable) {
            target.delete()
            "failed"
        }
    }

    override suspend fun setWallpaperBlur(percent: Int): String? {
        app.preferences.setBackgroundBlurPercent(percent)
        return null
    }

    override suspend fun setLyricsEnabled(enabled: Boolean): String? {
        app.preferences.setLyricsEnabled(enabled)
        return null
    }

    override suspend fun capabilities(): RemoteCapabilities {
        val touchEnabled = store.isTouchEnabled()
        val service = SleepTimerAccessibilityService.instance
        val touch = touchEnabled && service?.hasRemoteGestureCapability() == true
        val text = touchEnabled && RemoteTextViewService.isReady()
        val stream = context.getSystemService(MediaProjectionManager::class.java) != null
        return RemoteCapabilities(stream = stream, touch = touch, text = text)
    }

    override suspend fun startStream(request: RemoteStreamRequest, sink: RemoteStreamSink): String? =
        ScreenStreamCoordinator.start(context, request, sink)

    override suspend fun stopStream(reason: String) {
        withContext(Dispatchers.Main.immediate) {
            SleepTimerAccessibilityService.instance?.cancelRemoteTouch()
            ScreenStreamCoordinator.stop(context, reason)
        }
    }

    override suspend fun touch(action: String, x: Float, y: Float): String? {
        if (!store.isTouchEnabled()) return "touch_disabled"
        val service = SleepTimerAccessibilityService.instance ?: return "accessibility_unavailable"
        if (!service.hasRemoteGestureCapability()) return "unsupported"
        return withContext(Dispatchers.Main.immediate) {
            service.performRemoteTouch(action, x, y)
        }
    }

    override suspend fun scroll(x: Float, y: Float, delta: Float): String? {
        if (!store.isTouchEnabled()) return "touch_disabled"
        val service = SleepTimerAccessibilityService.instance ?: return "accessibility_unavailable"
        if (!service.hasRemoteGestureCapability()) return "unsupported"
        return withContext(Dispatchers.Main.immediate) {
            service.performRemoteScroll(x, y, delta)
        }
    }

    override suspend fun text(text: String): String? {
        if (!store.isTouchEnabled()) return "touch_disabled"
        return withContext(Dispatchers.Main.immediate) {
            if (!RemoteTextViewService.isReady()) "unsupported"
            else if (RemoteTextViewService.commitText(text)) null else "unsupported"
        }
    }

    private fun drawableToBitmap(drawable: Drawable, maxWidth: Int, maxHeight: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            if (src.width <= maxWidth && src.height <= maxHeight) return src
            val scale = minOf(maxWidth.toFloat() / src.width, maxHeight.toFloat() / src.height)
            val w = (src.width * scale).toInt().coerceAtLeast(1)
            val h = (src.height * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(src, w, h, true)
        }
        val intrinsicW = drawable.intrinsicWidth.takeIf { it > 0 } ?: maxWidth
        val intrinsicH = drawable.intrinsicHeight.takeIf { it > 0 } ?: maxHeight
        val scale = minOf(maxWidth.toFloat() / intrinsicW, maxHeight.toFloat() / intrinsicH, 1f)
        val w = (intrinsicW * scale).toInt().coerceAtLeast(1)
        val h = (intrinsicH * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        return bitmap
    }

    private companion object {
        const val ICON_SIZE = 128
    }
}
