package com.tvware.launcher.remote

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

internal data class WsMessage(val opcode: Int, val payload: ByteArray) {
    companion object {
        const val TEXT = 1
        const val BINARY = 2
    }
}

internal class WsProtocolException(message: String) : IOException(message)

/**
 * Minimal server-side RFC 6455 connection: one request path per connection, client frames
 * must be masked, fragmented messages are reassembled up to the configured limits.
 */
internal class RemoteWebSocket(
    private val input: InputStream,
    private val output: OutputStream,
    private val maxTextBytes: Int,
    private val maxBinaryBytes: Int,
) {
    private val writeLock = Any()

    /** Reads and validates the HTTP upgrade request, writes the 101 response on success. */
    fun acceptHandshake(expectedPath: String): Boolean {
        val headerBytes = readHeaderBlock() ?: return false
        val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(" ")
        if (requestLine.size < 3 || requestLine[0] != "GET") {
            writeHttpError(400, "Bad Request")
            return false
        }
        val path = requestLine[1].substringBefore('?')
        if (path != expectedPath) {
            writeHttpError(404, "Not Found")
            return false
        }
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val index = line.indexOf(':')
            if (index <= 0) continue
            headers[line.substring(0, index).trim().lowercase(LocaleHolder.ROOT)] =
                line.substring(index + 1).trim()
        }
        val upgrade = headers["upgrade"].orEmpty().lowercase(LocaleHolder.ROOT)
        val connection = headers["connection"].orEmpty().lowercase(LocaleHolder.ROOT)
        val version = headers["sec-websocket-version"]
        val key = headers["sec-websocket-key"]
        if (upgrade != "websocket" ||
            !connection.split(',').any { it.trim() == "upgrade" } ||
            version != "13" ||
            key.isNullOrBlank()
        ) {
            writeHttpError(400, "Bad Request")
            return false
        }
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(StandardCharsets.US_ASCII)),
        )
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        synchronized(writeLock) {
            output.write(response.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
        }
        return true
    }

    /** Returns null on clean close/EOF. Throws WsProtocolException on invalid frames. */
    fun readMessage(): WsMessage? {
        var messageOpcode = -1
        var accumulated: ByteArrayOutputStream? = null
        while (true) {
            val frame = readFrame() ?: return null
            when (frame.opcode) {
                0x8 -> {
                    sendClose(1000)
                    return null
                }
                0x9 -> {
                    sendFrame(0xA, frame.payload)
                    continue
                }
                0xA -> continue
                0x1, 0x2 -> {
                    if (messageOpcode != -1) throw WsProtocolException("interleaved data frame")
                    val limit = if (frame.opcode == WsMessage.TEXT) maxTextBytes else maxBinaryBytes
                    if (frame.payload.size > limit) throw WsProtocolException("message too large")
                    if (frame.fin) {
                        return WsMessage(frame.opcode, frame.payload)
                    }
                    messageOpcode = frame.opcode
                    accumulated = ByteArrayOutputStream().apply { write(frame.payload) }
                }
                0x0 -> {
                    if (messageOpcode == -1 || accumulated == null) {
                        throw WsProtocolException("unexpected continuation")
                    }
                    val limit = if (messageOpcode == WsMessage.TEXT) maxTextBytes else maxBinaryBytes
                    if (accumulated.size() + frame.payload.size > limit) {
                        throw WsProtocolException("message too large")
                    }
                    accumulated.write(frame.payload)
                    if (frame.fin) {
                        return WsMessage(messageOpcode, accumulated.toByteArray())
                    }
                }
                else -> throw WsProtocolException("unknown opcode")
            }
        }
    }

    fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun sendBinary(bytes: ByteArray) {
        sendFrame(0x2, bytes)
    }

    fun sendClose(code: Int) {
        runCatching {
            sendFrame(0x8, byteArrayOf((code ushr 8).toByte(), code.toByte()))
        }
    }

    private data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(): Frame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) throw EOFException()
        val fin = (first and 0x80) != 0
        if ((first and 0x70) != 0) throw WsProtocolException("reserved bits set")
        val opcode = first and 0x0F
        val masked = (second and 0x80) != 0
        if (!masked) throw WsProtocolException("client frame not masked")
        var length = (second and 0x7F).toLong()
        if (length == 126L) {
            length = readUnsigned(2)
        } else if (length == 127L) {
            length = readUnsigned(8)
        }
        val control = opcode >= 0x8
        if (control && (!fin || length > 125)) throw WsProtocolException("invalid control frame")
        val maxFrame = maxOf(maxTextBytes, maxBinaryBytes).toLong()
        if (length > maxFrame) throw WsProtocolException("frame too large")
        val mask = readFully(4)
        val payload = readFully(length.toInt())
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return Frame(fin, opcode, payload)
    }

    private fun readUnsigned(bytes: Int): Long {
        var value = 0L
        repeat(bytes) {
            val b = input.read()
            if (b < 0) throw EOFException()
            value = (value shl 8) or b.toLong()
        }
        if (value < 0 || value > Int.MAX_VALUE) throw WsProtocolException("invalid length")
        return value
    }

    private fun readFully(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        return buffer
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        when {
            payload.size < 126 -> header.write(payload.size)
            payload.size <= 0xFFFF -> {
                header.write(126)
                header.write((payload.size ushr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }
            else -> {
                header.write(127)
                val size = payload.size.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((size ushr shift) and 0xFF).toInt())
                }
            }
        }
        synchronized(writeLock) {
            output.write(header.toByteArray())
            output.write(payload)
            output.flush()
        }
    }

    private fun readHeaderBlock(): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (out.size() < MAX_HANDSHAKE_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            if (b.toByte() == terminator[matched]) {
                matched++
                if (matched == terminator.size) return out.toByteArray()
            } else {
                matched = if (b.toByte() == terminator[0]) 1 else 0
            }
        }
        return null
    }

    private fun writeHttpError(code: Int, reason: String) {
        val body = "$code $reason\n".toByteArray(StandardCharsets.US_ASCII)
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            synchronized(writeLock) {
                output.write(header.toByteArray(StandardCharsets.US_ASCII))
                output.write(body)
                output.flush()
            }
        }
    }

    private object LocaleHolder {
        val ROOT: java.util.Locale = java.util.Locale.ROOT
    }

    private companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_HANDSHAKE_BYTES = 8 * 1024
    }
}
