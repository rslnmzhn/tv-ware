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
            [00:15.000]<00:15.000>Synthetic <00:15.500>second line
            [00:20.5]
        """.trimIndent()

        val lines = LrclibLyricsClient.parseLrcLyrics(lrc, durationMs = 60_000L)

        assertEquals(3, lines.size)
        assertEquals("Synthetic first line", lines[0].text)
        assertEquals(10_000L, lines[0].startMs)
        assertEquals(14_500L, lines[0].endMs)
        assertEquals("Synthetic second line", lines[1].text)
        assertEquals(14_500L, lines[1].startMs)
        assertEquals(29_750L, lines[1].endMs)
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
        assertEquals(LyricsSyncType.LINE, synced.syncType)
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
                        decodedPath.contains("track_name=Synthetic Alpha") -> Triple(200, "", alphaBody)
                        decodedPath.contains("track_name=Rate Limited") -> Triple(429, "Retry-After: 2\r\n", "")
                        decodedPath.contains("track_name=Synthetic Plain") -> Triple(200, "", plainBody)
                        decodedPath.contains("track_name=Synthetic Empty") -> Triple(200, "", "[]")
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
            assertEquals(LyricsSyncType.LINE, (alpha as LyricsState.Ready).data.syncType)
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
            assertEquals(3, requests.get())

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
            assertEquals(4, requests.get())

            val failed = client.fetchLyrics(
                title = "Synthetic Error",
                artist = "Synthetic Artist",
                album = "",
                durationMs = 180_000L,
            )
            assertTrue(failed is LyricsState.Error)
            assertEquals(5, requests.get())
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }
}
