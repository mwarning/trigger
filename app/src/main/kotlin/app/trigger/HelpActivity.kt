/*
* Copyright (C) 2025 The Trigger Contributors
* SPDX-License-Identifier: GPL-3.0-or-later
*/

package app.trigger

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar

class HelpActivity : AppCompatActivity() {
    private val locationPermissionHelper = LocationPermissionHelper(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        title = getString(R.string.title_help)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)

        // the background location section is only relevant for Gearslip (Android 9+)
        if (!resources.getBoolean(R.bool.gearslip_supported)) {
            findViewById<TextView>(R.id.backgroundLocationTitle).visibility = View.GONE
            findViewById<TextView>(R.id.backgroundLocationText).visibility = View.GONE
            findViewById<Button>(R.id.backgroundLocationButton).visibility = View.GONE
        }

        findViewById<Button>(R.id.backgroundLocationButton).setOnClickListener {
            locationPermissionHelper.request()
        }

        findViewById<Button>(R.id.developerOptionsButton).setOnClickListener {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.help_developer_options_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }
}
