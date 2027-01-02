package com.tvware.launcher.sleep

import com.tvware.launcher.data.BackgroundMediaKind
import com.tvware.launcher.data.BackgroundMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelBackdropTest {
    private val regionA = intArrayOf(10, 20, 100, 80)
    private val regionB = intArrayOf(30, 40, 120, 90)

    @Test
    fun localBlurOnlyWhenOwnLauncherAndSourceAvailable() {
        assertEquals(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, resolvePanelBackdropMode(true, true))
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(true, false))
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(false, true))
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, resolvePanelBackdropMode(false, false))
    }

    @Test
    fun fallbackNeverRequestsForeignScreenPixels() {
        var cropCalls = 0
        val mode = resolvePanelBackdropMode(false, true)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, mode)
        assertNull(obtainLocalWallpaperCrop(mode) { cropCalls++; null })
        assertEquals(0, cropCalls)
    }

    @Test
    fun localCropPassesRegionAndBlurConstantsMatchSpec() {
        var calls = 0
        var seen: IntArray? = null
        val result = obtainLocalWallpaperCrop(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, regionA) {
            calls++
            seen = it
            null
        }
        assertNull(result)
        assertEquals(1, calls)
        assertTrue(seen!!.contentEquals(regionA))
        assertEquals(18f, LOCAL_BACKDROP_BLUR_RADIUS_DP, 0f)
        assertTrue((GLASS_SCRIM_ARGB ushr 24) in 1..254)
    }

    @Test
    fun sameSourceTokenAndRegionDoesNotRecapture() {
        var captureCount = 0
        val store = PanelBackdropStore<String>()
        store.setOwnForeground(true)
        store.setSource("token-1", true) { requested, result ->
            captureCount++
            result("frame-${requested[2]}")
        }

        val first = store.obtain(regionA)
        assertNotNull(first)
        assertEquals(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, first!!.mode)
        assertEquals("token-1", first.sourceToken)
        assertTrue(first.region!!.contentEquals(regionA))
        assertEquals("frame-100", store.crop(regionA))
        assertEquals(1, captureCount)

        val repeated = store.obtain(regionA)
        assertEquals("token-1", repeated!!.sourceToken)
        assertEquals("frame-100", store.crop(regionA))
        assertEquals(1, captureCount)
    }

    @Test
    fun changingSourceTokenOrRegionRecaptures() {
        var captureCount = 0
        val store = PanelBackdropStore<String>()
        store.setOwnForeground(true)
        store.setSource("token-1", true) { requested, result ->
            captureCount++
            result("frame-${requested[2]}")
        }

        store.obtain(regionA)
        assertEquals(1, captureCount)

        store.obtain(regionB)
        assertEquals(2, captureCount)
        assertNull(store.crop(regionA))
        assertEquals("frame-120", store.crop(regionB))

        store.setSource("token-2", true) { requested, result ->
            captureCount++
            result("new-${requested[2]}")
        }
        assertNull(store.crop(regionB))
        val changed = store.obtain(regionB)
        assertEquals("token-2", changed!!.sourceToken)
        assertEquals(3, captureCount)
        assertEquals("new-120", store.crop(regionB))
    }

    @Test
    fun staleFrameFromOldRequestIsDiscardedAndDoesNotOverwriteNewer() {
        val callbacks = mutableListOf<Pair<IntArray, (String?) -> Unit>>()
        val discarded = mutableListOf<String>()
        val store = PanelBackdropStore<String> { discarded.add(it) }
        store.setOwnForeground(true)
        store.setSource("token-1", true) { requested, result ->
            callbacks.add(requested.copyOf() to result)
        }

        store.obtain(regionA)
        store.obtain(regionB)
        assertEquals(2, callbacks.size)

        callbacks[1].second("new-frame")
        assertEquals("new-frame", store.crop(regionB))

        callbacks[0].second("old-frame")
        assertEquals("new-frame", store.crop(regionB))
        assertNull(store.crop(regionA))
        assertEquals(listOf("old-frame"), discarded)
    }

    @Test
    fun staleFrameAfterClearOrPauseIsDiscarded() {
        val callbacks = mutableListOf<(String?) -> Unit>()
        val discarded = mutableListOf<String>()
        val store = PanelBackdropStore<String> { discarded.add(it) }
        store.setOwnForeground(true)
        store.setSource("token-1", true) { _, result -> callbacks.add(result) }

        store.obtain(regionA)
        store.clear()
        callbacks[0]("stale-after-clear")
        assertNull(store.crop(regionA))
        assertEquals(listOf("stale-after-clear"), discarded)

        store.obtain(regionA)
        store.setOwnForeground(false)
        callbacks[1]("stale-after-pause")
        assertNull(store.crop(regionA))
        assertEquals(listOf("stale-after-clear", "stale-after-pause"), discarded)
    }

    @Test
    fun pauseClearCloseAndReleaseFreeCachedBitmapAndAllowFreshCapture() {
        var captureCount = 0
        val discarded = mutableListOf<String>()
        val store = PanelBackdropStore<String> { discarded.add(it) }
        store.setOwnForeground(true)
        store.setSource("token-1", true) { _, result ->
            captureCount++
            result("frame-$captureCount")
        }

        store.obtain(regionA)
        assertEquals("frame-1", store.crop(regionA))

        store.setOwnForeground(false)
        assertNull(store.crop(regionA))
        assertEquals(listOf("frame-1"), discarded)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, store.mode())
        val fallback = store.obtain(regionA)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, fallback!!.mode)
        assertEquals(1, captureCount)

        store.setOwnForeground(true)
        store.obtain(regionA)
        assertEquals("frame-2", store.crop(regionA))
        assertEquals(2, captureCount)

        store.clear()
        assertNull(store.crop(regionA))
        store.obtain(regionA)
        assertEquals("frame-3", store.crop(regionA))
        assertEquals(3, captureCount)

        store.release()
        assertNull(store.crop(regionA))
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, store.mode())
        val afterRelease = store.obtain(regionA)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, afterRelease!!.mode)
        assertEquals(3, captureCount)
    }

    @Test
    fun simulatedFrostedNeverInvokesCapture() {
        var captureCount = 0
        val store = PanelBackdropStore<String>()
        store.setSource("token-1", true) { _, result ->
            captureCount++
            result("frame")
        }
        val foreign = store.obtain(regionA)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, foreign!!.mode)
        assertNull(store.crop(regionA))
        assertEquals(0, captureCount)

        store.setOwnForeground(true)
        store.setSource("token-1", false) { _, result ->
            captureCount++
            result("frame")
        }
        val unavailable = store.obtain(regionA)
        assertEquals(PanelBackdropMode.SIMULATED_FROSTED, unavailable!!.mode)
        assertNull(store.crop(regionA))
        assertEquals(0, captureCount)
    }

    @Test
    fun renderCacheReusesBlurredResultByTokenAndRegionAndDropsStale() {
        val cache = PanelBackdropRenderCache<String>()
        var reads = 0
        val discarded = mutableListOf<String>()
        val create = { reads++; "blur-$reads" }

        assertEquals("blur-1", cache.getOrCreate("token-1", regionA, 100, 80, 2f, create))
        assertEquals("blur-1", cache.getOrCreate("token-1", regionA, 100, 80, 2f, create))
        assertEquals(1, reads)

        assertEquals("blur-2", cache.getOrCreate("token-1", regionB, 100, 80, 2f, create))
        assertEquals(2, reads)
        assertTrue(discarded.isEmpty())
        cache.clear { discarded.add(it) }
        assertEquals(listOf("blur-2"), discarded)
        assertEquals("blur-3", cache.getOrCreate("token-1", regionB, 100, 80, 2f, create))
        assertEquals(3, reads)

        var nullReads = 0
        val nullCache = PanelBackdropRenderCache<String>()
        assertNull(nullCache.getOrCreate("token-1", regionA, 100, 80, 2f) { nullReads++; null })
        assertNull(nullCache.getOrCreate("token-1", regionA, 100, 80, 2f) { nullReads++; null })
        assertEquals(1, nullReads)
        assertFalse(nullCache.hasEntryFor("token-1", regionB))
        nullCache.clear()
        assertEquals("recovered", nullCache.getOrCreate("token-1", regionA, 100, 80, 2f) { "recovered" })
    }

    @Test
    fun nullCaptureRetriesAreBoundedAndStopWithoutLoop() {
        var calls = 0
        val store = PanelBackdropStore<String>()
        store.setOwnForeground(true)
        store.setSource("token-1", true) { _, result ->
            calls++
            result(null)
        }

        repeat(MAX_BACKDROP_CAPTURE_ATTEMPTS) { attempt ->
            val frame = store.obtain(regionA)
            assertEquals(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, frame!!.mode)
            assertNull(store.crop(regionA))
            assertEquals(attempt + 1, calls)
        }
        store.obtain(regionA)
        store.obtain(regionA)
        assertEquals(MAX_BACKDROP_CAPTURE_ATTEMPTS, calls)
    }

    @Test
    fun nullThenSuccessOnNextAttemptPublishesOwnedFrame() {
        var calls = 0
        var changes = 0
        val store = PanelBackdropStore<String>()
        store.onChanged = { changes++ }
        store.setOwnForeground(true)
        store.setSource("token-1", true) { _, result ->
            calls++
            result(if (calls == 1) null else "frame-$calls")
        }

        store.obtain(regionA)
        assertNull(store.crop(regionA))
        assertEquals(1, calls)
        assertEquals(0, changes)

        store.obtain(regionA)
        assertEquals(2, calls)
        assertEquals("frame-2", store.crop(regionA))
        assertEquals(1, changes)

        store.obtain(regionA)
        assertEquals(2, calls)
        assertEquals("frame-2", store.crop(regionA))
    }

    @Test
    fun lateNonNullFrameAfterNullIsAcceptedWithoutNewCapture() {
        val callbacks = mutableListOf<(String?) -> Unit>()
        var calls = 0
        val store = PanelBackdropStore<String>()
        store.setOwnForeground(true)
        store.setSource("token-1", true) { _, result ->
            calls++
            callbacks.add(result)
        }

        store.obtain(regionA)
        callbacks[0](null)
        assertNull(store.crop(regionA))
        callbacks[0]("late-frame")
        assertEquals("late-frame", store.crop(regionA))
        assertEquals(1, calls)
    }

    @Test
    fun mediaArtworkDisablesPhotoBackdropLikeVideoAndAurora() {
        assertEquals(
            OwnWallpaperBackdropSource.PHOTO,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = null,
                videoPath = null,
                mediaArtworkVisible = false,
                backgroundMode = BackgroundMode.CUSTOM_FILE,
                customKind = BackgroundMediaKind.IMAGE,
                hasPhotoBitmap = true,
            ),
        )
        assertEquals(
            OwnWallpaperBackdropSource.NONE,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = null,
                videoPath = null,
                mediaArtworkVisible = true,
                backgroundMode = BackgroundMode.CUSTOM_FILE,
                customKind = BackgroundMediaKind.IMAGE,
                hasPhotoBitmap = true,
            ),
        )
        assertEquals(
            OwnWallpaperBackdropSource.NONE,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = null,
                videoPath = "/video.mp4",
                mediaArtworkVisible = true,
                backgroundMode = BackgroundMode.CUSTOM_FILE,
                customKind = BackgroundMediaKind.VIDEO,
                hasPhotoBitmap = false,
            ),
        )
        assertEquals(
            OwnWallpaperBackdropSource.NONE,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = 2,
                videoPath = null,
                mediaArtworkVisible = true,
                backgroundMode = BackgroundMode.GRADIENT,
                customKind = BackgroundMediaKind.NONE,
                hasPhotoBitmap = false,
            ),
        )
        assertEquals(
            OwnWallpaperBackdropSource.VIDEO,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = null,
                videoPath = "/video.mp4",
                mediaArtworkVisible = false,
                backgroundMode = BackgroundMode.CUSTOM_FILE,
                customKind = BackgroundMediaKind.VIDEO,
                hasPhotoBitmap = false,
            ),
        )
        assertEquals(
            OwnWallpaperBackdropSource.AURORA,
            resolveOwnWallpaperBackdropSource(
                auroraVariant = 2,
                videoPath = "/video.mp4",
                mediaArtworkVisible = false,
                backgroundMode = BackgroundMode.CUSTOM_FILE,
                customKind = BackgroundMediaKind.VIDEO,
                hasPhotoBitmap = false,
            ),
        )
    }

    @Test
    fun videoCaptureFrameIsBoundedProportionalAndIndependentOfPanelRegion() {
        val fullHd = videoCaptureFrameDimensions(1920, 1080)
        val uhd = videoCaptureFrameDimensions(3840, 2160)
        assertTrue(fullHd.contentEquals(intArrayOf(640, 360)))
        assertTrue(uhd.contentEquals(intArrayOf(640, 360)))
        assertEquals(640, maxOf(fullHd[0], fullHd[1]))
        val small = videoCaptureFrameDimensions(320, 240)
        assertTrue(small.contentEquals(intArrayOf(320, 240)))
        assertTrue(videoCaptureFrameDimensions(0, 1080).contentEquals(intArrayOf(0, 0)))
    }

    @Test
    fun videoCropUsesReducedFrameResolutionWithoutUpscaling() {
        val frameWidth = 640
        val frameHeight = 360
        val region = intArrayOf(50, 100, 400, 300)
        val plan = planReducedFrameCrop(frameWidth, frameHeight, 1920, 1080, region)!!
        assertEquals(16, plan.srcLeft)
        assertEquals(33, plan.srcTop)
        assertEquals(134, plan.srcWidth)
        assertEquals(101, plan.srcHeight)
        assertEquals(plan.srcWidth, plan.dstWidth)
        assertEquals(plan.srcHeight, plan.dstHeight)

        val ops = FakeBitmapOps()
        val frame = FakeBitmap(id = 1, width = frameWidth, height = frameHeight)
        val cropped = cropReducedFrameToRegion(ops, frame, 1920, 1080, region)
        assertNotNull(cropped)
        assertNotSame(frame, cropped)
        assertFalse(frame.recycled)
        assertTrue(ops.calls.single().contentEquals(intArrayOf(16, 33, 134, 101, 134, 101)))
    }

    @Test
    fun photoCropAlwaysDrawsIntoNewOwnedBuffer() {
        val ops = FakeBitmapOps()
        val source = FakeBitmap(id = 7, width = 1920, height = 1080)
        val fullScreen = intArrayOf(0, 0, 1920, 1080)
        val plan = planPhotoCoverCrop(1920, 1080, 1920, 1080, fullScreen)!!
        assertEquals(0, plan.srcLeft)
        assertEquals(0, plan.srcTop)
        assertEquals(1920, plan.srcWidth)
        assertEquals(1080, plan.srcHeight)
        assertEquals(960, plan.dstWidth)
        assertEquals(540, plan.dstHeight)

        val output = cropWallpaperPhotoToRegion(ops, source, 1920, 1080, fullScreen)
        assertNotNull(output)
        assertNotSame(source, output)
        assertFalse(source.recycled)
        assertEquals(960, output!!.width)
        assertEquals(540, output.height)
        assertTrue(ops.calls.single().contentEquals(intArrayOf(0, 0, 1920, 1080, 960, 540)))
    }

    @Test
    fun opaqueVideoValidationRejectsTransparentCopyButAcceptsBlackFrame() {
        assertFalse(hasOpaqueVideoPixels(IntArray(4)))
        assertFalse(hasOpaqueVideoPixels(intArrayOf(0x00FFFFFF, 0x00000000)))
        assertTrue(hasOpaqueVideoPixels(intArrayOf(0, 0xFF000000.toInt())))
        assertTrue(hasOpaqueVideoPixels(intArrayOf(0xFFFFFFFF.toInt(), 0)))
    }

    @Test
    fun staticNoiseTileIsDeterministicAndBoundedTransparent() {
        val first = generateNoiseTilePixels()
        val second = generateNoiseTilePixels()
        assertTrue(first.contentEquals(second))
        assertEquals(BACKDROP_NOISE_TILE_SIZE * BACKDROP_NOISE_TILE_SIZE, first.size)
        assertTrue(BACKDROP_NOISE_MAX_ALPHA in 1..32)
        var hasZero = false
        var hasPositive = false
        for (pixel in first) {
            val alpha = (pixel ushr 24) and 0xFF
            assertTrue(alpha in 0..BACKDROP_NOISE_MAX_ALPHA)
            if (alpha == 0) hasZero = true
            if (alpha > 0) hasPositive = true
            assertEquals(0xFF, (pixel ushr 16) and 0xFF)
            assertEquals(0xFF, (pixel ushr 8) and 0xFF)
            assertEquals(0xFF, pixel and 0xFF)
        }
        assertTrue(hasZero)
        assertTrue(hasPositive)
        assertTrue(generateNoiseTilePixels(0).isEmpty())
    }

    @Test
    fun blurRadiusMaps18dpFromScreenPixelsToCapturePixels() {
        assertEquals(18f, backdropBlurRadiusPx(432, 432, 1f), 0.001f)
        assertEquals(6f, backdropBlurRadiusPx(144, 432, 1f), 0.001f)
        assertEquals(12f, backdropBlurRadiusPx(288, 864, 2f), 0.001f)
        assertEquals(36f, backdropBlurRadiusPx(864, 864, 2f), 0.001f)
        assertEquals(0f, backdropBlurRadiusPx(0, 432, 1f), 0f)
        assertEquals(0f, backdropBlurRadiusPx(432, 0, 1f), 0f)
    }

    private data class FakeBitmap(
        val id: Int,
        val width: Int,
        val height: Int,
        var recycled: Boolean = false,
    )

    private class FakeBitmapOps : BackdropBitmapOps<FakeBitmap> {
        val calls = mutableListOf<IntArray>()
        private var nextId = 100

        override fun width(bitmap: FakeBitmap): Int = bitmap.width
        override fun height(bitmap: FakeBitmap): Int = bitmap.height

        override fun cropToNewBitmap(
            source: FakeBitmap,
            srcLeft: Int,
            srcTop: Int,
            srcWidth: Int,
            srcHeight: Int,
            dstWidth: Int,
            dstHeight: Int,
        ): FakeBitmap {
            calls.add(
                intArrayOf(srcLeft, srcTop, srcWidth, srcHeight, dstWidth, dstHeight),
            )
            return FakeBitmap(id = nextId++, width = dstWidth, height = dstHeight)
        }
    }

    @Test
    fun coverCropMatchesContentScaleCropCoordinates() {
        assertTrue(
            computeCoverCropToRegion(
                sourceWidth = 1920,
                sourceHeight = 1080,
                screenWidth = 1920,
                screenHeight = 1080,
                region = intArrayOf(100, 200, 300, 300),
            )!!.contentEquals(intArrayOf(100, 200, 300, 300)),
        )
        val crop = computeCoverCropToRegion(
            sourceWidth = 1000,
            sourceHeight = 1000,
            screenWidth = 1920,
            screenHeight = 1080,
            region = intArrayOf(100, 200, 300, 300),
        )!!
        // scale = 1.92, vertical origin = -420 -> floor/ceil source rectangle.
        assertEquals(52, crop[0])
        assertEquals(322, crop[1])
        assertEquals(157, crop[2])
        assertEquals(158, crop[3])
        assertNull(computeCoverCropToRegion(0, 1080, 1920, 1080, regionA))
        assertNull(computeCoverCropToRegion(1920, 1080, 1920, 1080, intArrayOf(0, 0, 0, 10)))
    }

    @Test
    fun boxBlurActuallyBlursPixels() {
        val width = 9
        val height = 9
        val pixels = IntArray(width * height) { 0xFF000000.toInt() }
        pixels[4 * width + 4] = 0xFFFFFFFF.toInt()
        val before = pixels.copyOf()

        boxBlurArgb(pixels, width, height, 2)

        assertFalse(pixels.contentEquals(before))
        val center = pixels[4 * width + 4]
        assertEquals(255, (center ushr 24) and 0xFF)
        val centerRed = (center ushr 16) and 0xFF
        val neighborRed = (pixels[4 * width + 5] ushr 16) and 0xFF
        assertTrue(centerRed in 1..254)
        assertTrue(neighborRed > 0)
    }
}
