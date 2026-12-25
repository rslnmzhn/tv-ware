package com.tvware.launcher.data

import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * Checks that the uploaded container has a video track with a decoder on this
 * device. Audio tracks are irrelevant: playback never selects or decodes them.
 */
internal fun isSupportedVideoWallpaper(file: File): Boolean {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.absolutePath)
        var videoFormat: MediaFormat? = null
        var videoMime: String? = null
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!mime.startsWith("video/")) continue
            val width = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
            val height = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
            if (width > 0 && height > 0) {
                videoFormat = format
                videoMime = mime
                break
            }
        }
        val format = videoFormat ?: return false
        val mime = videoMime ?: return false
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val byFormat = runCatching { codecList.findDecoderForFormat(format) }.getOrNull()
        if (!byFormat.isNullOrBlank()) return true
        codecList.codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    } catch (_: Throwable) {
        false
    } finally {
        runCatching { extractor.release() }
    }
}
