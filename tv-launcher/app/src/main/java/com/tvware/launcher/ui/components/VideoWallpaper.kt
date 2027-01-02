package com.tvware.launcher.ui.components

import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tvware.launcher.data.MediaScreenBackground
import com.tvware.launcher.data.backgroundBlurRadiusDp
import com.tvware.launcher.data.normalizeWallpaperDivisor
import java.io.File
import java.io.IOException

/** True while the root video host owns the background, so screens draw no opaque fallback. */
val LocalVideoWallpaperActive = staticCompositionLocalOf { false }

/** True while the root Aurora SVG host owns the background. */
val LocalAuroraWallpaperActive = staticCompositionLocalOf { false }

internal fun wallpaperLayerScale(
    parentWidthPx: Float,
    parentHeightPx: Float,
    layerWidthPx: Float,
    layerHeightPx: Float,
    divisor: Int,
): Float {
    if (layerWidthPx <= 0f || layerHeightPx <= 0f) {
        return normalizeWallpaperDivisor(divisor).toFloat()
    }
    return maxOf(parentWidthPx / layerWidthPx, parentHeightPx / layerHeightPx)
}

internal fun shouldPauseWallpaperVideo(
    showMediaScreen: Boolean,
    mediaBackground: MediaScreenBackground,
): Boolean = showMediaScreen && mediaBackground == MediaScreenBackground.ARTWORK

@Composable
internal fun WallpaperVideoHost(
    file: File,
    blurPercent: Int,
    modifier: Modifier = Modifier,
    onFailed: () -> Unit = {},
    resolutionDivisor: Int = 1,
    paused: Boolean = false,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var surfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val currentOnFailed by rememberUpdatedState(onFailed)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val blurCache = remember { VideoWallpaperBlurCache() }
    val surfaceTracker = remember(mainHandler) {
        VideoWallpaperSurfaceTracker<SurfaceTexture> { texture ->
            mainHandler.post { texture.release() }
        }
    }
    val divisor = normalizeWallpaperDivisor(resolutionDivisor)

    val texture = surfaceTexture
    DisposableEffect(file, texture, resumed, paused) {
        if (!resumed || paused || texture == null) return@DisposableEffect onDispose {}
        surfaceTracker.workerStarted(texture)
        val player = SilentVideoWallpaperPlayer(
            file = file,
            surfaceTexture = texture,
            onFailure = { mainHandler.post { currentOnFailed() } },
            onExited = { surfaceTracker.workerExited(texture) },
        )
        try {
            player.start()
        } catch (error: Throwable) {
            surfaceTracker.workerExited(texture)
            throw error
        }
        onDispose { player.stop() }
    }

    // The native container is laid out at screen/divisor and given a hardware
    // layer, so HWUI must rasterize the TextureView at the reduced size even
    // with blur=0. Blur is applied to that container in reduced pixels, then
    // the Compose layer scales it uniformly back to the full screen. The
    // decoder keeps the original MediaFormat (no KEY_WIDTH/HEIGHT rewrite).
    BoxWithConstraints(modifier = modifier) {
        val layerWidth = maxWidth / divisor.toFloat()
        val layerHeight = maxHeight / divisor.toFloat()
        val parentWidthPx = with(LocalDensity.current) { maxWidth.toPx() }
        val parentHeightPx = with(LocalDensity.current) { maxHeight.toPx() }
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(layerWidth, layerHeight)
                .then(
                    if (divisor > 1) {
                        Modifier.graphicsLayer {
                            // Uniform centered scale keeps the reduced layer edge-to-edge without stretching.
                            val scale = wallpaperLayerScale(
                                parentWidthPx,
                                parentHeightPx,
                                size.width,
                                size.height,
                                divisor,
                            )
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = TransformOrigin.Center
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            AndroidView(
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        addView(
                            TextureView(ctx).apply {
                                isOpaque = true
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        surfaceTexture = st
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        if (surfaceTexture === st) surfaceTexture = null
                                        return surfaceTracker.onSurfaceDestroyed(st)
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            },
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                },
                update = { container ->
                    applyVideoWallpaperLayer(container, blurPercent, blurCache, divisor)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

internal data class VideoWallpaperLayerPlan(
    val blurRadiusPx: Float,
    val hardwareLayer: Boolean,
)

internal fun resolveVideoWallpaperLayerPlan(
    percent: Int,
    density: Float,
    resolutionDivisor: Int = 1,
): VideoWallpaperLayerPlan {
    val divisor = normalizeWallpaperDivisor(resolutionDivisor)
    val radiusDp = backgroundBlurRadiusDp(percent)
    val radiusPx = if (radiusDp <= 0f) 0f else radiusDp * density / divisor
    return VideoWallpaperLayerPlan(
        blurRadiusPx = radiusPx,
        hardwareLayer = divisor > 1 || radiusPx > 0f,
    )
}

internal class VideoWallpaperBlurCache {
    private var appliedContainer: Any? = null
    private var appliedPlan: VideoWallpaperLayerPlan? = null

    /** Returns the layer plan to apply, or null when [container] already has it. */
    fun planToApply(
        container: Any,
        percent: Int,
        density: Float,
        resolutionDivisor: Int = 1,
    ): VideoWallpaperLayerPlan? {
        val plan = resolveVideoWallpaperLayerPlan(percent, density, resolutionDivisor)
        if (container === appliedContainer && plan == appliedPlan) return null
        appliedContainer = container
        appliedPlan = plan
        return plan
    }
}

/**
 * Delays SurfaceTexture.release() when a worker still owns it. Returning false
 * from onSurfaceTextureDestroyed transfers release ownership to this tracker.
 */
internal class VideoWallpaperSurfaceTracker<T : Any>(
    private val releaseSurface: (T) -> Unit,
) {
    private class Entry {
        var workers = 0
        var destroyed = false
    }

    private val lock = Any()
    private val entries = HashMap<T, Entry>()

    fun workerStarted(surface: T) {
        synchronized(lock) {
            entries.getOrPut(surface) { Entry() }.workers++
        }
    }

    fun workerExited(surface: T) {
        var release = false
        synchronized(lock) {
            val entry = entries[surface] ?: return
            entry.workers--
            if (entry.workers <= 0) {
                entries.remove(surface)
                release = entry.destroyed
            }
        }
        if (release) releaseSurface(surface)
    }

    /** True when the framework can release immediately; false defers release until workers exit. */
    fun onSurfaceDestroyed(surface: T): Boolean {
        synchronized(lock) {
            val entry = entries[surface]
            if (entry != null && entry.workers > 0) {
                entry.destroyed = true
                return false
            }
            entries.remove(surface)
            return true
        }
    }
}

internal fun applyVideoWallpaperLayer(
    container: FrameLayout,
    percent: Int,
    cache: VideoWallpaperBlurCache,
    resolutionDivisor: Int = 1,
) {
    val plan = cache.planToApply(
        container,
        percent,
        container.resources.displayMetrics.density,
        resolutionDivisor,
    ) ?: return
    container.setLayerType(
        if (plan.hardwareLayer) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE,
        null,
    )
    val effect = if (plan.blurRadiusPx <= 0f) {
        null
    } else {
        RenderEffect.createBlurEffect(plan.blurRadiusPx, plan.blurRadiusPx, Shader.TileMode.CLAMP)
    }
    // RenderEffect + layer live on the native parent, never on TextureView.
    container.setRenderEffect(effect)
}

internal class WallpaperPlaybackClock {
    private var firstPtsUs = -1L
    private var baseNs = 0L

    fun reset() {
        firstPtsUs = -1L
        baseNs = 0L
    }

    /** Delay before rendering a frame with [ptsUs], measured from [nowNs]. */
    fun delayNanos(ptsUs: Long, nowNs: Long): Long {
        val pts = ptsUs.coerceAtLeast(0L)
        if (firstPtsUs < 0L) {
            firstPtsUs = pts
            baseNs = nowNs
            return 0L
        }
        val elapsedUs = (pts - firstPtsUs).coerceAtLeast(0L)
        val delayNs = elapsedUs * 1_000L - (nowNs - baseNs)
        return delayNs.coerceIn(0L, MAX_FRAME_DELAY_NS)
    }

    private companion object {
        const val MAX_FRAME_DELAY_NS = 10_000_000_000L
    }
}

/**
 * Decodes only the video track to a SurfaceTexture on a worker thread; no
 * AudioTrack, audio codec or audio focus is ever created. Pacing follows
 * presentation timestamps and the clip loops until stopped.
 */
private class SilentVideoWallpaperPlayer(
    private val file: File,
    private val surfaceTexture: SurfaceTexture,
    private val onFailure: () -> Unit,
    private val onExited: () -> Unit = {},
) {
    @Volatile
    private var running = true
    private var thread: Thread? = null

    fun start() {
        if (thread != null) return
        thread = Thread({
            try {
                runLoop()
            } finally {
                onExited()
            }
        }, "tv-wallpaper-video").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        val worker = thread
        thread = null
        worker?.interrupt()
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(400L) }
        }
    }

    private fun runLoop() {
        var failures = 0
        while (running) {
            var extractor: MediaExtractor? = null
            var codec: MediaCodec? = null
            var surface: Surface? = null
            try {
                val mediaExtractor = MediaExtractor()
                extractor = mediaExtractor
                mediaExtractor.setDataSource(file.absolutePath)
                var trackIndex = -1
                var format: MediaFormat? = null
                for (index in 0 until mediaExtractor.trackCount) {
                    val candidate = mediaExtractor.getTrackFormat(index)
                    val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (!mime.startsWith("video/")) continue
                    trackIndex = index
                    format = candidate
                    break
                }
                if (trackIndex < 0 || format == null) throw IOException("No video track")
                mediaExtractor.selectTrack(trackIndex)

                val width = format.getInteger(MediaFormat.KEY_WIDTH).coerceAtLeast(1)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT).coerceAtLeast(1)
                surfaceTexture.setDefaultBufferSize(width, height)
                val outputSurface = Surface(surfaceTexture)
                surface = outputSurface
                val mime = format.getString(MediaFormat.KEY_MIME)
                    ?: throw IOException("No video mime")
                val decoder = MediaCodec.createDecoderByType(mime)
                codec = decoder
                decoder.configure(format, outputSurface, null, 0)
                decoder.start()

                val bufferInfo = MediaCodec.BufferInfo()
                val clock = WallpaperPlaybackClock()
                while (running) {
                    var inputDone = false
                    var outputDone = false
                    clock.reset()
                    while (running && !outputDone) {
                        if (!inputDone) {
                            val inputIndex = decoder.dequeueInputBuffer(10_000L)
                            if (inputIndex >= 0) {
                                val inputBuffer = decoder.getInputBuffer(inputIndex)
                                if (inputBuffer == null) {
                                    decoder.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputDone = true
                                } else {
                                    val sampleSize = mediaExtractor.readSampleData(inputBuffer, 0)
                                    if (sampleSize < 0) {
                                        decoder.queueInputBuffer(
                                            inputIndex,
                                            0,
                                            0,
                                            0L,
                                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                        )
                                        inputDone = true
                                    } else {
                                        decoder.queueInputBuffer(
                                            inputIndex,
                                            0,
                                            sampleSize,
                                            mediaExtractor.sampleTime.coerceAtLeast(0L),
                                            mediaExtractor.sampleFlags,
                                        )
                                        mediaExtractor.advance()
                                    }
                                }
                            }
                        }

                        val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                        when {
                            outputIndex >= 0 -> {
                                val endOfStream =
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                // Some decoders flag the final picture itself as EOS.
                                outputDone = endOfStream
                                if (endOfStream && bufferInfo.size == 0) {
                                    decoder.releaseOutputBuffer(outputIndex, false)
                                } else {
                                    val waitNs = clock.delayNanos(
                                        bufferInfo.presentationTimeUs,
                                        System.nanoTime(),
                                    )
                                    if (waitNs > 0L) sleepNanos(waitNs)
                                    if (!running) {
                                        decoder.releaseOutputBuffer(outputIndex, false)
                                        break
                                    }
                                    decoder.releaseOutputBuffer(outputIndex, true)
                                }
                            }
                            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                            else -> Unit
                        }
                    }
                    if (!running || !outputDone) break
                    failures = 0
                    // Reuse the same decoder, surface and extractor for the next loop.
                    mediaExtractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    decoder.flush()
                    sleepNanos(REPLAY_DELAY_NS)
                }
            } catch (_: Throwable) {
                if (running) failures++
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
                runCatching { surface?.release() }
            }

            if (!running) break
            if (failures >= MAX_FAILURES) {
                onFailure()
                return
            }
            sleepNanos(FAILURE_RETRY_NS)
        }
    }

    private fun sleepNanos(waitNs: Long) {
        try {
            Thread.sleep(
                waitNs / 1_000_000L,
                (waitNs % 1_000_000L).toInt().coerceIn(0, 999_999),
            )
        } catch (_: InterruptedException) {
            // Stop flag is checked by the loop.
        }
    }

    private companion object {
        const val MAX_FAILURES = 3
        const val REPLAY_DELAY_NS = 24_000_000L
        const val FAILURE_RETRY_NS = 500_000_000L
    }
}
