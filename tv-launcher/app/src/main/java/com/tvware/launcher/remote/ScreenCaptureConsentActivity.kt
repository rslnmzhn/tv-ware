package com.tvware.launcher.remote

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * Invisible trampoline that shows the mandatory system MediaProjection consent dialog.
 * It never grants capture by itself; every stream session needs fresh user consent.
 */
class ScreenCaptureConsentActivity : Activity() {
    private var generation: Long = 0L
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = WeakReference(this)
        generation = intent?.getLongExtra(EXTRA_GENERATION, 0L) ?: 0L
        if (savedInstanceState == null && generation != 0L &&
            ScreenStreamCoordinator.isGenerationActive(generation)
        ) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            if (manager == null) {
                handled = true
                ScreenStreamCoordinator.onConsentResult(generation, RESULT_CANCELED, null)
                finish()
                return
            }
            val consent = runCatching { manager.createScreenCaptureIntent() }.getOrNull()
            if (consent == null) {
                handled = true
                ScreenStreamCoordinator.onConsentResult(generation, RESULT_CANCELED, null)
                finish()
                return
            }
            runCatching { startActivityForResult(consent, REQUEST_CODE) }.onFailure {
                handled = true
                ScreenStreamCoordinator.onConsentResult(generation, RESULT_CANCELED, null)
                finish()
            }
        } else {
            handled = true
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE || handled) return
        handled = true
        ScreenStreamCoordinator.onConsentResult(generation, resultCode, data)
        finish()
    }

    override fun onDestroy() {
        if (active?.get() === this) active = null
        if (!handled && generation != 0L && ScreenStreamCoordinator.isGenerationActive(generation)) {
            handled = true
            ScreenStreamCoordinator.onConsentResult(generation, RESULT_CANCELED, null)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_GENERATION = "generation"
        private const val REQUEST_CODE = 8767
        @Volatile
        private var active: WeakReference<ScreenCaptureConsentActivity>? = null

        fun finishActive() {
            active?.get()?.let { activity ->
                runCatching { activity.finish() }
            }
        }
    }
}
