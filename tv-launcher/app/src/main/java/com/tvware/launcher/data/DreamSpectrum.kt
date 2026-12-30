package com.tvware.launcher.data

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val SPECTRUM_BAR_COUNT = 48
internal const val SPECTRUM_MIN_FREQ_HZ = 40f
internal const val SPECTRUM_MAX_FREQ_HZ = 8_000f
internal const val SPECTRUM_SEGMENT_LEVELS = 16
internal const val SPECTRUM_ATTACK_TAU_SECONDS = 0.030f
internal const val SPECTRUM_RELEASE_TAU_SECONDS = 0.200f
internal const val SPECTRUM_GAMMA = 1.18f
private const val FFT_MAX_MAGNITUDE = 181f // hypot(-128, -128)

internal fun shouldShowDreamSpectrum(media: MediaSessionInfo?): Boolean =
    media?.isPlaying == true

/**
 * Maps a raw 8-bit complex bin to a 0..1 visual level. Values are normalized against
 * the full 8-bit complex range (not clamped at 128) and shaped with a gamma curve so
 * ordinary levels stay below the ceiling and leave headroom for strong peaks.
 */
internal fun shapeSpectrumLevel(rawNormalized: Float): Float =
    rawNormalized.coerceIn(0f, 1f).pow(SPECTRUM_GAMMA)

/**
 * Maps the 8-bit complex FFT from android.media.audiofx.Visualizer (capture size n)
 * to logarithmically spaced magnitude bars in 0..1. Allocates the output array.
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
    fillSpectrumBars(fft, bars, samplingRateMilliHz, minFreqHz, maxFreqHz)
    return bars
}

/**
 * Allocation-free variant used on the capture callback: fills [out] with real FFT magnitudes.
 */
internal fun fillSpectrumBars(
    fft: ByteArray,
    out: FloatArray,
    samplingRateMilliHz: Int = 44_100_000,
    minFreqHz: Float = SPECTRUM_MIN_FREQ_HZ,
    maxFreqHz: Float = SPECTRUM_MAX_FREQ_HZ,
) {
    val barCount = out.size
    if (barCount == 0) return
    for (index in 0 until barCount) out[index] = 0f
    val n = fft.size
    if (n < 4 || samplingRateMilliHz <= 0) return
    val sampleRateHz = samplingRateMilliHz / 1000f
    val maxBin = n / 2 - 1
    val high = maxFreqHz.coerceAtMost(sampleRateHz / 2f)
    if (high <= 0f) return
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
            val magnitude = hypot(real, imag) / FFT_MAX_MAGNITUDE
            val level = shapeSpectrumLevel(magnitude)
            if (level > peak) peak = level
        }
        out[bar] = peak
    }
}

internal fun spectrumSmoothingAlpha(dtSeconds: Float, tauSeconds: Float): Float =
    1f - exp(-dtSeconds.coerceAtLeast(0f) / tauSeconds.coerceAtLeast(0.001f))

internal fun advanceSpectrumBar(
    current: Float,
    target: Float,
    attackAlpha: Float,
    releaseAlpha: Float,
): Float {
    val cur = current.coerceIn(0f, 1f)
    val tgt = target.coerceIn(0f, 1f)
    val alpha = (if (tgt > cur) attackAlpha else releaseAlpha).coerceIn(0f, 1f)
    return (cur + (tgt - cur) * alpha).coerceIn(0f, 1f)
}

/** Number of full square segments lit for a 0..1 level; empty segments are not drawn. */
internal fun spectrumLitSegments(level: Float, levels: Int = SPECTRUM_SEGMENT_LEVELS): Int {
    if (levels <= 0 || level <= 0f) return 0
    return (level.coerceIn(0f, 1f) * levels).roundToInt().coerceIn(0, levels)
}

/**
 * Compare unrounded levels: interpolation can light an intermediate column even when
 * both endpoint bars still round to their previous segment counts.
 */
internal fun hasSpectrumVisualChanged(
    bars: FloatArray,
    shownLit: FloatArray,
): Boolean {
    var changed = false
    for (index in bars.indices) {
        val lit = bars[index]
        if (shownLit[index] != lit) {
            shownLit[index] = lit
            changed = true
        }
    }
    return changed
}
