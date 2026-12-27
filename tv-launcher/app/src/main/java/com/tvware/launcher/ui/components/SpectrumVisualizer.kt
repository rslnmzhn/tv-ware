package com.tvware.launcher.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tvware.launcher.data.SPECTRUM_BAR_COUNT
import com.tvware.launcher.data.SPECTRUM_DECAY
import com.tvware.launcher.data.fftToSpectrumBars
import com.tvware.launcher.data.nextSpectrumFrame
import com.tvware.launcher.ui.theme.LauncherColors

/**
 * Single output-mix capture shared by the music screen and the dream screensaver.
 * Multiple active visualizers subscribe to the same Visualizer instance, so there is
 * never more than one FFT capture and no duplicate/conflicting audio effect.
 */
internal object DreamSpectrumCapture {
    private val owners = LinkedHashSet<Any>()
    private var session: DreamSpectrumSession? = null
    private val _bars = mutableStateOf(FloatArray(SPECTRUM_BAR_COUNT))
    val bars: State<FloatArray> get() = _bars
    private val _available = mutableStateOf(false)
    val available: State<Boolean> get() = _available

    fun acquire(owner: Any, context: Context) {
        if (!owners.add(owner)) return
        if (owners.size == 1) start(context.applicationContext)
    }

    fun release(owner: Any) {
        if (!owners.remove(owner)) return
        if (owners.isEmpty()) stop()
    }

    private fun start(appContext: Context) {
        _available.value = false
        _bars.value = FloatArray(SPECTRUM_BAR_COUNT)
        val newSession = DreamSpectrumSession(
            appContext = appContext,
            onBars = { _bars.value = it },
            onAvailable = { _available.value = true },
            onUnavailable = { _available.value = false },
        )
        session = newSession
        newSession.start()
    }

    private fun stop() {
        session?.stop()
        session = null
        _bars.value = FloatArray(SPECTRUM_BAR_COUNT)
        _available.value = false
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
    val available by DreamSpectrumCapture.available
    if (!available) return
    val currentBars by DreamSpectrumCapture.bars
    Canvas(modifier = modifier) {
        if (currentBars.isEmpty() || size.width <= 0f || size.height <= 0f) return@Canvas
        val slotWidth = size.width / currentBars.size
        val barWidth = slotWidth * 0.62f
        val corner = CornerRadius(barWidth / 2f, barWidth / 2f)
        val brush = Brush.verticalGradient(
            colors = listOf(
                LauncherColors.TextPrimary.copy(alpha = 0.95f),
                LauncherColors.Accent.copy(alpha = 0.9f),
            ),
            startY = 0f,
            endY = size.height,
        )
        currentBars.forEachIndexed { index, value ->
            val level = value.coerceIn(0f, 1f)
            if (level <= 0.002f) return@forEachIndexed
            val height = level * size.height
            val left = index * slotWidth + (slotWidth - barWidth) / 2f
            drawRoundRect(
                brush = brush,
                topLeft = Offset(left, size.height - height),
                size = Size(barWidth, height),
                cornerRadius = corner,
            )
        }
    }
}

/**
 * Captures only the system output mix FFT while the music screen or dream is active.
 * No microphone recording, waveform, raw audio, or FFT bytes are stored or transmitted.
 */
private class DreamSpectrumSession(
    private val appContext: Context,
    private val onBars: (FloatArray) -> Unit,
    private val onAvailable: () -> Unit,
    private val onUnavailable: () -> Unit,
) : Visualizer.OnDataCaptureListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var smoothed = FloatArray(SPECTRUM_BAR_COUNT)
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
            captureRate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(1)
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
        val target = fftToSpectrumBars(fft, SPECTRUM_BAR_COUNT, samplingRate)
        if (!signalLogged) {
            val nonZero = target.count { it > 0.001f }
            if (nonZero > 0) {
                signalLogged = true
                val peak = ((target.maxOrNull() ?: 0f) * 100f).toInt() / 100f
                Log.i(TAG, "FFT signal detected: bars=$nonZero/${SPECTRUM_BAR_COUNT} peak=$peak")
            }
        }
        val frame = synchronized(lock) {
            smoothed = nextSpectrumFrame(smoothed, target, SPECTRUM_DECAY)
            smoothed.copyOf()
        }
        mainHandler.post { if (!stopped) onBars(frame) }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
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
