package com.tvware.launcher.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.tvware.launcher.data.BackgroundMode
import com.tvware.launcher.data.MediaSessionInfo
import com.tvware.launcher.data.shouldShowDreamSpectrum
import com.tvware.launcher.ui.components.SpectrumVisualizer
import com.tvware.launcher.ui.theme.LauncherColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val DriftPeriodSteps = 12
private const val DriftIntervalMs = 30_000L
private val DreamSpectrumHeight = 140.dp

internal fun idleDriftOffset(step: Int): Pair<Float, Float> {
    val angle = 2.0 * PI * (step.mod(DriftPeriodSteps)) / DriftPeriodSteps
    val dx = (sin(angle) * 18.0).toFloat()
    val dy = (cos(angle * 2.0) * 12.0).toFloat()
    return dx to dy
}

@Composable
fun IdleDreamScreen(
    media: MediaSessionInfo?,
    backgroundMode: BackgroundMode,
    customBackgroundBitmap: ImageBitmap?,
    backgroundBlurPercent: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var driftStep by remember { mutableIntStateOf(0) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                nowMillis = System.currentTimeMillis()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_LOCALE_CHANGED)
        }
        context.registerReceiver(receiver, filter)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(DriftIntervalMs)
            nowMillis = System.currentTimeMillis()
            driftStep = (driftStep + 1) % DriftPeriodSteps
        }
    }

    val locale = Locale.getDefault()
    val timeZone = TimeZone.getDefault()
    val is24Hour = DateFormat.is24HourFormat(context)
    val timePattern = remember(locale, is24Hour) {
        DateFormat.getBestDateTimePattern(locale, if (is24Hour) "Hm" else "hm")
    }
    val datePattern = remember(locale) {
        DateFormat.getBestDateTimePattern(locale, "EEEEdMMMM")
    }
    val timeFormat = remember(timePattern, locale, timeZone) {
        SimpleDateFormat(timePattern, locale).apply { this.timeZone = timeZone }
    }
    val dateFormat = remember(datePattern, locale, timeZone) {
        SimpleDateFormat(datePattern, locale).apply { this.timeZone = timeZone }
    }
    val nowDate = Date(nowMillis)
    val timeText = timeFormat.format(nowDate)
    val dateText = dateFormat.format(nowDate)

    val (targetX, targetY) = idleDriftOffset(driftStep)
    val driftX by animateFloatAsState(targetValue = targetX, animationSpec = tween(1_200), label = "dream_dx")
    val driftY by animateFloatAsState(targetValue = targetY, animationSpec = tween(1_200), label = "dream_dy")
    val textShadow = Shadow(
        color = Color.Black.copy(alpha = 0.75f),
        offset = Offset(0f, 2f),
        blurRadius = 10f,
    )

    Box(modifier = modifier.fillMaxSize()) {
        LauncherBackground(
            mode = backgroundMode,
            customBitmap = customBackgroundBitmap,
            scrimAlpha = 0f,
            blurPercent = backgroundBlurPercent,
        )
        // Soft center vignette keeps the clock readable without hiding the wallpaper.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.42f),
                                Color.Black.copy(alpha = 0.18f),
                                Color.Transparent,
                            ),
                            center = this.center,
                            radius = size.minDimension * 0.72f,
                        ),
                    )
                },
        )
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .graphicsLayer {
                    translationX = driftX.dp.toPx()
                    translationY = driftY.dp.toPx()
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = timeText,
                style = TextStyle(
                    fontSize = 112.sp,
                    fontWeight = FontWeight.Light,
                    color = LauncherColors.TextPrimary,
                    fontFeatureSettings = "tnum",
                    shadow = textShadow,
                ),
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = dateText,
                style = TextStyle(
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Normal,
                    color = LauncherColors.TextPrimary.copy(alpha = 0.9f),
                    shadow = textShadow,
                ),
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(DreamSpectrumHeight),
            contentAlignment = Alignment.Center,
        ) {
            SpectrumVisualizer(
                active = shouldShowDreamSpectrum(media),
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
