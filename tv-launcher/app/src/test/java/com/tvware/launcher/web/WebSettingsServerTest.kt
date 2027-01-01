package com.tvware.launcher.web

import com.tvware.launcher.data.BackgroundMode
import com.tvware.launcher.data.LyricsAnimation
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class WebSettingsServerTest {

    @Test
    fun serverEnforcesTokenAndHandlesSettingsAndBackground() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var state = WebSettingsSnapshot(
            backgroundMode = BackgroundMode.GRADIENT,
            hasCustomBackground = false,
            gridColumns = 5,
            mediaScreenEnabled = true,
            mediaAccessGranted = true,
            lyricsEnabled = true,
            lyricsAnimation = LyricsAnimation.KARAOKE,
            lyricsSyncOffsetMs = 0,
            hasSpicyLyricsKey = false,
            spicyLyricsKeyHint = "",
            autoStartHapp = true,
            hiddenApps = listOf(WebAppItem("com.hidden.app", "Hidden App", isPinned = false)),
            visibleApps = listOf(WebAppItem("com.youtube.tv", "YouTube", isPinned = true)),
        )
        var uploadedBytes: ByteArray? = null
        var clearedBg = false
        var savedApiKey: String? = null

        val server = WebSettingsServer(
            scope = scope,
            preferredPort = 0,
            hostAddressProvider = { "127.0.0.1" },
            handler = object : WebSettingsHandler {
                override suspend fun getSnapshot(): WebSettingsSnapshot = state

                override suspend fun updateSettings(patch: WebSettingsPatch): WebSettingsSnapshot {
                    patch.backgroundMode?.let {
                        state = state.copy(backgroundMode = it)
                        if (it == BackgroundMode.CUSTOM_FILE) {
                            state = state.copy(hasCustomBackground = true, customBackgroundType = "image")
                        }
                    }
                    patch.backgroundBlurPercent?.let { state = state.copy(backgroundBlurPercent = it.coerceIn(0, 100)) }
                    patch.mediaScreenBackground?.let { state = state.copy(mediaScreenBackground = it) }
                    patch.gridColumns?.let { state = state.copy(gridColumns = it) }
                    patch.mediaScreenEnabled?.let { state = state.copy(mediaScreenEnabled = it) }
                    patch.lyricsEnabled?.let { state = state.copy(lyricsEnabled = it) }
                    patch.lyricsAnimation?.let { state = state.copy(lyricsAnimation = it) }
                    patch.lyricsSyncOffsetMs?.let { state = state.copy(lyricsSyncOffsetMs = it) }
                    patch.autoStartHapp?.let { state = state.copy(autoStartHapp = it) }
                    patch.spicyLyricsApiKey?.let {
                        savedApiKey = it
                        state = state.copy(hasSpicyLyricsKey = it.isNotBlank(), spicyLyricsKeyHint = "••••${it.takeLast(4)}")
                    }
                    if (patch.clearSpicyLyricsKey) {
                        savedApiKey = ""
                        state = state.copy(hasSpicyLyricsKey = false, spicyLyricsKeyHint = "")
                    }
                    patch.unhidePackage?.let { pkg ->
                        val item = state.hiddenApps.firstOrNull { it.packageName == pkg }
                        if (item != null) {
                            state = state.copy(
                                hiddenApps = state.hiddenApps.filterNot { it.packageName == pkg },
                                visibleApps = state.visibleApps + item,
                            )
                        }
                    }
                    return state
                }

                override suspend fun saveCustomBackground(bytes: ByteArray): Boolean {
                    uploadedBytes = bytes
                    state = state.copy(
                        backgroundMode = BackgroundMode.CUSTOM_FILE,
                        hasCustomBackground = true,
                        customBackgroundType = "video",
                    )
                    return true
                }

                override suspend fun clearCustomBackground() {
                    clearedBg = true
                    state = state.copy(backgroundMode = BackgroundMode.GRADIENT, hasCustomBackground = false)
                }
            },
        )

        try {
            val info = server.start()
            assertNotNull(info)
            val baseUrl = "http://127.0.0.1:${info!!.port}"

            val unauth = (URL("$baseUrl/api/state").openConnection() as HttpURLConnection)
            assertEquals(401, unauth.responseCode)
            unauth.disconnect()

            val htmlConn = (URL("$baseUrl/?t=${info.token}").openConnection() as HttpURLConnection)
            assertEquals(200, htmlConn.responseCode)
            val html = htmlConn.inputStream.bufferedReader().readText()
            assertTrue(html.contains("TV Launcher"))
            assertTrue(html.contains("Spicy Lyrics"))
            assertTrue(html.contains("data-lyrics-anim"))
            assertTrue(html.contains("Apple Music"))
            assertTrue(html.contains("syncOffsetInput"))
            assertTrue(html.contains("Загрузить фото или видео"))
            assertTrue(html.contains("bgBlurRange"))
            assertTrue(html.contains("Стандартный"))
            assertTrue(html.contains("data-media-bg"))
            assertTrue(html.contains("Обои лаунчера"))
            assertTrue(html.contains("По обложке"))
            htmlConn.disconnect()

            val postConn = (URL("$baseUrl/api/settings").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Auth-Token", info.token)
                setRequestProperty("Content-Type", "application/json")
            }
            postConn.outputStream.use {
                it.write(
                    """{"gridColumns":6,"spicyLyricsApiKey":"sl_sk_secret_9876","unhidePackage":"com.hidden.app","lyricsAnimation":"APPLE","lyricsSyncOffsetMs":-150,"backgroundBlurPercent":35,"mediaScreenBackground":"LAUNCHER_WALLPAPER"}"""
                        .toByteArray(),
                )
            }
            assertEquals(200, postConn.responseCode)
            val updatedJson = JSONObject(postConn.inputStream.bufferedReader().readText())
            assertEquals(6, updatedJson.getInt("gridColumns"))
            assertEquals("APPLE", updatedJson.getString("lyricsAnimation"))
            assertEquals(-150, updatedJson.getInt("lyricsSyncOffsetMs"))
            assertEquals(35, updatedJson.getInt("backgroundBlurPercent"))
            assertEquals("LAUNCHER_WALLPAPER", updatedJson.getString("mediaScreenBackground"))
            assertTrue(updatedJson.getBoolean("hasSpicyLyricsKey"))
            assertEquals("••••9876", updatedJson.getString("spicyLyricsKeyHint"))
            assertFalse(updatedJson.toString().contains("sl_sk_secret_9876"))
            assertEquals("sl_sk_secret_9876", savedApiKey)
            assertEquals(0, updatedJson.getJSONArray("hiddenApps").length())
            postConn.disconnect()

            val uploadConn = (URL("$baseUrl/api/background").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Auth-Token", info.token)
                setRequestProperty("Content-Type", "image/png")
            }
            val sampleBytes = byteArrayOf(1, 2, 3, 4, 5)
            uploadConn.outputStream.use { it.write(sampleBytes) }
            assertEquals(200, uploadConn.responseCode)
            assertArrayEquals(sampleBytes, uploadedBytes)
            uploadConn.disconnect()

            val deleteConn = (URL("$baseUrl/api/background").openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                setRequestProperty("X-Auth-Token", info.token)
            }
            assertEquals(200, deleteConn.responseCode)
            assertTrue(clearedBg)
            deleteConn.disconnect()
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun backgroundUploadStreamsToTempFileClampsBlurAndRejectsOversize() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val uploadDir = Files.createTempDirectory("tv-bg-upload-test").toFile()
        var state = WebSettingsSnapshot(
            backgroundMode = BackgroundMode.GRADIENT,
            hasCustomBackground = false,
            gridColumns = 5,
            mediaScreenEnabled = true,
            mediaAccessGranted = true,
            lyricsEnabled = true,
            lyricsAnimation = LyricsAnimation.APPLE,
            lyricsSyncOffsetMs = 0,
            hasSpicyLyricsKey = false,
            spicyLyricsKeyHint = "",
            autoStartHapp = true,
            hiddenApps = emptyList(),
            visibleApps = emptyList(),
        )
        var uploadedSize = -1L
        var uploadedPrefix = ""
        var uploadedContentType: String? = null
        var rejectUpload = false
        val server = WebSettingsServer(
            scope = scope,
            preferredPort = 0,
            hostAddressProvider = { "127.0.0.1" },
            uploadTempDir = uploadDir,
            handler = object : WebSettingsHandler {
                override suspend fun getSnapshot(): WebSettingsSnapshot = state
                override suspend fun updateSettings(patch: WebSettingsPatch): WebSettingsSnapshot {
                    patch.backgroundBlurPercent?.let { state = state.copy(backgroundBlurPercent = it.coerceIn(0, 100)) }
                    return state
                }
                override suspend fun saveCustomBackground(bytes: ByteArray): Boolean = false
                override suspend fun saveCustomBackgroundFile(file: File, contentType: String?): Boolean {
                    if (rejectUpload) return false
                    uploadedSize = file.length()
                    uploadedPrefix = file.inputStream().use { input ->
                        val bytes = ByteArray(8)
                        val read = input.read(bytes)
                        String(bytes, 0, read.coerceAtLeast(0), StandardCharsets.US_ASCII)
                    }
                    uploadedContentType = contentType
                    state = state.copy(
                        backgroundMode = BackgroundMode.CUSTOM_FILE,
                        hasCustomBackground = true,
                        customBackgroundType = "video",
                    )
                    return true
                }
                override suspend fun clearCustomBackground() = Unit
            },
        )
        try {
            val info = server.start()!!
            val base = "http://127.0.0.1:${info.port}"
            val payload = ByteArray(200_000) { index -> (index % 251).toByte() }
            val upload = (URL("$base/api/background").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("X-Auth-Token", info.token)
                setRequestProperty("Content-Type", "video/mp4")
            }
            upload.outputStream.use { it.write(payload) }
            assertEquals(200, upload.responseCode)
            val uploadedJson = JSONObject(upload.inputStream.bufferedReader().readText())
            assertTrue(uploadedJson.getBoolean("hasCustomBackground"))
            assertEquals("video", uploadedJson.getString("customBackgroundType"))
            assertEquals(payload.size.toLong(), uploadedSize)
            assertEquals(payload.copyOfRange(0, 8).toString(StandardCharsets.US_ASCII), uploadedPrefix)
            assertEquals("video/mp4", uploadedContentType)
            upload.disconnect()
            for (attempt in 0 until 50) {
                if (uploadDir.listFiles().isNullOrEmpty()) break
                Thread.sleep(20)
            }
            assertTrue("temp upload was not cleaned", uploadDir.listFiles().isNullOrEmpty())

            rejectUpload = true
            val invalid = (URL("$base/api/background").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(4)
                setRequestProperty("X-Auth-Token", info.token)
            }
            invalid.outputStream.use { it.write(byteArrayOf(1, 2, 3, 4)) }
            assertEquals(400, invalid.responseCode)
            invalid.disconnect()
            assertTrue(uploadDir.listFiles().isNullOrEmpty())

            val oversized = Socket("127.0.0.1", info.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write(
                    (
                        "POST /api/background HTTP/1.1\r\n" +
                            "Host: 127.0.0.1\r\n" +
                            "X-Auth-Token: ${info.token}\r\n" +
                            "Content-Length: ${120L * 1024L * 1024L}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(StandardCharsets.ISO_8859_1),
                )
                socket.getOutputStream().flush()
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(oversized.orEmpty().contains("413"))

            for ((input, expected) in listOf(150 to 100, -20 to 0)) {
                val patch = (URL("$base/api/settings").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("X-Auth-Token", info.token)
                    setRequestProperty("Content-Type", "application/json")
                }
                patch.outputStream.use { it.write("""{"backgroundBlurPercent":$input}""".toByteArray()) }
                assertEquals(200, patch.responseCode)
                assertEquals(expected, JSONObject(patch.inputStream.bufferedReader().readText()).getInt("backgroundBlurPercent"))
                patch.disconnect()
            }
        } finally {
            server.stop()
            scope.cancel()
            uploadDir.deleteRecursively()
        }
    }

    @Test
    fun idleClientTimeoutDoesNotCrashServer() {
        var uncaught: Throwable? = null
        val handler = CoroutineExceptionHandler { _, throwable -> uncaught = throwable }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        val snapshot = WebSettingsSnapshot(
            backgroundMode = BackgroundMode.GRADIENT,
            hasCustomBackground = false,
            gridColumns = 5,
            mediaScreenEnabled = true,
            mediaAccessGranted = true,
            lyricsEnabled = true,
            lyricsAnimation = LyricsAnimation.KARAOKE,
            lyricsSyncOffsetMs = 0,
            hasSpicyLyricsKey = false,
            spicyLyricsKeyHint = "",
            autoStartHapp = true,
            hiddenApps = emptyList(),
            visibleApps = emptyList(),
        )
        val server = WebSettingsServer(
            scope = scope,
            preferredPort = 0,
            hostAddressProvider = { "127.0.0.1" },
            socketTimeoutMs = 100,
            handler = object : WebSettingsHandler {
                override suspend fun getSnapshot(): WebSettingsSnapshot = snapshot
                override suspend fun updateSettings(patch: WebSettingsPatch): WebSettingsSnapshot = snapshot
                override suspend fun saveCustomBackground(bytes: ByteArray): Boolean = false
                override suspend fun clearCustomBackground() = Unit
            },
        )

        try {
            val info = server.start()
            assertNotNull(info)
            Socket("127.0.0.1", info!!.port).use {
                Thread.sleep(250)
            }
            assertNull(uncaught)

            val conn = (URL("http://127.0.0.1:${info.port}/api/state?t=${info.token}").openConnection() as HttpURLConnection)
            assertEquals(200, conn.responseCode)
            conn.disconnect()
            assertNull(uncaught)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun invalidLyricsAnimationDoesNotOverwriteCurrentStyle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var state = WebSettingsSnapshot(
            backgroundMode = BackgroundMode.GRADIENT,
            hasCustomBackground = false,
            gridColumns = 5,
            mediaScreenEnabled = true,
            mediaAccessGranted = true,
            lyricsEnabled = true,
            lyricsAnimation = LyricsAnimation.APPLE,
            lyricsSyncOffsetMs = 0,
            hasSpicyLyricsKey = false,
            spicyLyricsKeyHint = "",
            autoStartHapp = true,
            hiddenApps = emptyList(),
            visibleApps = emptyList(),
        )
        val server = WebSettingsServer(
            scope = scope,
            preferredPort = 0,
            hostAddressProvider = { "127.0.0.1" },
            handler = object : WebSettingsHandler {
                override suspend fun getSnapshot(): WebSettingsSnapshot = state
                override suspend fun updateSettings(patch: WebSettingsPatch): WebSettingsSnapshot {
                    patch.lyricsAnimation?.let { state = state.copy(lyricsAnimation = it) }
                    patch.lyricsSyncOffsetMs?.let { state = state.copy(lyricsSyncOffsetMs = it) }
                    patch.mediaScreenBackground?.let { state = state.copy(mediaScreenBackground = it) }
                    return state
                }
                override suspend fun saveCustomBackground(bytes: ByteArray): Boolean = false
                override suspend fun clearCustomBackground() = Unit
            },
        )
        try {
            val info = server.start()
            assertNotNull(info)
            val conn = (URL("http://127.0.0.1:${info!!.port}/api/settings").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Auth-Token", info.token)
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write("""{"lyricsAnimation":"BOGUS","mediaScreenBackground":"BOGUS"}""".toByteArray()) }
            assertEquals(200, conn.responseCode)
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            assertEquals("APPLE", json.getString("lyricsAnimation"))
            assertEquals("ARTWORK", json.getString("mediaScreenBackground"))
            conn.disconnect()
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun unauthorizedUploadIsRejectedBeforeBodyReadAndTempFileCreation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val uploadDir = Files.createTempDirectory("tv-bg-auth-test").toFile()
        var saveCalled = false
        val snapshot = WebSettingsSnapshot(
            backgroundMode = BackgroundMode.GRADIENT,
            hasCustomBackground = false,
            gridColumns = 5,
            mediaScreenEnabled = true,
            mediaAccessGranted = true,
            lyricsEnabled = true,
            lyricsAnimation = LyricsAnimation.KARAOKE,
            lyricsSyncOffsetMs = 0,
            hasSpicyLyricsKey = false,
            spicyLyricsKeyHint = "",
            autoStartHapp = true,
            hiddenApps = emptyList(),
            visibleApps = emptyList(),
        )
        val server = WebSettingsServer(
            scope = scope,
            preferredPort = 0,
            hostAddressProvider = { "127.0.0.1" },
            uploadTempDir = uploadDir,
            handler = object : WebSettingsHandler {
                override suspend fun getSnapshot(): WebSettingsSnapshot = snapshot
                override suspend fun updateSettings(patch: WebSettingsPatch): WebSettingsSnapshot = snapshot
                override suspend fun saveCustomBackground(bytes: ByteArray): Boolean {
                    saveCalled = true
                    return true
                }
                override suspend fun saveCustomBackgroundFile(file: File, contentType: String?): Boolean {
                    saveCalled = true
                    return true
                }
                override suspend fun clearCustomBackground() = Unit
            },
        )
        try {
            val info = server.start()
            assertNotNull(info)
            val statusLine = Socket("127.0.0.1", info!!.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write(
                    (
                        "POST /api/background HTTP/1.1\r\n" +
                            "Host: 127.0.0.1\r\n" +
                            "Content-Type: image/png\r\n" +
                            "Content-Length: 1024\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(StandardCharsets.ISO_8859_1),
                )
                socket.getOutputStream().flush()
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(statusLine.orEmpty().contains("401"))
            assertTrue("upload temp dir must stay empty", uploadDir.listFiles().isNullOrEmpty())
            assertFalse(saveCalled)
        } finally {
            server.stop()
            scope.cancel()
            uploadDir.deleteRecursively()
        }
    }

    @Test
    fun qrMatrixEncodesUrlIntoSquareGrid() {
        val matrix = encodeQrMatrix("http://192.168.1.42:8765/?t=abc123", sizePx = 128)
        assertNotNull(matrix)
        assertEquals(128, matrix!!.width)
        assertEquals(128, matrix.height)
        var darkCount = 0
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix.get(x, y)) darkCount++
            }
        }
        assertTrue(darkCount in 100 until (128 * 128))
    }
}
