/*
* Copyright (C) 2025 The Trigger Contributors
* SPDX-License-Identifier: GPL-3.0-or-later
*/

package app.trigger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/*
 * Asks for location access "all the time" (background location).
 *
 * Opening a door from the car display (Gearslip) runs in the background. Android only
 * lets the app trigger WiFi scans there (to find the door WiFi sooner) if it has
 * background location access.
 *
 * Must be created during activity construction (it registers activity result launchers).
 */
class LocationPermissionHelper(private val activity: AppCompatActivity) {
    private val requestForegroundForResult = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.any { it }) {
            // background access can only be requested after foreground access
            requestBackground()
        } else {
            showMessage(R.string.missing_location_permission)
        }
    }

    private val requestBackgroundForResult = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        showMessage(if (isGranted) R.string.permission_granted else R.string.background_location_denied)
    }

    // Ask for background location access, asking for foreground access first if needed.
    fun request() {
        if (hasBackgroundLocation(activity)) {
            showMessage(R.string.background_location_granted)
            return
        }
        if (!hasForegroundLocation(activity)) {
            requestForegroundForResult.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ))
            return
        }
        requestBackground()
    }

    // Ask once (ever) if the app is used with Gearslip and has foreground location access.
    fun requestOnceForGearslip() {
        if (!Settings.isGearslipUsed()
            || Settings.isBackgroundLocationAsked()
            || !hasForegroundLocation(activity)
            || hasBackgroundLocation(activity)) {
            return
        }
        Settings.storeBackgroundLocationAsked()
        requestBackground()
    }

    private fun requestBackground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || activity.isFinishing || activity.isDestroyed) {
            return
        }

        // localized name of the "Allow all the time" option (Android 11+)
        val optionLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.packageManager.backgroundPermissionOptionLabel.toString()
        } else {
            activity.getString(R.string.background_location_option_default)
        }

        AlertDialog.Builder(activity)
            .setTitle(R.string.background_location_title)
            .setMessage(activity.getString(R.string.background_location_message, optionLabel))
            .setPositiveButton(R.string.background_location_continue) { _, _ ->
                // on Android 11+ this opens the app's location permission settings
                requestBackgroundForResult.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            .setNegativeButton(R.string.background_location_not_now, null)
            .show()
    }

    private fun showMessage(textId: Int) {
        Toast.makeText(activity.applicationContext, textId, Toast.LENGTH_LONG).show()
    }

    companion object {
        fun hasForegroundLocation(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun hasBackgroundLocation(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                // no separate background permission before Android 10
                return hasForegroundLocation(context)
            }
            return hasForegroundLocation(context) && ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
