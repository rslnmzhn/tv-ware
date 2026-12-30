package com.tvware.launcher.remote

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
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class RemoteServerTest {

    private class FakeBridge : RemoteBridge {
        var status = RemoteStatus(
            name = "Test TV",
            volume = 30,
            muted = false,
            brightness = 80,
            sleepRemainingSec = 0,
            media = RemoteMediaStatus(
                title = "Song",
                artist = "Artist",
                positionMs = 1000,
                durationMs = 200000,
                playing = true,
            ),
            favorites = listOf("com.example.app"),
        )
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var mediaResult: String? = null
        var sleepResult: String? = null
        var globalActionResult: String? = null
        var commitResult: String? = null
        var committedBytes: ByteArray? = null
        var committedMime: String? = null
        var capabilities = RemoteCapabilities(stream = true, touch = true, text = true)
        var streamStartError: String? = null
        var touchError: String? = null
        var scrollError: String? = null
        var textError: String? = null
        val streamRequests = Collections.synchronizedList(mutableListOf<RemoteStreamRequest>())
        val stopStreamReasons = Collections.synchronizedList(mutableListOf<String>())
        @Volatile
        var lastSink: RemoteStreamSink? = null

        override suspend fun status(): RemoteStatus = status
        override suspend fun apps(): List<RemoteApp> = listOf(
            RemoteApp("com.example.app", "Example App", "iVBORw0KGgo="),
        )

        override suspend fun launch(packageName: String): String? {
            calls.add("launch:$packageName")
            return if (packageName == "com.example.app") null else "not_found"
        }

        override suspend fun setVolume(percent: Int): String? {
            calls.add("volume:$percent")
            status = status.copy(volume = percent)
            return null
        }

        override suspend fun setMuted(muted: Boolean): String? {
            calls.add("mute:$muted")
            status = status.copy(muted = muted)
            return null
        }

        override suspend fun setBrightness(percent: Int): String? {
            calls.add("brightness:$percent")
            status = status.copy(brightness = percent)
            return null
        }

        override suspend fun setSleepTimer(minutes: Int): String? {
            calls.add("sleep:$minutes")
            sleepResult?.let { return it }
            status = status.copy(sleepRemainingSec = if (minutes == 0) 0 else minutes * 60L)
            return null
        }

        override suspend fun media(action: String, positionMs: Long?): String? {
            calls.add("media:$action:${positionMs ?: ""}")
            return mediaResult
        }

        override suspend fun performGlobalAction(action: Int): String? {
            calls.add("key:$action")
            return globalActionResult
        }

        override suspend fun commitWallpaper(file: File, mime: String): String? {
            committedBytes = file.readBytes()
            committedMime = mime
            calls.add("wallpaper:${file.length()}:$mime")
            return commitResult
        }

        override suspend fun setWallpaperBlur(percent: Int): String? {
            calls.add("blur:$percent")
            return null
        }

        override suspend fun setLyricsEnabled(enabled: Boolean): String? {
            calls.add("lyrics:$enabled")
            return null
        }

        override suspend fun capabilities(): RemoteCapabilities = capabilities

        override suspend fun startStream(request: RemoteStreamRequest, sink: RemoteStreamSink): String? {
            calls.add("stream:${request.maxSize}:${request.fps}:${request.bitrate}")
            streamStartError?.let { return it }
            streamRequests.add(request)
            lastSink = sink
            return null
        }

        override suspend fun stopStream(reason: String) {
            calls.add("stopStream:$reason")
            stopStreamReasons.add(reason)
            lastSink = null
        }

        override suspend fun touch(action: String, x: Float, y: Float): String? {
            calls.add("touch:$action:${fmt(x)}:${fmt(y)}")
            return touchError
        }

        override suspend fun scroll(x: Float, y: Float, delta: Float): String? {
            calls.add("scroll:${fmt(x)}:${fmt(y)}:${fmt(delta)}")
            return scrollError
        }

        private fun fmt(value: Float): String = String.format(java.util.Locale.US, "%.3f", value)

        override suspend fun text(text: String): String? {
            calls.add("text:$text")
            return textError
        }
    }

    private class TestEnvironment(
        val limits: RemoteLimits = RemoteLimits(),
        val bridge: FakeBridge = FakeBridge(),
    ) : Closeable {
        val dir: File = Files.createTempDirectory("tvware-remote-server").toFile()
        val identityDir: File = File(dir, "identity").apply { mkdirs() }
        val uploadDir: File = File(dir, "uploads").apply { mkdirs() }
        val identity: RemoteTlsIdentity = RemoteTlsIdentity.loadOrCreate(identityDir)
        val store: RemoteDeviceStore = RemoteDeviceStore(File(dir, "devices.json"))
        val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server: RemoteServer = RemoteServer(
            scope = scope,
            identity = identity,
            store = store,
            bridge = bridge,
            uploadDir = uploadDir,
            preferredPort = 0,
            limits = limits,
            clock = { System.currentTimeMillis() },
        )
        val port: Int = server.start() ?: error("server did not start")

        override fun close() {
            server.stop()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private class TestClient(
        pinnedFingerprint: String?,
        host: String,
        port: Int,
        path: String = "/v1",
    ) : Closeable {
        private val socket: SSLSocket
        private val input: InputStream
        private val output: OutputStream
        val pushEvents = Collections.synchronizedList(mutableListOf<JSONObject>())
        private val pendingBinary = java.util.ArrayDeque<ByteArray>()
        var closed = false
            private set

        init {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val cert = chain?.firstOrNull() ?: throw CertificateException("no cert")
                    val fingerprint = RemoteTlsIdentity.sha256Hex(cert.encoded)
                    if (pinnedFingerprint != null && fingerprint != pinnedFingerprint) {
                        throw CertificateException("certificate pin mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            socket = context.socketFactory.createSocket(host, port) as SSLSocket
            socket.soTimeout = 4000
            socket.startHandshake()
            input = socket.inputStream
            output = socket.outputStream

            val keyBytes = ByteArray(16)
            SecureRandom().nextBytes(keyBytes)
            val key = Base64.getEncoder().encodeToString(keyBytes)
            val request = "GET $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
            output.write(request.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
            val response = readHeaderBlock()
            require(response.startsWith("HTTP/1.1 101")) { "unexpected handshake: $response" }
        }

        fun sendText(text: String) {
            sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
        }

        fun sendBinary(bytes: ByteArray) {
            sendFrame(0x2, bytes)
        }

        fun request(id: Int, body: JSONObject): JSONObject {
            val payload = JSONObject(body.toString()).put("id", id)
            sendText(payload.toString())
            return awaitResponse(id)
        }

        fun awaitResponse(id: Int): JSONObject {
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                val frame = readRawFrame(remaining) ?: error("connection closed awaiting id=$id")
                when (frame.first) {
                    0x2 -> {
                        pendingBinary.addLast(frame.second)
                        continue
                    }
                    0x1 -> {
                        val json = JSONObject(String(frame.second, StandardCharsets.UTF_8))
                        if (json.has("event")) {
                            pushEvents.add(json)
                            continue
                        }
                        if (json.opt("id") == id) return json
                    }
                    else -> continue
                }
            }
            error("timeout awaiting response id=$id")
        }

        fun readRawFrame(timeoutMs: Int = 3000): Pair<Int, ByteArray>? {
            socket.soTimeout = timeoutMs.coerceAtLeast(1)
            return try {
                readMessage()
            } catch (_: SocketTimeoutException) {
                null
            } catch (_: EOFException) {
                closed = true
                null
            }
        }

        fun nextStreamEvent(timeoutMs: Int = 3000): JSONObject? {
            synchronized(pushEvents) {
                val index = pushEvents.indexOfFirst { it.optString("event") == "stream" }
                if (index >= 0) return pushEvents.removeAt(index)
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                val frame = readRawFrame(remaining) ?: return null
                when (frame.first) {
                    0x2 -> pendingBinary.addLast(frame.second)
                    0x1 -> {
                        val json = JSONObject(String(frame.second, StandardCharsets.UTF_8))
                        if (json.optString("event") == "stream") return json
                        pushEvents.add(json)
                    }
                    0x8 -> return null
                }
            }
            return null
        }

        fun nextBinaryFrame(timeoutMs: Int = 3000): ByteArray? {
            if (pendingBinary.isNotEmpty()) return pendingBinary.removeFirst()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                val frame = readRawFrame(remaining) ?: return null
                when (frame.first) {
                    0x2 -> return frame.second
                    0x1 -> pushEvents.add(JSONObject(String(frame.second, StandardCharsets.UTF_8)))
                    0x8 -> return null
                }
            }
            return null
        }



        fun readEvent(timeoutMs: Long = 3000): JSONObject? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                socket.soTimeout = remaining
                val text = try {
                    readTextMessageOrNull()
                } catch (_: SocketTimeoutException) {
                    return null
                } catch (_: EOFException) {
                    return null
                } ?: return null
                val json = JSONObject(text)
                if (json.has("event")) {
                    pushEvents.add(json)
                    return json
                }
            }
            return null
        }

        fun readTextMessageOrNull(): String? {
            val message = readMessage() ?: run {
                closed = true
                return null
            }
            if (message.first != 0x1) return ""
            return String(message.second, StandardCharsets.UTF_8)
        }

        fun readUntilClosed(timeoutMs: Int = 3000): Boolean {
            socket.soTimeout = timeoutMs
            return try {
                while (true) {
                    val message = readMessage() ?: return true
                    if (message.first == 0x8) return true
                }
                @Suppress("UNREACHABLE_CODE")
                true
            } catch (_: EOFException) {
                true
            } catch (_: SocketTimeoutException) {
                false
            } catch (_: Exception) {
                closed = true
                true
            }
        }

        private fun readMessage(): Pair<Int, ByteArray>? {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val opcode = first and 0x0F
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = ((input.read() shl 8) or input.read()).toLong()
            } else if (length == 127L) {
                length = 0L
                repeat(8) { length = (length shl 8) or input.read().toLong() }
            }
            val payload = ByteArray(length.toInt())
            var offset = 0
            while (offset < payload.size) {
                val read = input.read(payload, offset, payload.size - offset)
                if (read < 0) throw EOFException()
                offset += read
            }
            return opcode to payload
        }

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            val out = java.io.ByteArrayOutputStream()
            out.write(0x80 or opcode)
            when {
                payload.size < 126 -> out.write(0x80 or payload.size)
                payload.size <= 0xFFFF -> {
                    out.write(0x80 or 126)
                    out.write((payload.size ushr 8) and 0xFF)
                    out.write(payload.size and 0xFF)
                }
                else -> {
                    out.write(0x80 or 127)
                    val size = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) out.write(((size ushr shift) and 0xFF).toInt())
                }
            }
            val mask = ByteArray(4)
            SecureRandom().nextBytes(mask)
            out.write(mask)
            for (i in payload.indices) {
                out.write(payload[i].toInt() xor mask[i and 3].toInt())
            }
            output.write(out.toByteArray())
            output.flush()
        }

        private fun readHeaderBlock(): String {
            val out = java.io.ByteArrayOutputStream()
            while (out.size() < 16 * 1024) {
                val b = input.read()
                if (b < 0) break
                out.write(b)
                if (out.size() >= 4) {
                    val bytes = out.toByteArray()
                    val n = bytes.size
                    if (bytes[n - 4] == 13.toByte() && bytes[n - 3] == 10.toByte() &&
                        bytes[n - 2] == 13.toByte() && bytes[n - 1] == 10.toByte()
                    ) {
                        return String(bytes, StandardCharsets.ISO_8859_1)
                    }
                }
            }
            return String(out.toByteArray(), StandardCharsets.ISO_8859_1)
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private fun awaitPending(server: RemoteServer, timeoutMs: Long = 3000): RemotePairRequest {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            server.pendingPairRequests.value.firstOrNull()?.let { return it }
            Thread.sleep(15)
        }
        error("no pending pair request")
    }

    private fun jsonOf(vararg pairs: Pair<String, Any>): JSONObject =
        JSONObject().apply { pairs.forEach { (key, value) -> put(key, value) } }

    private fun awaitCondition(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("condition timed out", condition())
    }

    private fun assertPts(packet: ByteArray, expected: Long) {
        var actual = 0L
        for (i in 0 until 8) {
            actual = (actual shl 8) or (packet[1 + i].toLong() and 0xFF)
        }
        assertEquals(expected, actual)
    }

    @Test
    fun streamCapabilitiesFramesTouchAndTwoClientConflict() {
        val env = TestEnvironment(RemoteLimits(requestBurst = 1000, requestPerSecond = 1000.0))
        try {
            TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port).use { c1 ->
                TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port).use { c2 ->
                    c1.sendText(jsonOf("op" to "pair", "id" to 500, "name" to "Client One").toString())
                    val p1 = awaitPending(env.server)
                    assertTrue(env.server.approvePair(p1.id))
                    assertTrue(c1.awaitResponse(500).getBoolean("ok"))
                    c2.sendText(jsonOf("op" to "pair", "id" to 501, "name" to "Client Two").toString())
                    val p2 = awaitPending(env.server)
                    assertTrue(env.server.approvePair(p2.id))
                    assertTrue(c2.awaitResponse(501).getBoolean("ok"))

                    var response = c1.request(1, jsonOf("op" to "capabilities"))
                    assertTrue(response.getBoolean("ok"))
                    var caps = response.getJSONObject("data")
                    assertEquals(3, caps.length())
                    assertTrue(caps.getBoolean("stream"))
                    assertTrue(caps.getBoolean("touch"))
                    assertTrue(caps.getBoolean("text"))

                    env.bridge.capabilities = RemoteCapabilities(stream = false, touch = false, text = false)
                    caps = c1.request(2, jsonOf("op" to "capabilities")).getJSONObject("data")
                    assertFalse(caps.getBoolean("stream"))
                    assertFalse(caps.getBoolean("touch"))
                    assertFalse(caps.getBoolean("text"))
                    assertEquals("unsupported", c1.request(3, jsonOf("op" to "streamStart")).getString("error"))
                    env.bridge.capabilities = RemoteCapabilities(stream = true, touch = true, text = true)

                    assertEquals(
                        "invalid_request",
                        c1.request(4, jsonOf("op" to "streamStart", "maxSize" to "big")).getString("error"),
                    )
                    response = c1.request(
                        10,
                        jsonOf(
                            "op" to "streamStart",
                            "maxSize" to 1280,
                            "fps" to 30,
                            "bitrate" to 4_000_000,
                        ),
                    )
                    assertTrue(response.getBoolean("ok"))
                    var event = c1.nextStreamEvent()!!
                    assertEquals("stream", event.getString("event"))
                    var data = event.getJSONObject("data")
                    assertEquals("pending", data.getString("state"))
                    assertEquals(0, data.getInt("width"))
                    assertEquals(0, data.getInt("height"))
                    assertEquals("", data.getString("reason"))
                    assertEquals(RemoteStreamRequest(1280, 30, 4_000_000), env.bridge.streamRequests.last())

                    // Second client gets a clear conflict error and cannot inject input.
                    assertEquals("busy", c2.request(11, jsonOf("op" to "streamStart")).getString("error"))
                    assertEquals(
                        "stream_required",
                        c1.request(12, jsonOf("op" to "touch", "action" to "down", "x" to 0.5, "y" to 0.5))
                            .getString("error"),
                    )
                    assertEquals(
                        "forbidden",
                        c2.request(
                            13,
                            jsonOf("op" to "touch", "action" to "down", "x" to 0.5, "y" to 0.5),
                        ).getString("error"),
                    )

                    val sink = env.bridge.lastSink!!
                    sink.onEvent(RemoteStreamEvent("started", 1280, 720, ""))
                    event = c1.nextStreamEvent()!!
                    data = event.getJSONObject("data")
                    assertEquals("started", data.getString("state"))
                    assertEquals(1280, data.getInt("width"))
                    assertEquals(720, data.getInt("height"))
                    assertEquals("", data.getString("reason"))

                    assertTrue(c2.request(2, jsonOf("op" to "status")).getBoolean("ok"))
                    assertTrue(c2.pushEvents.none { it.optString("event") == "stream" })

                    val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte())
                    sink.onFrame(1, 0L, config)
                    val configPacket = c1.nextBinaryFrame()!!
                    assertEquals(1, configPacket[0].toInt())
                    assertPts(configPacket, 0L)
                    assertArrayEquals(config, configPacket.copyOfRange(9, configPacket.size))

                    val key = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22)
                    sink.onFrame(2, 0x0102030405L, key)
                    val keyPacket = c1.nextBinaryFrame()!!
                    assertEquals(2, keyPacket[0].toInt())
                    assertPts(keyPacket, 0x0102030405L)
                    assertArrayEquals(key, keyPacket.copyOfRange(9, keyPacket.size))

                    val inter = byteArrayOf(0, 0, 1, 0x41, 0x01)
                    sink.onFrame(0, 777L, inter)
                    val interPacket = c1.nextBinaryFrame()!!
                    assertEquals(0, interPacket[0].toInt())
                    assertPts(interPacket, 777L)
                    assertArrayEquals(inter, interPacket.copyOfRange(9, interPacket.size))
                    assertNull(c2.nextBinaryFrame(300))

                    assertTrue(
                        c1.request(20, jsonOf("op" to "touch", "action" to "down", "x" to 0.25, "y" to 0.5))
                            .getBoolean("ok"),
                    )
                    assertTrue(
                        c1.request(21, jsonOf("op" to "touch", "action" to "move", "x" to 0.3, "y" to 0.6))
                            .getBoolean("ok"),
                    )
                    assertTrue(
                        c1.request(22, jsonOf("op" to "touch", "action" to "up", "x" to 0.3, "y" to 0.6))
                            .getBoolean("ok"),
                    )
                    assertTrue(
                        c1.request(
                            23,
                            jsonOf("op" to "scroll", "x" to 0.5, "y" to 0.5, "delta" to 1.5),
                        ).getBoolean("ok"),
                    )
                    assertTrue(c1.request(24, jsonOf("op" to "text", "text" to "hello")).getBoolean("ok"))
                    assertTrue(env.bridge.calls.contains("touch:down:0.250:0.500"))
                    assertTrue(env.bridge.calls.contains("touch:move:0.300:0.600"))
                    assertTrue(env.bridge.calls.contains("touch:up:0.300:0.600"))
                    assertTrue(env.bridge.calls.contains("scroll:0.500:0.500:1.500"))
                    assertTrue(env.bridge.calls.contains("text:hello"))

                    assertEquals(
                        "invalid_request",
                        c1.request(25, jsonOf("op" to "touch", "action" to "down", "x" to 1.2, "y" to 0.5))
                            .getString("error"),
                    )
                    assertEquals(
                        "invalid_request",
                        c1.request(26, jsonOf("op" to "scroll", "x" to 0.5, "y" to 0.5)).getString("error"),
                    )
                    assertEquals(
                        "invalid_request",
                        c1.request(27, jsonOf("op" to "text", "text" to "x".repeat(1001))).getString("error"),
                    )
                    assertEquals(
                        "forbidden",
                        c2.request(28, jsonOf("op" to "scroll", "x" to 0.5, "y" to 0.5, "delta" to 1.0))
                            .getString("error"),
                    )
                    env.bridge.touchError = "touch_disabled"
                    assertEquals(
                        "touch_disabled",
                        c1.request(29, jsonOf("op" to "touch", "action" to "up", "x" to 0.3, "y" to 0.6))
                            .getString("error"),
                    )
                    env.bridge.touchError = null

                    assertTrue(c1.request(30, jsonOf("op" to "streamStop")).getBoolean("ok"))
                    event = c1.nextStreamEvent()!!
                    data = event.getJSONObject("data")
                    assertEquals("stopped", data.getString("state"))
                    assertEquals(1280, data.getInt("width"))
                    assertEquals(720, data.getInt("height"))
                    assertEquals("client_stop", data.getString("reason"))
                    awaitCondition { env.bridge.stopStreamReasons.contains("client_stop") }
                    assertEquals(
                        "stream_required",
                        c1.request(31, jsonOf("op" to "touch", "action" to "down", "x" to 0.1, "y" to 0.1))
                            .getString("error"),
                    )

                    // Error event releases the stream slot for the next client.
                    assertTrue(c2.request(32, jsonOf("op" to "streamStart")).getBoolean("ok"))
                    c2.nextStreamEvent()!!
                    env.bridge.lastSink!!.onEvent(RemoteStreamEvent("error", 0, 0, "consent_denied"))
                    event = c2.nextStreamEvent()!!
                    data = event.getJSONObject("data")
                    assertEquals("error", data.getString("state"))
                    assertEquals("consent_denied", data.getString("reason"))
                    assertTrue(c2.request(33, jsonOf("op" to "streamStart")).getBoolean("ok"))
                    c2.nextStreamEvent()!!
                }
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun streamStopsOnDisconnectRevokeAndServerStop() {
        val env = TestEnvironment(RemoteLimits(requestBurst = 1000, requestPerSecond = 1000.0))
        try {
            val first = TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port)
            first.sendText(jsonOf("op" to "pair", "id" to 1, "name" to "Disconnect Client").toString())
            val pending = awaitPending(env.server)
            assertTrue(env.server.approvePair(pending.id))
            assertTrue(first.awaitResponse(1).getBoolean("ok"))
            assertTrue(first.request(2, jsonOf("op" to "streamStart")).getBoolean("ok"))
            first.nextStreamEvent()!!
            env.bridge.lastSink!!.onEvent(RemoteStreamEvent("started", 960, 540, ""))
            first.nextStreamEvent()!!
            first.close()
            awaitCondition { env.bridge.stopStreamReasons.contains("disconnected") }

            TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port).use { second ->
                second.sendText(jsonOf("op" to "pair", "id" to 1, "name" to "Revoke Client").toString())
                val p2 = awaitPending(env.server)
                assertTrue(env.server.approvePair(p2.id))
                assertTrue(second.awaitResponse(1).getBoolean("ok"))
                assertTrue(second.request(2, jsonOf("op" to "streamStart")).getBoolean("ok"))
                second.nextStreamEvent()!!
                env.bridge.lastSink!!.onEvent(RemoteStreamEvent("started", 960, 540, ""))
                second.nextStreamEvent()!!
                val deviceId = env.server.devices.value.first { it.name == "Revoke Client" }.id
                assertTrue(env.server.revokeDevice(deviceId))
                awaitCondition { env.bridge.stopStreamReasons.contains("revoked") }
            }

            val third = TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port)
            third.sendText(jsonOf("op" to "pair", "id" to 1, "name" to "Server Stop Client").toString())
            val p3 = awaitPending(env.server)
            assertTrue(env.server.approvePair(p3.id))
            assertTrue(third.awaitResponse(1).getBoolean("ok"))
            assertTrue(third.request(2, jsonOf("op" to "streamStart")).getBoolean("ok"))
            third.nextStreamEvent()!!
            env.bridge.lastSink!!.onEvent(RemoteStreamEvent("started", 960, 540, ""))
            third.nextStreamEvent()!!
            env.server.stop()
            awaitCondition { env.bridge.stopStreamReasons.contains("server_stopped") }
            third.close()
        } finally {
            env.close()
        }
    }

    @Test
    fun tlsPinIsEnforcedAndProtocolFlowWorksEndToEnd() {
        val env = TestEnvironment(RemoteLimits(requestBurst = 500, requestPerSecond = 500.0))
        try {
            val host = "127.0.0.1"
            // Wrong pin must fail the TLS handshake.
            val pinFailure = runCatching {
                TestClient("0".repeat(64), host, env.port).use { }
            }.exceptionOrNull()
            assertTrue(pinFailure is SSLHandshakeException || pinFailure is CertificateException)

            val client = TestClient(env.identity.fingerprintHex, host, env.port)
            client.use { c ->
                // Unauthorized before pair/auth.
                var response = c.request(1, jsonOf("op" to "status"))
                assertFalse(response.getBoolean("ok"))
                assertEquals("unauthorized", response.getString("error"))

                response = c.request(2, jsonOf("op" to "auth", "token" to "nope"))
                assertEquals("unauthorized", response.getString("error"))

                // Pair requires explicit server approval; no secret in request.
                val pairPayload = jsonOf("op" to "pair", "name" to "Test Phone")
                c.sendText(JSONObject(pairPayload.toString()).put("id", 3).toString())
                val pending = awaitPending(env.server)
                assertEquals("Test Phone", pending.name)
                assertEquals("127.0.0.1", pending.remoteAddress)
                assertTrue(env.identity.fingerprintShort.matches(Regex("[0-9a-f]{12}")))
                assertEquals(env.identity.fingerprintShort, env.identity.fingerprintHex.take(12))
                assertTrue(c.pushEvents.none { it.has("event") })
                assertTrue(env.server.approvePair(pending.id))
                assertFalse(env.server.approvePair(pending.id))
                response = c.awaitResponse(3)
                assertTrue(response.getBoolean("ok"))
                val token = response.getJSONObject("data").getString("token")
                assertTrue(token.length >= 40)
                assertTrue(env.server.pendingPairRequests.value.isEmpty())
                assertEquals(1, env.server.devices.value.size)
                assertEquals("Test Phone", env.server.devices.value.first().name)
                val storeText = File(env.dir, "devices.json").readText()
                assertFalse(storeText.contains(token))

                // Pair connection is already authorized.
                response = c.request(4, jsonOf("op" to "status"))
                assertTrue(response.getBoolean("ok"))
                val status = response.getJSONObject("data")
                assertEquals("Test TV", status.getString("name"))
                assertEquals(30, status.getInt("volume"))
                assertFalse(status.getBoolean("muted"))
                assertEquals(80, status.getInt("brightness"))
                assertEquals(0L, status.getLong("sleepRemainingSec"))
                assertEquals("Song", status.getJSONObject("media").getString("title"))
                assertEquals("Artist", status.getJSONObject("media").getString("artist"))
                assertEquals(1000L, status.getJSONObject("media").getLong("positionMs"))
                assertEquals(200000L, status.getJSONObject("media").getLong("durationMs"))
                assertTrue(status.getJSONObject("media").getBoolean("playing"))
                assertEquals("com.example.app", status.getJSONArray("favorites").getString(0))

                response = c.request(5, jsonOf("op" to "apps"))
                val apps = response.getJSONObject("data").getJSONArray("apps")
                assertEquals(1, apps.length())
                assertEquals("com.example.app", apps.getJSONObject(0).getString("package"))
                assertEquals("Example App", apps.getJSONObject(0).getString("label"))
                assertEquals("iVBORw0KGgo=", apps.getJSONObject(0).getString("icon"))
                assertFalse(apps.getJSONObject(0).getString("icon").startsWith("data:"))

                // Commands and validation.
                assertTrue(c.request(6, jsonOf("op" to "launch", "package" to "com.example.app")).getBoolean("ok"))
                assertEquals("invalid_request", c.request(7, jsonOf("op" to "launch", "package" to "../bad")).getString("error"))
                assertTrue(c.request(8, jsonOf("op" to "volume", "value" to 55)).getBoolean("ok"))
                assertEquals("invalid_request", c.request(9, jsonOf("op" to "volume", "value" to 101)).getString("error"))
                assertTrue(c.request(10, jsonOf("op" to "mute", "value" to true)).getBoolean("ok"))
                assertTrue(c.request(11, jsonOf("op" to "brightness", "value" to 42)).getBoolean("ok"))
                assertEquals("invalid_request", c.request(12, jsonOf("op" to "brightness", "value" to 14)).getString("error"))
                assertTrue(c.request(13, jsonOf("op" to "sleepTimer", "minutes" to 30)).getBoolean("ok"))
                assertTrue(c.request(14, jsonOf("op" to "sleepTimer", "minutes" to 0)).getBoolean("ok"))
                assertTrue(c.request(15, jsonOf("op" to "media", "action" to "play")).getBoolean("ok"))
                assertTrue(c.request(16, jsonOf("op" to "media", "action" to "pause")).getBoolean("ok"))
                assertTrue(c.request(17, jsonOf("op" to "media", "action" to "next")).getBoolean("ok"))
                assertTrue(c.request(18, jsonOf("op" to "media", "action" to "previous")).getBoolean("ok"))
                assertTrue(c.request(19, jsonOf("op" to "media", "action" to "seek", "positionMs" to 5000)).getBoolean("ok"))
                assertEquals("invalid_request", c.request(20, jsonOf("op" to "media", "action" to "seek")).getString("error"))
                assertEquals("invalid_request", c.request(21, jsonOf("op" to "media", "action" to "stop")).getString("error"))
                assertTrue(c.request(22, jsonOf("op" to "key", "code" to 3)).getBoolean("ok"))
                assertTrue(c.request(23, jsonOf("op" to "key", "code" to 4)).getBoolean("ok"))
                assertTrue(c.request(24, jsonOf("op" to "key", "code" to 223)).getBoolean("ok"))
                assertTrue(c.request(25, jsonOf("op" to "key", "code" to 19)).getBoolean("ok"))
                assertTrue(c.request(26, jsonOf("op" to "key", "code" to 23)).getBoolean("ok"))
                assertEquals("unsupported", c.request(27, jsonOf("op" to "key", "code" to 999)).getString("error"))
                assertTrue(c.request(28, jsonOf("op" to "wallpaperBlur", "value" to 25)).getBoolean("ok"))
                assertTrue(c.request(29, jsonOf("op" to "lyricsEnabled", "value" to false)).getBoolean("ok"))
                assertEquals(
                    "unknown_op",
                    c.request(30, jsonOf("op" to "shell", "command" to "rm -rf /")).getString("error"),
                )

                // Wallpaper binary upload: chunks -> finish -> bridge receives exact bytes.
                val payload = ByteArray(70_000) { (it % 251).toByte() }
                assertTrue(
                    c.request(31, jsonOf("op" to "wallpaperStart", "size" to payload.size, "mime" to "image/png"))
                        .getBoolean("ok"),
                )
                c.sendBinary(payload.copyOfRange(0, 65_536))
                c.sendBinary(payload.copyOfRange(65_536, payload.size))
                assertTrue(c.request(32, jsonOf("op" to "wallpaperFinish")).getBoolean("ok"))
                assertArrayEquals(payload, env.bridge.committedBytes)
                assertEquals("image/png", env.bridge.committedMime)
                assertTrue(env.bridge.calls.contains("wallpaper:70000:image/png"))

                assertEquals(
                    "too_large",
                    c.request(
                        33,
                        jsonOf(
                            "op" to "wallpaperStart",
                            "size" to (20L * 1024 * 1024 + 1),
                            "mime" to "image/png",
                        ),
                    ).getString("error"),
                )
                assertEquals(
                    "invalid_mime",
                    c.request(34, jsonOf("op" to "wallpaperStart", "size" to 10, "mime" to "text/html"))
                        .getString("error"),
                )
                assertTrue(
                    c.request(35, jsonOf("op" to "wallpaperStart", "size" to 10, "mime" to "image/png"))
                        .getBoolean("ok"),
                )
                assertEquals("size_mismatch", c.request(36, jsonOf("op" to "wallpaperFinish")).getString("error"))

                // Server-initiated status event.
                val event = c.readEvent(3000) ?: c.pushEvents.firstOrNull()
                assertNotNull("expected status event", event)
                assertEquals("status", event!!.getString("event"))
                assertTrue(event.getJSONObject("data").has("volume"))

                // Second connection auth; wrong token fails; revoke closes active session.
                val tokenFromPair = token
                TestClient(env.identity.fingerprintHex, host, env.port).use { second ->
                    assertEquals(
                        "unauthorized",
                        second.request(1, jsonOf("op" to "status")).getString("error"),
                    )
                    assertEquals(
                        "unauthorized",
                        second.request(2, jsonOf("op" to "auth", "token" to "bad")).getString("error"),
                    )
                    assertTrue(
                        second.request(3, jsonOf("op" to "auth", "token" to tokenFromPair))
                            .getBoolean("ok"),
                    )
                    assertTrue(second.request(4, jsonOf("op" to "status")).getBoolean("ok"))
                    val deviceId = env.server.devices.value.first().id
                    assertTrue(env.server.revokeDevice(deviceId))
                    assertTrue(second.readUntilClosed())
                }
                TestClient(env.identity.fingerprintHex, host, env.port).use { third ->
                    assertEquals(
                        "unauthorized",
                        third.request(1, jsonOf("op" to "auth", "token" to tokenFromPair))
                            .getString("error"),
                    )
                }
            }

            val expectedCalls = listOf(
                "launch:com.example.app",
                "volume:55",
                "mute:true",
                "brightness:42",
                "sleep:30",
                "sleep:0",
                "media:play:",
                "media:pause:",
                "media:next:",
                "media:previous:",
                "media:seek:5000",
                "key:2",
                "key:1",
                "key:8",
                "key:16",
                "key:20",
                "blur:25",
                "lyrics:false",
            )
            expectedCalls.forEach { assertTrue("missing call $it in ${env.bridge.calls}", env.bridge.calls.contains(it)) }
        } finally {
            env.close()
        }
    }

    @Test
    fun pairRejectionTimeoutAndRateLimits() {
        // Reject + per-IP pair rate limit.
        val env = TestEnvironment(RemoteLimits(pairMaxPerIp = 1, pairTimeoutMs = 2000))
        try {
            TestClient(env.identity.fingerprintHex, "127.0.0.1", env.port).use { c ->
                c.sendText(jsonOf("op" to "pair", "id" to 1, "name" to "Phone").toString())
                val pending = awaitPending(env.server)
                assertTrue(env.server.rejectPair(pending.id))
                val rejected = c.awaitResponse(1)
                assertEquals("pair_rejected", rejected.getString("error"))
                assertEquals(
                    "rate_limited",
                    c.request(2, jsonOf("op" to "pair", "name" to "Phone 2")).getString("error"),
                )
                assertEquals(
                    "invalid_request",
                    c.request(3, jsonOf("op" to "pair", "name" to "")).getString("error"),
                )
            }
        } finally {
            env.close()
        }

        // Pair timeout clears pending request.
        val timeoutEnv = TestEnvironment(RemoteLimits(pairTimeoutMs = 250, pairMaxPerIp = 5))
        try {
            TestClient(timeoutEnv.identity.fingerprintHex, "127.0.0.1", timeoutEnv.port).use { c ->
                val response = c.request(1, jsonOf("op" to "pair", "name" to "Slow"))
                assertEquals("pair_timeout", response.getString("error"))
                assertTrue(timeoutEnv.server.pendingPairRequests.value.isEmpty())
            }
        } finally {
            timeoutEnv.close()
        }

        // Pending cap and auth failure cap.
        val limits = RemoteLimits(
            maxPendingPairs = 1,
            pairTimeoutMs = 5000,
            authMaxFailuresPerSession = 2,
            authMaxFailuresPerIp = 10,
        )
        val env2 = TestEnvironment(limits)
        try {
            TestClient(env2.identity.fingerprintHex, "127.0.0.1", env2.port).use { first ->
                first.sendText(jsonOf("op" to "pair", "id" to 1, "name" to "First").toString())
                val pending = awaitPending(env2.server)
                TestClient(env2.identity.fingerprintHex, "127.0.0.1", env2.port).use { second ->
                    assertEquals(
                        "rate_limited",
                        second.request(2, jsonOf("op" to "pair", "name" to "Second")).getString("error"),
                    )
                    assertTrue(env2.server.rejectPair(pending.id))
                    assertEquals("pair_rejected", first.awaitResponse(1).getString("error"))

                    assertEquals(
                        "unauthorized",
                        second.request(3, jsonOf("op" to "auth", "token" to "bad1")).getString("error"),
                    )
                    assertEquals(
                        "unauthorized",
                        second.request(4, jsonOf("op" to "auth", "token" to "bad2")).getString("error"),
                    )
                    assertTrue(second.readUntilClosed())
                }
            }
        } finally {
            env2.close()
        }
    }

    @Test
    fun httpPathAndWebSocketHandshakeAreStrict() {
        val env = TestEnvironment()
        try {
            val context = SSLContext.getInstance("TLS")
            context.init(null, null, SecureRandom())
            val socket = context.socketFactory.createSocket("127.0.0.1", env.port) as SSLSocket
            // Self-signed default trust rejects; use pinned client path for HTTP 404 check.
        } catch (_: Throwable) {
            // expected: default trust store rejects self-signed cert
        } finally {
            env.close()
        }
        val env2 = TestEnvironment()
        try {
            // Wrong path answers HTTP 404 instead of upgrading.
            val context = SSLContext.getInstance("TLS")
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            val socket = context.socketFactory.createSocket("127.0.0.1", env2.port) as SSLSocket
            socket.soTimeout = 3000
            socket.startHandshake()
            socket.outputStream.write(
                (
                    "GET /wrong HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\n" +
                        "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                        "Sec-WebSocket-Version: 13\r\n\r\n"
                    ).toByteArray(StandardCharsets.ISO_8859_1),
            )
            socket.outputStream.flush()
            val response = ByteArray(64)
            val read = socket.inputStream.read(response)
            assertTrue(read > 0)
            assertTrue(String(response, 0, read, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 404"))
            socket.close()
        } finally {
            env2.close()
        }
    }
}
