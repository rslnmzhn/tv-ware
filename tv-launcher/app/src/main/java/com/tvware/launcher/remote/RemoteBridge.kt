package com.tvware.launcher.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

data class RemoteMediaStatus(
    val title: String = "",
    val artist: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("artist", artist)
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("playing", playing)
}

data class RemoteStatus(
    val name: String,
    val volume: Int,
    val muted: Boolean,
    val brightness: Int,
    val sleepRemainingSec: Long,
    val media: RemoteMediaStatus = RemoteMediaStatus(),
    val favorites: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("volume", volume.coerceIn(0, 100))
        .put("muted", muted)
        .put("brightness", brightness.coerceIn(15, 100))
        .put("sleepRemainingSec", sleepRemainingSec.coerceAtLeast(0L))
        .put("media", media.toJson())
        .put("favorites", JSONArray(favorites))
}

data class RemoteApp(
    val packageName: String,
    val label: String,
    val iconPngBase64: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("package", packageName)
        .put("label", label)
        .put("icon", iconPngBase64)
}

data class RemoteCapabilities(
    val stream: Boolean,
    val touch: Boolean,
    val text: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stream", stream)
        .put("touch", touch)
        .put("text", text)
}

data class RemoteStreamRequest(
    val maxSize: Int,
    val fps: Int,
    val bitrate: Int,
)

data class RemoteStreamEvent(
    val state: String,
    val width: Int,
    val height: Int,
    val reason: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("state", state)
        .put("width", width)
        .put("height", height)
        .put("reason", reason)
}

/** Callbacks from the capture/encoder side; implementations must never block. */
interface RemoteStreamSink {
    fun onEvent(event: RemoteStreamEvent)
    fun onFrame(flags: Int, ptsUs: Long, data: ByteArray)
}

/**
 * Device capabilities and controls behind the protocol. Every command returns null on success
 * or a protocol error code.
 */
interface RemoteBridge {
    suspend fun status(): RemoteStatus
    suspend fun apps(): List<RemoteApp>
    suspend fun launch(packageName: String): String?
    suspend fun setVolume(percent: Int): String?
    suspend fun setMuted(muted: Boolean): String?
    suspend fun setBrightness(percent: Int): String?
    suspend fun setSleepTimer(minutes: Int): String?
    suspend fun media(action: String, positionMs: Long?): String?
    suspend fun performGlobalAction(action: Int): String?
    suspend fun commitWallpaper(file: File, mime: String): String?
    suspend fun setWallpaperBlur(percent: Int): String?
    suspend fun setLyricsEnabled(enabled: Boolean): String?

    suspend fun capabilities(): RemoteCapabilities
    suspend fun startStream(request: RemoteStreamRequest, sink: RemoteStreamSink): String?
    suspend fun stopStream(reason: String)
    suspend fun touch(action: String, x: Float, y: Float): String?
    suspend fun scroll(x: Float, y: Float, delta: Float): String?
    suspend fun text(text: String): String?
}

object RemoteStreamProfiles {
    data class Profile(val maxSize: Int, val fps: Int, val bitrate: Int)

    data class Negotiated(val maxSize: Int, val fps: Int, val bitrate: Int) {
        fun toRequest() = RemoteStreamRequest(maxSize, fps, bitrate)
    }

    val profiles = listOf(
        Profile(960, 15, 1_000_000),
        Profile(1280, 30, 4_000_000),
        Profile(1920, 30, 8_000_000),
        Profile(1920, 60, 15_000_000),
    )

    const val DEFAULT_MAX_SIZE = 1280
    const val DEFAULT_FPS = 30
    const val DEFAULT_BITRATE = 4_000_000
    const val MIN_BITRATE = 1_000_000
    const val MAX_BITRATE = 15_000_000

    /**
     * Picks the highest profile whose size/fps do not exceed the request and caps the bitrate
     * by both the request and the profile. Unknown/large values are clamped to the top profile.
     */
    fun negotiate(maxSize: Int, fps: Int, bitrate: Int): Negotiated {
        val size = maxSize.coerceIn(profiles.first().maxSize, profiles.last().maxSize)
        val rate = fps.coerceIn(profiles.first().fps, profiles.last().fps)
        val bits = bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE)
        val fitting = profiles.filter { it.maxSize <= size && it.fps <= rate }
        val profile = fitting.maxByOrNull { it.maxSize.toLong() * it.fps } ?: profiles.first()
        return Negotiated(
            maxSize = profile.maxSize,
            fps = profile.fps,
            bitrate = minOf(bits, profile.bitrate),
        )
    }
}

/**
 * Splits MediaCodec H.264 output into one config (SPS/PPS) message and/or one access unit
 * message with 4-byte Annex B start codes.
 */
object H264Packetizer {
    const val FLAG_CONFIG = 1
    const val FLAG_KEYFRAME = 2

    data class Packet(val flags: Int, val ptsUs: Long, val data: ByteArray)

    fun packetize(
        data: ByteArray,
        codecConfig: Boolean,
        keyFrame: Boolean,
        ptsUs: Long,
    ): List<Packet> {
        if (data.isEmpty()) return emptyList()
        val nals = splitNalUnits(data)
        if (codecConfig) {
            return listOf(Packet(FLAG_CONFIG, 0L, annexB(nals, data)))
        }
        val configNals = nals.filter { nalType(it) == 7 || nalType(it) == 8 }
        val otherNals = nals.filterNot { nalType(it) == 7 || nalType(it) == 8 }
        val packets = ArrayList<Packet>(2)
        if (configNals.isNotEmpty()) {
            packets.add(Packet(FLAG_CONFIG, 0L, annexB(configNals)))
        }
        if (otherNals.isNotEmpty()) {
            val isKey = keyFrame || otherNals.any { nalType(it) == 5 }
            packets.add(
                Packet(
                    flags = if (isKey) FLAG_KEYFRAME else 0,
                    ptsUs = ptsUs.coerceAtLeast(0L),
                    data = annexB(otherNals),
                ),
            )
        }
        return packets
    }

    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (start code offset, payload offset)
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (i + 4 <= data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to i + 4)
                    i += 4
                    continue
                }
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i to i + 3)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) {
            return listOf(data)
        }
        val result = ArrayList<ByteArray>(starts.size)
        for (index in starts.indices) {
            val payloadStart = starts[index].second
            val payloadEnd = if (index + 1 < starts.size) starts[index + 1].first else data.size
            if (payloadEnd > payloadStart) {
                result.add(data.copyOfRange(payloadStart, payloadEnd))
            }
        }
        return result
    }

    private fun nalType(nal: ByteArray): Int =
        if (nal.isEmpty()) 0 else nal[0].toInt() and 0x1F

    private fun annexB(nals: List<ByteArray>, original: ByteArray? = null): ByteArray {
        if (nals.isEmpty()) return original ?: ByteArray(0)
        // Preserve the original bytes if they already contain Annex B start codes.
        if (original != null && hasStartCode(original)) return original
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun annexB(nals: List<ByteArray>): ByteArray = annexB(nals, null)

    private fun hasStartCode(data: ByteArray): Boolean {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 0.toByte() && data[3] == 1.toByte()
        ) {
            return true
        }
        return data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 1.toByte()
    }
}

/**
 * TV firmware without `android.hardware.faketouch` cannot inject gestures at all:
 * AccessibilityServiceConnection.dispatchGesture() immediately reports failure before
 * MotionEventInjector runs. This mapper turns normalized touch/scroll intent into D-pad
 * global actions (focused-item navigation) so touches still affect the TV.
 */
object RemoteDpadFallback {
    const val DPAD_UP = 16
    const val DPAD_DOWN = 17
    const val DPAD_LEFT = 18
    const val DPAD_RIGHT = 19
    const val DPAD_CENTER = 20
    const val MAX_STEPS = 8

    fun scrollActions(delta: Float): List<Int> {
        if (!delta.isFinite() || delta == 0f) return emptyList()
        val count = kotlin.math.ceil(kotlin.math.abs(delta)).toInt().coerceIn(1, MAX_STEPS)
        val action = if (delta > 0f) DPAD_DOWN else DPAD_UP
        return List(count) { action }
    }

    fun touchActions(
        points: List<Pair<Float, Float>>,
        startX: Float,
        startY: Float,
        width: Int,
        height: Int,
        moved: Boolean,
    ): List<Int> {
        if (!moved || points.isEmpty()) return listOf(DPAD_CENTER)
        val last = points.last()
        val dx = last.first - startX
        val dy = last.second - startY
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        return if (kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
            val count = (kotlin.math.abs(dy) / h * 5f).roundToInt().coerceIn(1, 5)
            val action = if (dy < 0f) DPAD_DOWN else DPAD_UP
            List(count) { action }
        } else {
            val count = (kotlin.math.abs(dx) / w * 5f).roundToInt().coerceIn(1, 5)
            val action = if (dx < 0f) DPAD_RIGHT else DPAD_LEFT
            List(count) { action }
        }
    }
}

/** Android key code to AccessibilityService.GLOBAL_ACTION_* mapping (no shell/intent fallback). */
object RemoteKeyActions {
    const val GLOBAL_ACTION_BACK = 1
    const val GLOBAL_ACTION_HOME = 2
    const val GLOBAL_ACTION_LOCK_SCREEN = 8
    const val GLOBAL_ACTION_DPAD_UP = 16
    const val GLOBAL_ACTION_DPAD_DOWN = 17
    const val GLOBAL_ACTION_DPAD_LEFT = 18
    const val GLOBAL_ACTION_DPAD_RIGHT = 19
    const val GLOBAL_ACTION_DPAD_CENTER = 20

    fun globalActionFor(keyCode: Int): Int? = when (keyCode) {
        3 -> GLOBAL_ACTION_HOME          // KEYCODE_HOME
        4 -> GLOBAL_ACTION_BACK          // KEYCODE_BACK
        223 -> GLOBAL_ACTION_LOCK_SCREEN // KEYCODE_SLEEP: closest public accessibility action
        19 -> GLOBAL_ACTION_DPAD_UP      // KEYCODE_DPAD_UP
        20 -> GLOBAL_ACTION_DPAD_DOWN    // KEYCODE_DPAD_DOWN
        21 -> GLOBAL_ACTION_DPAD_LEFT    // KEYCODE_DPAD_LEFT
        22 -> GLOBAL_ACTION_DPAD_RIGHT   // KEYCODE_DPAD_RIGHT
        23 -> GLOBAL_ACTION_DPAD_CENTER  // KEYCODE_DPAD_CENTER
        else -> null
    }
}
