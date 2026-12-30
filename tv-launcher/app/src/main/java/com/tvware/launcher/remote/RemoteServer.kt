package com.tvware.launcher.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class RemotePairRequest(
    val id: String,
    val name: String,
    val remoteAddress: String,
    val createdAtMs: Long,
)

data class RemoteLimits(
    val maxConnections: Int = 8,
    val maxTextBytes: Int = 16 * 1024,
    val maxBinaryChunkBytes: Int = 64 * 1024,
    val maxUploadBytes: Long = 96L * 1024 * 1024,
    val maxImageBytes: Long = 20L * 1024 * 1024,
    val pairTimeoutMs: Long = 60_000,
    val maxPendingPairs: Int = 3,
    val pairMaxPerIp: Int = 3,
    val pairWindowMs: Long = 5 * 60_000,
    val authMaxFailuresPerIp: Int = 10,
    val authMaxFailuresPerSession: Int = 5,
    val authWindowMs: Long = 5 * 60_000,
    val maxNameLength: Int = 64,
    val requestBurst: Int = 30,
    val requestPerSecond: Double = 15.0,
)

private class SlidingWindowCounter(
    private val max: Int,
    private val windowMs: Long,
    private val clock: () -> Long,
) {
    private val events = HashMap<String, ArrayDeque<Long>>()

    fun acquire(key: String): Boolean = synchronized(this) {
        val now = clock()
        val queue = events.getOrPut(key) { ArrayDeque() }
        prune(queue, now)
        if (queue.size >= max) return false
        queue.addLast(now)
        if (events.size > 256) {
            val iterator = events.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                prune(entry.value, now)
                if (entry.value.isEmpty()) iterator.remove()
            }
        }
        true
    }

    fun isLimited(key: String): Boolean = synchronized(this) {
        val now = clock()
        val queue = events[key] ?: return false
        prune(queue, now)
        queue.size >= max
    }

    fun record(key: String) = synchronized(this) {
        val now = clock()
        val queue = events.getOrPut(key) { ArrayDeque() }
        prune(queue, now)
        queue.addLast(now)
    }

    private fun prune(queue: ArrayDeque<Long>, now: Long) {
        while (queue.isNotEmpty() && now - queue.first() >= windowMs) {
            queue.removeFirst()
        }
    }
}

private class RequestRateLimiter(
    private val burst: Int,
    private val perSecond: Double,
    private val clock: () -> Long,
) {
    private var tokens = burst.toDouble()
    private var lastRefillMs = clock()

    @Synchronized
    fun allow(): Boolean {
        val now = clock()
        val elapsed = (now - lastRefillMs).coerceAtLeast(0L)
        tokens = (tokens + elapsed / 1000.0 * perSecond).coerceAtMost(burst.toDouble())
        lastRefillMs = now
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}

private data class Upload(
    val file: File,
    val output: FileOutputStream,
    val mime: String,
    val expectedSize: Long,
    var received: Long = 0L,
)

private sealed interface PairOutcome {
    data class Approved(val token: String, val deviceId: String) : PairOutcome
    data class Rejected(val code: String) : PairOutcome
}

private class PendingPair(
    val request: RemotePairRequest,
    val deferred: CompletableDeferred<PairOutcome> = CompletableDeferred(),
)

private class Session(
    val socket: Socket,
    val ws: RemoteWebSocket,
    val remoteAddress: String,
    val rateLimiter: RequestRateLimiter,
) {
    @Volatile
    var authorized: Boolean = false

    @Volatile
    var deviceId: String? = null

    var authFailures: Int = 0
    var closeAfterResponse: Boolean = false
    var upload: Upload? = null
}

class RemoteServer(
    private val scope: CoroutineScope,
    private val identity: RemoteTlsIdentity,
    private val store: RemoteDeviceStore,
    private val bridge: RemoteBridge,
    private val uploadDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
    private val preferredPort: Int = DEFAULT_PORT,
    private val limits: RemoteLimits = RemoteLimits(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val onStateChanged: () -> Unit = {},
) {
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var running = false
    private val activeConnections = AtomicInteger(0)
    private val openSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val sessions = Collections.newSetFromMap(ConcurrentHashMap<Session, Boolean>())
    private val pendingPairs = LinkedHashMap<String, PendingPair>()
    private val pairLimiter = SlidingWindowCounter(limits.pairMaxPerIp, limits.pairWindowMs, clock)
    private val authFailureLimiter =
        SlidingWindowCounter(limits.authMaxFailuresPerIp, limits.authWindowMs, clock)
    private var pairCounter = 0

    private val _pendingPairRequests = kotlinx.coroutines.flow.MutableStateFlow<List<RemotePairRequest>>(emptyList())
    val pendingPairRequests: kotlinx.coroutines.flow.StateFlow<List<RemotePairRequest>> =
        _pendingPairRequests

    private val _devices = kotlinx.coroutines.flow.MutableStateFlow<List<RemoteDevice>>(store.devices())
    val devices: kotlinx.coroutines.flow.StateFlow<List<RemoteDevice>> = _devices

    val port: Int
        get() = synchronized(lock) { serverSocket?.localPort ?: 0 }

    val isRunning: Boolean
        get() = synchronized(lock) { running }

    fun start(): Int? = synchronized(lock) {
        if (running) return serverSocket?.localPort
        val socket = runCatching {
            val context = identity.sslContext()
            (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", preferredPort))
                val enabled = enabledProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (enabled.isNotEmpty()) enabledProtocols = enabled.toTypedArray()
            }
        }.getOrNull() ?: return null
        serverSocket = socket
        running = true
        acceptJob = scope.launch(Dispatchers.IO) {
            acceptLoop(socket)
        }
        _devices.value = store.devices()
        socket.localPort
    }

    fun stop() {
        val pending: List<PendingPair>
        synchronized(lock) {
            running = false
            val socket = serverSocket
            serverSocket = null
            val job = acceptJob
            acceptJob = null
            pending = pendingPairs.values.toList()
            pendingPairs.clear()
            val sockets = openSockets.toList()
            val activeSessions = sessions.toList()
            job?.cancel()
            runCatching { socket?.close() }
            activeSessions.forEach { session ->
                runCatching { session.ws.sendClose(1001) }
                runCatching { session.socket.close() }
            }
            sockets.forEach { runCatching { it.close() } }
            _pendingPairRequests.value = emptyList()
        }
        pending.forEach { it.deferred.complete(PairOutcome.Rejected("unavailable")) }
        onStateChanged()
    }

    fun approvePair(id: String): Boolean {
        val pending = synchronized(lock) { pendingPairs.remove(id) } ?: return false
        val token = store.newToken()
        val device = store.addDevice(pending.request.name, token)
        val outcome = if (device != null) {
            PairOutcome.Approved(token, device.id)
        } else {
            PairOutcome.Rejected("max_devices")
        }
        pending.deferred.complete(outcome)
        refreshState()
        return device != null
    }

    fun rejectPair(id: String): Boolean {
        val pending = synchronized(lock) { pendingPairs.remove(id) } ?: return false
        pending.deferred.complete(PairOutcome.Rejected("pair_rejected"))
        refreshState()
        return true
    }

    fun revokeDevice(deviceId: String): Boolean {
        val removed = store.revoke(deviceId)
        if (!removed) return false
        sessions.filter { it.deviceId == deviceId }.forEach { closeSession(it) }
        refreshState()
        return true
    }

    fun revokeAllDevices() {
        store.revokeAll()
        sessions.forEach { closeSession(it) }
        refreshState()
    }

    private fun closeSession(session: Session) {
        runCatching { session.ws.sendClose(1008) }
        runCatching { session.socket.close() }
    }

    private fun refreshState() {
        _pendingPairRequests.value = synchronized(lock) {
            pendingPairs.values.map { it.request }.sortedBy { it.createdAtMs }
        }
        _devices.value = store.devices()
        onStateChanged()
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        while (currentCoroutineContext().isActive && !socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            if (activeConnections.incrementAndGet() > limits.maxConnections) {
                activeConnections.decrementAndGet()
                runCatching { client.close() }
                continue
            }
            openSockets.add(client)
            scope.launch(Dispatchers.IO) {
                try {
                    runSession(client)
                } finally {
                    openSockets.remove(client)
                    activeConnections.decrementAndGet()
                }
            }
        }
    }

    private suspend fun runSession(socket: Socket) {
        var session: Session? = null
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val ssl = socket as SSLSocket
            ssl.startHandshake()
            socket.soTimeout = 0
            val ws = RemoteWebSocket(
                input = ssl.inputStream.buffered(),
                output = ssl.outputStream,
                maxTextBytes = limits.maxTextBytes,
                maxBinaryBytes = limits.maxBinaryChunkBytes,
            )
            if (!ws.acceptHandshake(ENDPOINT_PATH)) return
            session = Session(
                socket = socket,
                ws = ws,
                remoteAddress = socket.inetAddress?.hostAddress.orEmpty(),
                rateLimiter = RequestRateLimiter(limits.requestBurst, limits.requestPerSecond, clock),
            )
            sessions.add(session)
            coroutineScope {
                val pushJob = launch(Dispatchers.IO) { pushStatusLoop(session) }
                try {
                    readLoop(session)
                } finally {
                    pushJob.cancel()
                    cleanupUpload(session)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Connection dropped or TLS/protocol rejected; socket is closed in finally.
        } finally {
            session?.let {
                cleanupUpload(it)
                sessions.remove(it)
            }
            runCatching { socket.close() }
        }
    }

    private suspend fun readLoop(session: Session) {
        while (true) {
            val message = try {
                session.ws.readMessage() ?: return
            } catch (_: WsProtocolException) {
                runCatching { session.ws.sendClose(1002) }
                return
            }
            when (message.opcode) {
                WsMessage.TEXT -> {
                    val response = handleTextMessage(session, String(message.payload, StandardCharsets.UTF_8))
                    session.ws.sendText(response.toString())
                    if (session.closeAfterResponse) {
                        runCatching { session.ws.sendClose(1008) }
                        return
                    }
                }
                WsMessage.BINARY -> {
                    handleBinaryMessage(session, message.payload)
                }
            }
        }
    }

    private suspend fun handleTextMessage(session: Session, text: String): JSONObject {
        val request = runCatching { JSONObject(text) }.getOrNull()
            ?: return errorResponse(null, "invalid_json")
        val id = if (request.has("id") && !request.isNull("id")) request.opt("id") else null
        if (!session.rateLimiter.allow()) return errorResponse(id, "rate_limited")
        return try {
            handleRequest(session, id, request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            errorResponse(id, "failed")
        }
    }

    private suspend fun handleRequest(session: Session, rawId: Any?, request: JSONObject): JSONObject {
        val id = rawId ?: JSONObject.NULL
        val op = stringField(request, "op") ?: return errorResponse(id, "invalid_request")
        when (op) {
            "pair" -> return handlePair(session, id, request)
            "auth" -> return handleAuth(session, id, request)
        }
        if (!session.authorized) return errorResponse(id, "unauthorized")
        when (op) {
            "status" -> {
                val status = bridge.status()
                return okResponse(id, status.toJson())
            }
            "apps" -> {
                val apps = bridge.apps()
                val data = JSONObject().put(
                    "apps",
                    JSONArray().apply { apps.forEach { put(it.toJson()) } },
                )
                return okResponse(id, data)
            }
            "launch" -> {
                val pkg = stringField(request, "package")
                if (pkg == null || !PACKAGE_REGEX.matches(pkg)) return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.launch(pkg))
            }
            "volume" -> {
                val value = intField(request, "value") ?: return errorResponse(id, "invalid_request")
                if (value !in 0..100) return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setVolume(value))
            }
            "mute" -> {
                val value = booleanField(request, "value") ?: return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setMuted(value))
            }
            "brightness" -> {
                val value = intField(request, "value") ?: return errorResponse(id, "invalid_request")
                if (value !in 15..100) return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setBrightness(value))
            }
            "sleepTimer" -> {
                val minutes = intField(request, "minutes") ?: return errorResponse(id, "invalid_request")
                if (minutes !in 0..240) return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setSleepTimer(minutes))
            }
            "media" -> {
                val action = stringField(request, "action") ?: return errorResponse(id, "invalid_request")
                if (action !in MEDIA_ACTIONS) return errorResponse(id, "invalid_request")
                val positionMs = if (action == "seek") {
                    val value = longField(request, "positionMs")
                        ?: return errorResponse(id, "invalid_request")
                    if (value < 0L) return errorResponse(id, "invalid_request")
                    value
                } else {
                    null
                }
                return commandResponse(id, bridge.media(action, positionMs))
            }
            "key" -> {
                val code = intField(request, "code") ?: return errorResponse(id, "invalid_request")
                val action = RemoteKeyActions.globalActionFor(code)
                    ?: return errorResponse(id, "unsupported")
                return commandResponse(id, bridge.performGlobalAction(action))
            }
            "wallpaperStart" -> return handleWallpaperStart(session, id, request)
            "wallpaperFinish" -> return handleWallpaperFinish(session, id)
            "wallpaperBlur" -> {
                val value = intField(request, "value") ?: return errorResponse(id, "invalid_request")
                if (value !in 0..100) return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setWallpaperBlur(value))
            }
            "lyricsEnabled" -> {
                val value = booleanField(request, "value") ?: return errorResponse(id, "invalid_request")
                return commandResponse(id, bridge.setLyricsEnabled(value))
            }
            else -> return errorResponse(id, "unknown_op")
        }
    }

    private suspend fun handlePair(session: Session, id: Any, request: JSONObject): JSONObject {
        if (session.upload != null) return errorResponse(id, "upload_in_progress")
        val rawName = stringField(request, "name")?.trim()
            ?: return errorResponse(id, "invalid_request")
        if (rawName.isEmpty() || rawName.length > limits.maxNameLength ||
            rawName.any { it.isISOControl() }
        ) {
            return errorResponse(id, "invalid_request")
        }
        if (!pairLimiter.acquire(session.remoteAddress)) return errorResponse(id, "rate_limited")
        val pending = synchronized(lock) {
            if (pendingPairs.size >= limits.maxPendingPairs) return errorResponse(id, "rate_limited")
            val requestId = "p${++pairCounter}-${store.newToken().take(8)}"
            val pairRequest = RemotePairRequest(
                id = requestId,
                name = rawName,
                remoteAddress = session.remoteAddress,
                createdAtMs = clock(),
            )
            PendingPair(pairRequest).also {
                pendingPairs[requestId] = it
            }
        }
        refreshState()
        val outcome = withTimeoutOrNull(limits.pairTimeoutMs) { pending.deferred.await() }
        if (outcome == null) {
            val removed = synchronized(lock) {
                if (pendingPairs[pending.request.id] === pending) {
                    pendingPairs.remove(pending.request.id)
                    true
                } else {
                    false
                }
            }
            if (!removed) {
                val late = withTimeoutOrNull(LATE_PAIR_RESULT_WAIT_MS) { pending.deferred.await() }
                if (late is PairOutcome.Approved) {
                    session.authorized = true
                    session.deviceId = late.deviceId
                    return okResponse(id, JSONObject().put("token", late.token))
                }
                return errorResponse(id, (late as? PairOutcome.Rejected)?.code ?: "unavailable")
            }
            refreshState()
            return errorResponse(id, "pair_timeout")
        }
        return when (outcome) {
            is PairOutcome.Approved -> {
                session.authorized = true
                session.deviceId = outcome.deviceId
                okResponse(id, JSONObject().put("token", outcome.token))
            }
            is PairOutcome.Rejected -> errorResponse(id, outcome.code)
        }
    }

    private fun handleAuth(session: Session, id: Any, request: JSONObject): JSONObject {
        if (session.upload != null) return errorResponse(id, "upload_in_progress")
        if (authFailureLimiter.isLimited(session.remoteAddress)) {
            session.closeAfterResponse = true
            return errorResponse(id, "rate_limited")
        }
        val token = stringField(request, "token")
        if (token.isNullOrBlank() || token.length > 256) {
            return errorResponse(id, "invalid_request")
        }
        val device = store.findByToken(token)
        if (device == null) {
            session.authFailures++
            authFailureLimiter.record(session.remoteAddress)
            if (session.authFailures >= limits.authMaxFailuresPerSession) {
                session.closeAfterResponse = true
            }
            return errorResponse(id, "unauthorized")
        }
        session.authorized = true
        session.deviceId = device.id
        session.authFailures = 0
        store.touch(device.id)
        _devices.value = store.devices()
        onStateChanged()
        return okResponse(id, JSONObject())
    }

    private fun handleWallpaperStart(session: Session, id: Any, request: JSONObject): JSONObject {
        if (session.upload != null) return errorResponse(id, "busy")
        val size = longField(request, "size") ?: return errorResponse(id, "invalid_request")
        val mime = stringField(request, "mime")?.lowercase() ?: return errorResponse(id, "invalid_request")
        val isImage = mime in IMAGE_MIMES
        val isVideo = mime in VIDEO_MIMES
        if (!isImage && !isVideo) return errorResponse(id, "invalid_mime")
        if (size <= 0L) return errorResponse(id, "invalid_request")
        val maxBytes = if (isImage) limits.maxImageBytes else limits.maxUploadBytes
        if (size > maxBytes) return errorResponse(id, "too_large")
        val file = runCatching {
            uploadDir.mkdirs()
            File.createTempFile("remote_wallpaper_", ".part", uploadDir)
        }.getOrNull() ?: return errorResponse(id, "failed")
        val output = runCatching { FileOutputStream(file) }.getOrNull() ?: run {
            file.delete()
            return errorResponse(id, "failed")
        }
        session.upload = Upload(file, output, mime, size)
        return okResponse(id, JSONObject())
    }

    private suspend fun handleWallpaperFinish(session: Session, id: Any): JSONObject {
        val upload = session.upload ?: return errorResponse(id, "no_upload")
        if (upload.received != upload.expectedSize) {
            cleanupUpload(session)
            return errorResponse(id, "size_mismatch")
        }
        session.upload = null
        runCatching { upload.output.flush() }
        runCatching { upload.output.close() }
        val result = try {
            bridge.commitWallpaper(upload.file, upload.mime)
        } catch (e: CancellationException) {
            upload.file.delete()
            throw e
        } catch (_: Throwable) {
            "failed"
        }
        if (result != null) {
            upload.file.delete()
            return errorResponse(id, result)
        }
        upload.file.delete()
        return okResponse(id, JSONObject())
    }

    private fun handleBinaryMessage(session: Session, payload: ByteArray) {
        val upload = session.upload
        if (upload == null) {
            runCatching {
                session.ws.sendText(
                    errorResponse(null, "unexpected_binary").toString(),
                )
            }
            return
        }
        if (payload.size > limits.maxBinaryChunkBytes ||
            upload.received + payload.size > upload.expectedSize
        ) {
            cleanupUpload(session)
            runCatching {
                session.ws.sendText(errorResponse(null, "size_mismatch").toString())
            }
            return
        }
        try {
            upload.output.write(payload)
            upload.received += payload.size
        } catch (_: Throwable) {
            cleanupUpload(session)
            runCatching {
                session.ws.sendText(errorResponse(null, "failed").toString())
            }
        }
    }

    private fun cleanupUpload(session: Session) {
        val upload = session.upload ?: return
        session.upload = null
        runCatching { upload.output.close() }
        runCatching { upload.file.delete() }
    }

    private suspend fun pushStatusLoop(session: Session) {
        var lastPayload: String? = null
        var lastSentAt = 0L
        var first = true
        while (currentCoroutineContext().isActive) {
            delay(if (first) FIRST_PUSH_DELAY_MS else PUSH_INTERVAL_MS)
            first = false
            if (!session.authorized) {
                lastPayload = null
                continue
            }
            val status = try {
                bridge.status().toJson()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            val serialized = status.toString()
            val now = clock()
            if (serialized != lastPayload || now - lastSentAt >= STATUS_HEARTBEAT_MS) {
                val event = JSONObject()
                    .put("event", "status")
                    .put("data", status)
                try {
                    session.ws.sendText(event.toString())
                } catch (_: Throwable) {
                    return
                }
                lastPayload = serialized
                lastSentAt = now
            }
        }
    }

    private fun okResponse(id: Any, data: JSONObject): JSONObject =
        JSONObject().put("id", id).put("ok", true).put("data", data)

    private fun errorResponse(id: Any?, code: String): JSONObject =
        JSONObject().put("id", id ?: JSONObject.NULL).put("ok", false).put("error", code)

    private fun commandResponse(id: Any, errorCode: String?): JSONObject =
        if (errorCode == null) okResponse(id, JSONObject()) else errorResponse(id, errorCode)

    private fun stringField(obj: JSONObject, key: String): String? =
        obj.opt(key) as? String

    private fun booleanField(obj: JSONObject, key: String): Boolean? =
        obj.opt(key) as? Boolean

    private fun intField(obj: JSONObject, key: String): Int? = when (val value = obj.opt(key)) {
        is Int -> value
        is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
        else -> null
    }

    private fun longField(obj: JSONObject, key: String): Long? = when (val value = obj.opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    companion object {
        const val DEFAULT_PORT = 8767
        const val ENDPOINT_PATH = "/v1"
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val LATE_PAIR_RESULT_WAIT_MS = 1_000L
        private const val FIRST_PUSH_DELAY_MS = 100L
        private const val PUSH_INTERVAL_MS = 1_000L
        private const val STATUS_HEARTBEAT_MS = 30_000L
        private val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val MEDIA_ACTIONS = setOf("play", "pause", "next", "previous", "seek")
        private val IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
        private val VIDEO_MIMES = setOf("video/mp4", "video/webm")
    }
}
