package com.tvware.launcher.ui.components

import com.tvware.launcher.data.MediaScreenBackground
import com.tvware.launcher.data.backgroundBlurRadiusDp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun blurCacheSkipsRepeatedPlan() {
        val cache = VideoWallpaperBlurCache()
        val container = Any()
        assertEquals(48f, cache.planToApply(container, 50, 2f)!!.blurRadiusPx, 0.001f)
        assertNull(cache.planToApply(container, 50, 2f))
        assertEquals(96f, cache.planToApply(container, 100, 2f)!!.blurRadiusPx, 0.001f)
        assertNull(cache.planToApply(container, 150, 2f))
        assertEquals(0f, cache.planToApply(container, 0, 2f)!!.blurRadiusPx, 0f)
        assertNull(cache.planToApply(container, 0, 2f))
    }

    @Test
    fun blurCacheScalesRadiusForReducedLayer() {
        val cache = VideoWallpaperBlurCache()
        val container = Any()
        assertEquals(24f, cache.planToApply(container, 50, 2f, 2)!!.blurRadiusPx, 0.001f)
        assertNull(cache.planToApply(container, 50, 2f, 2))
        assertEquals(12f, cache.planToApply(container, 50, 2f, 4)!!.blurRadiusPx, 0.001f)
        assertEquals(6f, cache.planToApply(container, 50, 2f, 8)!!.blurRadiusPx, 0.001f)
        assertEquals(48f, cache.planToApply(container, 50, 2f, 1)!!.blurRadiusPx, 0.001f)
        assertNull(cache.planToApply(container, 50, 2f, 1))
    }

    @Test
    fun blurCacheReappliesSamePlanForNewContainer() {
        val cache = VideoWallpaperBlurCache()
        val first = Any()
        val second = Any()
        val plan = cache.planToApply(first, 50, 2f, 4)!!
        assertTrue(plan.hardwareLayer)
        assertNull(cache.planToApply(first, 50, 2f, 4))
        assertEquals(plan, cache.planToApply(second, 50, 2f, 4))
        assertNull(cache.planToApply(second, 50, 2f, 4))
    }

    @Test
    fun reducedLayerScalesUniformlyToCoverParent() {
        assertEquals(4f, wallpaperLayerScale(1920f, 1080f, 480f, 270f, 4), 0.001f)
        val rounded = wallpaperLayerScale(1366f, 768f, 342f, 192f, 4)
        assertEquals(4f, rounded, 0.001f)
        assertTrue(342f * rounded >= 1366f)
        assertEquals(8f, wallpaperLayerScale(1920f, 1080f, 0f, 0f, 8), 0.001f)
    }

    @Test
    fun wallpaperPausePredicateOnlyCoversArtworkMediaScreen() {
        assertTrue(shouldPauseWallpaperVideo(true, MediaScreenBackground.ARTWORK))
        assertFalse(shouldPauseWallpaperVideo(true, MediaScreenBackground.LAUNCHER_WALLPAPER))
        assertFalse(shouldPauseWallpaperVideo(false, MediaScreenBackground.ARTWORK))
        assertFalse(shouldPauseWallpaperVideo(false, MediaScreenBackground.LAUNCHER_WALLPAPER))
    }

    @Test
    fun originalResolutionWithoutBlurSkipsExtraHardwareLayer() {
        val plan = resolveVideoWallpaperLayerPlan(0, 2f, 1)
        assertEquals(0f, plan.blurRadiusPx, 0f)
        assertFalse(plan.hardwareLayer)
    }

    @Test
    fun reducedResolutionWithoutBlurStillRequiresHardwareLayer() {
        for (divisor in listOf(2, 4, 8)) {
            val plan = resolveVideoWallpaperLayerPlan(0, 2f, divisor)
            assertEquals(0f, plan.blurRadiusPx, 0f)
            assertTrue("divisor=$divisor must keep the reduced-size layer", plan.hardwareLayer)
        }
    }

    @Test
    fun anyPositiveBlurRequiresHardwareLayer() {
        val plan = resolveVideoWallpaperLayerPlan(1, 2f, 1)
        assertTrue(plan.blurRadiusPx > 0f)
        assertTrue(plan.hardwareLayer)
    }

    @Test
    fun blurPlanInvalidatesWhenOnlyDivisorChangesAtZeroBlur() {
        val cache = VideoWallpaperBlurCache()
        val container = Any()
        val original = cache.planToApply(container, 0, 2f, 1)!!
        assertFalse(original.hardwareLayer)
        val reduced = cache.planToApply(container, 0, 2f, 2)!!
        assertEquals(0f, reduced.blurRadiusPx, 0f)
        assertTrue(reduced.hardwareLayer)
        assertNull(cache.planToApply(container, 0, 2f, 2))
        val restored = cache.planToApply(container, 0, 2f, 1)!!
        assertFalse(restored.hardwareLayer)
    }

    @Test
    fun blurStrengthAfterCoverScaleIsIndependentOfDivisor() {
        val expectedRadiusPx = backgroundBlurRadiusDp(50) * 2f
        for (divisor in listOf(1, 2, 4, 8)) {
            val plan = resolveVideoWallpaperLayerPlan(50, 2f, divisor)
            val scale = wallpaperLayerScale(
                1920f,
                1080f,
                1920f / divisor,
                1080f / divisor,
                divisor,
            )
            assertEquals(expectedRadiusPx, plan.blurRadiusPx * scale, 0.001f)
        }
    }

    @Test
    fun blurPercentIsClampedToZeroThroughHundred() {
        assertEquals(0f, resolveVideoWallpaperLayerPlan(-20, 2f, 1).blurRadiusPx, 0f)
        assertEquals(
            resolveVideoWallpaperLayerPlan(100, 2f, 1).blurRadiusPx,
            resolveVideoWallpaperLayerPlan(150, 2f, 1).blurRadiusPx,
            0f,
        )
    }

    @Test
    fun surfaceTrackerAllowsImmediateReleaseWithoutWorkers() {
        val released = mutableListOf<String>()
        val tracker = VideoWallpaperSurfaceTracker<String> { released += it }
        assertTrue(tracker.onSurfaceDestroyed("surface"))
        assertTrue(released.isEmpty())
    }

    @Test
    fun surfaceTrackerDefersReleaseUntilLastWorkerExits() {
        val released = mutableListOf<String>()
        val tracker = VideoWallpaperSurfaceTracker<String> { released += it }
        tracker.workerStarted("surface")
        assertFalse(tracker.onSurfaceDestroyed("surface"))
        assertTrue(released.isEmpty())
        tracker.workerExited("surface")
        assertEquals(listOf("surface"), released)
    }

    @Test
    fun surfaceTrackerWaitsForAllWorkersOnSameSurface() {
        val released = mutableListOf<String>()
        val tracker = VideoWallpaperSurfaceTracker<String> { released += it }
        tracker.workerStarted("surface")
        tracker.workerStarted("surface")
        assertFalse(tracker.onSurfaceDestroyed("surface"))
        tracker.workerExited("surface")
        assertTrue(released.isEmpty())
        tracker.workerExited("surface")
        assertEquals(listOf("surface"), released)
    }

    @Test
    fun surfaceTrackerDoesNotReleaseUndestroyedSurfaceWhenWorkerExits() {
        val released = mutableListOf<String>()
        val tracker = VideoWallpaperSurfaceTracker<String> { released += it }
        tracker.workerStarted("surface")
        tracker.workerExited("surface")
        assertTrue(released.isEmpty())
        assertTrue(tracker.onSurfaceDestroyed("surface"))
        assertTrue(released.isEmpty())
    }

    @Test
    fun surfaceTrackerReleasesOnceWhenWorkersExitConcurrentlyAfterDestroy() {
        val released = mutableListOf<String>()
        val tracker = VideoWallpaperSurfaceTracker<String> { released += it }
        repeat(4) { tracker.workerStarted("surface") }
        val gate = CountDownLatch(1)
        val done = CountDownLatch(4)
        val workers = (1..4).map {
            Thread {
                gate.await()
                tracker.workerExited("surface")
                done.countDown()
            }.apply { start() }
        }
        assertFalse(tracker.onSurfaceDestroyed("surface"))
        gate.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        workers.forEach { it.join(2_000L) }
        assertEquals(listOf("surface"), released)
    }
}
