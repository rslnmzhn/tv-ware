package com.tvware.launcher.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.sleep.SleepTimerAccessibilityService
import com.tvware.launcher.web.findLanIpv4Address
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class RemoteUiState(
    val enabled: Boolean = true,
    val running: Boolean = false,
    val port: Int = RemoteServer.DEFAULT_PORT,
    val address: String? = null,
    val fingerprintHex: String = "",
    val fingerprintShort: String = "",
    val mdnsServiceName: String = "",
    val devices: List<RemoteDevice> = emptyList(),
    val pendingPairs: List<RemotePairRequest> = emptyList(),
    val touchEnabled: Boolean = false,
    val touchServiceReady: Boolean = false,
    val touchMode: String = "",
    val textInputReady: Boolean = false,
)

interface MdnsAdvertiser {
    fun register(serviceName: String, port: Int, txt: Map<String, String>)
    fun unregister()
}

class NsdAdvertiser(context: Context) : MdnsAdvertiser {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var listener: NsdManager.RegistrationListener? = null

    override fun register(serviceName: String, port: Int, txt: Map<String, String>) {
        mainHandler.post {
            if (registered) return@post
            val manager = appContext.getSystemService(NsdManager::class.java) ?: return@post
            val info = NsdServiceInfo().apply {
                this.serviceName = serviceName
                serviceType = SERVICE_TYPE
                this.port = port
                txt.forEach { (key, value) -> setAttribute(key, value) }
            }
            val registrationListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    registered = false
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            }
            listener = registrationListener
            runCatching {
                manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener)
                registered = true
            }.onFailure {
                listener = null
                registered = false
            }
        }
    }

    override fun unregister() {
        mainHandler.post {
            val manager = appContext.getSystemService(NsdManager::class.java)
            val current = listener
            listener = null
            val wasRegistered = registered
            registered = false
            if (manager != null && current != null && wasRegistered) {
                runCatching { manager.unregisterService(current) }
            }
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_tvware._tcp."
    }
}

class RemoteController(
    context: Context,
    private val scope: CoroutineScope,
    private val advertiser: MdnsAdvertiser = NsdAdvertiser(context),
) {
    private val app = context.applicationContext as LauncherApp
    private val identityDir = File(app.filesDir, "remote_server")
    private val identity = RemoteTlsIdentity.loadOrCreate(identityDir)
    private val store = RemoteDeviceStore(File(identityDir, "devices.json"))
    private val bridge: RemoteBridge = RemoteAndroidBridge(app, store)
    private val lock = Any()
    private var server: RemoteServer? = null
    private var boundPort: Int = RemoteServer.DEFAULT_PORT

    private val _state = MutableStateFlow(
        RemoteUiState(
            enabled = store.isEnabled(),
            fingerprintHex = identity.fingerprintHex,
            fingerprintShort = identity.fingerprintShort,
            mdnsServiceName = serviceName(),
            devices = store.devices(),
        ),
    )
    val state: StateFlow<RemoteUiState> = _state.asStateFlow()

    fun startIfEnabled() {
        if (store.isEnabled()) start() else publish()
    }

    fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        if (enabled) start() else stop()
    }

    fun approvePair(id: String): Boolean = server?.approvePair(id) ?: false

    fun rejectPair(id: String): Boolean = server?.rejectPair(id) ?: false

    fun revokeDevice(id: String) {
        val current = server
        if (current != null) {
            current.revokeDevice(id)
        } else {
            store.revoke(id)
            publish()
        }
    }

    fun setTouchEnabled(enabled: Boolean) {
        store.setTouchEnabled(enabled)
        if (!enabled) {
            SleepTimerAccessibilityService.instance?.cancelRemoteTouch()
        }
        publish()
    }

    fun refresh() {
        publish()
    }

    private fun start() {
        synchronized(lock) {
            if (server != null) {
                publishLocked()
                return
            }
            val candidate = RemoteServer(
                scope = scope,
                identity = identity,
                store = store,
                bridge = bridge,
                uploadDir = File(app.cacheDir, "remote_upload"),
                preferredPort = RemoteServer.DEFAULT_PORT,
                onStateChanged = { publish() },
            )
            val port = candidate.start()
            if (port != null) {
                server = candidate
                boundPort = port
                advertiser.register(
                    serviceName = serviceName(),
                    port = port,
                    txt = mapOf(
                        "v" to "1",
                        "path" to RemoteServer.ENDPOINT_PATH,
                        "fp" to identity.fingerprintShort,
                    ),
                )
            } else {
                boundPort = RemoteServer.DEFAULT_PORT
            }
        }
        publish()
    }

    private fun stop() {
        val current = synchronized(lock) {
            val existing = server
            server = null
            existing
        }
        advertiser.unregister()
        current?.stop()
        publish()
    }

    private fun publish() {
        synchronized(lock) { publishLocked() }
    }

    private fun publishLocked() {
        val current = server
        _state.value = RemoteUiState(
            enabled = store.isEnabled(),
            running = current?.isRunning == true,
            port = boundPort,
            address = findLanIpv4Address(),
            fingerprintHex = identity.fingerprintHex,
            fingerprintShort = identity.fingerprintShort,
            mdnsServiceName = serviceName(),
            devices = current?.devices?.value ?: store.devices(),
            pendingPairs = current?.pendingPairRequests?.value ?: emptyList(),
            touchEnabled = store.isTouchEnabled(),
            touchServiceReady = SleepTimerAccessibilityService.instance?.isRemoteTouchAvailable() == true,
            touchMode = SleepTimerAccessibilityService.instance?.touchInputMode().orEmpty(),
            textInputReady = RemoteTextViewService.isReady(),
        )
    }

    private fun serviceName(): String =
        Build.MODEL?.trim().orEmpty().ifEmpty { "tv-ware" }.take(48)
}
