package com.tvware.launcher.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import com.tvware.launcher.R
import java.io.ByteArrayOutputStream

/**
 * Foreground mediaProjection service with a visible stop action. Captures video only (no audio),
 * encodes H.264/AAC-free H264 Annex B and hands access units to ScreenStreamCoordinator.
 * Protected/secure windows stay black per Android MediaProjection policy.
 */
class ScreenStreamService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var generation: Long = 0L
    private var resultCode: Int = 0
    private var resultData: Intent? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var encoderThread: HandlerThread? = null
    private var encoderHandler: Handler? = null
    private var config: ScreenStreamEncoder.Config? = null
    private var width: Int = 0
    private var height: Int = 0
    private var starting = false
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val requestedGeneration = intent?.getLongExtra(EXTRA_GENERATION, 0L) ?: 0L
        if (action == ACTION_STOP) {
            stopCapture("notification_stop", "stopped", notify = true, forcedGeneration = requestedGeneration)
            return START_NOT_STICKY
        }
        if (action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        generation = requestedGeneration
        if (generation == 0L || !ScreenStreamCoordinator.isGenerationActive(generation)) {
            stopSelf()
            return START_NOT_STICKY
        }
        resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
        val request = RemoteStreamRequest(
            maxSize = intent.getIntExtra(EXTRA_MAX_SIZE, RemoteStreamProfiles.DEFAULT_MAX_SIZE),
            fps = intent.getIntExtra(EXTRA_FPS, RemoteStreamProfiles.DEFAULT_FPS),
            bitrate = intent.getIntExtra(EXTRA_BITRATE, RemoteStreamProfiles.DEFAULT_BITRATE),
        )
        isRunning = true
        ensureChannel()
        val foregroundStarted = runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            true
        }.getOrDefault(false)
        if (!foregroundStarted) {
            failStart("capture_failed")
            return START_NOT_STICKY
        }
        if (encoder != null || mediaProjection != null || starting) {
            releaseCaptureLocked(notify = false, reason = "restarted")
        }
        stopping = false
        starting = true
        val thread = HandlerThread("tvware-remote-encoder").apply { start() }
        encoderThread = thread
        val handler = Handler(thread.looper)
        encoderHandler = handler
        handler.post { startCapture(request) }
        return START_NOT_STICKY
    }

    private fun startCapture(request: RemoteStreamRequest) {
        if (stopping || !ScreenStreamCoordinator.isGenerationActive(generation)) {
            mainHandler.post { stopCapture("cancelled", "stopped", notify = false) }
            return
        }
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
                ?: error("no projection manager")
            val data = resultData ?: error("no consent data")
            val projection = manager.getMediaProjection(resultCode, data) ?: error("no projection")
            mediaProjection = projection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        if (!stopping) {
                            stopCapture("projection_stopped", "stopped", notify = true)
                        }
                    }
                }
            }
            projectionCallback = callback
            projection.registerCallback(callback, mainHandler)

            val selected = ScreenStreamEncoder.select(this, request) ?: error("no encoder")
            config = selected
            val codec = MediaCodec.createByCodecName(selected.codecName)
            encoder = codec
            codec.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
                    override fun onOutputBufferAvailable(
                        codec: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        handleOutputBuffer(codec, index, info)
                    }
                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        mainHandler.post {
                            stopCapture("encoder_error", "error", notify = true)
                        }
                    }
                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        emitCsdConfig(format)
                    }
                },
                encoderHandler!!,
            )
            codec.configure(selected.format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()
            val display = projection.createVirtualDisplay(
                "tvware-remote",
                selected.width,
                selected.height,
                selected.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                encoderHandler,
            )
            virtualDisplay = display
            width = selected.width
            height = selected.height
            starting = false
            requestSyncFrame(codec)
            ScreenStreamCoordinator.onServiceEvent(
                generation,
                RemoteStreamEvent("started", width, height, ""),
            )
        } catch (_: Throwable) {
            failStart("capture_failed")
        }
    }

    private fun failStart(reason: String) {
        starting = false
        val active = ScreenStreamCoordinator.isGenerationActive(generation)
        releaseCaptureLocked(notify = false, reason = reason)
        if (active) {
            ScreenStreamCoordinator.onServiceEvent(
                generation,
                RemoteStreamEvent("error", width, height, reason),
            )
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun handleOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        try {
            val buffer = codec.getOutputBuffer(index)
            if (buffer == null || info.size <= 0) {
                codec.releaseOutputBuffer(index, false)
                return
            }
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val data = ByteArray(info.size)
            buffer.get(data)
            codec.releaseOutputBuffer(index, false)
            val packets = H264Packetizer.packetize(
                data = data,
                codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0,
                keyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0,
                ptsUs = info.presentationTimeUs,
            )
            for (packet in packets) {
                ScreenStreamCoordinator.onServiceFrame(generation, packet.flags, packet.ptsUs, packet.data)
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                mainHandler.post {
                    stopCapture("encoder_eos", "stopped", notify = true)
                }
            }
        } catch (_: Throwable) {
            mainHandler.post {
                stopCapture("encoder_error", "error", notify = true)
            }
        }
    }

    private fun emitCsdConfig(format: MediaFormat) {
        val csd = ArrayList<ByteArray>(2)
        for (key in arrayOf("csd-0", "csd-1")) {
            val buffer = format.getByteBuffer(key) ?: continue
            val duplicate = buffer.duplicate()
            val bytes = ByteArray(duplicate.remaining())
            duplicate.get(bytes)
            if (bytes.isNotEmpty()) csd.add(bytes)
        }
        if (csd.isEmpty()) return
        val out = ByteArrayOutputStream()
        for (bytes in csd) {
            val hasStartCode = bytes.size >= 4 &&
                bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                bytes[2] == 0.toByte() && bytes[3] == 1.toByte()
            if (!hasStartCode) out.write(byteArrayOf(0, 0, 0, 1))
            out.write(bytes)
        }
        val combined = out.toByteArray()
        val packets = H264Packetizer.packetize(combined, codecConfig = true, keyFrame = false, ptsUs = 0L)
        for (packet in packets) {
            ScreenStreamCoordinator.onServiceFrame(generation, packet.flags, packet.ptsUs, packet.data)
        }
    }

    private fun requestSyncFrame(codec: MediaCodec) {
        runCatching {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }
    }

    private fun stopCapture(
        reason: String,
        state: String,
        notify: Boolean,
        forcedGeneration: Long = 0L,
    ) {
        if (stopping) return
        val activeGeneration = if (generation != 0L) generation else forcedGeneration
        val hadCapture = encoder != null || mediaProjection != null || virtualDisplay != null || starting
        stopping = true
        starting = false
        releaseCaptureLocked(notify = false, reason = reason)
        if (notify && hadCapture && activeGeneration != 0L &&
            ScreenStreamCoordinator.isGenerationActive(activeGeneration)
        ) {
            ScreenStreamCoordinator.onServiceEvent(
                activeGeneration,
                RemoteStreamEvent(state, width, height, reason),
            )
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun releaseCaptureLocked(notify: Boolean, reason: String) {
        val display = virtualDisplay
        virtualDisplay = null
        runCatching { display?.release() }
        val surface = inputSurface
        inputSurface = null
        runCatching { surface?.release() }
        val codec = encoder
        encoder = null
        if (codec != null) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        val projection = mediaProjection
        mediaProjection = null
        projectionCallback?.let { callback ->
            runCatching { projection?.unregisterCallback(callback) }
        }
        projectionCallback = null
        runCatching { projection?.stop() }
        val thread = encoderThread
        encoderThread = null
        encoderHandler = null
        runCatching { thread?.quitSafely() }
        config = null
        if (notify && generation != 0L) {
            // Notifications are handled by stopCapture; kept for symmetry.
        }
    }

    override fun onDestroy() {
        isRunning = false
        if (!stopping && (encoder != null || mediaProjection != null || starting)) {
            stopping = true
            val active = ScreenStreamCoordinator.isGenerationActive(generation)
            releaseCaptureLocked(notify = false, reason = "service_destroyed")
            if (active) {
                ScreenStreamCoordinator.onServiceEvent(
                    generation,
                    RemoteStreamEvent("stopped", width, height, "service_destroyed"),
                )
            }
        }
        ScreenStreamCoordinator.onServiceStopped(generation)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Трансляция экрана",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Уведомление с кнопкой остановки удалённой трансляции"
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, ScreenStreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stream),
            "Остановить",
            stopIntent,
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stream)
            .setContentTitle("Трансляция экрана")
            .setContentText("mzhn-remote: нажмите «Остановить», чтобы завершить")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(stopAction)
            .build()
    }

    companion object {
        const val ACTION_START = "com.tvware.launcher.remote.action.STREAM_START"
        const val ACTION_STOP = "com.tvware.launcher.remote.action.STREAM_STOP"
        const val EXTRA_GENERATION = "generation"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_MAX_SIZE = "maxSize"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        private const val CHANNEL_ID = "remote_screen_stream"
        private const val NOTIFICATION_ID = 8767

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
