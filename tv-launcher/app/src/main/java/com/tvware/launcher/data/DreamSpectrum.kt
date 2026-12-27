package com.tvware.launcher.data

import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val SPECTRUM_BAR_COUNT = 48
internal const val SPECTRUM_MIN_FREQ_HZ = 40f
internal const val SPECTRUM_MAX_FREQ_HZ = 16_000f
internal const val SPECTRUM_DECAY = 0.78f

internal fun shouldShowDreamSpectrum(media: MediaSessionInfo?): Boolean =
    media?.isPlaying == true

/**
 * Maps the 8-bit complex FFT from android.media.audiofx.Visualizer (capture size n)
 * to logarithmically spaced magnitude bars in 0..1.
 */
internal fun fftToSpectrumBars(
    fft: ByteArray,
    barCount: Int = SPECTRUM_BAR_COUNT,
    samplingRateMilliHz: Int = 44_100_000,
    minFreqHz: Float = SPECTRUM_MIN_FREQ_HZ,
    maxFreqHz: Float = SPECTRUM_MAX_FREQ_HZ,
): FloatArray {
    if (barCount <= 0) return FloatArray(0)
    val bars = FloatArray(barCount)
    val n = fft.size
    if (n < 4 || samplingRateMilliHz <= 0) return bars
    val sampleRateHz = samplingRateMilliHz / 1000f
    val maxBin = n / 2 - 1
    val high = maxFreqHz.coerceAtMost(sampleRateHz / 2f)
    if (high <= 0f) return bars
    val low = minFreqHz.coerceIn(1f, high)
    val ratio = high / low
    for (bar in 0 until barCount) {
        val startFreq = low * ratio.pow(bar.toFloat() / barCount)
        val endFreq = low * ratio.pow((bar + 1).toFloat() / barCount)
        val startBin = (startFreq * n / sampleRateHz).roundToInt().coerceIn(1, maxBin)
        val endBin = (endFreq * n / sampleRateHz).roundToInt().coerceIn(startBin, maxBin)
        var peak = 0f
        for (bin in startBin..endBin) {
            // FFT layout: bytes 0/1 are DC/Nyquist; complex bins k start at 2k.
            val real = fft[bin * 2].toFloat()
            val imag = fft[bin * 2 + 1].toFloat()
            val magnitude = (hypot(real, imag) / 128f).coerceIn(0f, 1f)
            if (magnitude > peak) peak = magnitude
        }
        bars[bar] = peak
    }
    return bars
}

internal fun nextSpectrumFrame(
    previous: FloatArray,
    target: FloatArray,
    falloff: Float = SPECTRUM_DECAY,
): FloatArray = FloatArray(target.size) { index ->
    val decayed = previous.getOrElse(index) { 0f }.coerceIn(0f, 1f) * falloff.coerceIn(0f, 1f)
    maxOf(target[index].coerceIn(0f, 1f), decayed)
}
