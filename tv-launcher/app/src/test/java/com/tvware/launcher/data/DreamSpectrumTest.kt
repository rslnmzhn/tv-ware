package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.roundToInt

class DreamSpectrumTest {
    private val captureSize = 1024
    private val sampleRateMilliHz = 44_100_000
    private val sampleRateHz = 44_100f

    @Test
    fun silentOrInvalidFftProducesZeroBars() {
        assertTrue(fftToSpectrumBars(ByteArray(captureSize), 32, sampleRateMilliHz).all { it == 0f })
        assertTrue(fftToSpectrumBars(ByteArray(0), 32, sampleRateMilliHz).all { it == 0f })
        assertTrue(fftToSpectrumBars(ByteArray(captureSize), 0, sampleRateMilliHz).isEmpty())
        assertTrue(fftToSpectrumBars(ByteArray(captureSize), 32, 0).all { it == 0f })
    }

    @Test
    fun dcAndNyquistBytesAreIgnored() {
        val fft = ByteArray(captureSize)
        fft[0] = 127
        fft[1] = 127
        assertTrue(fftToSpectrumBars(fft, 32, sampleRateMilliHz).all { it == 0f })
    }

    @Test
    fun toneLightsTheBarCoveringItsFrequency() {
        val barCount = 48
        val toneHz = 1000f
        val fft = ByteArray(captureSize)
        val bin = (toneHz * captureSize / sampleRateHz).roundToInt()
        fft[bin * 2] = 100
        fft[bin * 2 + 1] = 0
        val bars = fftToSpectrumBars(fft, barCount, sampleRateMilliHz)
        val expectedBar = (
            ln(toneHz / SPECTRUM_MIN_FREQ_HZ) /
                ln(SPECTRUM_MAX_FREQ_HZ / SPECTRUM_MIN_FREQ_HZ) * barCount
            ).toInt().coerceIn(0, barCount - 1)
        assertEquals(barCount, bars.size)
        assertTrue(bars[expectedBar] > 0.7f)
        assertEquals(bars.maxOrNull(), bars[expectedBar])
        assertEquals(1, bars.count { it > 0f })
    }

    @Test
    fun higherToneMapsToHigherBar() {
        fun barFor(toneHz: Float): Int {
            val fft = ByteArray(captureSize)
            val bin = (toneHz * captureSize / sampleRateHz).roundToInt()
            fft[bin * 2] = 90
            val bars = fftToSpectrumBars(fft, 48, sampleRateMilliHz)
            return bars.indexOfFirst { it > 0f }
        }
        val low = barFor(200f)
        val high = barFor(4000f)
        assertTrue(low in 0 until 48)
        assertTrue(high in 0 until 48)
        assertTrue(high > low)
    }

    @Test
    fun magnitudeIsClampedToUnitRange() {
        val fft = ByteArray(captureSize)
        for (i in 2 until captureSize) fft[i] = Byte.MIN_VALUE
        val bars = fftToSpectrumBars(fft, 16, sampleRateMilliHz)
        assertTrue(bars.all { it in 0f..1f })
        assertTrue(bars.any { it == 1f })
    }

    @Test
    fun frameSmoothingRisesInstantlyAndDecaysGradually() {
        val frame = nextSpectrumFrame(
            previous = floatArrayOf(0f, 0.5f, 0f),
            target = floatArrayOf(1f, 0f, 0.2f),
            falloff = 0.8f,
        )
        assertEquals(1f, frame[0], 0.0001f)
        assertEquals(0.4f, frame[1], 0.0001f)
        assertEquals(0.2f, frame[2], 0.0001f)
        val silent = nextSpectrumFrame(frame, floatArrayOf(0f, 0f, 0f), falloff = 0.8f)
        assertEquals(0.8f, silent[0], 0.0001f)
        assertEquals(0.32f, silent[1], 0.0001f)
        assertEquals(0.16f, silent[2], 0.0001f)
    }
}
