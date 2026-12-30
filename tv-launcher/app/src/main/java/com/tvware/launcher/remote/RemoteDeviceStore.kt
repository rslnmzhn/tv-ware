package com.tvware.launcher.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class RemoteDevice(
    val id: String,
    val name: String,
    val tokenHash: String,
    val createdAtMs: Long,
    val lastSeenMs: Long,
)

private data class StoreState(
    val enabled: Boolean = true,
    val touchEnabled: Boolean = false,
    val devices: List<RemoteDevice> = emptyList(),
)

/**
 * Persists the server on/off switch and paired devices. Only SHA-256 token hashes are stored;
 * raw pairing tokens exist only in the pair response.
 */
class RemoteDeviceStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxDevices: Int = 16,
) {
    private val lock = Any()
    private val random = SecureRandom()

    fun isEnabled(): Boolean = synchronized(lock) { read().enabled }

    fun setEnabled(enabled: Boolean) = synchronized(lock) {
        val state = read()
        write(state.copy(enabled = enabled))
    }

    fun isTouchEnabled(): Boolean = synchronized(lock) { read().touchEnabled }

    fun setTouchEnabled(enabled: Boolean) = synchronized(lock) {
        val state = read()
        write(state.copy(touchEnabled = enabled))
    }

    fun devices(): List<RemoteDevice> = synchronized(lock) { read().devices }

    fun addDevice(name: String, token: String): RemoteDevice? = synchronized(lock) {
        val state = read()
        if (state.devices.size >= maxDevices) return null
        val now = clock()
        val device = RemoteDevice(
            id = randomId(),
            name = name,
            tokenHash = hashToken(token),
            createdAtMs = now,
            lastSeenMs = now,
        )
        write(state.copy(devices = state.devices + device))
        device
    }

    fun findByToken(token: String): RemoteDevice? = synchronized(lock) {
        val candidate = hashToken(token).toByteArray(Charsets.UTF_8)
        var match: RemoteDevice? = null
        for (device in read().devices) {
            val stored = device.tokenHash.toByteArray(Charsets.UTF_8)
            if (MessageDigest.isEqual(stored, candidate) && match == null) match = device
        }
        match
    }

    fun touch(deviceId: String): RemoteDevice? = synchronized(lock) {
        val state = read()
        var updated: RemoteDevice? = null
        val devices = state.devices.map { device ->
            if (device.id == deviceId) {
                device.copy(lastSeenMs = clock()).also { updated = it }
            } else {
                device
            }
        }
        if (updated != null) write(state.copy(devices = devices))
        updated
    }

    fun revoke(deviceId: String): Boolean = synchronized(lock) {
        val state = read()
        val remaining = state.devices.filterNot { it.id == deviceId }
        if (remaining.size == state.devices.size) return false
        write(state.copy(devices = remaining))
        true
    }

    fun revokeAll() = synchronized(lock) {
        write(read().copy(devices = emptyList()))
    }

    fun newToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun randomId(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun hashToken(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun read(): StoreState {
        if (!file.isFile) return StoreState()
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val devices = root.optJSONArray("devices") ?: JSONArray()
            val list = ArrayList<RemoteDevice>()
            for (i in 0 until devices.length()) {
                val item = devices.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val tokenHash = item.optString("tokenHash")
                if (id.isBlank() || tokenHash.isBlank()) continue
                list.add(
                    RemoteDevice(
                        id = id,
                        name = item.optString("name"),
                        tokenHash = tokenHash,
                        createdAtMs = item.optLong("createdAtMs"),
                        lastSeenMs = item.optLong("lastSeenMs"),
                    ),
                )
            }
            StoreState(
                enabled = root.optBoolean("enabled", true),
                touchEnabled = root.optBoolean("touchEnabled", false),
                devices = list,
            )
        }.getOrDefault(StoreState())
    }

    private fun write(state: StoreState) {
        file.parentFile?.mkdirs()
        val root = JSONObject()
            .put("enabled", state.enabled)
            .put("touchEnabled", state.touchEnabled)
            .put("devices", JSONArray().apply {
                state.devices.forEach { device ->
                    put(
                        JSONObject()
                            .put("id", device.id)
                            .put("name", device.name)
                            .put("tokenHash", device.tokenHash)
                            .put("createdAtMs", device.createdAtMs)
                            .put("lastSeenMs", device.lastSeenMs),
                    )
                }
            })
        val temp = File(file.parentFile, "${file.name}.tmp")
        runCatching { temp.setReadable(false, false); temp.setWritable(false, false) }
        temp.writeText(root.toString(), Charsets.UTF_8)
        runCatching { temp.setReadable(true, true); temp.setWritable(true, true) }
        if (!temp.renameTo(file)) {
            file.writeText(root.toString(), Charsets.UTF_8)
            temp.delete()
        }
    }
}
