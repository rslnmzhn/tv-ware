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

@Composable
internal fun SpectrumVisualizer(
    active: Boolean,
    modifier: Modifier = Modifier,
    barCount: Int = SPECTRUM_BAR_COUNT,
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
    var bars by remember { mutableStateOf(FloatArray(barCount)) }
    var available by remember { mutableStateOf(false) }
    DisposableEffect(capturing, barCount) {
        bars = FloatArray(barCount)
        available = false
        if (!capturing) return@DisposableEffect onDispose {}
        val session = DreamSpectrumSession(
            context = context,
            barCount = barCount,
            onBars = { bars = it },
            onAvailable = { available = true },
        )
        session.start()
        onDispose {
            session.stop()
            bars = FloatArray(barCount)
            available = false
        }
    }

    if (!capturing || !available) return
    val currentBars = bars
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
 * Captures only the system output mix FFT while the dream shows active music.
 * No waveform, raw audio, or FFT bytes are stored or transmitted.
 */
private class DreamSpectrumSession(
    context: Context,
    private val barCount: Int,
    private val onBars: (FloatArray) -> Unit,
    private val onAvailable: () -> Unit,
) : Visualizer.OnDataCaptureListener {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var smoothed = FloatArray(barCount)
    private var visualizer: Visualizer? = null
    private var captureRate = 1_000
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
            if (!stopped) onAvailable()
        } catch (t: Throwable) {
            Log.w(TAG, "Output-mix visualizer unavailable: ${t.javaClass.simpleName}: ${t.message}")
            stop()
        }
    }

    override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

    override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
        if (stopped || fft == null) return
        val target = fftToSpectrumBars(fft, barCount, samplingRate)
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
        }
    }

    private companion object {
        const val TAG = "DreamSpectrum"
    }
}
