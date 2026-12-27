package com.tvware.launcher

import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.service.dreams.DreamService
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.tvware.launcher.data.BackgroundMediaKind
import com.tvware.launcher.data.BackgroundMode
import com.tvware.launcher.data.LauncherSettings
import com.tvware.launcher.data.MediaMonitorState
import com.tvware.launcher.data.detectBackgroundMediaKind
import com.tvware.launcher.ui.components.LocalVideoWallpaperActive
import com.tvware.launcher.ui.components.WallpaperVideoHost
import com.tvware.launcher.ui.screens.IdleDreamScreen
import com.tvware.launcher.ui.theme.TvLauncherTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class LauncherDreamService : DreamService(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = true

        window.setBackgroundDrawable(ColorDrawable(AndroidColor.BLACK))
        val app = application as LauncherApp
        window.decorView.setViewTreeLifecycleOwner(this)
        window.decorView.setViewTreeSavedStateRegistryOwner(this)

        val composeView = ComposeView(this).apply {
            setBackgroundColor(AndroidColor.BLACK)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                TvLauncherTheme {
                    val mediaState by app.mediaMonitor.state.collectAsStateWithLifecycle(
                        initialValue = MediaMonitorState(),
                    )
                    val settings by app.preferences.settingsFlow.collectAsStateWithLifecycle(
                        initialValue = LauncherSettings(),
                    )
                    val background by produceState<Pair<BackgroundMediaKind, ImageBitmap?>>(
                        initialValue = BackgroundMediaKind.NONE to null,
                        settings.backgroundMode,
                        settings.customBackgroundPath,
                    ) {
                        val path = settings.customBackgroundPath
                        value = if (settings.backgroundMode == BackgroundMode.CUSTOM_FILE && !path.isNullOrBlank()) {
                            withContext(Dispatchers.IO) {
                                val file = File(path)
                                if (!file.isFile) {
                                    BackgroundMediaKind.NONE to null
                                } else {
                                    val kind = detectBackgroundMediaKind(file)
                                    if (kind == BackgroundMediaKind.IMAGE) {
                                        kind to app.iconCache.loadCustomBackground(path)
                                    } else {
                                        kind to null
                                    }
                                }
                            }
                        } else {
                            BackgroundMediaKind.NONE to null
                        }
                    }
                    var videoFailed by remember(
                        settings.backgroundMode,
                        settings.customBackgroundPath,
                        background.first,
                    ) { mutableStateOf(false) }
                    val videoPath = settings.customBackgroundPath
                    val videoActive = settings.backgroundMode == BackgroundMode.CUSTOM_FILE &&
                        background.first == BackgroundMediaKind.VIDEO &&
                        !videoPath.isNullOrBlank() &&
                        !videoFailed
                    CompositionLocalProvider(LocalVideoWallpaperActive provides videoActive) {
                        // No Compose background here: Compose draws above the AndroidView video host;
                        // the ComposeView's black background already keeps the dream window opaque.
                        Box(modifier = Modifier.fillMaxSize()) {
                            if (videoActive && !videoPath.isNullOrBlank()) {
                                WallpaperVideoHost(
                                    file = File(videoPath),
                                    blurPercent = settings.backgroundBlurPercent,
                                    modifier = Modifier.fillMaxSize(),
                                    onFailed = { videoFailed = true },
                                )
                            }
                            IdleDreamScreen(
                                media = mediaState.activeMedia,
                                backgroundMode = settings.backgroundMode,
                                customBackgroundBitmap = background.second,
                                backgroundBlurPercent = settings.backgroundBlurPercent,
                            )
                        }
                    }
                }
            }
        }

        setContentView(composeView)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        (application as? LauncherApp)?.mediaMonitor?.refreshAccessAndSessions()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onDreamingStopped() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        super.onDreamingStopped()
    }

    override fun onDetachedFromWindow() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onDetachedFromWindow()
    }

    override fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }
}
