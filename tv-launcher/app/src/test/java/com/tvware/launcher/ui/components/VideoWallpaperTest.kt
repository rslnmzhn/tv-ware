package com.tvware.launcher.ui.components

import com.tvware.launcher.data.MediaScreenBackground
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun blurCacheScalesRadiusForReducedLayer() {
        val cache = VideoWallpaperBlurCache()
        assertEquals(24f, cache.radiusPxToApply(50, 2f, 2)!!, 0.001f)
        assertNull(cache.radiusPxToApply(50, 2f, 2))
        assertEquals(12f, cache.radiusPxToApply(50, 2f, 4)!!, 0.001f)
        assertEquals(6f, cache.radiusPxToApply(50, 2f, 8)!!, 0.001f)
        assertEquals(48f, cache.radiusPxToApply(50, 2f, 1)!!, 0.001f)
        assertNull(cache.radiusPxToApply(50, 2f, 1))
    }

    @Test
    fun reducedLayerScalesUniformlyToCoverParent() {
        assertEquals(4f, wallpaperLayerScale(1920f, 1080f, 480f, 270f, 4), 0.001f)
        val rounded = wallpaperLayerScale(1366f, 768f, 341f, 192f, 4)
        assertTrue(rounded >= 4f)
        assertTrue(kotlin.math.abs(rounded - 4f) < 0.02f)
        assertEquals(8f, wallpaperLayerScale(1920f, 1080f, 0f, 0f, 8), 0.001f)
    }

    @Test
    fun wallpaperPausePredicateOnlyCoversArtworkMediaScreen() {
        assertTrue(shouldPauseWallpaperVideo(true, MediaScreenBackground.ARTWORK))
        assertFalse(shouldPauseWallpaperVideo(true, MediaScreenBackground.LAUNCHER_WALLPAPER))
        assertFalse(shouldPauseWallpaperVideo(false, MediaScreenBackground.ARTWORK))
        assertFalse(shouldPauseWallpaperVideo(false, MediaScreenBackground.LAUNCHER_WALLPAPER))
    }
}
