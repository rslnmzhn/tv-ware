package com.tvware.launcher.ui.screens

import com.tvware.launcher.data.LrclibLyricsClient
import com.tvware.launcher.data.LyricSyllable
import com.tvware.launcher.data.LyricsSyncType
import com.tvware.launcher.data.computePlaybackPositionMs
import com.tvware.launcher.data.findActiveLyricGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleLyricsTimingTest {
    private fun syl(start: Long, end: Long) = LyricSyllable("la", false, start, end)
    private fun sylText(text: String) = LyricSyllable(text, false, 0, 1_000)

    @Test
    fun activeSyllableIndexHandlesBeforeBetweenAndAfter() {
        val syllables = listOf(syl(1_000, 2_000), syl(3_000, 4_000))
        assertEquals(-1, appleActiveSyllableIndex(syllables, 999))
        assertEquals(0, appleActiveSyllableIndex(syllables, 1_000))
        assertEquals(0, appleActiveSyllableIndex(syllables, 1_500))
        assertEquals(0, appleActiveSyllableIndex(syllables, 2_500))
        assertEquals(1, appleActiveSyllableIndex(syllables, 3_000))
        assertEquals(1, appleActiveSyllableIndex(syllables, 9_999))
    }

    @Test
    fun syllableProgressIsLinear() {
        val syllable = syl(1_000, 2_000)
        assertEquals(0f, appleSyllableProgress(syllable, 500), 0.001f)
        assertEquals(0.25f, appleSyllableProgress(syllable, 1_250), 0.001f)
        assertEquals(0.5f, appleSyllableProgress(syllable, 1_500), 0.001f)
        assertEquals(0.75f, appleSyllableProgress(syllable, 1_750), 0.001f)
        assertEquals(1f, appleSyllableProgress(syllable, 2_000), 0.001f)
        assertEquals(1f, appleSyllableProgress(syllable, 2_500), 0.001f)
    }

    @Test
    fun zeroDurationSyllableIsInstant() {
        val syllable = syl(1_000, 1_000)
        assertEquals(0f, appleSyllableProgress(syllable, 999), 0.001f)
        assertEquals(1f, appleSyllableProgress(syllable, 1_000), 0.001f)
    }

    @Test
    fun syllableCharRangesMatchSpaceSeparatedWords() {
        val syllables = listOf(sylText("la"), sylText("la"))
        assertEquals(
            listOf(AppleCharRange(0, 2), AppleCharRange(3, 5)),
            appleSyllableCharRanges(syllables, "la la"),
        )
    }

    @Test
    fun syllableCharRangesShiftForLeadingSpace() {
        val syllables = listOf(sylText(" la"))
        assertEquals(
            listOf(AppleCharRange(-1, 2)),
            appleSyllableCharRanges(syllables, "la"),
        )
    }

    @Test
    fun syllableCharRangesRejectMismatchedText() {
        val syllables = listOf(sylText("la"), sylText("la"))
        assertEquals(emptyList<AppleCharRange>(), appleSyllableCharRanges(syllables, "different"))
    }

    @Test
    fun lrclibEstimatedSyllablesCoverTextAndDriveAppleWipeProgressively() {
        val line = LrclibLyricsClient.parseLrcLyrics(
            "[00:10.00]Hello, wonderful world!\n[00:20.00]Synthetic next line",
            durationMs = 30_000L,
        ).first()
        val ranges = appleSyllableCharRanges(line.syllables, line.text)
        assertEquals(line.syllables.size, ranges.size)
        val covered = BooleanArray(line.text.length)
        ranges.forEach { range ->
            assertTrue(range.end > range.start)
            for (index in range.start until range.end) {
                assertFalse("Character covered twice", covered[index])
                covered[index] = true
            }
        }
        line.text.forEachIndexed { index, ch ->
            if (!ch.isWhitespace()) assertTrue("Uncovered character at $index", covered[index])
        }

        val target = line.syllables.first { it.endMs - it.startMs >= 100L }
        val duration = target.endMs - target.startMs
        assertEquals(-1, appleActiveSyllableIndex(line.syllables, target.startMs - 1L))
        assertEquals(0f, appleSyllableProgress(target, target.startMs), 0.001f)
        val quarter = appleSyllableProgress(target, target.startMs + duration / 4L)
        val half = appleSyllableProgress(target, target.startMs + duration / 2L)
        val threeQuarters = appleSyllableProgress(target, target.startMs + duration * 3L / 4L)
        assertEquals(0.25f, quarter, 0.02f)
        assertEquals(0.5f, half, 0.02f)
        assertEquals(0.75f, threeQuarters, 0.02f)
        assertTrue(quarter < half && half < threeQuarters)
        assertEquals(1f, appleSyllableProgress(target, target.endMs), 0.001f)
        assertEquals(1f, appleSyllableProgress(target, target.endMs + 500L), 0.001f)
    }

    @Test
    fun generatedSyllablesFollowSeekAndPauseAcrossLines() {
        val lines = LrclibLyricsClient.parseLrcLyrics(
            """
                [00:10.00]Alpha beta gamma
                [00:15.00]Delta epsilon zeta
                [00:20.00]Eta theta iota
            """.trimIndent(),
            durationMs = 30_000L,
        )
        val secondLine = lines[1]
        val activeSyllable = secondLine.syllables.first { it.endMs - it.startMs >= 100L }
        val activeIndex = secondLine.syllables.indexOf(activeSyllable)
        val mid = (activeSyllable.startMs + activeSyllable.endMs) / 2L

        // A seek into the middle of line 2 selects line 2 and the correct syllable.
        val group = findActiveLyricGroup(lines, mid, LyricsSyncType.SYLLABLE)
        assertEquals(1, group.primaryIndex)
        assertEquals(activeIndex, appleActiveSyllableIndex(secondLine.syllables, mid))
        val progress = appleSyllableProgress(activeSyllable, mid)
        assertTrue(progress > 0f && progress < 1f)
        assertEquals((mid - activeSyllable.startMs).toFloat() / (activeSyllable.endMs - activeSyllable.startMs), progress, 0.0001f)

        // Paused playback keeps the frozen position and the same partial fill.
        val pausedPosition = computePlaybackPositionMs(
            positionMs = mid,
            durationMs = 180_000L,
            playbackSpeed = 0f,
            lastUpdateElapsedMs = 1_000L,
            nowElapsedMs = 6_000L,
            isPlaying = false,
        )
        assertEquals(mid, pausedPosition)
        assertEquals(progress, appleSyllableProgress(activeSyllable, pausedPosition), 0.0001f)

        // Seeking backwards re-selects the earlier line and resets the wipe.
        val back = lines[0].syllables.first().startMs
        assertEquals(0, findActiveLyricGroup(lines, back, LyricsSyncType.SYLLABLE).primaryIndex)
        assertEquals(0, appleActiveSyllableIndex(lines[0].syllables, back))
        assertEquals(0f, appleSyllableProgress(lines[0].syllables.first(), back), 0.0001f)
    }
}
