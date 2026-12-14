/*
* Copyright (C) 2025 The Trigger Contributors
* SPDX-License-Identifier: GPL-3.0-or-later
*/

package app.trigger

import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import app.seb3thehacker.gearslip.sdk.GearslipAppService
import app.seb3thehacker.gearslip.sdk.Glyph
import app.seb3thehacker.gearslip.sdk.Screen
import app.seb3thehacker.gearslip.sdk.listScreen
import app.seb3thehacker.gearslip.sdk.messageScreen
import app.trigger.DoorReply.ReplyCode
import app.trigger.MainActivity.Action
import app.trigger.bluetooth.BluetoothRequestHandler
import app.trigger.https.HttpsRequestHandler
import app.trigger.mqtt.MqttRequestHandler
import app.trigger.nuki.NukiRequestHandler
import app.trigger.ssh.SshRequestHandler
import org.conscrypt.OpenSSLProvider
import java.security.Security

/*
 * Shows the doors on the car display via Gearslip (https://github.com/twinksoftware/Gearslip).
 * Tapping a door opens it. If there is only one door that can be opened,
 * it is opened right away when the app is started on the car display.
 *
 * There are no dialogs on the car display, so this does not use DoorActionRunner:
 * - the SSH key passphrase is asked for with the car keyboard
 * - a missing Bluetooth permission has to be granted in the app on the phone
 * - the door's WiFi is joined by the phone itself; WiFi scans to speed this up need
 *   location access "all the time", granted in the app on the phone (see HelpActivity)
 *
 * The Gearslip SDK calls all callbacks on the main thread.
 */
@RequiresApi(Build.VERSION_CODES.P)
class GearslipService : GearslipAppService(), OnTaskCompleted {
    private val mainHandler = Handler(Looper.getMainLooper())

    // door id => status line shown below the door name
    private val doorStatus = HashMap<Int, String>()
    // doors with a running or pending open request
    private val busyDoors = HashSet<Int>()
    private var usedWifi = false
    private var connected = false

    override fun onCreate() {
        super.onCreate()
        WifiTools.init(applicationContext)
        BluetoothTools.init(applicationContext)
        if (!Settings.isInitialized()) {
            // do not reload doors if the app is already running (keeps entered SSH passphrases)
            Settings.init(applicationContext)
        }
        Security.insertProviderAt(OpenSSLProvider(), 1)
    }

    override fun onCarStart() {
        connected = true
        // the app on the phone then asks for background location access (see LocationPermissionHelper)
        Settings.storeGearslipUsed()

        // single door: open it directly, without showing a list
        val door = getOpenableDoors().singleOrNull()
        if (door != null) {
            onAction(ITEM_PREFIX + door.id)
        }
    }

    override fun onCarStop() {
        connected = false
        doorStatus.clear()
        busyDoors.clear()
        releaseWifi()
    }

    override fun onDestroy() {
        releaseWifi()
        super.onDestroy()
    }

    override fun onGetScreen(): Screen {
        val doors = getOpenableDoors()
        if (doors.isEmpty()) {
            return messageScreen(getString(R.string.gearslip_no_doors), getString(R.string.app_name_value))
        }

        val singleDoor = doors.singleOrNull()
        if (singleDoor != null) {
            val busy = singleDoor.id in busyDoors
            val text = doorStatus[singleDoor.id] ?: getString(R.string.gearslip_tap_to_open)
            return messageScreen(text, singleDoor.name) {
                if (!busy) {
                    action(ITEM_PREFIX + singleDoor.id, getString(R.string.gearslip_open_again), Glyph.REFRESH, primary = true)
                }
            }
        }

        return listScreen(getString(R.string.app_name_value)) {
            for (door in doors.take(Screen.MAX_ITEMS)) {
                item(
                    id = ITEM_PREFIX + door.id,
                    title = door.name,
                    subtitle = doorStatus[door.id] ?: getString(R.string.gearslip_tap_to_open),
                    icon = if (door.id in busyDoors) Glyph.REFRESH else Glyph.HOME,
                    enabled = door.id !in busyDoors,
                )
            }
        }
    }

    override fun onAction(id: String) {
        val doorId = id.removePrefix(ITEM_PREFIX).toIntOrNull() ?: return
        val door = Settings.getDoor(doorId) ?: return
        if (doorId in busyDoors) {
            return
        }
        busyDoors.add(doorId)
        openDoor(door)
    }

    override fun onTextInput(fieldId: String, text: String) {
        val doorId = fieldId.removePrefix(PASSPHRASE_PREFIX).toIntOrNull() ?: return
        val door = Settings.getDoor(doorId) as? SshDoor ?: return

        if (text.isNotEmpty() && SshRequestHandler.testPassphrase(door.keypair, text)) {
            door.passphrase_tmp = text
            openDoor(door)
        } else {
            finishWithStatus(door, getString(R.string.passphrase_invalid))
        }
    }

    // Same checks as DoorActionRunner, but without dialogs.
    private fun openDoor(door: Door) {
        if (!door.isActionSupported(Action.OPEN_DOOR)) {
            finishWithStatus(door, getString(R.string.door_open_not_supported, door.name))
            return
        }

        if (!checkBluetoothPermission(door) || !checkConnectedWifi(door) || !checkSshPassphrase(door)) {
            return
        }

        setStatus(door, getString(R.string.opening_door, door.name))

        val action = Action.OPEN_DOOR
        when (door) {
            is HttpsDoor -> HttpsRequestHandler(this, door, action).start()
            is SshDoor -> SshRequestHandler(this, door, action).start()
            is BluetoothDoor -> BluetoothRequestHandler(this, door, action).start()
            is NukiDoor -> NukiRequestHandler(this, door, action).start()
            is MqttDoor -> MqttRequestHandler(this, door, action).start()
            else -> {
                Log.e(TAG, "Unknown door type: ${door.type}")
                finishWithStatus(door, getString(R.string.error))
            }
        }
    }

    private fun checkBluetoothPermission(door: Door): Boolean {
        if ((door is BluetoothDoor || door is NukiDoor)
            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            && !Utils.hasBluetoothConnectPermission(this)) {
            finishWithStatus(door, getString(R.string.gearslip_grant_bluetooth_permission))
            return false
        }
        return true
    }

    private fun checkConnectedWifi(door: Door): Boolean {
        if (!door.getWiFiRequired()) {
            if (usedWifi) {
                releaseWifi()
            }
            return true
        }

        val ssids = door.getWiFiSSIDs()
        if (WifiTools.isBoundTo(ssids)) {
            return true
        }

        usedWifi = true
        setStatus(door, getString(R.string.gearslip_searching_wifi))
        WifiTools.requestNetwork(
            ssids,
            keepTrying = true,
            onSearching = { ssid ->
                if (LocationPermissionHelper.hasBackgroundLocation(this)) {
                    setStatus(door, getString(R.string.gearslip_connecting_wifi, ssid))
                } else {
                    // no WiFi scans possible, waiting might take a while
                    setStatus(door, getString(R.string.gearslip_connecting_wifi_no_location, ssid))
                }
            },
            onRetry = { ssid, attempt ->
                setStatus(door, getString(R.string.gearslip_waiting_wifi, ssid, attempt))
            },
            onConnected = {
                if (connected && door.id in busyDoors) {
                    openDoor(door)
                }
            },
            onFailed = { message ->
                Log.d(TAG, message)
                finishWithStatus(door, message)
            }
        )
        return false
    }

    private fun checkSshPassphrase(door: Door): Boolean {
        if (door !is SshDoor || !door.needsPassphrase() || door.passphrase_tmp.isNotEmpty()) {
            return true
        }

        // try passphrases of other doors
        for (other in Settings.getDoors()) {
            if (other is SshDoor && other.needsPassphrase() && other.passphrase_tmp.isNotEmpty()) {
                if (SshRequestHandler.testPassphrase(door.keypair, other.passphrase_tmp)) {
                    door.passphrase_tmp = other.passphrase_tmp
                    return true
                }
            }
        }

        // ask with the car keyboard, continues in onTextInput()
        setStatus(door, getString(R.string.gearslip_passphrase_required))
        requestTextInput(PASSPHRASE_PREFIX + door.id, getString(R.string.gearslip_enter_passphrase, door.name))
        return false
    }

    // called from the request handler threads
    override fun onTaskResult(setupId: Int, action: Action, code: ReplyCode, message: String) {
        mainHandler.post {
            if (!connected || setupId !in busyDoors) {
                // late result that does not matter anymore
                return@post
            }
            val door = Settings.getDoor(setupId) ?: return@post
            val state = door.parseReply(DoorReply(action, code, message))
            val text = state.message.ifEmpty { state.code.name.lowercase() }
            finishWithStatus(door, text)
        }
    }

    private fun setStatus(door: Door, text: String) {
        doorStatus[door.id] = text
        invalidateScreen()
    }

    private fun finishWithStatus(door: Door, text: String) {
        busyDoors.remove(door.id)
        setStatus(door, text)
    }

    private fun invalidateScreen() {
        if (connected) {
            invalidate()
        }
    }

    private fun releaseWifi() {
        if (usedWifi) {
            usedWifi = false
            WifiTools.releaseNetwork()
        }
    }

    private fun getOpenableDoors(): List<Door> {
        return Settings.getDoors().filter { it.isActionSupported(Action.OPEN_DOOR) }
    }

    companion object {
        private const val TAG = "GearslipService"
        private const val ITEM_PREFIX = "door_"
        private const val PASSPHRASE_PREFIX = "passphrase_"
    }
}
