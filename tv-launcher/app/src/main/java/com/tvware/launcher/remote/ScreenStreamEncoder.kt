package com.tvware.launcher.remote

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.WindowManager
import kotlin.math.roundToInt

object ScreenStreamEncoder {
    const val MIME_AVC = "video/avc"

    data class Config(
        val codecName: String,
        val format: MediaFormat,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val densityDpi: Int,
    )

    fun select(context: Context, request: RemoteStreamRequest): Config? {
        val windowManager = context.getSystemService(WindowManager::class.java) ?: return null
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.maximumWindowMetrics.bounds
        } else {
            null
        }
        val metrics = context.resources.displayMetrics
        val screenWidth = bounds?.width()?.takeIf { it > 0 } ?: metrics.widthPixels
        val screenHeight = bounds?.height()?.takeIf { it > 0 } ?: metrics.heightPixels
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val densityDpi = context.resources.configuration.densityDpi.takeIf { it > 0 }
            ?: metrics.densityDpi
        val longSide = maxOf(screenWidth, screenHeight).toDouble()
        val candidateSides = listOf(request.maxSize, 1920, 1280, 960, 640, 480)
            .map { minOf(it, request.maxSize) }
            .distinct()
            .sortedDescending()

        val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (codecInfo in codecInfos) {
            if (!codecInfo.isEncoder || codecInfo.supportedTypes.none { it.equals(MIME_AVC, true) }) continue
            val caps = runCatching { codecInfo.getCapabilitiesForType(MIME_AVC) }.getOrNull() ?: continue
            val videoCaps = caps.videoCapabilities ?: continue
            val widthAlignment = maxOf(2, videoCaps.widthAlignment.takeIf { it > 0 } ?: 2)
            val heightAlignment = maxOf(2, videoCaps.heightAlignment.takeIf { it > 0 } ?: 2)
            for (side in candidateSides) {
                val scale = side / longSide
                var width = alignDown((screenWidth * scale).roundToInt(), widthAlignment)
                var height = alignDown((screenHeight * scale).roundToInt(), heightAlignment)
                while (width >= 2 && height >= 2 && !videoCaps.isSizeSupported(width, height)) {
                    width = alignDown(width - widthAlignment, widthAlignment)
                    height = alignDown(height - heightAlignment, heightAlignment)
                }
                if (width < 2 || height < 2) continue
                val frameRates = runCatching { videoCaps.getSupportedFrameRatesFor(width, height) }
                    .getOrNull() ?: videoCaps.supportedFrameRates
                val fpsUpper = (frameRates.upper as Number).toDouble()
                val fpsLower = (frameRates.lower as Number).toDouble()
                var fps = minOf(request.fps.toDouble(), fpsUpper).roundToInt().coerceAtLeast(1)
                if (fps.toDouble() < fpsLower) {
                    fps = kotlin.math.ceil(fpsLower).toInt().coerceAtLeast(1)
                }
                if (fps > 60) fps = 60
                val bitrateLower = (videoCaps.bitrateRange.lower as Number).toInt().coerceAtLeast(1)
                val bitrateUpper = (videoCaps.bitrateRange.upper as Number).toInt().coerceAtLeast(bitrateLower)
                val bitrate = request.bitrate.coerceIn(bitrateLower, bitrateUpper)
                val bitrateMode = if (
                    caps.encoderCapabilities?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    ) == true
                ) {
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                } else {
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                }
                val format = MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                    setLong(
                        MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                        (1_000_000L / fps.coerceAtLeast(1)).coerceAtLeast(1_000L),
                    )
                }
                return Config(
                    codecName = codecInfo.name,
                    format = format,
                    width = width,
                    height = height,
                    fps = fps,
                    bitrate = bitrate,
                    densityDpi = densityDpi,
                )
            }
        }
        return null
    }

    private fun alignDown(value: Int, alignment: Int): Int =
        (value / alignment) * alignment
}
