package com.tvware.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundMediaTest {

    private fun kindOf(vararg bytes: Int): BackgroundMediaKind {
        val header = ByteArray(bytes.size) { bytes[it].toByte() }
        return detectBackgroundMediaKind(header, header.size)
    }

    @Test
    fun detectsSupportedImageAndVideoSignatures() {
        assertEquals(BackgroundMediaKind.IMAGE, kindOf(0xFF, 0xD8, 0xFF, 0xE0))
        assertEquals(
            BackgroundMediaKind.IMAGE,
            kindOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        )
        assertEquals(
            BackgroundMediaKind.IMAGE,
            kindOf('G'.code, 'I'.code, 'F'.code, '8'.code, '9'.code, 'a'.code),
        )
        assertEquals(
            BackgroundMediaKind.IMAGE,
            kindOf(
                'R'.code, 'I'.code, 'F'.code, 'F'.code,
                0, 0, 0, 0,
                'W'.code, 'E'.code, 'B'.code, 'P'.code,
            ),
        )
        assertEquals(
            BackgroundMediaKind.VIDEO,
            kindOf(0, 0, 0, 24, 'f'.code, 't'.code, 'y'.code, 'p'.code, 'i'.code, 's'.code, 'o'.code, 'm'.code),
        )
        assertEquals(
            BackgroundMediaKind.VIDEO,
            kindOf(0x1A, 0x45, 0xDF, 0xA3),
        )
    }

    @Test
    fun rejectsUnknownOrTruncatedHeaders() {
        assertEquals(BackgroundMediaKind.NONE, kindOf())
        assertEquals(BackgroundMediaKind.NONE, kindOf(0x01, 0x02, 0x03))
        assertEquals(BackgroundMediaKind.NONE, kindOf('f'.code, 't'.code, 'y'.code, 'p'.code))
        assertEquals(BackgroundMediaKind.NONE, kindOf('R'.code, 'I'.code, 'F'.code, 'F'.code))
    }

    @Test
    fun blurPercentMapsMonotonicallyToRadiusAndClamps() {
        assertEquals(0f, backgroundBlurRadiusDp(-25), 0.001f)
        assertEquals(0f, backgroundBlurRadiusDp(0), 0.001f)
        assertEquals(MAX_BACKGROUND_BLUR_DP / 2f, backgroundBlurRadiusDp(50), 0.001f)
        assertEquals(MAX_BACKGROUND_BLUR_DP, backgroundBlurRadiusDp(100), 0.001f)
        assertEquals(MAX_BACKGROUND_BLUR_DP, backgroundBlurRadiusDp(150), 0.001f)
        var previous = -1f
        for (percent in 0..100) {
            val radius = backgroundBlurRadiusDp(percent)
            assertEquals(true, radius > previous)
            previous = radius
        }
    }

    @Test
    fun mediaTypeNamesAreStableForWebPanel() {
        assertEquals("none", backgroundMediaKindName(BackgroundMediaKind.NONE))
        assertEquals("image", backgroundMediaKindName(BackgroundMediaKind.IMAGE))
        assertEquals("video", backgroundMediaKindName(BackgroundMediaKind.VIDEO))
    }

    @Test
    fun mediaScreenBackgroundDefaultsToArtworkAndParsesStoredValues() {
        assertEquals(MediaScreenBackground.ARTWORK, parseMediaScreenBackground(null))
        assertEquals(MediaScreenBackground.ARTWORK, parseMediaScreenBackground(""))
        assertEquals(MediaScreenBackground.ARTWORK, parseMediaScreenBackground("bogus"))
        assertEquals(
            MediaScreenBackground.LAUNCHER_WALLPAPER,
            parseMediaScreenBackground("LAUNCHER_WALLPAPER"),
        )
        assertEquals(
            MediaScreenBackground.LAUNCHER_WALLPAPER,
            parseMediaScreenBackground("launcher_wallpaper"),
        )
        assertEquals(MediaScreenBackground.ARTWORK, parseMediaScreenBackground("ARTWORK"))
        assertEquals(null, parseMediaScreenBackgroundOrNull("bogus"))
    }
}
