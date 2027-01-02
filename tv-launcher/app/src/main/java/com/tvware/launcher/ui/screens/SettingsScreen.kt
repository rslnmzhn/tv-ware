package com.tvware.launcher.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.tvware.launcher.LauncherApp
import com.tvware.launcher.data.BackgroundMediaKind
import com.tvware.launcher.data.BackgroundMode
import com.tvware.launcher.data.MediaScreenBackground
import com.tvware.launcher.ui.LauncherUiState
import com.tvware.launcher.ui.theme.LauncherColors
import com.tvware.launcher.web.generateQrBitmap

@Composable
fun SettingsScreen(
    uiState: LauncherUiState,
    onRequestMediaAccess: () -> Unit,
    onRetryServer: () -> Unit,
    onDebugApplePreview: (() -> Unit)? = null,
    onBackgroundModeChange: (BackgroundMode) -> Unit = {},
    onBackgroundBlurAdjust: (Int) -> Unit = {},
    onClearCustomBackground: () -> Unit = {},
    onMediaScreenBackgroundChange: (MediaScreenBackground) -> Unit = {},
    onOpenRemoteControl: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    val brightnessApp = LocalContext.current.applicationContext as LauncherApp
    val brightnessState by brightnessApp.brightnessMute.state.collectAsStateWithLifecycle()
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        brightnessApp.brightnessMute.refreshMuteDiagnostic()
        withFrameNanos { }
        runCatching { firstFocus.requestFocus() }
    }

    val url = uiState.webSettingsUrl
    val qrBitmap = remember(url) {
        url?.let { generateQrBitmap(it, sizePx = 512) }
    }
    val hasCustomBackground = !uiState.customBackgroundPath.isNullOrBlank()

    Box(modifier = modifier.fillMaxSize()) {
        LauncherBackground(
            mode = uiState.backgroundMode,
            customBitmap = uiState.customBackgroundBitmap,
            scrimAlpha = 0.72f,
            blurPercent = uiState.backgroundBlurPercent,
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 20.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Настройки лаунчера",
                    style = TextStyle(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Medium,
                        color = LauncherColors.TextPrimary,
                    ),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ActionChip(
                        label = "Удалённое управление",
                        onClick = onOpenRemoteControl,
                    )
                    ActionChip(
                        label = "Назад",
                        onClick = onBack,
                        modifier = Modifier.focusRequester(firstFocus),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = 10.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val cardShape = RoundedCornerShape(20.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(LauncherColors.SurfaceCard.copy(alpha = 0.92f))
                        .border(1.dp, LauncherColors.BorderSubtle, cardShape)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val qrShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier = Modifier
                            .size(140.dp)
                            .clip(qrShape)
                            .background(if (qrBitmap != null) Color.White else LauncherColors.SurfaceElevated)
                            .padding(10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (qrBitmap != null) {
                            Image(
                                bitmap = qrBitmap,
                                contentDescription = "QR-код настроек",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                text = "Нет сети",
                                style = TextStyle(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = LauncherColors.TextMuted,
                                ),
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Откройте настройки в браузере",
                            style = TextStyle(
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LauncherColors.TextPrimary,
                            ),
                        )
                        Text(
                            text = "QR-код или ссылка — в той же сети Wi-Fi / LAN.",
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Normal,
                                lineHeight = 15.sp,
                                color = LauncherColors.TextSecondary,
                            ),
                        )

                        val urlShape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(urlShape)
                                .background(LauncherColors.BgBlack.copy(alpha = 0.75f))
                                .border(1.dp, LauncherColors.BorderSubtle, urlShape)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = url ?: "Подключите ТВ к Wi-Fi или LAN и нажмите «Повторить»",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = if (url != null) FontFamily.Monospace else FontFamily.Default,
                                    color = if (url != null) LauncherColors.TextPrimary else LauncherColors.TextMuted,
                                ),
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StatusLine(
                                label = "Доступ к медиа:",
                                value = if (uiState.mediaState.hasAccess) "активен" else "не выдан",
                                active = uiState.mediaState.hasAccess,
                            )
                            StatusLine(
                                label = "Тексты песен:",
                                value = when {
                                    uiState.hasSpicyLyricsKey -> "Spicy Lyrics (ключ задан)"
                                    uiState.lyricsEnabled -> "LRCLIB (автопоиск)"
                                    else -> "выключены"
                                },
                                active = uiState.lyricsEnabled,
                            )
                        }
                        StatusLine(
                            label = "Фон:",
                            value = when (uiState.backgroundMode) {
                                BackgroundMode.BLACK -> "чёрный"
                                BackgroundMode.GRADIENT -> "стандартный"
                                BackgroundMode.CUSTOM_FILE -> when (uiState.customBackgroundKind) {
                                    BackgroundMediaKind.VIDEO -> "видеообои"
                                    BackgroundMediaKind.IMAGE -> "фотообои"
                                    BackgroundMediaKind.NONE -> "обои"
                                }
                            },
                            active = uiState.backgroundMode == BackgroundMode.CUSTOM_FILE && hasCustomBackground,
                        )

                        if (!uiState.mediaState.hasAccess || url == null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (!uiState.mediaState.hasAccess) {
                                    ActionChip(
                                        label = "Разрешить доступ к медиа",
                                        onClick = onRequestMediaAccess,
                                    )
                                }
                                if (url == null) {
                                    ActionChip(
                                        label = "Повторить",
                                        onClick = onRetryServer,
                                    )
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Фон",
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LauncherColors.TextPrimary,
                        ),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionChip(
                            label = "Стандартный",
                            onClick = { onBackgroundModeChange(BackgroundMode.GRADIENT) },
                        )
                        ActionChip(
                            label = "Чёрный",
                            onClick = { onBackgroundModeChange(BackgroundMode.BLACK) },
                        )
                        if (hasCustomBackground) {
                            ActionChip(
                                label = "Обои",
                                onClick = { onBackgroundModeChange(BackgroundMode.CUSTOM_FILE) },
                            )
                            ActionChip(
                                label = "Удалить",
                                onClick = onClearCustomBackground,
                            )
                        }
                    }
                    if (hasCustomBackground) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ActionChip(
                                label = "−10%",
                                onClick = { onBackgroundBlurAdjust(-10) },
                            )
                            Text(
                                text = "Размытие ${uiState.backgroundBlurPercent}%",
                                style = TextStyle(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = LauncherColors.TextPrimary,
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                            ActionChip(
                                label = "+10%",
                                onClick = { onBackgroundBlurAdjust(10) },
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Фон музыки:",
                        style = TextStyle(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal,
                            color = LauncherColors.TextSecondary,
                        ),
                    )
                    ActionChip(
                        label = "Обои лаунчера",
                        onClick = {
                            onMediaScreenBackgroundChange(MediaScreenBackground.LAUNCHER_WALLPAPER)
                        },
                        active = uiState.mediaScreenBackground == MediaScreenBackground.LAUNCHER_WALLPAPER,
                    )
                    ActionChip(
                        label = "По обложке",
                        onClick = {
                            onMediaScreenBackgroundChange(MediaScreenBackground.ARTWORK)
                        },
                        active = uiState.mediaScreenBackground == MediaScreenBackground.ARTWORK,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Яркость (MUTE-панель): ${brightnessState.brightnessPercent}%",
                        style = TextStyle(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal,
                            color = LauncherColors.TextSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionChip(
                            label = "Панель",
                            onClick = { brightnessApp.brightnessMute.openBrightnessSlider() },
                        )
                        ActionChip(
                            label = "-1%",
                            onClick = { brightnessApp.brightnessMute.adjustBrightnessBy(-1) },
                        )
                        ActionChip(
                            label = "+1%",
                            onClick = { brightnessApp.brightnessMute.adjustBrightnessBy(1) },
                        )
                        ActionChip(
                            label = "Вкл",
                            onClick = { brightnessApp.brightnessMute.setEnabled(true) },
                            active = brightnessState.enabled,
                        )
                        ActionChip(
                            label = "Выкл",
                            onClick = { brightnessApp.brightnessMute.setEnabled(false) },
                            active = !brightnessState.enabled,
                        )
                        ActionChip(
                            label = "100%",
                            onClick = { brightnessApp.brightnessMute.resetToFull() },
                        )
                    }
                    Text(
                        text = "MUTE: ${brightnessState.diagnosticMuteEvents} · короткий mute ${brightnessState.diagnosticMuteShortMutes} · панель ${brightnessState.diagnosticMuteSliderOpens} · открыта: ${if (brightnessState.sliderVisible) "да" else "нет"} · mute: ${if (brightnessState.diagnosticSystemMuted) "да" else "нет"}",
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            color = LauncherColors.TextMuted,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Text(
                        text = "VOL всегда штатный. Короткое MUTE — обычный mute; удержание ~1с или «Панель» открывает карусель MUTE слева по центру высоты: пять иконок на стекле (на своих обоях размытие, поверх приложений имитация).\n" +
                            "↑↓ — 7 пунктов (в «Качестве обоев» — переключение шкал), ←→ — значение; OK — сразу закрыть, усиление не сбрасывается; Назад/5с — закрыть.\n" +
                            "Выше +6 дБ — отпустить → и нажать → ещё раз; -1%/+1%/100% — только яркость.\n" +
                            "Качество обоев: две шкалы «Разрешение» и «Размытие», ←→ меняют только активную; OK закрывает без изменений.\n" +
                            "Таймер сна: OK применяет выбор, уход/Назад/5с отменяют черновик.\n" +
                            "Bluetooth: без доступа OK запрашивает разрешение; с доступом ←→ выделяют сопряжённое устройство, OK открывает настройки Bluetooth (или общие), подключение вручную.",
                        style = TextStyle(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Normal,
                            color = LauncherColors.TextMuted,
                        ),
                    )
                }

                if (onDebugApplePreview != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = "Отладка",
                            style = TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = LauncherColors.TextMuted,
                            ),
                        )
                        ActionChip(
                            label = "Apple Music preview",
                            onClick = onDebugApplePreview,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusLine(
    label: String,
    value: String,
    active: Boolean,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                color = LauncherColors.TextSecondary,
            ),
        )
        Text(
            text = value,
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (active) LauncherColors.VpnActive else LauncherColors.TextMuted,
            ),
        )
    }
}

@Composable
internal fun ActionChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val containerColor = if (active) {
        LauncherColors.Accent.copy(alpha = 0.22f)
    } else {
        LauncherColors.SurfaceElevated
    }
    val borderColor = if (active) {
        LauncherColors.Accent.copy(alpha = 0.75f)
    } else {
        LauncherColors.BorderSubtle
    }

    Surface(
        onClick = onClick,
        modifier = modifier.onFocusChanged { isFocused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f, pressedScale = 0.98f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = containerColor,
            focusedContainerColor = LauncherColors.FocusSurface,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, borderColor), shape = shape),
            focusedBorder = Border.None,
        ),
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = if (isFocused) LauncherColors.FocusContent else LauncherColors.TextPrimary,
            ),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}
