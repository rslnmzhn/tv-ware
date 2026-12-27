package com.tvware.launcher.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.tvware.launcher.data.SLEEP_TIMER_PRESETS_MINUTES
import com.tvware.launcher.data.SleepTimerController
import com.tvware.launcher.data.SleepTimerResult
import com.tvware.launcher.data.formatSleepRemaining
import com.tvware.launcher.data.formatSleepWarning
import com.tvware.launcher.data.sleepTimerResultMessage
import com.tvware.launcher.ui.LauncherUiState
import com.tvware.launcher.ui.theme.LauncherColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SleepTimerScreen(
    uiState: LauncherUiState,
    sleepTimer: SleepTimerController,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val timer by sleepTimer.state.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf<String?>(null) }
    val backFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        sleepTimer.refreshStatus()
        withFrameNanos { }
        runCatching { backFocus.requestFocus() }
    }

    val endTimeText = remember(timer.endAtMs) {
        if (!timer.active || timer.endAtMs <= 0L) {
            ""
        } else {
            val locale = Locale.getDefault()
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(
                locale,
                if (android.text.format.DateFormat.is24HourFormat(context)) "Hm" else "hm",
            )
            SimpleDateFormat(pattern, locale).format(Date(timer.endAtMs))
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        LauncherBackground(
            mode = uiState.backgroundMode,
            customBitmap = uiState.customBackgroundBitmap,
            scrimAlpha = 0.5f,
            blurPercent = uiState.backgroundBlurPercent,
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f)),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 48.dp, vertical = 28.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Таймер сна",
                    style = TextStyle(
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Medium,
                        color = LauncherColors.TextPrimary,
                    ),
                )
                ActionChip(
                    label = "Назад",
                    onClick = onBack,
                    modifier = Modifier.focusRequester(backFocus),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                val cardShape = RoundedCornerShape(24.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.84f)
                        .clip(cardShape)
                        .background(LauncherColors.SurfaceCard.copy(alpha = 0.9f))
                        .border(1.dp, LauncherColors.BorderSubtle, cardShape)
                        .padding(horizontal = 28.dp, vertical = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (timer.accessibilityEnabled) {
                                "Служба сна: включена"
                            } else {
                                "Служба сна: выключена"
                            },
                            style = TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (timer.accessibilityEnabled) {
                                    LauncherColors.VpnActive
                                } else {
                                    LauncherColors.TextSecondary
                                },
                            ),
                        )
                        if (!timer.accessibilityEnabled) {
                            ActionChip(
                                label = "Включить службу сна",
                                onClick = {
                                    if (!openAccessibilitySettings(context)) {
                                        notice = "Откройте Настройки → Специальные возможности"
                                    }
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (timer.exactAlarmAllowed) {
                                "Точный таймер: разрешён"
                            } else {
                                "Точный таймер: приблизительный"
                            },
                            style = TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Normal,
                                color = LauncherColors.TextSecondary,
                            ),
                        )
                        if (!timer.exactAlarmAllowed) {
                            ActionChip(
                                label = "Разрешить точный таймер",
                                onClick = {
                                    if (!openExactAlarmSettings(context)) {
                                        notice = "Откройте Настройки → Приложения → Специальный доступ"
                                    }
                                },
                            )
                        }
                    }

                    if (timer.active) {
                        Text(
                            text = "Осталось",
                            style = TextStyle(
                                fontSize = 14.sp,
                                color = LauncherColors.TextSecondary,
                            ),
                        )
                        Text(
                            text = formatSleepRemaining(timer.remainingMs),
                            style = TextStyle(
                                fontSize = 48.sp,
                                fontWeight = FontWeight.Medium,
                                color = LauncherColors.TextPrimary,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        Text(
                            text = if (timer.warning) {
                                "${formatSleepWarning(timer.remainingMs)} · сон в $endTimeText"
                            } else {
                                "Сон в $endTimeText"
                            },
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = if (timer.warning) FontWeight.Medium else FontWeight.Normal,
                                color = if (timer.warning) LauncherColors.TextPrimary else LauncherColors.TextSecondary,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ActionChip(
                                label = "−10 мин",
                                onClick = {
                                    notice = null
                                    sleepTimer.adjustActive(-10)
                                },
                            )
                            ActionChip(
                                label = "+10 мин",
                                onClick = {
                                    notice = null
                                    sleepTimer.adjustActive(10)
                                },
                            )
                            ActionChip(
                                label = "Отменить таймер",
                                onClick = {
                                    notice = null
                                    sleepTimer.cancelTimer()
                                },
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Задать заново:",
                                style = TextStyle(
                                    fontSize = 14.sp,
                                    color = LauncherColors.TextSecondary,
                                ),
                            )
                            SLEEP_TIMER_PRESETS_MINUTES.forEach { minutes ->
                                ActionChip(
                                    label = "$minutes мин",
                                    onClick = {
                                        if (sleepTimer.startTimer(minutes)) {
                                            notice = null
                                        } else {
                                            notice = "Сначала включите службу сна в специальных возможностях"
                                        }
                                    },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "Длительность",
                            style = TextStyle(
                                fontSize = 14.sp,
                                color = LauncherColors.TextSecondary,
                            ),
                        )
                        Text(
                            text = "${timer.selectedMinutes} мин",
                            style = TextStyle(
                                fontSize = 44.sp,
                                fontWeight = FontWeight.Medium,
                                color = LauncherColors.TextPrimary,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SLEEP_TIMER_PRESETS_MINUTES.forEach { minutes ->
                                ActionChip(
                                    label = "$minutes мин",
                                    onClick = {
                                        notice = null
                                        sleepTimer.selectDuration(minutes)
                                    },
                                    active = timer.selectedMinutes == minutes,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ActionChip(
                                label = "−5 мин",
                                onClick = {
                                    notice = null
                                    sleepTimer.adjustSelectedDuration(-5)
                                },
                            )
                            ActionChip(
                                label = "+5 мин",
                                onClick = {
                                    notice = null
                                    sleepTimer.adjustSelectedDuration(5)
                                },
                            )
                            ActionChip(
                                label = "Запустить таймер",
                                onClick = {
                                    if (sleepTimer.startTimer()) {
                                        notice = null
                                    } else {
                                        notice = "Сначала включите службу сна в специальных возможностях"
                                    }
                                },
                            )
                        }
                    }

                    val message = notice ?: sleepTimerResultMessage(timer.lastResult)
                    if (message != null) {
                        Text(
                            text = message,
                            textAlign = TextAlign.Center,
                            style = TextStyle(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Normal,
                                color = LauncherColors.TextMuted,
                            ),
                        )
                    }
                    if (!timer.accessibilityEnabled) {
                        Text(
                            text = "Служба сна не читает содержимое окон: она нужна только для HOME и перевода ТВ в сон по таймеру.",
                            textAlign = TextAlign.Center,
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = LauncherColors.TextMuted,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SleepTimerWarningHost(controller: SleepTimerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    if (!state.active || !state.warning) return
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { cancelFocus.requestFocus() }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.68f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                text = formatSleepWarning(state.remainingMs),
                style = TextStyle(
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Medium,
                    color = LauncherColors.TextPrimary,
                    fontFeatureSettings = "tnum",
                ),
            )
            Text(
                text = "Текущее приложение будет закрыто (Home), затем ТВ перейдёт в сон.",
                style = TextStyle(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Normal,
                    color = LauncherColors.TextSecondary,
                    textAlign = TextAlign.Center,
                ),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ActionChip(
                    label = "Отменить",
                    onClick = { controller.cancelTimer() },
                    modifier = Modifier.focusRequester(cancelFocus),
                )
                ActionChip(
                    label = "+5 минут",
                    onClick = { controller.extendBy(5) },
                )
            }
        }
    }
}

private fun openAccessibilitySettings(context: Context): Boolean {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(intent) }.isSuccess) return true
    return runCatching {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
}

private fun openExactAlarmSettings(context: Context): Boolean {
    val packageUri = Uri.parse("package:${context.packageName}")
    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(intent) }.isSuccess) return true
    return runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
}
