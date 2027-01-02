package com.tvware.launcher.sleep

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws crisp white vector glyphs for the center/±1 slots and lazily caches small real-blur
 * bitmaps only for outer ±2 slots that request blur > 0.
 */
internal class ControlPanelIconRenderer(
    baseIconPx: Float,
    private val blurRadiusPx: Float,
    blurPaddingPx: Float,
) {
    private class Glyph(val strokes: List<Path>, val fills: List<Path>)

    private val iconPx = baseIconPx.roundToInt().coerceAtLeast(1).toFloat()
    private val paddingPx = blurPaddingPx.roundToInt().coerceAtLeast(0)
    private val bitmapSizePx = iconPx.roundToInt() + paddingPx * 2
    private val unitScale = iconPx / 24f
    private val shadowOffsetPx = iconPx * 0.04f
    private val glyphs = HashMap<String, Glyph>()
    private val blurred = HashMap<String, Bitmap>()
    private val destRect = RectF()

    private val whiteStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.85f * unitScale
    }
    private val whiteFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val shadowStroke = Paint(whiteStroke).apply { color = Color.BLACK }
    private val shadowFill = Paint(whiteFill).apply { color = Color.BLACK }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun drawSharp(canvas: Canvas, key: String, centerX: Float, centerY: Float, scale: Float, alpha: Float) {
        if (alpha <= 0.004f || scale <= 0f) return
        val glyph = glyphs.getOrPut(key) { buildGlyph(key) }
        val size = iconPx * scale
        canvas.save()
        canvas.translate(centerX - size / 2f, centerY - size / 2f)
        canvas.scale(scale, scale)
        val shadowAlpha = (120f * alpha).roundToInt().coerceIn(0, 255)
        if (shadowAlpha > 0) {
            shadowStroke.alpha = shadowAlpha
            shadowFill.alpha = shadowAlpha
            canvas.save()
            canvas.translate(0f, shadowOffsetPx)
            drawGlyph(canvas, glyph, shadowStroke, shadowFill)
            canvas.restore()
        }
        val whiteAlpha = (255f * alpha).roundToInt().coerceIn(0, 255)
        whiteStroke.alpha = whiteAlpha
        whiteFill.alpha = whiteAlpha
        drawGlyph(canvas, glyph, whiteStroke, whiteFill)
        canvas.restore()
    }

    fun drawBlurred(canvas: Canvas, key: String, centerX: Float, centerY: Float, scale: Float, alpha: Float) {
        if (alpha <= 0.004f || scale <= 0f || blurRadiusPx <= 0f) return
        val bitmap = blurred.getOrPut(key) { renderBlurred(key) }
        val half = bitmapSizePx * scale / 2f
        destRect.set(centerX - half, centerY - half, centerX + half, centerY + half)
        bitmapPaint.alpha = (255f * alpha).roundToInt().coerceIn(0, 255)
        canvas.drawBitmap(bitmap, null, destRect, bitmapPaint)
    }

    fun release() {
        // Bitmaps may still be referenced by a hardware canvas; dropping refs is enough.
        blurred.clear()
        glyphs.clear()
    }

    private fun renderBlurred(key: String): Bitmap {
        val glyph = glyphs.getOrPut(key) { buildGlyph(key) }
        val bitmap = Bitmap.createBitmap(bitmapSizePx, bitmapSizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(paddingPx.toFloat(), paddingPx.toFloat())
        val filter = BlurMaskFilter(blurRadiusPx, BlurMaskFilter.Blur.NORMAL)
        val stroke = Paint(whiteStroke).apply {
            alpha = 255
            maskFilter = filter
        }
        val fill = Paint(whiteFill).apply {
            alpha = 255
            maskFilter = filter
        }
        drawGlyph(canvas, glyph, stroke, fill)
        return bitmap
    }

    private fun drawGlyph(canvas: Canvas, glyph: Glyph, stroke: Paint, fill: Paint) {
        for (path in glyph.fills) canvas.drawPath(path, fill)
        for (path in glyph.strokes) canvas.drawPath(path, stroke)
    }

    private fun buildGlyph(key: String): Glyph = when (key) {
        "gain" -> buildGain()
        "sleep_timer", "timer" -> buildTimer()
        "bluetooth" -> buildBluetooth()
        "quality" -> buildQuality()
        "resolution" -> buildResolution()
        "blur" -> buildBlur()
        "video" -> buildVideo()
        "svg" -> buildSvg()
        else -> buildBrightness()
    }

    private fun buildBrightness(): Glyph {
        val center = fillPath { addCircle(12f, 12f, 3.5f, Path.Direction.CW) }
        val rays = strokePath {
            for (i in 0 until 8) {
                val angle = Math.toRadians((i * 45).toDouble())
                val dx = cos(angle).toFloat()
                val dy = sin(angle).toFloat()
                moveTo(12f + dx * 6.3f, 12f + dy * 6.3f)
                lineTo(12f + dx * 9.4f, 12f + dy * 9.4f)
            }
        }
        return Glyph(strokes = listOf(rays), fills = listOf(center))
    }

    private fun buildGain(): Glyph {
        val body = fillPath {
            moveTo(3f, 9.5f)
            lineTo(6.5f, 9.5f)
            lineTo(11f, 5.5f)
            lineTo(11f, 18.5f)
            lineTo(6.5f, 14.5f)
            lineTo(3f, 14.5f)
            close()
        }
        val waves = strokePath {
            addArc(RectF(6.6f, 7.8f, 15f, 16.2f), -52f, 104f)
            addArc(RectF(3.4f, 4.6f, 18.2f, 19.4f), -52f, 104f)
        }
        return Glyph(strokes = listOf(waves), fills = listOf(body))
    }

    private fun buildTimer(): Glyph {
        val dial = strokePath {
            addCircle(12f, 13.2f, 7.2f, Path.Direction.CW)
        }
        val crown = strokePath {
            moveTo(12f, 6f)
            lineTo(12f, 3.5f)
            moveTo(9.4f, 3.3f)
            lineTo(14.6f, 3.3f)
            moveTo(17f, 7.8f)
            lineTo(18.6f, 6.2f)
        }
        val hands = strokePath {
            moveTo(12f, 13.2f)
            lineTo(12f, 9.1f)
            moveTo(12f, 13.2f)
            lineTo(15.2f, 15.1f)
        }
        return Glyph(strokes = listOf(dial, crown, hands), fills = emptyList())
    }

    private fun buildBluetooth(): Glyph {
        val rune = strokePath {
            moveTo(12f, 3.4f)
            lineTo(12f, 20.6f)
            moveTo(12f, 3.4f)
            lineTo(17.2f, 8.2f)
            lineTo(6.8f, 16.4f)
            moveTo(12f, 20.6f)
            lineTo(17.2f, 15.8f)
            lineTo(6.8f, 7.6f)
        }
        return Glyph(strokes = listOf(rune), fills = emptyList())
    }

    private fun buildResolution(): Glyph {
        val frame = strokePath {
            addRoundRect(RectF(2.8f, 4.6f, 21.2f, 17.7f), 2.2f, 2.2f, Path.Direction.CW)
        }
        val stand = strokePath {
            moveTo(12f, 17.7f)
            lineTo(12f, 20.4f)
            moveTo(8.4f, 20.4f)
            lineTo(15.6f, 20.4f)
        }
        val resize = strokePath {
            moveTo(9.2f, 14.8f)
            lineTo(14.8f, 9.2f)
            moveTo(14.8f, 9.2f)
            lineTo(11.9f, 9.2f)
            moveTo(14.8f, 9.2f)
            lineTo(14.8f, 12.1f)
            moveTo(9.2f, 14.8f)
            lineTo(12.1f, 14.8f)
            moveTo(9.2f, 14.8f)
            lineTo(9.2f, 11.9f)
        }
        return Glyph(strokes = listOf(frame, stand, resize), fills = emptyList())
    }

    private fun buildQuality(): Glyph {
        val frame = strokePath {
            addRoundRect(RectF(2.8f, 4.6f, 21.2f, 17.7f), 2.2f, 2.2f, Path.Direction.CW)
            moveTo(12f, 17.7f)
            lineTo(12f, 20.4f)
            moveTo(8.4f, 20.4f)
            lineTo(15.6f, 20.4f)
        }
        val dots = fillPath {
            addCircle(8.2f, 9.2f, 1.35f, Path.Direction.CW)
            addCircle(15.8f, 9.2f, 1.35f, Path.Direction.CW)
            addCircle(8.2f, 13.4f, 1.35f, Path.Direction.CW)
            addCircle(15.8f, 13.4f, 1.35f, Path.Direction.CW)
        }
        return Glyph(strokes = listOf(frame), fills = listOf(dots))
    }

    private fun buildBlur(): Glyph {
        val dots = fillPath {
            val coords = floatArrayOf(5.2f, 12f, 18.8f)
            for (x in coords) {
                for (y in coords) {
                    val corner = abs(x - 12f) > 1f && abs(y - 12f) > 1f
                    val center = abs(x - 12f) < 1f && abs(y - 12f) < 1f
                    val radius = when {
                        center -> 2.25f
                        corner -> 1.15f
                        else -> 1.65f
                    }
                    addCircle(x, y, radius, Path.Direction.CW)
                }
            }
        }
        return Glyph(strokes = emptyList(), fills = listOf(dots))
    }

    private fun buildVideo(): Glyph {
        val frame = strokePath {
            addRoundRect(RectF(2.6f, 4.4f, 21.4f, 19.6f), 3.2f, 3.2f, Path.Direction.CW)
        }
        val play = fillPath {
            moveTo(9.8f, 8.4f)
            lineTo(15.8f, 12f)
            lineTo(9.8f, 15.6f)
            close()
        }
        return Glyph(strokes = listOf(frame), fills = listOf(play))
    }

    private fun buildSvg(): Glyph {
        val curve = strokePath {
            moveTo(4.2f, 17.8f)
            cubicTo(8f, 5.2f, 16f, 18.8f, 19.8f, 6.2f)
        }
        val anchors = fillPath {
            addRect(2.9f, 16.5f, 5.5f, 19.1f, Path.Direction.CW)
            addRect(18.5f, 4.9f, 21.1f, 7.5f, Path.Direction.CW)
        }
        return Glyph(strokes = listOf(curve), fills = listOf(anchors))
    }

    private fun strokePath(block: Path.() -> Unit): Path = scaledPath(Path().apply(block))

    private fun fillPath(block: Path.() -> Unit): Path = scaledPath(Path().apply(block))

    private fun scaledPath(path: Path): Path {
        path.transform(Matrix().apply { setScale(unitScale, unitScale) })
        return path
    }
}
