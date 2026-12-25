package com.tvware.launcher.ui.screens

import com.tvware.launcher.data.LyricLine
import com.tvware.launcher.data.LyricsData
import com.tvware.launcher.data.LyricsSyncType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsFooterLabelTest {

    private fun data(syncType: LyricsSyncType, attribution: String?) = LyricsData(
        trackId = "lrclib:1",
        syncType = syncType,
        lines = listOf(LyricLine("Synthetic line", startMs = 0L, endMs = 0L)),
        source = "lrclib",
        attribution = attribution,
    )

    @Test
    fun staticLyricsAreClearlyMarkedAsUnsynced() {
        assertEquals(
            "Без синхронизации · Текст: LRCLIB",
            lyricsFooterLabel(data(LyricsSyncType.STATIC, "Текст: LRCLIB")),
        )
        assertEquals(
            "Без синхронизации",
            lyricsFooterLabel(data(LyricsSyncType.STATIC, null)),
        )
    }

    @Test
    fun syncedLyricsOnlyShowAttributionAndEmptyFooterIsNull() {
        assertEquals(
            "Текст: LRCLIB",
            lyricsFooterLabel(data(LyricsSyncType.SYLLABLE, "Текст: LRCLIB")),
        )
        assertEquals(
            "Текст: LRCLIB",
            lyricsFooterLabel(data(LyricsSyncType.LINE, "Текст: LRCLIB")),
        )
        assertNull(lyricsFooterLabel(data(LyricsSyncType.SYLLABLE, "   ")))
    }
}
