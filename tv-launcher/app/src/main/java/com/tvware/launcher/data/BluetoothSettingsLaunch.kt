package com.tvware.launcher.data

internal data class SystemSettingsHandler(
    val packageName: String,
    val className: String,
    val exported: Boolean,
    val enabled: Boolean,
    val system: Boolean,
)

internal fun selectSystemSettingsHandler(
    candidates: List<SystemSettingsHandler>,
): SystemSettingsHandler? = candidates.firstOrNull { candidate ->
    candidate.exported &&
        candidate.enabled &&
        candidate.system &&
        candidate.packageName.isNotBlank() &&
        candidate.className.isNotBlank()
}

internal fun launchFirstSystemSettingsHandler(
    actions: List<String>,
    findHandler: (String) -> SystemSettingsHandler?,
    launch: (String, SystemSettingsHandler) -> Unit,
): Boolean {
    for (action in actions) {
        val handler = findHandler(action) ?: continue
        if (runCatching { launch(action, handler) }.isSuccess) return true
    }
    return false
}
