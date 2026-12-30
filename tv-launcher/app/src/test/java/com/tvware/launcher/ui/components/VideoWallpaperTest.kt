package com.tvware.launcher.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoWallpaperTest {

    @Test
    fun playbackClockUsesFirstFrameAsReference() {
        val clock = WallpaperPlaybackClock()
        assertEquals(0L, clock.delayNanos(1_000_000L, 5_000_000L))
        assertEquals(39_000_000L, clock.delayNanos(1_040_000L, 6_000_000L))
    }

    @Test
    fun playbackClockDoesNotWaitForEarlierOrNegativePts() {
        val clock = WallpaperPlaybackClock()
        assertEquals(0L, clock.delayNanos(-5_000L, 100L))
        assertEquals(0L, clock.delayNanos(0L, 500L))
        assertEquals(0L, clock.delayNanos(-5_000L, 500L))
    }

    @Test
    fun playbackClockClampsLongGaps() {
        val clock = WallpaperPlaybackClock()
        clock.delayNanos(0L, 0L)
        assertEquals(10_000_000_000L, clock.delayNanos(20_000_000L, 0L))
    }

    @Test
    fun playbackClockResetStartsNextLoopFromFirstFrame() {
        val clock = WallpaperPlaybackClock()
        clock.delayNanos(1_000_000L, 0L)
        clock.reset()
        assertEquals(0L, clock.delayNanos(2_000_000L, 0L))
        assertEquals(499_000_000L, clock.delayNanos(2_500_000L, 1_000_000L))
    }

    @Test
    fun blurCacheSkipsRepeatedRadius() {
        val cache = VideoWallpaperBlurCache()
        assertEquals(48f, cache.radiusPxToApply(50, 2f)!!, 0.001f)
        assertNull(cache.radiusPxToApply(50, 2f))
        assertEquals(96f, cache.radiusPxToApply(100, 2f)!!, 0.001f)
        assertNull(cache.radiusPxToApply(150, 2f))
        assertEquals(0f, cache.radiusPxToApply(0, 2f)!!, 0f)
        assertNull(cache.radiusPxToApply(0, 2f))
    }
}
