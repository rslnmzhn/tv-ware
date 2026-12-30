package com.tvware.launcher.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Process-wide owner of the single screen capture stream. Each start launches the system
 * MediaProjection consent activity; frames/events are routed only to the current sink.
 */
object ScreenStreamCoordinator {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var generationCounter = 0L

    @Volatile
    private var activeGeneration = 0L

    @Volatile
    private var activeSink: RemoteStreamSink? = null

    @Volatile
    private var activeRequest: RemoteStreamRequest? = null

    private var activeContext: Context? = null
    private var consentTimeout: Runnable? = null
    private var serviceRequestedGeneration = 0L

    fun start(context: Context, request: RemoteStreamRequest, sink: RemoteStreamSink): String? {
        val appContext = context.applicationContext
        val generation: Long
        synchronized(lock) {
            if (activeSink != null) return "busy"
            generation = ++generationCounter
            activeGeneration = generation
            activeSink = sink
            activeRequest = request
            activeContext = appContext
        }
        mainHandler.post { launchConsent(generation) }
        return null
    }

    fun stop(context: Context, reason: String) {
        val appContext = context.applicationContext
        val sink: RemoteStreamSink?
        val generation: Long
        val hadService: Boolean
        synchronized(lock) {
            generation = activeGeneration
            sink = activeSink
            if (generation == 0L && sink == null) return
            activeGeneration = 0L
            activeSink = null
            activeRequest = null
            hadService = serviceRequestedGeneration != 0L
        }
        mainHandler.post {
            cancelConsentTimeout()
            ScreenCaptureConsentActivity.finishActive()
            if (hadService || ScreenStreamService.isRunning) {
                runCatching {
                    appContext.startService(
                        Intent(appContext, ScreenStreamService::class.java)
                            .setAction(ScreenStreamService.ACTION_STOP)
                            .putExtra(ScreenStreamService.EXTRA_GENERATION, generation),
                    )
                }
            }
        }
    }

    fun isGenerationActive(generation: Long): Boolean = activeGeneration == generation

    fun onConsentResult(generation: Long, resultCode: Int, data: Intent?) {
        cancelConsentTimeout()
        val context: Context
        val request: RemoteStreamRequest
        synchronized(lock) {
            if (generation != activeGeneration) return
            if (resultCode != Activity.RESULT_OK || data == null) {
                failLocked(generation, "consent_denied")
                return
            }
            val ctx = activeContext ?: run {
                failLocked(generation, "capture_failed")
                return
            }
            val req = activeRequest ?: run {
                failLocked(generation, "capture_failed")
                return
            }
            context = ctx
            request = req
        }
        val started = runCatching {
            context.startForegroundService(
                Intent(context, ScreenStreamService::class.java)
                    .setAction(ScreenStreamService.ACTION_START)
                    .putExtra(ScreenStreamService.EXTRA_GENERATION, generation)
                    .putExtra(ScreenStreamService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(ScreenStreamService.EXTRA_RESULT_DATA, data)
                    .putExtra(ScreenStreamService.EXTRA_MAX_SIZE, request.maxSize)
                    .putExtra(ScreenStreamService.EXTRA_FPS, request.fps)
                    .putExtra(ScreenStreamService.EXTRA_BITRATE, request.bitrate),
            )
            serviceRequestedGeneration = generation
            true
        }.getOrDefault(false)
        if (!started) {
            fail(generation, "capture_failed")
        }
    }

    private fun launchConsent(generation: Long) {
        if (generation != activeGeneration) return
        val context = activeContext ?: return
        val intent = Intent(context, ScreenCaptureConsentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(ScreenCaptureConsentActivity.EXTRA_GENERATION, generation)
        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            fail(generation, "consent_unavailable")
            return
        }
        val timeout = Runnable {
            if (generation == activeGeneration) {
                ScreenCaptureConsentActivity.finishActive()
                fail(generation, "consent_timeout")
            }
        }
        consentTimeout = timeout
        mainHandler.postDelayed(timeout, CONSENT_TIMEOUT_MS)
    }

    private fun cancelConsentTimeout() {
        consentTimeout?.let { mainHandler.removeCallbacks(it) }
        consentTimeout = null
    }

    private fun failLocked(generation: Long, reason: String): RemoteStreamSink? {
        if (generation != activeGeneration) return null
        val sink = activeSink
        activeGeneration = 0L
        activeSink = null
        activeRequest = null
        if (serviceRequestedGeneration == generation) serviceRequestedGeneration = 0L
        mainHandler.post {
            cancelConsentTimeout()
            ScreenCaptureConsentActivity.finishActive()
            sink?.onEvent(RemoteStreamEvent("error", 0, 0, reason))
        }
        return sink
    }

    private fun fail(generation: Long, reason: String) {
        val sink = synchronized(lock) { failLocked(generation, reason) } ?: return
    }

    fun onServiceEvent(generation: Long, event: RemoteStreamEvent) {
        val sink: RemoteStreamSink?
        var clearService = false
        synchronized(lock) {
            if (generation != activeGeneration) {
                if (event.state == "stopped" || event.state == "error") {
                    if (serviceRequestedGeneration == generation) {
                        serviceRequestedGeneration = 0L
                        clearService = true
                    }
                }
                sink = null
            } else {
                sink = activeSink
                if (event.state == "stopped" || event.state == "error") {
                    activeGeneration = 0L
                    activeSink = null
                    activeRequest = null
                    if (serviceRequestedGeneration == generation) serviceRequestedGeneration = 0L
                    clearService = true
                }
            }
        }
        if (clearService) mainHandler.post { cancelConsentTimeout() }
        sink?.onEvent(event)
    }

    fun onServiceFrame(generation: Long, flags: Int, ptsUs: Long, data: ByteArray) {
        val sink = synchronized(lock) {
            if (generation == activeGeneration) activeSink else null
        } ?: return
        sink.onFrame(flags, ptsUs, data)
    }

    fun onServiceStopped(generation: Long) {
        synchronized(lock) {
            if (serviceRequestedGeneration == generation) serviceRequestedGeneration = 0L
        }
    }

    const val CONSENT_TIMEOUT_MS = 60_000L
}
