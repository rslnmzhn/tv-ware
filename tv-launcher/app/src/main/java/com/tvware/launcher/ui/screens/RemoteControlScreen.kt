package com.tvware.launcher.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.tvware.launcher.LauncherApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.tvware.launcher.remote.RemoteUiState
import com.tvware.launcher.ui.LauncherUiState
import com.tvware.launcher.ui.theme.LauncherColors

@Composable
fun RemoteControlScreen(
    uiState: LauncherUiState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext as LauncherApp
    val controller = app.remoteController
    val remote by controller.state.collectAsStateWithLifecycle()
    var pairingOpen by remember { mutableStateOf(false) }
    val backFocus = remember { FocusRequester() }
    var notificationsGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted
    }

    BackHandler {
        if (pairingOpen) pairingOpen = false else onBack()
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { backFocus.requestFocus() }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            controller.refresh()
            delay(1_000L)
        }
    }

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
                .padding(horizontal = 56.dp, vertical = 30.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Удалённое управление",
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

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = 16.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Сервер mzhn-remote:",
                        style = TextStyle(fontSize = 18.sp, color = LauncherColors.TextPrimary),
                    )
                    ActionChip(
                        label = if (remote.enabled) "Включён" else "Выключен",
                        onClick = { controller.setEnabled(!remote.enabled) },
                        active = remote.enabled,
                    )
                }
                val statusText = when {
                    !remote.enabled -> "Сервер выключен. Включите, чтобы принимать подключения в LAN."
                    remote.running -> "WSS ${remote.address ?: "нет сети"}:${remote.port}/v1"
                    else -> "Сервер включён, но порт ${remote.port} занят или сеть недоступна."
                }
                Text(
                    text = statusText,
                    style = TextStyle(fontSize = 15.sp, color = LauncherColors.TextSecondary),
                )
                Text(
                    text = "mDNS: _tvware._tcp.local. • ${remote.mdnsServiceName}",
                    style = TextStyle(fontSize = 14.sp, color = LauncherColors.TextMuted),
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Касания и ввод с пульта:",
                        style = TextStyle(fontSize = 15.sp, color = LauncherColors.TextPrimary),
                    )
                    ActionChip(
                        label = if (remote.touchEnabled) "Разрешены" else "Выключены",
                        onClick = { controller.setTouchEnabled(!remote.touchEnabled) },
                        active = remote.touchEnabled,
                    )
                }
                Text(
                    text = "Явное разрешение ТВ на тапы, удержания, свайпы и текст. Работает только во время активной трансляции этого подключения.",
                    style = TextStyle(fontSize = 13.sp, color = LauncherColors.TextSecondary),
                )
                val touchModeLabel = when {
                    !remote.touchServiceReady -> "недоступна"
                    remote.touchMode == "gesture" -> "жесты (dispatchGesture)"
                    remote.touchMode == "dpad" -> "D-pad эмуляция касаний (ТВ без touch/faketouch)"
                    else -> "недоступна"
                }
                Text(
                    text = "Служба управления: $touchModeLabel · Удалённый ввод (IME): ${if (remote.textInputReady) "активен" else "не выбран"}",
                    style = TextStyle(fontSize = 13.sp, color = LauncherColors.TextMuted),
                )
                if (!notificationsGranted) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionChip(
                            label = "Разрешить уведомления",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    notificationsGranted = true
                                }
                            },
                        )
                        Text(
                            text = "для видимой кнопки «Остановить» трансляцию",
                            style = TextStyle(fontSize = 13.sp, color = LauncherColors.TextMuted),
                        )
                    }
                }

                Text(
                    text = "Код сертификата для сверки на клиенте (первые 12 hex SHA-256):",
                    style = TextStyle(fontSize = 15.sp, color = LauncherColors.TextSecondary),
                )
                Text(
                    text = remote.fingerprintShort,
                    style = TextStyle(
                        fontSize = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        color = LauncherColors.TextPrimary,
                    ),
                )
                Text(
                    text = remote.fingerprintHex,
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = LauncherColors.TextMuted,
                    ),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionChip(
                        label = "Сопряжение",
                        onClick = { pairingOpen = true },
                    )
                }

                Text(
                    text = "Сопряжённые устройства (${remote.devices.size})",
                    style = TextStyle(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = LauncherColors.TextPrimary,
                    ),
                )
                if (remote.devices.isEmpty()) {
                    Text(
                        text = "Нет сопряжённых устройств.",
                        style = TextStyle(fontSize = 14.sp, color = LauncherColors.TextMuted),
                    )
                }
                remote.devices.forEach { device ->
                    Row(
                        modifier = Modifier.fillMaxWidth(0.8f),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = device.name,
                                style = TextStyle(
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = LauncherColors.TextPrimary,
                                ),
                            )
                            Text(
                                text = "id ${device.id}",
                                style = TextStyle(
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = LauncherColors.TextMuted,
                                ),
                            )
                        }
                        ActionChip(
                            label = "Отозвать",
                            onClick = { controller.revokeDevice(device.id) },
                        )
                    }
                }
            }
        }

        if (pairingOpen) {
            PairingWindow(
                remote = remote,
                onApprove = { id -> controller.approvePair(id) },
                onReject = { id -> controller.rejectPair(id) },
                onClose = { pairingOpen = false },
            )
        }
    }
}

private fun hasNotificationPermission(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
}

@Composable
private fun PairingWindow(
    remote: RemoteUiState,
    onApprove: (String) -> Boolean,
    onReject: (String) -> Boolean,
    onClose: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    val rejectFocus = remember { FocusRequester() }
    var notice by remember { mutableStateOf<String?>(null) }
    val pending = remote.pendingPairs

    // Focus the safe action first: confirming a request always needs a deliberate LEFT + OK.
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { (if (pending.isNotEmpty()) rejectFocus else closeFocus).requestFocus() }
    }
    LaunchedEffect(pending.map { it.id }) {
        withFrameNanos { }
        runCatching { (if (pending.isNotEmpty()) rejectFocus else closeFocus).requestFocus() }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.78f))
                .padding(horizontal = 48.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            val shape = RoundedCornerShape(24.dp)
            Column(
                modifier = Modifier
                    .widthIn(max = 860.dp)
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .clip(shape)
                    .background(LauncherColors.SurfaceCard.copy(alpha = 0.96f))
                    .border(1.dp, LauncherColors.BorderSubtle, shape)
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Окно сопряжения",
                    style = TextStyle(
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = LauncherColors.TextPrimary,
                    ),
                )
                ActionChip(
                    label = "Закрыть",
                    onClick = onClose,
                    modifier = Modifier.focusRequester(closeFocus),
                )
            }
            Text(
                text = "Код сертификата сервера: ${remote.fingerprintShort}",
                style = TextStyle(
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    color = LauncherColors.TextPrimary,
                ),
            )
            Text(
                text = "Сверьте имя и код с приложением-пультом. Подтверждайте только тот запрос, который вы сами отправили.",
                style = TextStyle(fontSize = 14.sp, color = LauncherColors.TextSecondary),
            )
            if (pending.isEmpty()) {
                Text(
                    text = "Ожидание запроса от клиента…",
                    style = TextStyle(fontSize = 16.sp, color = LauncherColors.TextMuted),
                )
            }
            notice?.let { text ->
                Text(
                    text = text,
                    style = TextStyle(fontSize = 14.sp, color = LauncherColors.TextSecondary),
                )
            }
            pending.forEachIndexed { index, request ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = request.name,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LauncherColors.TextPrimary,
                        ),
                    )
                    Text(
                        text = "Запрос с ${request.remoteAddress}",
                        style = TextStyle(fontSize = 13.sp, color = LauncherColors.TextMuted),
                    )
                    Text(
                        text = "Код сервера: ${remote.fingerprintShort}",
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = LauncherColors.TextSecondary,
                        ),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionChip(
                            label = "Подтвердить",
                            onClick = {
                                notice = if (onApprove(request.id)) null else "Не удалось подтвердить: запрос истёк или достигнут лимит устройств."
                            },
                            active = true,
                        )
                        ActionChip(
                            label = "Отклонить",
                            onClick = {
                                if (!onReject(request.id)) {
                                    notice = "Запрос уже неактуален."
                                }
                            },
                            modifier = if (index == 0) Modifier.focusRequester(rejectFocus) else Modifier,
                        )
                    }
                }
            }
        }
        }
    }
}
