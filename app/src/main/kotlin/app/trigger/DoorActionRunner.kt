/*
* Copyright (C) 2025 The Trigger Contributors
* SPDX-License-Identifier: GPL-3.0-or-later
*/

package app.trigger

import android.Manifest
import android.app.Dialog
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import app.trigger.MainActivity.Action
import app.trigger.bluetooth.BluetoothRequestHandler
import app.trigger.https.HttpsRequestHandler
import app.trigger.mqtt.MqttRequestHandler
import app.trigger.nuki.NukiRequestHandler
import app.trigger.ssh.SshRequestHandler

/*
 * Runs a door action from an activity: makes sure the door's WiFi network is
 * available, asks for the SSH key passphrase and Bluetooth permission if needed
 * and then starts the request handler of the door.
 *
 * Must be created during activity construction (it registers an activity result launcher).
 */
class DoorActionRunner(
    private val activity: AppCompatActivity,
    private val listener: OnTaskCompleted,
    // false if the action for this door is not relevant anymore (e.g. another door was selected)
    private val isDoorActive: (door: Door) -> Boolean = { true },
    // the action waits for user interaction or a WiFi connection
    private val onActionPending: (door: Door, action: Action) -> Unit = { _, _ -> },
    // the action was not started and will not be started (e.g. the user canceled a dialog)
    private val onActionAborted: (door: Door, action: Action) -> Unit = { _, _ -> },
) {
    private var ignoreWifiCheckForDoorId = -1
    private var pendingWifiDoorId = -1
    private var pendingWifiDialog: Dialog? = null
    private var pendingPermissionDoor: Door? = null
    private var pendingPermissionAction: Action? = null
    // only ask once per session for the location permission
    private var locationPermissionRequested = false

    // Location permission is needed to trigger WiFi scans (finds the door WiFi
    // sooner) and to read the WiFi SSID. The action continues either way.
    private val requestLocationForResult = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val door = pendingPermissionDoor
        val action = pendingPermissionAction
        pendingPermissionDoor = null
        pendingPermissionAction = null

        if (results.values.none { it }) {
            showMessage(R.string.missing_location_permission)
        }

        if (door != null && action != null && isDoorActive(door)) {
            run(door, action)
        }
    }

    private val requestBluetoothConnectForResult = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val door = pendingPermissionDoor
        val action = pendingPermissionAction
        pendingPermissionDoor = null
        pendingPermissionAction = null

        if (isGranted) {
            showMessage(R.string.permission_granted)
            if (door != null && action != null && isDoorActive(door)) {
                run(door, action)
            }
        } else {
            showMessage(R.string.missing_bluetooth_permission)
            if (door != null && action != null) {
                onActionAborted(door, action)
            }
        }
    }

    // Start the action. The result is reported via the listener.
    fun run(door: Door, action: Action) {
        // check if action is supported
        if (!door.isActionSupported(action)) {
            onActionAborted(door, action)
            return
        }

        if (!checkConnectedWifi(door, action)
            || !checkSshPassphrase(door, action)
            || !checkBluetoothScanPermissions(door, action)) {
            onActionPending(door, action)
            return
        }

        when (door) {
            is HttpsDoor -> HttpsRequestHandler(listener, door, action).start()
            is SshDoor -> SshRequestHandler(listener, door, action).start()
            is BluetoothDoor -> BluetoothRequestHandler(listener, door, action).start()
            is NukiDoor -> NukiRequestHandler(listener, door, action).start()
            is MqttDoor -> MqttRequestHandler(listener, door, action).start()
            else -> {
                // hm, invalid door
                Log.e(TAG, "Unknown door type: ${door.type}")
                onActionAborted(door, action)
            }
        }
    }

    // Cancel pending WiFi requests, close dialogs and release the WiFi network.
    fun release() {
        pendingWifiDialog?.dismiss()
        pendingWifiDialog = null
        pendingWifiDoorId = -1
        WifiTools.releaseNetwork()
    }

    private fun showMessage(textId: Int) {
        Toast.makeText(activity.applicationContext, textId, Toast.LENGTH_SHORT).show()
    }

    private fun showMessage(message: String) {
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun isActivityGone(): Boolean {
        return activity.isFinishing || activity.isDestroyed
    }

    private fun checkConnectedWifi(door: Door, action: Action): Boolean {
        if (door.id == ignoreWifiCheckForDoorId) {
            return true
        } else {
            ignoreWifiCheckForDoorId = -1
        }

        if (!door.getWiFiRequired()) {
            // do not route traffic of this door through a (possibly internet-less) WiFi
            WifiTools.releaseNetwork()
            return true
        }

        val ssids = door.getWiFiSSIDs()

        // the process is already bound to the door's WiFi network
        if (WifiTools.isBoundTo(ssids)) {
            return true
        }

        // ask for the location permission on explicit user actions
        if (action != Action.FETCH_STATE && !locationPermissionRequested && !hasLocationPermission()) {
            locationPermissionRequested = true
            pendingPermissionDoor = door
            pendingPermissionAction = action
            requestLocationForResult.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ))
            return false
        }

        // request is already in progress
        if (pendingWifiDoorId == door.id) {
            return false
        }
        pendingWifiDoorId = door.id

        // Bind to the door's WiFi network, even if it has no internet access.
        // Only wait for the device to join the WiFi on explicit user actions.
        WifiTools.requestNetwork(
            ssids,
            keepTrying = (action != Action.FETCH_STATE),
            onSearching = { ssid ->
                if (isActivityGone()) {
                    return@requestNetwork
                }
                val wifiBuilder = AlertDialog.Builder(activity)
                wifiBuilder.setTitle("Connecting to WLAN")
                wifiBuilder.setMessage("Waiting for '$ssid' ...")
                wifiBuilder.setCancelable(false)
                wifiBuilder.setNegativeButton(android.R.string.cancel) { dialog: DialogInterface, _: Int ->
                    dialog.cancel()
                }
                wifiBuilder.setOnCancelListener {
                    pendingWifiDoorId = -1
                    pendingWifiDialog = null
                    WifiTools.releaseNetwork()
                    onActionAborted(door, action)
                }
                pendingWifiDialog = wifiBuilder.show()
            },
            onRetry = { ssid, attempt ->
                (pendingWifiDialog as? AlertDialog)?.setMessage("Waiting for '$ssid' ... (retry $attempt)")
            },
            onConnected = {
                pendingWifiDialog?.dismiss()
                pendingWifiDialog = null
                pendingWifiDoorId = -1
                // now that we are connected, run the action
                if (isDoorActive(door)) {
                    run(door, action)
                }
            },
            onFailed = { msg ->
                Log.d(TAG, msg)
                pendingWifiDialog?.dismiss()
                pendingWifiDialog = null
                pendingWifiDoorId = -1
                showWifiIgnoreDialog(door, action)
            }
        )
        return false
    }

    private fun showWifiIgnoreDialog(door: Door, action: Action) {
        if (isActivityGone() || !isDoorActive(door)) {
            return
        }

        val ssids = door.getWiFiSSIDs()
        val currentSSID = WifiTools.getCurrentSSID()

        val message = if (WifiTools.isConnected()) {
            if (ssids.isNotEmpty() && !WifiTools.matchSSID(ssids, currentSSID)) {
                "Connected to wrong network ('$currentSSID') - ignore?"
            } else {
                null
            }
        } else {
            "WiFi disabled - ignore?"
        }

        if (message == null) {
            onActionAborted(door, action)
            return
        }

        val builder = AlertDialog.Builder(activity)
        builder.setTitle(if (WifiTools.isConnected()) "Wrong WiFi" else "WiFi Disabled")
        builder.setMessage(message)
        builder.setPositiveButton(R.string.yes) { _: DialogInterface, _: Int ->
            ignoreWifiCheckForDoorId = door.id
            // trigger again
            run(door, action)
        }
        builder.setNegativeButton(R.string.no) { dialog: DialogInterface, _: Int -> dialog.cancel() }
        builder.setOnCancelListener { onActionAborted(door, action) }
        builder.show()
    }

    private fun checkSshPassphrase(door: Door, action: Action): Boolean {
        if (door !is SshDoor) {
            return true
        }

        // check if passphrase is not needed
        if (!door.needsPassphrase() || door.passphrase_tmp.isNotEmpty()) {
            return true
        }

        // try other passphrases
        for (s in Settings.getDoors()) {
            if (s is SshDoor && s.needsPassphrase() && s.passphrase_tmp.isNotEmpty()) {
                if (SshRequestHandler.testPassphrase(door.keypair, s.passphrase_tmp)) {
                    showMessage("Reuse passphrase from ${s.name}")
                    door.passphrase_tmp = s.passphrase_tmp
                    return true
                }
            }
        }

        if (isActivityGone()) {
            return false
        }

        // ask for passphrase
        val dialog = Dialog(activity)
        dialog.setContentView(R.layout.dialog_ssh_passphrase)

        val passphraseEditText = dialog.findViewById<EditText>(R.id.PassphraseEditText)
        val abortButton = dialog.findViewById<Button>(R.id.AbortButton)
        val okButton = dialog.findViewById<Button>(R.id.OkButton)
        okButton.setOnClickListener {
            val passphrase = passphraseEditText.text.toString()
            if (SshRequestHandler.testPassphrase(door.keypair, passphrase)) {
                door.passphrase_tmp = passphrase
                showMessage(R.string.passphrase_accepted)
                dialog.dismiss()
                run(door, action)
            } else {
                showMessage(R.string.passphrase_invalid)
                dialog.cancel()
            }
        }
        abortButton.setOnClickListener { dialog.cancel() }
        dialog.setOnCancelListener { onActionAborted(door, action) }
        dialog.show()
        return false
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun checkBluetoothScanPermissions(door: Door, action: Action): Boolean {
        if (door is BluetoothDoor || door is NukiDoor) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (!Utils.hasBluetoothConnectPermission(activity)) {
                    pendingPermissionDoor = door
                    pendingPermissionAction = action
                    requestBluetoothConnectForResult.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    return false
                }
            }
        }

        return true
    }

    companion object {
        private const val TAG = "DoorActionRunner"
    }
}
