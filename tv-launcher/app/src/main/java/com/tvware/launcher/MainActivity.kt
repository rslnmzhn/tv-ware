package com.tvware.launcher

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import com.tvware.launcher.data.AppInfo
import com.tvware.launcher.data.LyricsAnimation
import com.tvware.launcher.data.MediaNotificationListenerService
import com.tvware.launcher.data.WallpaperControls
import com.tvware.launcher.data.resolveWallpaperRenderState
import com.tvware.launcher.data.wallpaperResolutionDivisor
import com.tvware.launcher.sleep.OwnWallpaperBackdropSource
import com.tvware.launcher.sleep.PanelBackdropProvider
import com.tvware.launcher.sleep.PanelBackdropSource
import com.tvware.launcher.sleep.cropWallpaperPhotoToRegion
import com.tvware.launcher.sleep.displayBoundsPx
import com.tvware.launcher.sleep.resolveOwnWallpaperBackdropSource
import com.tvware.launcher.ui.LauncherViewModel
import com.tvware.launcher.ui.components.AppContextDialog
import com.tvware.launcher.ui.components.AuroraWallpaper
import com.tvware.launcher.ui.components.LocalAuroraWallpaperActive
import com.tvware.launcher.ui.components.LocalVideoWallpaperActive
import com.tvware.launcher.ui.components.VideoWallpaperCapture
import com.tvware.launcher.ui.components.WallpaperVideoHost
import com.tvware.launcher.ui.components.auroraNames
import com.tvware.launcher.ui.components.captureAuroraWallpaperRegion
import com.tvware.launcher.ui.components.shouldPauseWallpaperVideo
import com.tvware.launcher.ui.screens.HomeScreen
import com.tvware.launcher.ui.screens.RemoteControlScreen
import com.tvware.launcher.ui.screens.SettingsScreen
import com.tvware.launcher.ui.screens.SleepTimerScreen
import com.tvware.launcher.ui.screens.SleepTimerWarningHost
import com.tvware.launcher.ui.screens.UpdateScreen
import com.tvware.launcher.ui.theme.TvLauncherTheme
import java.io.File

private data class TileMenu(val app: AppInfo, val pinnedRow: Boolean, val index: Int, val count: Int)

class MainActivity : ComponentActivity() {

    private val model: LauncherViewModel by viewModels()
    private var closeOverlays: (() -> Unit)? = null
    private var isOverlayOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.maybeAutoStartHapp()
            }
        }
        setContent {
            TvLauncherTheme {
                val state by model.uiState.collectAsStateWithLifecycle()
                val update by model.updateState.collectAsStateWithLifecycle()
                val wallpaperControls by WallpaperControls.state(this@MainActivity)
                    .collectAsStateWithLifecycle()
                val videoPaused = shouldPauseWallpaperVideo(
                    showMediaScreen = state.showMediaScreen,
                    mediaBackground = state.mediaScreenBackground,
                )
                val renderState = resolveWallpaperRenderState(
                    controls = wallpaperControls,
                    mode = state.backgroundMode,
                    customBackgroundPath = state.customBackgroundPath,
                    customKind = state.customBackgroundKind,
                    customFileExists = state.customBackgroundPath?.let { File(it).isFile } == true,
                    svgCount = auroraNames.size,
                )
                val svgVariant = renderState.svgVariant
                val auroraVariant = svgVariant?.takeUnless { videoPaused }
                val activeVideoPath = renderState.videoPath
                var videoFailed by remember(
                    state.backgroundMode,
                    state.customBackgroundPath,
                    state.customBackgroundKind,
                    activeVideoPath,
                    svgVariant != null,
                    wallpaperControls.videoToken,
                ) { mutableStateOf(false) }
                val playbackVideoPath = activeVideoPath?.takeIf { !videoFailed }
                val backdropPhotoBitmap = state.customBackgroundBitmap
                val backdropPhotoPath = state.customBackgroundPath
                val ownBackdropSource = resolveOwnWallpaperBackdropSource(
                    auroraVariant = auroraVariant,
                    videoPath = playbackVideoPath,
                    mediaArtworkVisible = videoPaused,
                    backgroundMode = state.backgroundMode,
                    customKind = state.customBackgroundKind,
                    hasPhotoBitmap = backdropPhotoBitmap != null,
                )
                val backdropProvider = remember(
                    ownBackdropSource,
                    auroraVariant,
                    playbackVideoPath,
                    videoPaused,
                    wallpaperControls.videoToken,
                    wallpaperControls.resolutionIndex,
                    backdropPhotoPath,
                    backdropPhotoBitmap,
                ) {
                    when (ownBackdropSource) {
                        OwnWallpaperBackdropSource.AURORA -> auroraVariant?.let { variant ->
                            PanelBackdropProvider(
                                token = "aurora:$variant",
                            ) { region, onResult ->
                                val bounds = displayBoundsPx(applicationContext)
                                onResult(
                                    captureAuroraWallpaperRegion(
                                        variant = variant,
                                        screenWidth = bounds[0],
                                        screenHeight = bounds[1],
                                        region = region,
                                    ),
                                )
                            }
                        }
                        OwnWallpaperBackdropSource.VIDEO -> playbackVideoPath?.let { path ->
                            PanelBackdropProvider(
                                token = "video:$path:" +
                                    "${wallpaperControls.videoToken}:" +
                                    "${wallpaperControls.resolutionIndex}",
                                cancel = { VideoWallpaperCapture.cancelPending() },
                            ) { region, onResult ->
                                val bounds = displayBoundsPx(applicationContext)
                                VideoWallpaperCapture.requestCapture(
                                    region = region,
                                    screenWidth = bounds[0],
                                    screenHeight = bounds[1],
                                    onResult = onResult,
                                )
                            }
                        }
                        OwnWallpaperBackdropSource.PHOTO -> backdropPhotoBitmap?.let { photoBitmap ->
                            PanelBackdropProvider(
                                token = "image:$backdropPhotoPath:" +
                                    System.identityHashCode(photoBitmap),
                            ) { region, onResult ->
                                val bounds = displayBoundsPx(applicationContext)
                                val source = runCatching { photoBitmap.asAndroidBitmap() }.getOrNull()
                                onResult(
                                    if (source == null) {
                                        null
                                    } else {
                                        cropWallpaperPhotoToRegion(
                                            source = source,
                                            screenWidth = bounds[0],
                                            screenHeight = bounds[1],
                                            region = region,
                                        )
                                    },
                                )
                            }
                        }
                        OwnWallpaperBackdropSource.NONE -> null
                    }
                }
                DisposableEffect(backdropProvider) {
                    PanelBackdropSource.setProvider(backdropProvider)
                    onDispose { }
                }
                CompositionLocalProvider(
                    LocalVideoWallpaperActive provides (playbackVideoPath != null),
                    LocalAuroraWallpaperActive provides (auroraVariant != null),
                ) {
                    // No Compose background: Compose draws above the AndroidView video host.
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (auroraVariant != null) {
                            AuroraWallpaper(
                                variant = auroraVariant,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else if (playbackVideoPath != null) {
                            WallpaperVideoHost(
                                file = File(playbackVideoPath),
                                blurPercent = state.backgroundBlurPercent,
                                modifier = Modifier.fillMaxSize(),
                                onFailed = { videoFailed = true },
                                resolutionDivisor = wallpaperResolutionDivisor(
                                    wallpaperControls.resolutionIndex,
                                ),
                                paused = videoPaused,
                            )
                        }
                var settings by remember { mutableStateOf(false) }
                var remoteControl by remember { mutableStateOf(false) }
                var updates by remember { mutableStateOf(false) }
                var sleepTimerOpen by remember { mutableStateOf(false) }
                var menu by remember { mutableStateOf<TileMenu?>(null) }
                isOverlayOpen = settings || remoteControl || updates || sleepTimerOpen
                closeOverlays = {
                    settings = false
                    remoteControl = false
                    updates = false
                    sleepTimerOpen = false
                    menu = null
                }
                LaunchedEffect(state.showMediaScreen) {
                    if (state.showMediaScreen) {
                        menu = null
                    }
                }
                val keepScreenOn = state.showMediaScreen && !settings && !remoteControl && !updates && !sleepTimerOpen
                DisposableEffect(keepScreenOn) {
                    if (keepScreenOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    onDispose {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
                LaunchedEffect(settings) {
                    if (settings) {
                        model.startWebSettingsServer()
                    }
                }
                BackHandler(enabled = !settings && !remoteControl && !updates && !sleepTimerOpen && menu == null && !state.showMediaScreen) {}
                if (remoteControl) {
                    RemoteControlScreen(
                        uiState = state,
                        onBack = {
                            remoteControl = false
                            settings = true
                        },
                    )
                } else if (settings) {
                    SettingsScreen(
                        uiState = state,
                        onRequestMediaAccess = ::openMediaAccessSettings,
                        onRetryServer = model::startWebSettingsServer,
                        onDebugApplePreview = if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                            {
                                model.setLyricsAnimationStyle(LyricsAnimation.APPLE)
                                model.setDebugMediaPreview(enabled = true, positionMs = 4_000L, isPlaying = true)
                                settings = false
                            }
                        } else {
                            null
                        },
                        onBackgroundModeChange = model::setBackgroundMode,
                        onBackgroundBlurAdjust = model::adjustBackgroundBlur,
                        onClearCustomBackground = model::clearCustomBackground,
                        onMediaScreenBackgroundChange = model::setMediaScreenBackground,
                        onOpenRemoteControl = {
                            settings = false
                            remoteControl = true
                        },
                        onBack = { settings = false },
                    )
                } else if (updates) {
                    UpdateScreen(
                        uiState = state,
                        update = update,
                        onCheck = { model.checkForUpdates(force = true) },
                        onDownload = model::downloadUpdate,
                        onInstall = model::installUpdate,
                        onBack = { updates = false },
                    )
                } else if (sleepTimerOpen) {
                    SleepTimerScreen(
                        uiState = state,
                        sleepTimer = (application as LauncherApp).sleepTimer,
                        onBack = { sleepTimerOpen = false },
                    )
                } else {
                    HomeScreen(
                        uiState = state,
                        getCachedArtwork = model::getCachedArtwork,
                        loadArtwork = model::loadArtwork,
                        onAppClick = { if (!model.launchApp(it)) message("Не удалось открыть ${it.label}") },
                        onAppLongClick = { app, pinned, index, count -> menu = TileMenu(app, pinned, index, count) },
                        onVpnClick = { if (!model.launchHapp()) message("Не удалось открыть Happ") },
                        onLauncherSettingsClick = { settings = true },
                        onSystemSettingsClick = { openSettings(Intent(Settings.ACTION_SETTINGS)) },
                        onUpdatesClick = { updates = true },
                        onSleepTimerClick = { sleepTimerOpen = true },
                        hasUpdate = update.available != null,
                        onDismissMediaScreen = model::dismissMediaScreen,
                        onOpenMediaScreen = model::openMediaScreen,
                        onToggleMediaPlayPause = model::toggleMediaPlayPause,
                        onSkipMediaPrevious = model::skipMediaPrevious,
                        onSkipMediaNext = model::skipMediaNext,
                        onSeekMedia = model::seekMediaBy,
                        onToggleLyrics = model::toggleLyricsEnabled,
                        onOpenMediaApp = {
                            if (!model.launchMediaApp()) message("Не удалось открыть приложение")
                        },
                        onMediaKeyInteraction = model::markMediaInteraction,
                    )
                }
                menu?.let { target ->
                    val pkg = target.app.packageName
                    AppContextDialog(
                        app = target.app,
                        isPinned = pkg in state.pinnedPackages,
                        canMoveLeft = target.index > 0,
                        canMoveRight = target.index + 1 < target.count,
                        onTogglePin = { model.togglePin(pkg); menu = null },
                        onMoveLeft = { model.moveApp(pkg, target.pinnedRow, -1); menu = null },
                        onMoveRight = { model.moveApp(pkg, target.pinnedRow, 1); menu = null },
                        onHide = { model.hideApp(pkg); menu = null },
                        onAppInfo = {
                            menu = null
                            openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
                        },
                        onDismiss = { menu = null },
                    )
                }
                if (!sleepTimerOpen) {
                    SleepTimerWarningHost(controller = (application as LauncherApp).sleepTimer)
                }
                    }
                }
            }
        }
        handleDebugIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        PanelBackdropSource.setLauncherResumed(true)
        (application as LauncherApp).sleepTimer.refreshStatus()
        model.onLauncherResumed(allowAutoShow = !isOverlayOpen)
    }

    override fun onPause() {
        PanelBackdropSource.setLauncherResumed(false)
        super.onPause()
    }

    override fun onStop() {
        model.stopWebSettingsServer()
        super.onStop()
    }

    override fun onDestroy() {
        PanelBackdropSource.setLauncherResumed(false)
        PanelBackdropSource.setProvider(null)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            isOverlayOpen = false
            closeOverlays?.invoke()
            model.onLauncherResumed(allowAutoShow = true)
        }
        handleDebugIntent(intent)
    }

    private fun handleDebugIntent(intent: Intent?) {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        if (intent?.action == "com.tvware.launcher.DEBUG_MEDIA_PREVIEW") {
            val enabled = intent.getBooleanExtra("enabled", true)
            val posMs = intent.getLongExtra("position_ms", 12_000L)
            val isPlaying = intent.getBooleanExtra("is_playing", true)
            model.setDebugMediaPreview(enabled = enabled, positionMs = posMs, isPlaying = isPlaying)
        } else if (intent?.action == "com.tvware.launcher.DEBUG_MEDIA_NEXT") {
            model.skipMediaNext()
        } else if (intent?.action == "com.tvware.launcher.DEBUG_MEDIA_PREV") {
            model.skipMediaPrevious()
        }
    }

    private fun openMediaAccessSettings() {
        val component = ComponentName(this, MediaNotificationListenerService::class.java).flattenToString()
        val detailIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
            putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
        }
        val listIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        val opened = runCatching { startActivity(detailIntent) }.isSuccess ||
            runCatching { startActivity(listIntent) }.isSuccess
        if (!opened) {
            message("Откройте доступ к уведомлениям в настройках или через ADB")
        }
    }

    private fun openSettings(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { message("Системные настройки недоступны") }
    }

    private fun message(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
