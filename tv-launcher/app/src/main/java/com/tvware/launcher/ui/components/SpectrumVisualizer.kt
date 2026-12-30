package com.tvware.launcher.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.util.Log
import android.view.Choreographer
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tvware.launcher.data.SPECTRUM_ATTACK_TAU_SECONDS
import com.tvware.launcher.data.SPECTRUM_BAR_COUNT
import com.tvware.launcher.data.SPECTRUM_RELEASE_TAU_SECONDS
import com.tvware.launcher.data.SPECTRUM_SEGMENT_LEVELS
import com.tvware.launcher.data.advanceSpectrumBar
import com.tvware.launcher.data.fillSpectrumBars
import com.tvware.launcher.data.hasSpectrumVisualChanged
import com.tvware.launcher.data.spectrumLitSegments
import com.tvware.launcher.data.spectrumSmoothingAlpha
import kotlin.math.min

/**
 * One output-mix capture and one vsync render loop shared by the music screen and dream.
 * FFT frames only update the target; smoothing runs per Choreographer frame, and Canvas
 * observes frameTick in its draw lambda so only the spectrum layer invalidates.
 */
internal object DreamSpectrumCapture {
    private const val GAP_RATIO = 0.22f
    private val owners = LinkedHashSet<Any>()
    private val targetLock = Any()
    private val targetBars = FloatArray(SPECTRUM_BAR_COUNT)
    private val currentBars = FloatArray(SPECTRUM_BAR_COUNT)
    private val shownLit = FloatArray(SPECTRUM_BAR_COUNT) { -1f }
    private var session: DreamSpectrumSession? = null
    private var choreographer: Choreographer? = null
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    @Volatile
    private var available = false

    // Cached per-size column geometry and reusable batched path; rebuilt only on resize.
    private var cachedWidth = -1f
    private var cachedHeight = -1f
    private var columnCount = 0
    private var segment = 0f
    private var horizontalGap = 0f
    private var verticalGap = 0f
    private var columnLower = IntArray(0)
    private var columnFraction = FloatArray(0)
    private var columnX = FloatArray(0)
    private val segmentPath = Path()

    /** Read only inside Canvas draw lambdas; changes invalidate draw without recomposition. */
    val frameTick = mutableIntStateOf(0)

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onFrame(frameTimeNanos)
    }

    fun acquire(owner: Any, context: Context) {
        if (!owners.add(owner)) return
        if (owners.size == 1) start(context.applicationContext)
    }

    fun release(owner: Any) {
        if (!owners.remove(owner)) return
        if (owners.isEmpty()) stop()
    }

    private fun start(appContext: Context) {
        available = false
        targetBars.fill(0f)
        currentBars.fill(0f)
        shownLit.fill(-1f)
        lastFrameNanos = 0L
        frameScheduled = false
        val newSession = DreamSpectrumSession(
            appContext = appContext,
            onFftTarget = { bars -> publishTarget(bars) },
            onAvailable = { onSessionAvailable() },
            onUnavailable = { available = false },
        )
        session = newSession
        newSession.start()
    }

    private fun onSessionAvailable() {
        if (owners.isEmpty()) return
        available = true
        shownLit.fill(-1f)
        choreographer = Choreographer.getInstance()
        lastFrameNanos = 0L
        scheduleFrame()
    }

    private fun publishTarget(bars: FloatArray) {
        synchronized(targetLock) {
            System.arraycopy(bars, 0, targetBars, 0, min(bars.size, targetBars.size))
        }
    }

    private fun scheduleFrame() {
        if (frameScheduled || owners.isEmpty() || !available) return
        val c = choreographer ?: return
        frameScheduled = true
        c.postFrameCallback(frameCallback)
    }

    private fun onFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (owners.isEmpty() || !available) return
        val dtSeconds = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.050f)
        }
        lastFrameNanos = frameTimeNanos
        val attackAlpha = spectrumSmoothingAlpha(dtSeconds, SPECTRUM_ATTACK_TAU_SECONDS)
        val releaseAlpha = spectrumSmoothingAlpha(dtSeconds, SPECTRUM_RELEASE_TAU_SECONDS)
        synchronized(targetLock) {
            for (index in 0 until SPECTRUM_BAR_COUNT) {
                val value = advanceSpectrumBar(
                    current = currentBars[index],
                    target = targetBars[index],
                    attackAlpha = attackAlpha,
                    releaseAlpha = releaseAlpha,
                )
                currentBars[index] = if (value < 0.001f) 0f else value
            }
        }
        if (available && hasSpectrumVisualChanged(currentBars, shownLit)) {
            frameTick.intValue++
        }
        scheduleFrame()
    }

    private fun stop() {
        available = false
        choreographer?.removeFrameCallback(frameCallback)
        choreographer = null
        frameScheduled = false
        lastFrameNanos = 0L
        session?.stop()
        session = null
        targetBars.fill(0f)
        currentBars.fill(0f)
        shownLit.fill(-1f)
        frameTick.intValue++
    }

    private fun updateGeometry(width: Float, height: Float) {
        val levels = SPECTRUM_SEGMENT_LEVELS
        // 16 square rows fill the height exactly; columns fill the full width edge to edge.
        val unit = height / (levels - GAP_RATIO)
        segment = unit * (1f - GAP_RATIO)
        verticalGap = unit * GAP_RATIO
        val columns = ((width + verticalGap) / (segment + verticalGap)).toInt().coerceAtLeast(1)
        columnCount = columns
        horizontalGap = if (columns > 1) {
            ((width - columns * segment) / (columns - 1)).coerceAtLeast(0f)
        } else {
            0f
        }
        if (columnLower.size < columns) {
            columnLower = IntArray(columns)
            columnFraction = FloatArray(columns)
            columnX = FloatArray(columns)
        }
        val maxIndex = SPECTRUM_BAR_COUNT - 1
        val positionScale = if (columns > 1) maxIndex.toFloat() / (columns - 1) else 0f
        for (column in 0 until columns) {
            val position = column * positionScale
            val lower = position.toInt()
            if (lower >= maxIndex) {
                columnLower[column] = maxIndex
                columnFraction[column] = 0f
            } else {
                columnLower[column] = lower
                columnFraction[column] = position - lower
            }
            columnX[column] = column * (segment + horizontalGap)
        }
        cachedWidth = width
        cachedHeight = height
    }

    fun draw(scope: DrawScope) {
        if (!available) return
        val levels = SPECTRUM_SEGMENT_LEVELS
        val width = scope.size.width
        val height = scope.size.height
        if (width <= 0f || height <= 0f) return
        if (width != cachedWidth || height != cachedHeight) updateGeometry(width, height)
        if (segment <= 0f || columnCount <= 0) return
        val maxIndex = SPECTRUM_BAR_COUNT - 1
        val step = segment + verticalGap
        val path = segmentPath.asAndroidPath()
        path.rewind()
        for (column in 0 until columnCount) {
            // Stretch/interpolate the 48 real FFT bars across all columns, low to high,
            // without mirroring or repeating any band.
            val lower = columnLower[column]
            val level = if (lower >= maxIndex) {
                currentBars[maxIndex]
            } else {
                val a = currentBars[lower]
                val b = currentBars[lower + 1]
                a + (b - a) * columnFraction[column]
            }
            val lit = spectrumLitSegments(level, levels)
            if (lit <= 0) continue
            val x = columnX[column]
            val right = x + segment
            for (segmentIndex in 0 until lit) {
                val bottom = height - segmentIndex * step
                path.addRect(x, bottom - segment, right, bottom, android.graphics.Path.Direction.CW)
            }
        }
        scope.drawPath(segmentPath, Color.White)
    }
}

@Composable
internal fun SpectrumVisualizer(
    active: Boolean,
    modifier: Modifier = Modifier,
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

    val capturing = active && resumed
    val owner = remember { Any() }
    DisposableEffect(capturing) {
        if (capturing) DreamSpectrumCapture.acquire(owner, context)
        onDispose { DreamSpectrumCapture.release(owner) }
    }

    if (!capturing) return
    Canvas(modifier = modifier) {
        // Snapshot read in draw phase: each vsync invalidates only this Canvas draw.
        if (DreamSpectrumCapture.frameTick.intValue >= 0) {
            DreamSpectrumCapture.draw(this)
        }
    }
}

/**
 * Captures only the system output mix FFT while active. No microphone recording,
 * waveform, raw audio, or FFT bytes are stored or transmitted.
 */
private class DreamSpectrumSession(
    private val appContext: Context,
    private val onFftTarget: (FloatArray) -> Unit,
    private val onAvailable: () -> Unit,
    private val onUnavailable: () -> Unit,
) : Visualizer.OnDataCaptureListener {
    private val fftBars = FloatArray(SPECTRUM_BAR_COUNT)
    private val levelHistogram = IntArray(SPECTRUM_SEGMENT_LEVELS + 1)
    private var fftFrames = 0
    private var maxLitSegments = 0
    private var visualizer: Visualizer? = null
    private var captureRate = 1_000
    @Volatile
    private var signalLogged = false
    @Volatile
    private var stopped = false

    fun start() {
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "Output-mix visualizer skipped: RECORD_AUDIO not granted")
            return
        }
        try {
            val v = Visualizer(0)
            visualizer = v
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = 1024.coerceIn(range[0], range[1])
            check(v.setCaptureSize(captureSize) == Visualizer.SUCCESS) { "setCaptureSize failed" }
            v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED)
            val maxRate = Visualizer.getMaxCaptureRate()
            captureRate = if (maxRate > 0) maxRate else 10_000
            check(v.setDataCaptureListener(this, captureRate, false, true) == Visualizer.SUCCESS) {
                "setDataCaptureListener failed"
            }
            check(v.setEnabled(true) == Visualizer.SUCCESS) { "setEnabled failed" }
            if (!stopped) {
                Log.i(TAG, "Output-mix capture started: session=0 size=$captureSize rate=${captureRate}mHz")
                onAvailable()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Output-mix visualizer unavailable: ${t.javaClass.simpleName}: ${t.message}")
            stop()
            onUnavailable()
        }
    }

    override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

    override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
        if (stopped || fft == null) return
        fillSpectrumBars(fft, fftBars, samplingRate)
        if (!signalLogged) {
            var nonZero = 0
            var peak = 0f
            for (bar in fftBars) {
                if (bar > 0.001f) nonZero++
                if (bar > peak) peak = bar
            }
            if (nonZero > 0) {
                signalLogged = true
                val roundedPeak = (peak * 100f).toInt() / 100f
                Log.i(TAG, "FFT signal detected: bars=$nonZero/${SPECTRUM_BAR_COUNT} peak=$roundedPeak")
            }
        }
        if (fftFrames < LEVEL_LOG_FRAMES) {
            for (bar in fftBars) {
                val lit = spectrumLitSegments(bar)
                levelHistogram[lit]++
                if (lit > maxLitSegments) maxLitSegments = lit
            }
            fftFrames++
            if (fftFrames == LEVEL_LOG_FRAMES) {
                val total = LEVEL_LOG_FRAMES * SPECTRUM_BAR_COUNT
                var acc = 0
                var median = 0
                var aboveFive = 0
                for (segments in 0..SPECTRUM_SEGMENT_LEVELS) {
                    acc += levelHistogram[segments]
                    if (median == 0 && acc * 2 >= total) median = segments
                    if (segments > 5) aboveFive += levelHistogram[segments]
                }
                Log.i(
                    TAG,
                    "FFT levels: frames=$fftFrames medianSegments=$median maxSegments=$maxLitSegments " +
                        "above5=${aboveFive * 100 / total}% histogram=${levelHistogram.joinToString(",")}",
                )
            }
        }
        onFftTarget(fftBars)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val v = visualizer
        visualizer = null
        if (v != null) {
            runCatching { v.setDataCaptureListener(null, captureRate, false, false) }
            runCatching { v.setEnabled(false) }
            runCatching { v.release() }
            Log.i(TAG, "Output-mix capture released")
        }
    }

    private companion object {
        const val TAG = "DreamSpectrum"
        const val LEVEL_LOG_FRAMES = 100
    }
}
