package com.tvware.launcher.ui.components

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.core.graphics.PathParser
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tvware.launcher.sleep.backdropCaptureDimensions
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** Display names for [AuroraWallpaper] variants; indices match the `variant` argument. */
val auroraNames: List<String> = AuroraScenes.map { it.title }

/**
 * Animated vector wallpaper rendered natively on Canvas from prebuilt paths, gradients and shaders.
 * Mirrors the SVG wallpapers in `assets/aurora`. Geometry is never rebuilt per frame; drawing is
 * capped near 30 fps and stops while the composable is not visible or the host lifecycle is paused.
 */
@Composable
fun AuroraWallpaper(variant: Int, modifier: Modifier = Modifier) {
    val index = Math.floorMod(variant, AuroraScenes.size)
    val renderer = remember(index) { AuroraRendererCache[index] }
    val lifecycleOwner = LocalLifecycleOwner.current
    var visible by remember { mutableStateOf(true) }
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var motionAllowed by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumed = true
                    motionAllowed = ValueAnimator.areAnimatorsEnabled()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        motionAllowed = ValueAnimator.areAnimatorsEnabled()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var timeSec by remember { mutableFloatStateOf(0f) }
    val animating = visible && resumed && motionAllowed

    LaunchedEffect(animating, renderer, index) {
        AuroraRendererCache.recordTime(index, timeSec)
        if (!animating) return@LaunchedEffect
        var clock = timeSec
        var lastDrawNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastDrawNanos == 0L) {
                    lastDrawNanos = now
                } else {
                    val delta = now - lastDrawNanos
                    if (delta >= FrameStepNanos) {
                        lastDrawNanos = now
                        clock += delta / 1_000_000_000f
                        timeSec = clock
                        AuroraRendererCache.recordTime(index, clock)
                    }
                }
            }
        }
    }

    Canvas(
        modifier = modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it },
    ) {
        drawIntoCanvas { canvas ->
            renderer.draw(canvas.nativeCanvas, size.width, size.height, timeSec)
        }
    }
}

private const val ViewWidth = 1920f
private const val ViewHeight = 1080f
private const val Overscan = 4096f
private const val Tau = 6.2831855f

// Slow ambient motion does not need 60 fps; every second vsync still looks fluid and halves GPU work.
private const val FrameStepNanos = 33_000_000L

private fun wave(timeSec: Float, periodSec: Float, phase: Float): Float =
    sin(Tau * (timeSec / periodSec + phase))

internal fun captureAuroraWallpaperRegion(
    variant: Int,
    screenWidth: Int,
    screenHeight: Int,
    region: IntArray,
): Bitmap? {
    if (screenWidth <= 0 || screenHeight <= 0) return null
    val output = backdropCaptureDimensions(region)
    if (output[0] <= 0 || output[1] <= 0) return null
    val index = Math.floorMod(variant, AuroraScenes.size)
    return runCatching {
        val bitmap = Bitmap.createBitmap(output[0], output[1], Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(
            output[0] / region[2].toFloat(),
            output[1] / region[3].toFloat(),
        )
        canvas.translate(-region[0].toFloat(), -region[1].toFloat())
        AuroraRendererCache[index].draw(
            canvas,
            screenWidth.toFloat(),
            screenHeight.toFloat(),
            AuroraRendererCache.timeFor(index),
        )
        bitmap
    }.getOrNull()
}

private object AuroraRendererCache {
    private val renderers = arrayOfNulls<AuroraRenderer>(AuroraScenes.size)
    private val times = FloatArray(AuroraScenes.size)

    fun recordTime(index: Int, timeSec: Float) {
        if (index in times.indices) times[index] = timeSec
    }

    fun timeFor(index: Int): Float = times.getOrElse(index) { 0f }

    operator fun get(index: Int): AuroraRenderer =
        renderers[index] ?: AuroraRenderer(AuroraScenes[index]).also { renderers[index] = it }
}

private class AuroraRenderer(spec: AuroraSceneSpec) {
    private val layers = Array(spec.layers.size) { AuroraLayer(spec.layers[it]) }
    private val backgroundPaint = Paint(Flags).apply {
        shader = LinearGradient(
            spec.bgX1,
            spec.bgY1,
            spec.bgX2,
            spec.bgY2,
            spec.bgColors,
            spec.bgStops,
            Shader.TileMode.CLAMP,
        )
    }
    private val veilPaint = Paint(Flags).apply {
        shader = RadialGradient(
            spec.veilX,
            spec.veilY,
            spec.veilR,
            spec.veilColors,
            spec.veilStops,
            Shader.TileMode.CLAMP,
        )
    }

    fun draw(canvas: Canvas, width: Float, height: Float, timeSec: Float) {
        if (width <= 0f || height <= 0f) return
        val scale = max(width / ViewWidth, height / ViewHeight)
        val left = (width - ViewWidth * scale) * 0.5f
        val top = (height - ViewHeight * scale) * 0.5f
        val save = canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.drawRect(-Overscan, -Overscan, ViewWidth + Overscan, ViewHeight + Overscan, backgroundPaint)
        for (layer in layers) layer.draw(canvas, timeSec)
        canvas.drawRect(-Overscan, -Overscan, ViewWidth + Overscan, ViewHeight + Overscan, veilPaint)
        canvas.restoreToCount(save)
    }

    private companion object {
        const val Flags = Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG
    }
}

private class AuroraLayer(spec: AuroraLayerSpec) {
    private val path: Path = PathParser.createPathFromPathData(spec.pathData)
        ?: error("Invalid aurora path: ${spec.name}")
    private val motion = spec.motion
    private val pivotX = spec.pivotX
    private val pivotY = spec.pivotY
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
        shader = when (val gradient = spec.gradient) {
            is AuroraGradient.Linear -> LinearGradient(
                gradient.x1,
                gradient.y1,
                gradient.x2,
                gradient.y2,
                gradient.colors,
                gradient.stops,
                Shader.TileMode.CLAMP,
            )
            is AuroraGradient.Radial -> RadialGradient(
                0f,
                0f,
                gradient.radius,
                gradient.colors,
                gradient.stops,
                Shader.TileMode.CLAMP,
            )
        }
        alpha = (motion.alpha * 255f).roundToInt().coerceIn(0, 255)
    }

    fun draw(canvas: Canvas, timeSec: Float) {
        val m = motion
        val dx = if (m.ax != 0f) m.ax * wave(timeSec, m.tp, m.txp) else 0f
        val dy = if (m.ay != 0f) m.ay * wave(timeSec, m.tp, m.typ) else 0f
        canvas.save()
        canvas.translate(pivotX + dx, pivotY + dy)
        if (m.ar != 0f) {
            canvas.rotate(m.rot + m.ar * wave(timeSec, m.rp, m.rph))
        } else if (m.rot != 0f) {
            canvas.rotate(m.rot)
        }
        if (m.asc != 0f) {
            val scale = m.scale + m.asc * wave(timeSec, m.sp, m.sph)
            canvas.scale(scale, scale)
        } else if (m.scale != 1f) {
            canvas.scale(m.scale, m.scale)
        }
        if (m.aa != 0f) {
            paint.alpha = ((m.alpha + m.aa * wave(timeSec, m.ap, m.aph)) * 255f)
                .roundToInt()
                .coerceIn(0, 255)
        }
        canvas.drawPath(path, paint)
        canvas.restore()
    }
}
