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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tvware.launcher.data.backgroundBlurRadiusDp
import java.io.File
import java.io.IOException

/** True while the root video host owns the background, so screens draw no opaque fallback. */
val LocalVideoWallpaperActive = staticCompositionLocalOf { false }

@Composable
internal fun WallpaperVideoHost(
    file: File,
    blurPercent: Int,
    modifier: Modifier = Modifier,
    onFailed: () -> Unit = {},
) {
    val context = LocalContext.current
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

    val texture = surfaceTexture
    DisposableEffect(file, texture, resumed) {
        if (!resumed || texture == null) return@DisposableEffect onDispose {}
        val player = SilentVideoWallpaperPlayer(
            file = file,
            surfaceTexture = texture,
            onFailure = { mainHandler.post { currentOnFailed() } },
        )
        player.start()
        onDispose { player.stop() }
    }

    AndroidView(
        factory = {
            TextureView(context).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        surfaceTexture = st
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        if (surfaceTexture === st) surfaceTexture = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        update = { view -> applyVideoWallpaperBlur(view, blurPercent) },
        modifier = modifier,
    )
}

internal fun applyVideoWallpaperBlur(view: TextureView, percent: Int) {
    val radiusDp = backgroundBlurRadiusDp(percent)
    if (radiusDp <= 0f) {
        view.setRenderEffect(null)
        return
    }
    val radiusPx = radiusDp * view.resources.displayMetrics.density
    val effect = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
    view.setRenderEffect(effect)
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
) {
    @Volatile
    private var running = true
    private var thread: Thread? = null

    fun start() {
        if (thread != null) return
        thread = Thread(::runLoop, "tv-wallpaper-video").apply {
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
            var playedToEnd = false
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
                var inputDone = false
                var outputDone = false
                var firstPtsUs = -1L
                var baseNs = 0L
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
                            if (endOfStream) {
                                decoder.releaseOutputBuffer(outputIndex, false)
                                outputDone = true
                            } else {
                                val ptsUs = bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                if (firstPtsUs < 0L) {
                                    firstPtsUs = ptsUs
                                    baseNs = System.nanoTime()
                                }
                                val targetNs = baseNs + (ptsUs - firstPtsUs).coerceAtLeast(0L) * 1_000L
                                val waitNs = (targetNs - System.nanoTime()).coerceAtMost(10_000_000_000L)
                                if (waitNs > 0L) {
                                    try {
                                        Thread.sleep(
                                            waitNs / 1_000_000L,
                                            (waitNs % 1_000_000L).toInt().coerceIn(0, 999_999),
                                        )
                                    } catch (_: InterruptedException) {
                                        // Stop flag is checked below.
                                    }
                                }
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
                playedToEnd = outputDone && running
            } catch (_: Throwable) {
                if (running) failures++
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
                runCatching { surface?.release() }
            }

            if (!running) break
            if (playedToEnd) {
                failures = 0
                Thread.sleep(24L)
            } else {
                failures++
                if (failures >= MAX_FAILURES) {
                    onFailure()
                    return
                }
                Thread.sleep(500L)
            }
        }
    }

    private companion object {
        const val MAX_FAILURES = 3
    }
}
