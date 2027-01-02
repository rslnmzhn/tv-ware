package com.tvware.launcher

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.tvware.launcher.data.BluetoothPermissionCreate
import com.tvware.launcher.data.BluetoothPermissionLifecycle
import com.tvware.launcher.data.BluetoothPermissionOutcome
import com.tvware.launcher.data.BluetoothPermissionResult
import com.tvware.launcher.data.resolveBluetoothPermissionOutcome

/**
 * Transparent trampoline whose only job is the system BLUETOOTH_CONNECT runtime dialog.
 * It never requests permission on its own: the launcher opens it only after an explicit OK.
 * The standard Activity Result registry restores a pending request across recreation; a
 * recreated instance waits for that result instead of launching a second request.
 */
class BluetoothPermissionActivity : ComponentActivity() {
    private val permissionLifecycle = BluetoothPermissionLifecycle()
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val outcome = resolveBluetoothPermissionOutcome(
            granted = granted,
            hasPermission = hasPermission(),
            canShowRationale = {
                runCatching {
                    shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)
                }.getOrDefault(false)
            },
        )
        permissionLifecycle.onPermissionResult(outcome)?.let(::deliver)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (
            permissionLifecycle.onCreated(
                recreated = savedInstanceState != null,
                savedDelivered = savedInstanceState?.getBoolean(STATE_DELIVERED) == true,
                alreadyGranted = hasPermission(),
            )
        ) {
            BluetoothPermissionCreate.FINISH -> finish()
            BluetoothPermissionCreate.DELIVER_GRANTED -> deliver(BluetoothPermissionOutcome.GRANTED)
            BluetoothPermissionCreate.REQUEST -> {
                val accepted = runCatching {
                    permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }.isSuccess
                if (!accepted) {
                    permissionLifecycle.onRequestLaunchFailed()?.let(::deliver)
                }
            }
            BluetoothPermissionCreate.WAIT -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        permissionLifecycle.onResume(hasPermission())?.let(::deliver)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DELIVERED, permissionLifecycle.delivered)
    }

    override fun onDestroy() {
        // Keep waiting when the system recreates the Activity (config change or state restore).
        val preserveWaiting = isChangingConfigurations || !isFinishing
        permissionLifecycle.onDestroyed(preserveWaiting)?.let(BluetoothPermissionResult::deliver)
        super.onDestroy()
    }

    private fun deliver(outcome: BluetoothPermissionOutcome) {
        BluetoothPermissionResult.deliver(outcome)
        if (!isFinishing) finish()
    }

    private fun hasPermission(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val STATE_DELIVERED = "delivered"
    }
}
