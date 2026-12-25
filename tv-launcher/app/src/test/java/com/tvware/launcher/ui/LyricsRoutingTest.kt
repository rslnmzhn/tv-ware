package com.tvware.launcher.ui

import com.tvware.launcher.data.LyricsData
import com.tvware.launcher.data.LyricsState
import com.tvware.launcher.data.LyricsSyncType
import com.tvware.launcher.data.LyricLine
import com.tvware.launcher.data.MediaSessionInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsRoutingTest {

    @Test
    fun providerUsesLrclibWithoutSpicyKeyAndSpicyWithKey() {
        assertEquals(LyricsProvider.LRCLIB, selectLyricsProvider(""))
        assertEquals(LyricsProvider.LRCLIB, selectLyricsProvider("   "))
        assertEquals(LyricsProvider.SPICY, selectLyricsProvider("sl_test_key"))
    }

    @Test
    fun lyricsAreShownOnlyForTheTrackTheyWereRequestedFor() {
        val first = media("First synthetic track")
        val second = media("Second synthetic track")
        val ready = LyricsState.Ready(
            LyricsData(
                trackId = "lrclib:1",
                syncType = LyricsSyncType.LINE,
                lines = listOf(LyricLine("Synthetic line", startMs = 1_000L, endMs = 3_000L)),
                source = "lrclib",
            ),
        )
        val firstQuery = LyricsTrackQuery(
            mediaId = first.mediaId,
            title = first.title,
            artist = first.artist,
            album = first.album,
            durationMs = first.durationMs,
        )

        assertEquals(ready, resolveLyricsForMedia(first, LyricsBinding(firstQuery, ready)))
        assertEquals(LyricsState.Idle, resolveLyricsForMedia(second, LyricsBinding(firstQuery, ready)))
        assertEquals(LyricsState.Idle, resolveLyricsForMedia(null, LyricsBinding(firstQuery, ready)))
        val sameMetadataWithNewSession = first.copy(sessionKey = "other-session")
        assertEquals(ready, resolveLyricsForMedia(sameMetadataWithNewSession, LyricsBinding(firstQuery, ready)))
    }

    private fun media(title: String): MediaSessionInfo = MediaSessionInfo(
        sessionKey = "session",
        packageName = "com.dotify.app",
        appLabel = "Dotify",
        title = title,
        artist = "Synthetic Artist",
        album = "Synthetic Album",
        isPlaying = true,
        isPaused = false,
        durationMs = 180_000L,
        positionMs = 0L,
        playbackSpeed = 1f,
        positionUpdateTimeMs = 0L,
        canPlayPause = true,
        canSkipPrevious = true,
        canSkipNext = true,
        mediaId = "synthetic-id-$title",
        canSeek = true,
    )
}
