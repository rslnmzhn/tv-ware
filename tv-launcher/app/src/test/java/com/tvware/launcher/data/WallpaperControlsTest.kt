package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class WallpaperControlsTest {

    @Test
    fun resolutionOptionsDefaultToOriginal() {
        assertEquals(listOf("Оригинал", "1/2", "1/4", "1/8"), wallpaperResolutionLabels)
        assertEquals(1, wallpaperResolutionDivisor(0))
        assertEquals(2, wallpaperResolutionDivisor(1))
        assertEquals(4, wallpaperResolutionDivisor(2))
        assertEquals(8, wallpaperResolutionDivisor(3))
        assertEquals(1, wallpaperResolutionDivisor(-5))
        assertEquals(8, wallpaperResolutionDivisor(99))
        assertEquals(0, normalizeWallpaperResolutionIndex(-1))
        assertEquals(3, normalizeWallpaperResolutionIndex(7))
    }

    @Test
    fun videoOptionsExplainMissingVideoAndOnlyUseCurrentPath() {
        assertEquals(listOf("Видео"), wallpaperVideoLabels(hasVideo = true))
        assertEquals(listOf("Нет видео"), wallpaperVideoLabels(hasVideo = false))
        assertEquals(
            "/files/current.mp4",
            resolveCurrentVideoPath("/files/current.mp4", exists = true, isVideo = true),
        )
        assertNull(resolveCurrentVideoPath("/files/missing.mp4", exists = false, isVideo = true))
        assertNull(resolveCurrentVideoPath("/files/image.png", exists = true, isVideo = false))
        assertNull(resolveCurrentVideoPath(null, exists = false, isVideo = false))
    }

    @Test
    fun svgIndexIsClampedAndNegativeMeansExplicitReturn() {
        assertEquals(0, normalizeWallpaperSvgIndex(-1, 3))
        assertEquals(0, normalizeWallpaperSvgIndex(0, 3))
        assertEquals(2, normalizeWallpaperSvgIndex(9, 3))
        assertEquals(0, normalizeWallpaperSvgIndex(1, 0))
    }

    @Test
    fun svgOptionsIncludeExplicitOffEvenWithoutVariantsOrVideo() {
        assertEquals(listOf("Выкл."), wallpaperSvgLabels(emptyList()))
        assertEquals(listOf("Выкл.", "A", "B"), wallpaperSvgLabels(listOf("A", "B")))
        assertEquals(0, wallpaperSvgOptionIndex(active = false, variant = 1, count = 2))
        assertEquals(1, wallpaperSvgOptionIndex(active = true, variant = 0, count = 2))
        assertEquals(2, wallpaperSvgOptionIndex(active = true, variant = 9, count = 2))
        assertEquals(0, wallpaperSvgOptionIndex(active = true, variant = 0, count = 0))
        assertNull(wallpaperSvgVariantForOption(option = 0, count = 2))
        assertNull(wallpaperSvgVariantForOption(option = 1, count = 0))
        assertEquals(0, wallpaperSvgVariantForOption(option = 1, count = 2))
        assertEquals(1, wallpaperSvgVariantForOption(option = 2, count = 2))
        assertEquals(1, wallpaperSvgVariantForOption(option = 9, count = 2))
    }

    @Test
    fun renderStateUsesSettingsAsSourceOfTruthAndSvgOverridesIt() {
        val svgOn = WallpaperControlsState(svgIndex = 2, svgActive = true)
        assertEquals(
            WallpaperRenderState(svgVariant = 2),
            resolveWallpaperRenderState(
                controls = svgOn,
                mode = BackgroundMode.CUSTOM_FILE,
                customBackgroundPath = "/v.mp4",
                customKind = BackgroundMediaKind.VIDEO,
                customFileExists = true,
                svgCount = 4,
            ),
        )
        assertNull(
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(),
                mode = BackgroundMode.GRADIENT,
                customBackgroundPath = "/v.mp4",
                customKind = BackgroundMediaKind.VIDEO,
                customFileExists = true,
                svgCount = 4,
            ).videoPath,
        )
        assertNull(
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(),
                mode = BackgroundMode.BLACK,
                customBackgroundPath = "/v.mp4",
                customKind = BackgroundMediaKind.VIDEO,
                customFileExists = true,
                svgCount = 4,
            ).videoPath,
        )
        assertEquals(
            WallpaperRenderState(videoPath = "/v.mp4"),
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(),
                mode = BackgroundMode.CUSTOM_FILE,
                customBackgroundPath = "/v.mp4",
                customKind = BackgroundMediaKind.VIDEO,
                customFileExists = true,
                svgCount = 4,
            ),
        )
        assertNull(
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(),
                mode = BackgroundMode.CUSTOM_FILE,
                customBackgroundPath = "/img",
                customKind = BackgroundMediaKind.IMAGE,
                customFileExists = true,
                svgCount = 4,
            ).videoPath,
        )
        assertNull(
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(),
                mode = BackgroundMode.CUSTOM_FILE,
                customBackgroundPath = "/missing.mp4",
                customKind = BackgroundMediaKind.VIDEO,
                customFileExists = false,
                svgCount = 4,
            ).videoPath,
        )
        assertEquals(
            WallpaperRenderState(),
            resolveWallpaperRenderState(
                controls = WallpaperControlsState(svgActive = false),
                mode = BackgroundMode.GRADIENT,
                customBackgroundPath = null,
                customKind = BackgroundMediaKind.NONE,
                customFileExists = false,
                svgCount = 0,
            ),
        )
    }

    @Test
    fun videoSelectionDisablesSvgAndAdvancesRetryToken() {
        val initial = WallpaperControlsState(svgActive = true, svgIndex = 1, videoToken = 3)
        val selected = initial.afterVideoSelection()
        assertFalse(selected.svgActive)
        assertEquals(1, selected.svgIndex)
        assertEquals(4, selected.videoToken)
        assertEquals(5, selected.afterVideoSelection().videoToken)
    }
}
