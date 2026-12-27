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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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
    private var session: DreamSpectrumSession? = null
    private var choreographer: Choreographer? = null
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    @Volatile
    private var available = false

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
        frameTick.intValue++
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
        frameTick.intValue++
    }

    fun draw(scope: DrawScope) {
        if (!available) return
        val columns = SPECTRUM_BAR_COUNT
        val levels = SPECTRUM_SEGMENT_LEVELS
        if (scope.size.width <= 0f || scope.size.height <= 0f) return
        val unitsX = columns + (columns - 1) * GAP_RATIO
        val unitsY = levels + (levels - 1) * GAP_RATIO
        val unit = min(scope.size.width / unitsX, scope.size.height / unitsY)
        if (unit <= 0f) return
        val gap = unit * GAP_RATIO
        val segment = unit - gap
        val totalWidth = columns * unit - gap
        val totalHeight = levels * unit - gap
        val originX = (scope.size.width - totalWidth) * 0.5f
        val originY = scope.size.height - totalHeight
        for (column in 0 until columns) {
            val lit = spectrumLitSegments(currentBars[column], levels)
            if (lit <= 0) continue
            val x = originX + column * unit
            for (segmentIndex in 0 until lit) {
                val bottom = originY + totalHeight - segmentIndex * unit
                val top = bottom - segment
                scope.drawRect(
                    color = Color.White,
                    topLeft = Offset(x, top),
                    size = Size(segment, segment),
                )
            }
        }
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
    }
}
