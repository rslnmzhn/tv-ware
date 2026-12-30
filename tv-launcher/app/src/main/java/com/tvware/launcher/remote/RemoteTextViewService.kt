package com.tvware.launcher.remote

import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.inputmethod.EditorInfo

/**
 * Optional input method that only commits text into the focused field. It never reads window
 * content, never renders a keyboard and is inactive until the TV user selects it as an IME.
 */
class RemoteTextViewService : InputMethodService() {
    @Volatile
    private var inputActive = false

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inputActive = true
    }

    override fun onFinishInput() {
        inputActive = false
        super.onFinishInput()
    }

    override fun onCreateInputView(): View? = null

    override fun onEvaluateInputViewShown(): Boolean = false

    override fun onDestroy() {
        inputActive = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun commitFocusedText(text: String): Boolean {
        if (!inputActive) return false
        val connection = currentInputConnection ?: return false
        return runCatching {
            connection.beginBatchEdit()
            connection.commitText(text, 1)
            connection.endBatchEdit()
            true
        }.getOrDefault(false)
    }

    companion object {
        @Volatile
        var instance: RemoteTextViewService? = null
            private set

        fun isReady(): Boolean {
            val service = instance ?: return false
            return service.inputActive && runCatching { service.currentInputConnection != null }.getOrDefault(false)
        }

        fun commitText(text: String): Boolean = instance?.commitFocusedText(text) == true
    }
}
