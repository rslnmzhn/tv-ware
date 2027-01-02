package com.tvware.launcher.data

internal const val BLUETOOTH_NO_ACCESS_VALUE = "Нет доступа"
internal const val BLUETOOTH_NO_ACCESS_HINT = "OK — разрешить доступ"
internal const val BLUETOOTH_EMPTY_VALUE = "Нет сопряжённых"
internal const val BLUETOOTH_DISABLED_VALUE = "Bluetooth выключен"
internal const val BLUETOOTH_OPEN_HINT = "OK — открыть настройки Bluetooth"
internal const val BLUETOOTH_PERMISSION_DENIED_HINT = "Доступ к Bluetooth не выдан"
internal const val BLUETOOTH_PERMISSION_BLOCKED_HINT = "Разрешите Bluetooth в настройках приложения"

internal data class BluetoothDeviceOption(val address: String, val label: String)

internal enum class BluetoothPanelAction { REQUEST_PERMISSION, OPEN_SETTINGS }

internal fun bluetoothPanelOkAction(permissionGranted: Boolean): BluetoothPanelAction =
    if (permissionGranted) BluetoothPanelAction.OPEN_SETTINGS else BluetoothPanelAction.REQUEST_PERMISSION

internal fun bluetoothPanelDevices(
    permissionGranted: Boolean,
    bonded: List<BluetoothDeviceOption>,
): List<BluetoothDeviceOption> {
    if (!permissionGranted) return emptyList()
    return bonded
        .asSequence()
        .filter { it.address.isNotBlank() }
        .map { it.copy(label = it.label.trim().ifBlank { it.address }) }
        .distinctBy { it.address }
        .sortedBy { it.address }
        .toList()
}

/** Position prefix keeps n/N visible even when a long device name is ellipsized at the end. */
internal fun bluetoothPanelValue(
    device: BluetoothDeviceOption,
    index: Int,
    total: Int,
): String = "${index + 1} / $total · ${device.label}"

internal interface BluetoothPanelSource {
    fun hasPermission(): Boolean
    fun bondedDevices(): List<BluetoothDeviceOption>
    fun requestPermission()
    fun openSystemSettings(): Boolean
    fun isAdapterEnabled(): Boolean = true
    fun isPermissionBlocked(): Boolean = false
}

internal enum class BluetoothPermissionOutcome { GRANTED, DENIED, BLOCKED }

internal enum class BluetoothPermissionCreate { FINISH, DELIVER_GRANTED, REQUEST, WAIT }

/**
 * Rationale is queried only after an actual denial: before the first request Android also
 * returns false, so evaluating it earlier would misreport the permanently blocked state.
 */
internal fun resolveBluetoothPermissionOutcome(
    granted: Boolean,
    hasPermission: Boolean,
    canShowRationale: () -> Boolean,
): BluetoothPermissionOutcome {
    if (granted || hasPermission) return BluetoothPermissionOutcome.GRANTED
    return if (canShowRationale()) {
        BluetoothPermissionOutcome.DENIED
    } else {
        BluetoothPermissionOutcome.BLOCKED
    }
}

/**
 * Pure lifecycle policy for the transparent permission Activity. Recreation keeps waiting for
 * the Activity Result registry, genuine destroy ends once without leaking the controller listener,
 * and nothing is delivered twice.
 */
internal class BluetoothPermissionLifecycle {
    var delivered: Boolean = false
        private set
    var requested: Boolean = false
        private set
    var awaitingResult: Boolean = false
        private set

    fun onCreated(
        recreated: Boolean,
        savedDelivered: Boolean,
        alreadyGranted: Boolean,
    ): BluetoothPermissionCreate {
        if (delivered || savedDelivered) {
            delivered = true
            awaitingResult = false
            return BluetoothPermissionCreate.FINISH
        }
        if (recreated) {
            awaitingResult = true
            return BluetoothPermissionCreate.WAIT
        }
        if (alreadyGranted) {
            delivered = true
            awaitingResult = false
            return BluetoothPermissionCreate.DELIVER_GRANTED
        }
        requested = true
        awaitingResult = true
        return BluetoothPermissionCreate.REQUEST
    }

    fun onRequestLaunchFailed(): BluetoothPermissionOutcome? =
        finishWith(BluetoothPermissionOutcome.DENIED)

    fun onPermissionResult(outcome: BluetoothPermissionOutcome): BluetoothPermissionOutcome? =
        finishWith(outcome)

    fun onResume(alreadyGranted: Boolean): BluetoothPermissionOutcome? {
        if (delivered || !alreadyGranted) return null
        return finishWith(BluetoothPermissionOutcome.GRANTED)
    }

    fun onDestroyed(recreated: Boolean): BluetoothPermissionOutcome? {
        if (delivered) return null
        if (recreated) return null
        val result = if (requested || awaitingResult) BluetoothPermissionOutcome.DENIED else null
        delivered = true
        awaitingResult = false
        return result
    }

    private fun finishWith(outcome: BluetoothPermissionOutcome): BluetoothPermissionOutcome? {
        if (delivered) return null
        delivered = true
        awaitingResult = false
        return outcome
    }
}

/** One-shot bridge from the transparent permission Activity to the live controller. */
internal object BluetoothPermissionResult {
    private var listener: ((BluetoothPermissionOutcome) -> Unit)? = null

    fun setListener(callback: ((BluetoothPermissionOutcome) -> Unit)?) {
        listener = callback
    }

    fun deliver(outcome: BluetoothPermissionOutcome) {
        val callback = listener
        listener = null
        callback?.invoke(outcome)
    }

    fun clear() {
        listener = null
    }
}
