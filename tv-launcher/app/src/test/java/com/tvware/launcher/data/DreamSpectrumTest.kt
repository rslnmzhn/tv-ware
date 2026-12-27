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
    fun timeBasedSmoothingAttacksFasterThanItReleases() {
        val frameDt = 1f / 60f
        val attack = spectrumSmoothingAlpha(frameDt, SPECTRUM_ATTACK_TAU_SECONDS)
        val release = spectrumSmoothingAlpha(frameDt, SPECTRUM_RELEASE_TAU_SECONDS)
        assertTrue(attack > release)
        assertTrue(attack in 0.2f..0.6f)
        assertTrue(release in 0.02f..0.2f)
        assertEquals(0f, spectrumSmoothingAlpha(-1f, 0.1f), 0.0001f)

        var rising = 0f
        var falling = 1f
        repeat(10) {
            rising = advanceSpectrumBar(rising, 1f, attack, release)
            falling = advanceSpectrumBar(falling, 0f, attack, release)
        }
        assertTrue(rising > 0.9f)
        assertTrue(falling in 0.3f..0.9f)
        assertTrue(rising > 1f - falling)

        var settled = 0f
        repeat(120) { settled = advanceSpectrumBar(settled, 0.8f, attack, release) }
        assertEquals(0.8f, settled, 0.01f)
        assertEquals(1f, advanceSpectrumBar(1f, 2f, 1f, 1f), 0.0001f)
        assertEquals(0f, advanceSpectrumBar(0f, -1f, 1f, 1f), 0.0001f)
    }

    @Test
    fun litSegmentsAreWholeCountsWithoutEmptyBlocks() {
        assertEquals(0, spectrumLitSegments(0f))
        assertEquals(0, spectrumLitSegments(-0.5f))
        assertEquals(0, spectrumLitSegments(0.19f, 5))
        assertEquals(1, spectrumLitSegments(0.2f, 5))
        assertEquals(3, spectrumLitSegments(0.65f, 5))
        assertEquals(5, spectrumLitSegments(1f, 5))
        assertEquals(5, spectrumLitSegments(1.5f, 5))
        assertEquals(0, spectrumLitSegments(0.9f, 0))
        var previous = 0
        for (step in 0..100) {
            val lit = spectrumLitSegments(step / 100f, SPECTRUM_SEGMENT_LEVELS)
            assertTrue(lit in previous..SPECTRUM_SEGMENT_LEVELS)
            previous = lit
        }
        assertEquals(SPECTRUM_SEGMENT_LEVELS, previous)
    }

    @Test
    fun fillSpectrumBarsReusesOutputBuffer() {
        val out = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        fillSpectrumBars(ByteArray(0), out)
        assertTrue(out.all { it == 0f })
        val fft = ByteArray(captureSize)
        val bin = (1000f * captureSize / sampleRateHz).roundToInt()
        fft[bin * 2] = 100
        fillSpectrumBars(fft, out, sampleRateMilliHz)
        assertTrue(out.any { it > 0.7f })
        assertTrue(out.all { it in 0f..1f })
    }
}
