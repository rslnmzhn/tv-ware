package com.tvware.launcher.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class LrclibLyricsTest {

    @Test
    fun parseLrcHandlesOffsetMultipleTagsEnhancedWordsAndEmptyLines() {
        val lrc = """
            [ar:Synthetic Artist]
            [ti:Synthetic Song]
            [offset:+500]
            [00:10.50][00:30.25] Synthetic first line
            [00:15.000]<00:15.000>Synthetic <00:15.500>second <00:15.900>line
            [00:20.5]
        """.trimIndent()

        val lines = LrclibLyricsClient.parseLrcLyrics(lrc, durationMs = 60_000L)

        assertEquals(3, lines.size)
        assertEquals("Synthetic first line", lines[0].text)
        assertEquals(10_000L, lines[0].startMs)
        assertEquals(14_500L, lines[0].endMs)
        assertTrue(lines[0].syllables.isNotEmpty())
        assertEquals("Synthetic second line", lines[1].text)
        assertEquals(14_500L, lines[1].startMs)
        assertEquals(29_750L, lines[1].endMs)
        assertEquals(listOf("Synthetic", "second", "line"), lines[1].syllables.map { it.text })
        assertEquals(listOf(14_500L, 15_000L, 15_400L), lines[1].syllables.map { it.startMs })
        assertEquals(listOf(15_000L, 15_400L, 29_750L), lines[1].syllables.map { it.endMs })
        assertEquals("Synthetic first line", lines[2].text)
        assertEquals(29_750L, lines[2].startMs)
        assertEquals(60_000L, lines[2].endMs)
    }

    @Test
    fun parseLrcWithoutSyncedTextReturnsEmptyList() {
        assertTrue(LrclibLyricsClient.parseLrcLyrics("[ar:Synthetic]\n[00:01.00]\n").isEmpty())
        assertTrue(LrclibLyricsClient.parseLrcLyrics("just a plain synthetic line").isEmpty())
    }

    @Test
    fun enhancedLrcKeepsExactSyllablesAndAmbiguousChunksFallBackToEstimate() {
        val lrc = """
            [00:10.00]<00:10.00>Hel<00:10.20>lo <00:10.60>world
            [00:15.00]<00:15.00>Hello world
            [00:20.00]<00:20.00>Back <00:20.30>again
        """.trimIndent()

        val lines = LrclibLyricsClient.parseLrcLyrics(lrc, durationMs = 30_000L)
        assertEquals(3, lines.size)

        val exact = lines[0]
        assertEquals("Hello world", exact.text)
        assertEquals(10_000L, exact.startMs)
        assertEquals(15_000L, exact.endMs)
        assertEquals(listOf("Hel", "lo", "world"), exact.syllables.map { it.text })
        assertEquals(listOf(true, false, false), exact.syllables.map { it.isPartOfWord })
        assertEquals(listOf(10_000L, 10_200L, 10_600L), exact.syllables.map { it.startMs })
        assertEquals(listOf(10_200L, 10_600L, 15_000L), exact.syllables.map { it.endMs })

        // A timed chunk with two words is ambiguous: estimate this line instead
        // of silently treating the second word as starting at the chunk tag.
        val fallback = lines[1]
        assertEquals("Hello world", fallback.text)
        assertEquals(listOf("Hel", "lo", "world"), fallback.syllables.map { it.text })
        assertEquals(15_000L, fallback.syllables.first().startMs)
        assertTrue(fallback.syllables[1].startMs > 15_000L)
        assertTrue(fallback.syllables.last().endMs < fallback.endMs)

        val exactWords = lines[2]
        assertEquals(listOf("Back", "again"), exactWords.syllables.map { it.text })
        assertEquals(listOf(20_000L,20_300L), exactWords.syllables.map { it.startMs })
        assertEquals(listOf(20_300L, 30_000L), exactWords.syllables.map { it.endMs })
    }

    @Test
    fun standardLineEstimatesSyllablesWithLengthVowelsPunctuationAndPauses() {
        val lrc = """
            [00:10.00]Hello, wonderful world!
            [00:20.00]Synthetic final line
        """.trimIndent()

        val lines = LrclibLyricsClient.parseLrcLyrics(lrc, durationMs = 30_000L)
        assertEquals(2, lines.size)
        val first = lines[0]
        val second = lines[1]
        assertEquals(20_000L, first.endMs)
        assertEquals(30_000L, second.endMs)

        assertEquals(listOf("Hel", "lo,", "won", "der", "ful", "world!"), first.syllables.map { it.text })
        assertEquals(listOf(true, false, true, true, false, false), first.syllables.map { it.isPartOfWord })
        assertEquals(10_000L, first.syllables.first().startMs)
        for (syllable in first.syllables) {
            assertTrue(syllable.startMs >= 10_000L)
            assertTrue(syllable.endMs >= syllable.startMs)
            assertTrue(syllable.endMs <= 20_000L)
        }
        first.syllables.zipWithNext().forEach { (a, b) ->
            assertTrue("Syllables must stay ordered: $a -> $b", b.startMs >= a.endMs)
        }
        // Punctuation after "lo," leaves a real pause before the next word.
        assertTrue(first.syllables[2].startMs > first.syllables[1].endMs)
        // A 10-second line interval is not stretched across a long instrumental pause.
        assertTrue(first.syllables.last().endMs < first.endMs - 1_000L)
        // Duration follows text weight: "world!" is longer than "lo,".
        assertTrue(
            (first.syllables.last().endMs - first.syllables.last().startMs) >
                (first.syllables[1].endMs - first.syllables[1].startMs),
        )

        assertTrue(second.syllables.isNotEmpty())
        assertEquals(20_000L, second.syllables.first().startMs)
        assertTrue(second.syllables.last().endMs < second.endMs)
    }

    @Test
    fun lastLineUsesTrackEndAndCompressesOrLeavesTrailingPause() {
        val tight = LrclibLyricsClient.parseLrcLyrics(
            "[00:58.00]One two three four five six seven eight nine ten",
            durationMs = 60_000L,
        ).single()
        assertEquals(60_000L, tight.endMs)
        assertTrue(tight.syllables.isNotEmpty())
        assertTrue(tight.syllables.all { it.startMs >= 58_000L && it.endMs <= 60_000L })
        assertEquals(60_000L, tight.syllables.last().endMs)

        val longTail = LrclibLyricsClient.parseLrcLyrics(
            "[00:50.00]One two three",
            durationMs = 70_000L,
        ).single()
        assertEquals(70_000L, longTail.endMs)
        assertTrue(longTail.syllables.last().endMs > 50_000L)
        assertTrue(longTail.syllables.last().endMs < 70_000L)

        // No usable track duration, or a duration before the last line: bounded fallback.
        val unknownDuration = LrclibLyricsClient.parseLrcLyrics("[00:50.00]One two three", durationMs = 0L).single()
        assertEquals(58_000L, unknownDuration.endMs)
        assertTrue(unknownDuration.syllables.last().endMs < 58_000L)
        val shortDuration = LrclibLyricsClient.parseLrcLyrics("[00:50.00]One two three", durationMs = 10_000L).single()
        assertEquals(58_000L, shortDuration.endMs)
    }

    @Test
    fun parseSearchPrefersSyncedAndFallsBackToPlainLyrics() {
        val bothJson = """
            [
              {
                "id": 41,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "albumName": "Synthetic Album",
                "duration": 180,
                "instrumental": false,
                "syncedLyrics": null,
                "plainLyrics": "Synthetic plain first\n\nSynthetic plain second"
              },
              {
                "id": 42,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "albumName": "Synthetic Album",
                "duration": 180.4,
                "instrumental": false,
                "syncedLyrics": "[00:10.00]Synthetic timed line\n[00:14.50]Synthetic timed next",
                "plainLyrics": "Synthetic plain first\nSynthetic plain second"
              }
            ]
        """.trimIndent()

        val synced = LrclibLyricsClient.parseLrclibSearch(
            json = bothJson,
            title = "Synthetic Song",
            artist = "Synthetic Artist",
            album = "Synthetic Album",
            durationMs = 180_000L,
        )
        assertNotNull(synced)
        assertEquals("lrclib:42", synced!!.trackId)
        assertEquals(LyricsSyncType.SYLLABLE, synced.syncType)
        assertEquals("lrclib", synced.source)
        assertEquals(LrclibLyricsClient.LRCLIB_ATTRIBUTION, synced.attribution)
        assertEquals("Synthetic timed line", synced.lines[0].text)
        assertEquals(10_000L, synced.lines[0].startMs)
        assertEquals(14_500L, synced.lines[0].endMs)

        val plainJson = """
            [
              {
                "id": 43,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "syncedLyrics": null,
                "plainLyrics": "Synthetic plain first\n\nSynthetic plain second"
              }
            ]
        """.trimIndent()
        val plain = LrclibLyricsClient.parseLrclibSearch(
            json = plainJson,
            title = "Synthetic Song",
            artist = "Synthetic Artist",
            album = "",
            durationMs = 180_000L,
        )
        assertNotNull(plain)
        assertEquals("lrclib:43", plain!!.trackId)
        assertEquals(LyricsSyncType.STATIC, plain.syncType)
        assertEquals(listOf("Synthetic plain first", "Synthetic plain second"), plain.lines.map { it.text })
        assertTrue(plain.lines.all { it.startMs == 0L && it.endMs == 0L && it.syllables.isEmpty() })
        assertEquals(LrclibLyricsClient.LRCLIB_ATTRIBUTION, plain.attribution)
    }

    @Test
    fun parseSearchRejectsWrongArtistDurationAndInstrumentalRecords() {
        val json = """
            [
              {
                "id": 1,
                "trackName": "Synthetic Song",
                "artistName": "Different Artist",
                "duration": 180,
                "syncedLyrics": "[00:01.00]Wrong artist synthetic"
              },
              {
                "id": 2,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 205,
                "syncedLyrics": "[00:01.00]Too long synthetic"
              },
              {
                "id": 3,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "instrumental": true,
                "plainLyrics": null
              },
              {
                "id": 4,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 179.2,
                "syncedLyrics": "[00:02.00]Best duration synthetic"
              }
            ]
        """.trimIndent()

        val data = LrclibLyricsClient.parseLrclibSearch(
            json = json,
            title = "Synthetic Song",
            artist = "Synthetic Artist",
            album = "",
            durationMs = 180_000L,
        )
        assertNotNull(data)
        assertEquals("lrclib:4", data!!.trackId)

        assertNull(
            LrclibLyricsClient.parseLrclibSearch(
                json = "[{\"id\":3,\"trackName\":\"Synthetic Song\",\"artistName\":\"Synthetic Artist\",\"duration\":180,\"instrumental\":true,\"plainLyrics\":\"Synthetic\"}]",
                title = "Synthetic Song",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            ),
        )
    }

    @Test
    fun exactlyMatchingSyncedWinsButLooseMalformedOrWrongDurationSyncedDoesNotDisplacePlain() {
        val json = """
            [
              {
                "id": 10,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "syncedLyrics": null,
                "plainLyrics": "Synthetic exact plain"
              },
              {
                "id": 11,
                "trackName": "Synthetic Song (Live Edit)",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "syncedLyrics": "[00:01.00]Synthetic live line\n[00:03.00]Synthetic live next",
                "plainLyrics": null
              },
              {
                "id": 12,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "syncedLyrics": "[ar:Synthetic]\n[00:01.00]\n",
                "plainLyrics": "Synthetic malformed fallback"
              }
            ]
        """.trimIndent()

        val exactPlain = LrclibLyricsClient.parseLrclibSearch(
            json = json,
            title = "Synthetic Song",
            artist = "Synthetic Artist",
            album = "",
            durationMs = 180_000L,
        )
        assertNotNull(exactPlain)
        assertEquals("lrclib:10", exactPlain!!.trackId)
        assertEquals(LyricsSyncType.STATIC, exactPlain.syncType)
        assertEquals(listOf("Synthetic exact plain"), exactPlain.lines.map { it.text })

        val durationJson = """
            [
              {
                "id": 20,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 180,
                "syncedLyrics": null,
                "plainLyrics": "Synthetic exact duration plain"
              },
              {
                "id": 21,
                "trackName": "Synthetic Song",
                "artistName": "Synthetic Artist",
                "duration": 185,
                "syncedLyrics": "[00:01.00]Synthetic slightly longer version",
                "plainLyrics": null
              }
            ]
        """.trimIndent()
        val durationPlain = LrclibLyricsClient.parseLrclibSearch(
            json = durationJson,
            title = "Synthetic Song",
            artist = "Synthetic Artist",
            album = "",
            durationMs = 180_000L,
        )
        assertNotNull(durationPlain)
        assertEquals("lrclib:20", durationPlain!!.trackId)
        assertEquals(LyricsSyncType.STATIC, durationPlain.syncType)

        assertNull(
            LrclibLyricsClient.parseLrclibSearch(
                json = "[{\"id\":22,\"trackName\":\"Synthetic Song\",\"artistName\":\"Synthetic Artist\",\"duration\":180,\"syncedLyrics\":\"[ar:Synthetic]\\nnot timed\",\"plainLyrics\":null}]",
                title = "Synthetic Song",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            ),
        )
    }

    @Test
    fun clientUpgradesPlainOnlySearchResultViaMatchingSyncedFallback() = runBlocking {
        val requests = AtomicInteger(0)
        val seenPaths = CopyOnWriteArrayList<String>()
        val seenHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1))
                    val requestLine = reader.readLine() ?: return@use
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    requests.incrementAndGet()
                    val rawPath = requestLine.split(' ').getOrNull(1).orEmpty()
                    val decodedPath = URLDecoder.decode(rawPath, StandardCharsets.UTF_8.name())
                    seenPaths += rawPath
                    seenHeaders += headers

                    val fallbackPlain = """
                        [{
                          "id": 201,
                          "trackName": "Synthetic Fallback",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "instrumental": false,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic fallback line\nSynthetic fallback next"
                        }]
                    """.trimIndent()
                    val fallbackSynced = """
                        [{
                          "id": 201,
                          "trackName": "Synthetic Fallback",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "instrumental": false,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic fallback line\nSynthetic fallback next"
                        },{
                          "id": 202,
                          "trackName": "Synthetic Fallback",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "instrumental": false,
                          "syncedLyrics": "[00:01.00]Synthetic fallback line\n[00:03.00]Synthetic fallback next",
                          "plainLyrics": "Synthetic fallback line\nSynthetic fallback next"
                        }]
                    """.trimIndent()
                    val noUpgradePlain = """
                        [{
                          "id": 301,
                          "trackName": "Synthetic NoUpgrade",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic no upgrade plain"
                        }]
                    """.trimIndent()
                    val noUpgradeFallback = """
                        [{
                          "id": 301,
                          "trackName": "Synthetic NoUpgrade",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic no upgrade plain"
                        },{
                          "id": 302,
                          "trackName": "Different Synthetic Tune",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "syncedLyrics": "[00:01.00]Synthetic wrong song line",
                          "plainLyrics": null
                        }]
                    """.trimIndent()
                    val exactGetPlain = """
                        [{
                          "id": 401,
                          "trackName": "Synthetic ExactGet",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic get plain"
                        }]
                    """.trimIndent()
                    val exactGetSynced = """
                        {
                          "id": 402,
                          "trackName": "Synthetic ExactGet",
                          "artistName": "Synthetic Artist",
                          "duration": 180.4,
                          "instrumental": false,
                          "syncedLyrics": "[00:01.00]Synthetic get synced\n[00:03.00]Synthetic get next",
                          "plainLyrics": "Synthetic get synced\nSynthetic get next"
                        }
                    """.trimIndent()
                    val (status, body) = when {
                        decodedPath.startsWith("/api/get?") &&
                            decodedPath.contains("track_name=Synthetic ExactGet") -> 200 to exactGetSynced
                        decodedPath.contains("q=Synthetic Fallback") -> 200 to fallbackSynced
                        decodedPath.contains("track_name=Synthetic Fallback") -> 200 to fallbackPlain
                        decodedPath.contains("q=Synthetic NoUpgrade") -> 200 to noUpgradeFallback
                        decodedPath.contains("track_name=Synthetic NoUpgrade") -> 200 to noUpgradePlain
                        decodedPath.contains("q=Synthetic ExactGet") -> 200 to "[]"
                        decodedPath.contains("track_name=Synthetic ExactGet") -> 200 to exactGetPlain
                        else -> 404 to ""
                    }
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    val responseHeader =
                        "HTTP/1.1 $status Test\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().apply {
                        write(responseHeader.toByteArray(StandardCharsets.ISO_8859_1))
                        if (bytes.isNotEmpty()) write(bytes)
                        flush()
                    }
                }
            }
        }
        try {
            val client = LrclibLyricsClient(baseUrl = "http://127.0.0.1:${server.localPort}")
            val upgraded = client.fetchLyrics(
                title = "Synthetic Fallback",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(upgraded is LyricsState.Ready)
            assertEquals(LyricsSyncType.SYLLABLE, (upgraded as LyricsState.Ready).data.syncType)
            assertEquals("lrclib:202", upgraded.data.trackId)
            assertEquals(2, requests.get())
            val secondPath = URLDecoder.decode(seenPaths[1], StandardCharsets.UTF_8.name())
            assertTrue(secondPath.contains("q=Synthetic Fallback Synthetic Artist"))
            assertEquals(LrclibLyricsClient.CLIENT_USER_AGENT, seenHeaders[1]["user-agent"])
            assertFalse(seenHeaders[1].containsKey("authorization"))

            val plain = client.fetchLyrics(
                title = "Synthetic NoUpgrade",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(plain is LyricsState.Ready)
            assertEquals(LyricsSyncType.STATIC, (plain as LyricsState.Ready).data.syncType)
            assertEquals("lrclib:301", (plain as LyricsState.Ready).data.trackId)
            assertEquals(5, requests.get())

            val exactGet = client.fetchLyrics(
                title = "Synthetic ExactGet",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(exactGet is LyricsState.Ready)
            assertEquals(LyricsSyncType.SYLLABLE, (exactGet as LyricsState.Ready).data.syncType)
            assertEquals("lrclib:402", exactGet.data.trackId)
            assertEquals(8, requests.get())
            val getPath = URLDecoder.decode(seenPaths[7], StandardCharsets.UTF_8.name())
            assertTrue(getPath.startsWith("/api/get?"))
            assertTrue(getPath.contains("track_name=Synthetic ExactGet"))
            assertTrue(getPath.contains("duration=180"))
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }

    @Test
    fun clientSearchesWithoutKeyCachesAndHonorsRetryAfter() = runBlocking {
        val requests = AtomicInteger(0)
        val seenPaths = CopyOnWriteArrayList<String>()
        val seenHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1))
                    val requestLine = reader.readLine() ?: return@use
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    requests.incrementAndGet()
                    val rawPath = requestLine.split(' ').getOrNull(1).orEmpty()
                    val decodedPath = URLDecoder.decode(rawPath, StandardCharsets.UTF_8.name())
                    seenPaths += rawPath
                    seenHeaders += headers

                    val alphaBody = """
                        [{
                          "id": 101,
                          "trackName": "Synthetic Alpha",
                          "artistName": "Synthetic Artist",
                          "albumName": "Synthetic Album",
                          "duration": 180,
                          "instrumental": false,
                          "syncedLyrics": "[00:01.00]Synthetic alpha line\n[00:03.50]Synthetic alpha next",
                          "plainLyrics": "Synthetic alpha line\nSynthetic alpha next"
                        }]
                    """.trimIndent()
                    val plainBody = """
                        [{
                          "id": 102,
                          "trackName": "Synthetic Plain",
                          "artistName": "Synthetic Artist",
                          "duration": 180,
                          "instrumental": false,
                          "syncedLyrics": null,
                          "plainLyrics": "Synthetic plain fallback"
                        }]
                    """.trimIndent()
                    val (status, extraHeaders, body) = when {
                        decodedPath.startsWith("/api/get?") -> Triple(404, "", "")
                        decodedPath.contains("track_name=Synthetic Alpha") -> Triple(200, "", alphaBody)
                        decodedPath.contains("track_name=Rate Limited") -> Triple(429, "Retry-After: 2\r\n", "")
                        decodedPath.contains("track_name=Synthetic Plain") -> Triple(200, "", plainBody)
                        decodedPath.contains("q=Synthetic Plain") -> Triple(200, "", "[]")
                        decodedPath.contains("track_name=Synthetic Empty") ||
                            decodedPath.contains("q=Synthetic Empty") -> Triple(200, "", "[]")
                        decodedPath.contains("track_name=Synthetic Error") -> Triple(500, "", "")
                        else -> Triple(404, "", "")
                    }
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    val responseHeader =
                        "HTTP/1.1 $status Test\r\n${extraHeaders}Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().apply {
                        write(responseHeader.toByteArray(StandardCharsets.ISO_8859_1))
                        if (bytes.isNotEmpty()) write(bytes)
                        flush()
                    }
                }
            }
        }
        try {
            val now = AtomicLong(1_000_000L)
            val client = LrclibLyricsClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                nowMs = { now.get() },
            )

            val alpha = client.fetchLyrics(
                title = "Synthetic Alpha",
                artist = "Synthetic Artist",
                album = "Synthetic Album",
                durationMs = 180_000L,
            )
            assertTrue(alpha is LyricsState.Ready)
            assertEquals(LyricsSyncType.SYLLABLE, (alpha as LyricsState.Ready).data.syncType)
            assertEquals(1, requests.get())
            val decodedFirst = URLDecoder.decode(seenPaths[0], StandardCharsets.UTF_8.name())
            assertTrue(decodedFirst.contains("track_name=Synthetic Alpha"))
            assertTrue(decodedFirst.contains("artist_name=Synthetic Artist"))
            assertTrue(decodedFirst.contains("album_name=Synthetic Album"))
            assertEquals(LrclibLyricsClient.CLIENT_USER_AGENT, seenHeaders[0]["user-agent"])
            assertFalse(seenHeaders[0].containsKey("authorization"))

            val cached = client.fetchLyrics(
                title = "  synthetic alpha ",
                artist = "SYNTHETIC ARTIST",
                album = "Synthetic Album",
                durationMs = 180_200L,
            )
            assertTrue(cached is LyricsState.Ready)
            assertEquals(1, requests.get())

            val limited = client.fetchLyrics(
                title = "Rate Limited",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(limited is LyricsState.Error)
            assertEquals(2, requests.get())

            val duringCooldown = client.fetchLyrics(
                title = "Synthetic Plain",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(duringCooldown is LyricsState.Error)
            assertEquals(2, requests.get())

            now.addAndGet(2_000L)
            val plain = client.fetchLyrics(
                title = "Synthetic Plain",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(plain is LyricsState.Ready)
            assertEquals(LyricsSyncType.STATIC, (plain as LyricsState.Ready).data.syncType)
            assertEquals(5, requests.get())
            assertTrue(URLDecoder.decode(seenPaths[3], StandardCharsets.UTF_8.name()).contains("q=Synthetic Plain Synthetic Artist"))
            assertTrue(URLDecoder.decode(seenPaths[4], StandardCharsets.UTF_8.name()).contains("/api/get?"))

            val empty = client.fetchLyrics(
                title = "Synthetic Empty",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertEquals(LyricsState.NotFound, empty)
            val emptyCached = client.fetchLyrics(
                title = "Synthetic Empty",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertEquals(LyricsState.NotFound, emptyCached)
            assertEquals(8, requests.get())

            val failed = client.fetchLyrics(
                title = "Synthetic Error",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(failed is LyricsState.Error)
            assertEquals(9, requests.get())
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }
}
