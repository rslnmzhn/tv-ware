package com.tvware.launcher.sleep

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.tvware.launcher.data.BackgroundMediaKind
import com.tvware.launcher.data.BackgroundMode
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PanelBackdropMode {
    LOCAL_WALLPAPER_BLUR,
    SIMULATED_FROSTED,
}

const val LOCAL_BACKDROP_BLUR_RADIUS_DP = 18f
const val GLASS_SCRIM_ARGB: Int = 0x3312141C
internal const val BACKDROP_CAPTURE_SCALE = 0.5f
internal const val BACKDROP_VIDEO_CAPTURE_MAX_DIMENSION = 640
internal const val MAX_BACKDROP_CAPTURE_ATTEMPTS = 3
internal const val BACKDROP_NOISE_TILE_SIZE = 64
internal const val BACKDROP_NOISE_MAX_ALPHA = 10

internal fun generateNoiseTilePixels(size: Int = BACKDROP_NOISE_TILE_SIZE): IntArray {
    if (size <= 0) return IntArray(0)
    val pixels = IntArray(size * size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            var hash = (x * 73856093) xor (y * 19349663) xor 0x5F3759DF
            hash = hash xor (hash ushr 13)
            hash *= 0x5BD1E995
            hash = hash xor (hash ushr 15)
            val alpha = (hash and 0x7FFFFFFF) % (BACKDROP_NOISE_MAX_ALPHA + 1)
            pixels[y * size + x] = (alpha shl 24) or 0x00FFFFFF
        }
    }
    return pixels
}

internal enum class OwnWallpaperBackdropSource {
    NONE,
    AURORA,
    VIDEO,
    PHOTO,
}

internal fun resolveOwnWallpaperBackdropSource(
    auroraVariant: Int?,
    videoPath: String?,
    mediaArtworkVisible: Boolean,
    backgroundMode: BackgroundMode,
    customKind: BackgroundMediaKind,
    hasPhotoBitmap: Boolean,
): OwnWallpaperBackdropSource {
    if (mediaArtworkVisible) return OwnWallpaperBackdropSource.NONE
    return when {
        auroraVariant != null -> OwnWallpaperBackdropSource.AURORA
        videoPath != null -> OwnWallpaperBackdropSource.VIDEO
        backgroundMode == BackgroundMode.CUSTOM_FILE &&
            customKind == BackgroundMediaKind.IMAGE &&
            hasPhotoBitmap -> OwnWallpaperBackdropSource.PHOTO
        else -> OwnWallpaperBackdropSource.NONE
    }
}

data class PanelBackdropFrame(
    val mode: PanelBackdropMode,
    val sourceToken: String?,
    val region: IntArray?,
)

internal fun resolvePanelBackdropMode(
    ownLauncherForeground: Boolean,
    hasOwnWallpaperSource: Boolean,
): PanelBackdropMode =
    if (ownLauncherForeground && hasOwnWallpaperSource) {
        PanelBackdropMode.LOCAL_WALLPAPER_BLUR
    } else {
        PanelBackdropMode.SIMULATED_FROSTED
    }

internal fun obtainLocalWallpaperCrop(
    mode: PanelBackdropMode,
    region: IntArray = IntArray(0),
    crop: (IntArray) -> Bitmap?,
): Bitmap? {
    if (mode != PanelBackdropMode.LOCAL_WALLPAPER_BLUR) return null
    return runCatching { crop(region) }.getOrNull()
}

internal fun backdropCaptureDimensions(region: IntArray): IntArray {
    if (region.size < 4 || region[2] <= 0 || region[3] <= 0) return intArrayOf(0, 0)
    val width = max(1, ceil(region[2] * BACKDROP_CAPTURE_SCALE).toInt())
    val height = max(1, ceil(region[3] * BACKDROP_CAPTURE_SCALE).toInt())
    return intArrayOf(width, height)
}

internal fun videoCaptureFrameDimensions(screenWidth: Int, screenHeight: Int): IntArray {
    if (screenWidth <= 0 || screenHeight <= 0) return intArrayOf(0, 0)
    val maxDimension = max(screenWidth, screenHeight)
    val scale = min(1f, BACKDROP_VIDEO_CAPTURE_MAX_DIMENSION.toFloat() / maxDimension.toFloat())
    val width = max(1, (screenWidth * scale).roundToInt())
    val height = max(1, (screenHeight * scale).roundToInt())
    return intArrayOf(width, height)
}

internal fun backdropBlurRadiusPx(captureWidth: Int, regionWidth: Int, density: Float): Float {
    if (captureWidth <= 0 || regionWidth <= 0 || density <= 0f || !density.isFinite()) return 0f
    return LOCAL_BACKDROP_BLUR_RADIUS_DP * density *
        (captureWidth.toFloat() / regionWidth.toFloat())
}

internal fun hasOpaqueVideoPixels(pixels: IntArray): Boolean {
    for (pixel in pixels) {
        if ((pixel ushr 24) == 0xFF) return true
    }
    return false
}

internal fun displayBoundsPx(context: Context): IntArray {
    val bounds = runCatching {
        context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
    }.getOrNull()
    if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
        return intArrayOf(bounds.width(), bounds.height())
    }
    val metrics = context.resources.displayMetrics
    return intArrayOf(metrics.widthPixels, metrics.heightPixels)
}

/**
 * Keyed cache with stale-result rejection. All calls happen on the main thread (view draw,
 * activity callbacks and TextureView frame callbacks).
 */
internal class PanelBackdropStore<P : Any>(
    private val discard: (P) -> Unit = {},
) {
    private var ownForeground = false
    private var token: String? = null
    private var available = false
    private var capture: ((IntArray, (P?) -> Unit) -> Unit)? = null
    private var generation = 0L
    private var requestedToken: String? = null
    private var requestedRegion: IntArray? = null
    private var cachedToken: String? = null
    private var cachedRegion: IntArray? = null
    private var cachedPayload: P? = null
    private var pending = false
    private var attempts = 0
    var onChanged: (() -> Unit)? = null

    fun mode(): PanelBackdropMode =
        resolvePanelBackdropMode(ownForeground, available && token != null)

    fun setOwnForeground(foreground: Boolean): Boolean {
        if (ownForeground == foreground) return false
        ownForeground = foreground
        clearLocked()
        return true
    }

    fun setSource(
        newToken: String?,
        newAvailable: Boolean,
        newCapture: ((IntArray, (P?) -> Unit) -> Unit)?,
    ): Boolean {
        val changed = token != newToken || available != newAvailable
        token = newToken
        available = newAvailable
        capture = newCapture
        if (changed) clearLocked()
        return changed
    }

    fun obtain(region: IntArray?): PanelBackdropFrame? {
        val currentMode = mode()
        if (currentMode != PanelBackdropMode.LOCAL_WALLPAPER_BLUR) {
            return PanelBackdropFrame(PanelBackdropMode.SIMULATED_FROSTED, null, null)
        }
        if (region == null || region.size != 4 || region[2] <= 0 || region[3] <= 0) {
            return PanelBackdropFrame(PanelBackdropMode.SIMULATED_FROSTED, null, null)
        }
        val currentToken = token
            ?: return PanelBackdropFrame(PanelBackdropMode.SIMULATED_FROSTED, null, null)
        val sameRequest = requestedToken == currentToken && requestedRegion?.contentEquals(region) == true
        if (sameRequest) {
            val hasPayload = cachedToken == currentToken &&
                cachedRegion?.contentEquals(region) == true &&
                cachedPayload != null
            if (hasPayload || pending || attempts >= MAX_BACKDROP_CAPTURE_ATTEMPTS) {
                return PanelBackdropFrame(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, currentToken, region.copyOf())
            }
        } else {
            attempts = 0
        }
        return startCapture(currentToken, region)
    }

    private fun startCapture(currentToken: String, region: IntArray): PanelBackdropFrame {
        generation++
        val requestGeneration = generation
        cachedPayload?.let(discard)
        cachedPayload = null
        cachedToken = null
        cachedRegion = null
        requestedToken = currentToken
        requestedRegion = region.copyOf()
        attempts++
        pending = true

        val captureFn = capture
        if (captureFn == null) {
            pending = false
            return PanelBackdropFrame(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, currentToken, region.copyOf())
        }
        try {
            captureFn(region.copyOf()) { payload ->
                deliver(requestGeneration, currentToken, region, payload)
            }
        } catch (_: Throwable) {
            if (requestGeneration == generation) pending = false
        }
        return PanelBackdropFrame(PanelBackdropMode.LOCAL_WALLPAPER_BLUR, currentToken, region.copyOf())
    }

    fun crop(region: IntArray?): P? {
        if (mode() != PanelBackdropMode.LOCAL_WALLPAPER_BLUR || region == null) return null
        val currentToken = token ?: return null
        if (cachedToken != currentToken || cachedRegion?.contentEquals(region) != true) return null
        return cachedPayload
    }

    fun isPendingFor(region: IntArray?): Boolean =
        pending && mode() == PanelBackdropMode.LOCAL_WALLPAPER_BLUR &&
            requestedRegion?.contentEquals(region) == true

    fun clear() {
        clearLocked()
    }

    fun release() {
        clearLocked()
        ownForeground = false
        token = null
        available = false
        capture = null
    }

    private fun deliver(
        requestGeneration: Long,
        requestToken: String,
        region: IntArray,
        payload: P?,
    ) {
        val valid = requestGeneration == generation &&
            requestToken == token &&
            token != null &&
            available &&
            ownForeground
        if (!valid) {
            payload?.let(discard)
            return
        }
        pending = false
        if (payload == null) {
            if (requestedToken == requestToken && requestedRegion?.contentEquals(region) == true) {
                cachedPayload = null
                cachedToken = null
                cachedRegion = null
            }
            return
        }
        if (requestedToken != requestToken || requestedRegion?.contentEquals(region) != true) {
            discard(payload)
            return
        }
        cachedPayload = payload
        cachedToken = requestToken
        cachedRegion = region.copyOf()
        onChanged?.invoke()
    }

    private fun clearLocked() {
        generation++
        cachedPayload?.let(discard)
        cachedPayload = null
        cachedToken = null
        cachedRegion = null
        requestedToken = null
        requestedRegion = null
        pending = false
        attempts = 0
    }
}

internal class PanelBackdropRenderCache<P : Any>(
    private val discard: (P) -> Unit = {},
) {
    private var hasEntry = false
    private var token: String? = null
    private var region: IntArray? = null
    private var width = 0
    private var height = 0
    private var densityBits = 0
    private var value: P? = null

    fun getOrCreate(
        sourceToken: String?,
        region: IntArray?,
        width: Int,
        height: Int,
        density: Float,
        create: () -> P?,
    ): P? {
        if (hasEntry &&
            token == sourceToken &&
            this.region?.contentEquals(region) == true &&
            this.width == width &&
            this.height == height &&
            densityBits == density.toBits()
        ) {
            return value
        }
        dropValue()
        val created = create()
        hasEntry = true
        token = sourceToken
        this.region = region?.copyOf()
        this.width = width
        this.height = height
        densityBits = density.toBits()
        value = created
        return created
    }

    fun hasEntryFor(sourceToken: String?, region: IntArray?): Boolean =
        hasEntry && token == sourceToken && this.region?.contentEquals(region) == true

    fun clear(onDiscard: (P) -> Unit = discard) {
        value?.let(onDiscard)
        reset()
    }

    private fun dropValue() {
        value?.let(discard)
        reset()
    }

    private fun reset() {
        value = null
        hasEntry = false
        token = null
        region = null
        width = 0
        height = 0
        densityBits = 0
    }
}

internal data class BackdropCropPlan(
    val srcLeft: Int,
    val srcTop: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val dstWidth: Int,
    val dstHeight: Int,
)

internal fun computeCoverCropToRegion(
    sourceWidth: Int,
    sourceHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): IntArray? {
    if (sourceWidth <= 0 || sourceHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return null
    if (region.size != 4 || region[2] <= 0 || region[3] <= 0) return null
    val scale = max(screenWidth.toFloat() / sourceWidth, screenHeight.toFloat() / sourceHeight)
    val drawnWidth = sourceWidth * scale
    val drawnHeight = sourceHeight * scale
    val originX = (screenWidth - drawnWidth) / 2f
    val originY = (screenHeight - drawnHeight) / 2f
    val left = floor((region[0] - originX) / scale).toInt().coerceIn(0, sourceWidth - 1)
    val top = floor((region[1] - originY) / scale).toInt().coerceIn(0, sourceHeight - 1)
    val right = ceil((region[0] + region[2] - originX) / scale).toInt().coerceIn(left + 1, sourceWidth)
    val bottom = ceil((region[1] + region[3] - originY) / scale).toInt().coerceIn(top + 1, sourceHeight)
    return intArrayOf(left, top, right - left, bottom - top)
}

internal fun planPhotoCoverCrop(
    sourceWidth: Int,
    sourceHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): BackdropCropPlan? {
    val crop = computeCoverCropToRegion(sourceWidth, sourceHeight, screenWidth, screenHeight, region)
        ?: return null
    val output = backdropCaptureDimensions(region)
    if (output[0] <= 0 || output[1] <= 0) return null
    return BackdropCropPlan(
        srcLeft = crop[0],
        srcTop = crop[1],
        srcWidth = crop[2],
        srcHeight = crop[3],
        dstWidth = output[0],
        dstHeight = output[1],
    )
}

internal fun planReducedFrameCrop(
    frameWidth: Int,
    frameHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): BackdropCropPlan? {
    if (frameWidth <= 0 || frameHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return null
    if (region.size != 4 || region[2] <= 0 || region[3] <= 0) return null
    val scaleX = frameWidth.toFloat() / screenWidth
    val scaleY = frameHeight.toFloat() / screenHeight
    val left = floor(region[0] * scaleX).toInt().coerceIn(0, frameWidth - 1)
    val top = floor(region[1] * scaleY).toInt().coerceIn(0, frameHeight - 1)
    val right = ceil((region[0] + region[2]) * scaleX).toInt().coerceIn(left + 1, frameWidth)
    val bottom = ceil((region[1] + region[3]) * scaleY).toInt().coerceIn(top + 1, frameHeight)
    val width = right - left
    val height = bottom - top
    return BackdropCropPlan(
        srcLeft = left,
        srcTop = top,
        srcWidth = width,
        srcHeight = height,
        dstWidth = width,
        dstHeight = height,
    )
}

internal interface BackdropBitmapOps<B> {
    fun width(bitmap: B): Int
    fun height(bitmap: B): Int
    fun cropToNewBitmap(
        source: B,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
    ): B?
}

private object AndroidBackdropBitmapOps : BackdropBitmapOps<Bitmap> {
    private val cropPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    override fun width(bitmap: Bitmap): Int = bitmap.width
    override fun height(bitmap: Bitmap): Int = bitmap.height

    override fun cropToNewBitmap(
        source: Bitmap,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
    ): Bitmap? {
        if (srcLeft < 0 || srcTop < 0 || srcWidth <= 0 || srcHeight <= 0 ||
            dstWidth <= 0 || dstHeight <= 0 ||
            srcLeft + srcWidth > source.width || srcTop + srcHeight > source.height
        ) {
            return null
        }
        val output = runCatching {
            Bitmap.createBitmap(dstWidth, dstHeight, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        return try {
            // Draw into a fresh owned buffer; never recycle or publish the borrowed source.
            Canvas(output).drawBitmap(
                source,
                Rect(srcLeft, srcTop, srcLeft + srcWidth, srcTop + srcHeight),
                Rect(0, 0, dstWidth, dstHeight),
                cropPaint,
            )
            output
        } catch (_: Throwable) {
            if (!output.isRecycled) output.recycle()
            null
        }
    }
}

internal fun <B> cropWallpaperPhotoToRegion(
    ops: BackdropBitmapOps<B>,
    source: B,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): B? {
    val plan = planPhotoCoverCrop(
        sourceWidth = ops.width(source),
        sourceHeight = ops.height(source),
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        region = region,
    ) ?: return null
    return ops.cropToNewBitmap(
        source = source,
        srcLeft = plan.srcLeft,
        srcTop = plan.srcTop,
        srcWidth = plan.srcWidth,
        srcHeight = plan.srcHeight,
        dstWidth = plan.dstWidth,
        dstHeight = plan.dstHeight,
    )
}

internal fun cropWallpaperPhotoToRegion(
    source: Bitmap,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): Bitmap? = cropWallpaperPhotoToRegion(AndroidBackdropBitmapOps, source, screenWidth, screenHeight, region)

internal fun <B> cropReducedFrameToRegion(
    ops: BackdropBitmapOps<B>,
    frame: B,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): B? {
    val plan = planReducedFrameCrop(
        frameWidth = ops.width(frame),
        frameHeight = ops.height(frame),
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        region = region,
    ) ?: return null
    return ops.cropToNewBitmap(
        source = frame,
        srcLeft = plan.srcLeft,
        srcTop = plan.srcTop,
        srcWidth = plan.srcWidth,
        srcHeight = plan.srcHeight,
        dstWidth = plan.dstWidth,
        dstHeight = plan.dstHeight,
    )
}

internal fun cropReducedFrameToRegion(
    frame: Bitmap,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): Bitmap? = cropReducedFrameToRegion(AndroidBackdropBitmapOps, frame, screenWidth, screenHeight, region)

internal fun boxBlurArgb(pixels: IntArray, width: Int, height: Int, radius: Int) {
    if (radius <= 0 || width <= 0 || height <= 0 || pixels.size < width * height) return
    val temp = IntArray(width * height)
    repeat(3) {
        blurHorizontal(pixels, temp, width, height, radius)
        blurVertical(temp, pixels, width, height, radius)
    }
}

private fun blurHorizontal(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = 2 * radius + 1
    for (y in 0 until height) {
        val row = y * width
        var sa = 0
        var sr = 0
        var sg = 0
        var sb = 0
        for (offset in -radius..radius) {
            val c = src[row + offset.coerceIn(0, width - 1)]
            sa += (c ushr 24) and 0xFF
            sr += (c ushr 16) and 0xFF
            sg += (c ushr 8) and 0xFF
            sb += c and 0xFF
        }
        for (x in 0 until width) {
            dst[row + x] = packArgb(sa / window, sr / window, sg / window, sb / window)
            val outC = src[row + (x + radius + 1).coerceIn(0, width - 1)]
            val inC = src[row + (x - radius).coerceIn(0, width - 1)]
            sa += ((outC ushr 24) and 0xFF) - ((inC ushr 24) and 0xFF)
            sr += ((outC ushr 16) and 0xFF) - ((inC ushr 16) and 0xFF)
            sg += ((outC ushr 8) and 0xFF) - ((inC ushr 8) and 0xFF)
            sb += (outC and 0xFF) - (inC and 0xFF)
        }
    }
}

private fun blurVertical(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = 2 * radius + 1
    for (x in 0 until width) {
        var sa = 0
        var sr = 0
        var sg = 0
        var sb = 0
        for (offset in -radius..radius) {
            val c = src[offset.coerceIn(0, height - 1) * width + x]
            sa += (c ushr 24) and 0xFF
            sr += (c ushr 16) and 0xFF
            sg += (c ushr 8) and 0xFF
            sb += c and 0xFF
        }
        for (y in 0 until height) {
            dst[y * width + x] = packArgb(sa / window, sr / window, sg / window, sb / window)
            val outC = src[(y + radius + 1).coerceIn(0, height - 1) * width + x]
            val inC = src[(y - radius).coerceIn(0, height - 1) * width + x]
            sa += ((outC ushr 24) and 0xFF) - ((inC ushr 24) and 0xFF)
            sr += ((outC ushr 16) and 0xFF) - ((inC ushr 16) and 0xFF)
            sg += ((outC ushr 8) and 0xFF) - ((inC ushr 8) and 0xFF)
            sb += (outC and 0xFF) - (inC and 0xFF)
        }
    }
}

private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
    (a.coerceIn(0, 255) shl 24) or
        (r.coerceIn(0, 255) shl 16) or
        (g.coerceIn(0, 255) shl 8) or
        b.coerceIn(0, 255)

private fun blurBackdropBitmap(source: Bitmap, radiusPx: Float): Bitmap? {
    val width = source.width
    val height = source.height
    if (width <= 0 || height <= 0) return null
    val radius = radiusPx.roundToInt().coerceAtLeast(1)
    return runCatching {
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        boxBlurArgb(pixels, width, height, radius)
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { output ->
            output.setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }.getOrNull()
}

class PanelBackdropProvider(
    val token: String,
    val available: Boolean = true,
    val cancel: () -> Unit = {},
    val capture: (IntArray, (Bitmap?) -> Unit) -> Unit,
)

object PanelBackdropSource {
    private val discardBitmap: (Bitmap) -> Unit = { bitmap ->
        if (!bitmap.isRecycled) bitmap.recycle()
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val store = PanelBackdropStore(discardBitmap)
    private var provider: PanelBackdropProvider? = null
    private var listener: (() -> Unit)? = null
    private var launcherResumed = false
    private var homeContentVisible = false

    init {
        store.onChanged = { notifyListener() }
    }

    fun setLauncherResumed(resumed: Boolean) {
        if (launcherResumed == resumed) return
        launcherResumed = resumed
        updateOwnForeground()
    }

    fun setHomeContentVisible(visible: Boolean) {
        if (homeContentVisible == visible) return
        homeContentVisible = visible
        updateOwnForeground()
    }

    fun setProvider(newProvider: PanelBackdropProvider?) {
        if (provider === newProvider) return
        val previous = provider
        provider = newProvider
        val target = newProvider
        val changed = store.setSource(
            newToken = target?.token,
            newAvailable = target?.available == true,
            newCapture = { region, result ->
                if (target == null) {
                    result(null)
                } else {
                    mainHandler.post {
                        if (store.mode() != PanelBackdropMode.LOCAL_WALLPAPER_BLUR ||
                            !store.isPendingFor(region)
                        ) {
                            return@post
                        }
                        runCatching { target.capture(region, result) }.onFailure { result(null) }
                    }
                }
            },
        )
        if (changed) {
            previous?.cancel?.invoke()
            notifyListener()
        }
    }

    fun currentMode(): PanelBackdropMode = store.mode()

    fun obtain(mode: PanelBackdropMode, region: IntArray?): PanelBackdropFrame? {
        if (mode != PanelBackdropMode.LOCAL_WALLPAPER_BLUR ||
            store.mode() != PanelBackdropMode.LOCAL_WALLPAPER_BLUR
        ) {
            return PanelBackdropFrame(PanelBackdropMode.SIMULATED_FROSTED, null, null)
        }
        return store.obtain(region)
    }

    fun crop(region: IntArray?): Bitmap? {
        val mode = store.mode()
        if (mode != PanelBackdropMode.LOCAL_WALLPAPER_BLUR) return null
        return obtainLocalWallpaperCrop(mode, region ?: IntArray(0)) { store.crop(it) }
    }

    fun setPanelListener(newListener: (() -> Unit)?) {
        listener = newListener
    }

    fun closePanel() {
        provider?.cancel?.invoke()
        store.clear()
        notifyListener()
    }

    fun release() {
        provider?.cancel?.invoke()
        store.release()
        provider = null
        listener = null
        launcherResumed = false
        homeContentVisible = false
    }

    private fun updateOwnForeground() {
        val foreground = launcherResumed && homeContentVisible
        val changed = store.setOwnForeground(foreground)
        if (changed) {
            if (!foreground) provider?.cancel?.invoke()
            notifyListener()
        }
    }

    private fun notifyListener() {
        val current = listener ?: return
        runCatching { current() }
    }
}

object PanelBackdropRenderer {
    private data class RenderKey(
        val token: String,
        val region: IntArray,
        val width: Int,
        val height: Int,
        val densityBits: Int,
    ) {
        fun matches(
            token: String,
            region: IntArray,
            width: Int,
            height: Int,
            densityBits: Int,
        ): Boolean =
            this.token == token &&
                this.region.contentEquals(region) &&
                this.width == width &&
                this.height == height &&
                this.densityBits == densityBits
    }

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tv-panel-backdrop-blur").apply { isDaemon = true }
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = GLASS_SCRIM_ARGB
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val clipPath = Path()
    private var noiseTile: Bitmap? = null
    private var noisePaint: Paint? = null
    @Volatile
    private var listener: (() -> Unit)? = null
    private var activeKey: RenderKey? = null
    private var cachedBlurred: Bitmap? = null
    private var taskGeneration = 0L

    fun setListener(newListener: (() -> Unit)?) {
        listener = newListener
    }

    fun clear() {
        val old = synchronized(lock) {
            if (activeKey == null && cachedBlurred == null) return
            taskGeneration++
            activeKey = null
            val previous = cachedBlurred
            cachedBlurred = null
            previous
        }
        if (old != null && !old.isRecycled) old.recycle()
    }

    fun draw(
        canvas: Canvas,
        bounds: RectF,
        frame: PanelBackdropFrame?,
        wallpaperCrop: (IntArray) -> Bitmap?,
        cornerRadiusPx: Float = 0f,
        density: Float = 1f,
    ) {
        if (bounds.width() <= 0f || bounds.height() <= 0f) return
        val save = canvas.save()
        if (cornerRadiusPx > 0f) {
            clipPath.reset()
            clipPath.addRoundRect(bounds, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            canvas.clipPath(clipPath)
        } else {
            canvas.clipRect(bounds)
        }

        var drewLocal = false
        val region = frame?.region
        val sourceToken = frame?.sourceToken
        if (frame?.mode != PanelBackdropMode.LOCAL_WALLPAPER_BLUR ||
            sourceToken == null ||
            region == null ||
            region.size != 4 ||
            region[2] <= 0 ||
            region[3] <= 0
        ) {
            clear()
        } else {
            val width = bounds.width().roundToInt()
            val height = bounds.height().roundToInt()
            val densityBits = density.toBits()
            val regionCopy = region.copyOf()
            var blurred: Bitmap? = null
            var previousToRecycle: Bitmap? = null
            var scheduleKey: RenderKey? = null
            synchronized(lock) {
                val existing = activeKey
                if (existing != null &&
                    existing.matches(sourceToken, regionCopy, width, height, densityBits)
                ) {
                    blurred = cachedBlurred
                } else {
                    previousToRecycle = cachedBlurred
                    cachedBlurred = null
                    taskGeneration++
                    val key = RenderKey(sourceToken, regionCopy, width, height, densityBits)
                    activeKey = key
                    scheduleKey = key
                }
            }
            previousToRecycle?.let { if (!it.isRecycled) it.recycle() }

            scheduleKey?.let { key ->
                val crop = runCatching { wallpaperCrop(regionCopy) }.getOrNull()
                val ownedCrop = if (crop != null && crop.width > 0 && crop.height > 0) {
                    runCatching { crop.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    null
                }
                if (ownedCrop != null) {
                    val generation = synchronized(lock) {
                        if (activeKey === key) taskGeneration else -1L
                    }
                    if (generation >= 0L) {
                        executor.execute { blurTask(ownedCrop, key, regionCopy, density, generation) }
                    } else if (!ownedCrop.isRecycled) {
                        ownedCrop.recycle()
                    }
                }
            }

            if (blurred != null) {
                val padX = (region[2] - bounds.width()) / 2f
                val padY = (region[3] - bounds.height()) / 2f
                val dest = RectF(
                    bounds.left - padX,
                    bounds.top - padY,
                    bounds.right + padX,
                    bounds.bottom + padY,
                )
                canvas.drawBitmap(blurred, null, dest, bitmapPaint)
                canvas.drawRect(bounds, tintPaint)
                drewLocal = true
            }
        }
        if (!drewLocal) drawSimulated(canvas, bounds)
        canvas.restoreToCount(save)
    }

    private fun blurTask(
        ownedCrop: Bitmap,
        key: RenderKey,
        region: IntArray,
        density: Float,
        generation: Long,
    ) {
        val result = try {
            val radiusPx = backdropBlurRadiusPx(ownedCrop.width, region[2], density)
            blurBackdropBitmap(ownedCrop, radiusPx)
        } catch (_: Throwable) {
            null
        } finally {
            if (!ownedCrop.isRecycled) ownedCrop.recycle()
        }
        var stored = false
        var previous: Bitmap? = null
        synchronized(lock) {
            if (generation == taskGeneration && activeKey === key) {
                val old = cachedBlurred
                cachedBlurred = result
                stored = result != null
                if (old != null && old !== result) previous = old
            } else if (result != null && !result.isRecycled) {
                result.recycle()
            }
        }
        if (previous != null && !previous!!.isRecycled) previous!!.recycle()
        if (stored) notifyReady()
    }

    private fun notifyReady() {
        val current = listener ?: return
        runCatching { current() }
    }

    private fun drawSimulated(canvas: Canvas, bounds: RectF) {
        canvas.drawRect(bounds, tintPaint)
        val bands = 6
        val highlightHeight = bounds.height() * 0.45f
        for (index in 0 until bands) {
            val fraction = index / bands.toFloat()
            val alpha = ((1f - fraction) * 34f).roundToInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            highlightPaint.color = Color.argb(alpha, 255, 255, 255)
            val top = bounds.top + highlightHeight * fraction
            val bottom = bounds.top + highlightHeight * ((index + 1) / bands.toFloat())
            canvas.drawRect(bounds.left, top, bounds.right, bottom, highlightPaint)
        }
        canvas.drawRect(bounds, noisePaint())
    }

    private fun noisePaint(): Paint {
        noisePaint?.let { return it }
        val size = BACKDROP_NOISE_TILE_SIZE
        val tile = Bitmap.createBitmap(
            generateNoiseTilePixels(size),
            size,
            size,
            Bitmap.Config.ARGB_8888,
        )
        val paint = Paint(0).apply {
            style = Paint.Style.FILL
            shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
        noiseTile = tile
        noisePaint = paint
        return paint
    }
}
