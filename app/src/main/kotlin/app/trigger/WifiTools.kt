/*
* Copyright (C) 2025 The Trigger Contributors
* SPDX-License-Identifier: GPL-3.0-or-later
*/

package app.trigger

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper

object WifiTools {
    private const val TAG = "WifiTools"
    // time to wait for an already connected WiFi network to show up
    private const val EXISTING_NETWORK_TIMEOUT_MS = 2_000L
    // time the user has to confirm the system dialog when using WifiNetworkSpecifier
    private const val SPECIFIER_TIMEOUT_MS = 30_000

    private var wifiManager: WifiManager? = null
    private var connectivityManager: ConnectivityManager? = null

    // state of network requests, only accessed on the main thread
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var timeoutRunnable: Runnable? = null
    private var requestGeneration = 0
    private var boundNetwork: Network? = null
    private var boundSSIDs: String? = null

    fun init(context: Context) {
        wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    fun matchSSID(ssids: String?, ssid: String): Boolean {
        if (ssids != null) {
            for (element in ssids.split(",").toTypedArray()) {
                val e = element.trim { it <= ' ' }
                if (e.isNotEmpty() && e == ssid) {
                    return true
                }
            }
        }
        return false
    }

    // Note: needs coarse location permission
    fun getCurrentSSID(): String {
        // Note: needs coarse location permission
        return if (wifiManager != null) {
            unquoteSSID(wifiManager!!.connectionInfo.ssid)
        } else {
            ""
        }
    }

    private fun unquoteSSID(ssid: String): String {
        return if (ssid.length >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            // quoted string
            ssid.substring(1, ssid.length - 1)
        } else {
            // hexadecimal string...
            ssid
        }
    }

    fun isConnected(): Boolean {
        val networks = connectivityManager!!.allNetworks
        for (network in networks) {
            val networkInfo = connectivityManager!!.getNetworkInfo(network)
            if (networkInfo!!.type == ConnectivityManager.TYPE_WIFI) {
                return true
            }
        }
        return false
    }

    fun isConnectedWithInternet(): Boolean {
        if (connectivityManager == null) {
            return false
        }
        val mWifi = connectivityManager!!.getNetworkInfo(ConnectivityManager.TYPE_WIFI)
        return mWifi!!.isConnected
    }

    // Get the SSID of a specific network (not necessarily the default network).
    // Returns null if the SSID cannot be determined, e.g. because the
    // location permission is not granted and Android redacts the SSID.
    private fun getNetworkSSID(network: Network): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = connectivityManager?.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
            val ssid = info?.ssid
            if (ssid != null && ssid != WifiManager.UNKNOWN_SSID) {
                return unquoteSSID(ssid)
            }
        }
        // fallback: SSID of the WiFi the device is connected to
        val ssid = getCurrentSSID()
        if (ssid.isEmpty() || ssid == WifiManager.UNKNOWN_SSID) {
            return null
        }
        return ssid
    }

    // True if this process is currently bound to a WiFi network
    // that was requested for the given SSIDs and is still connected.
    fun isBoundTo(ssids: String): Boolean {
        val cm = connectivityManager ?: return false
        val network = boundNetwork ?: return false
        if (boundSSIDs != ssids) {
            return false
        }
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /*
    * Find a WiFi network (matching one of the comma separated SSIDs, if any)
    * and bind this process to it, so that all sockets use that WiFi network
    * even if it has no internet access and mobile data is the default network.
    *
    * 1. Try a WiFi network the device is already connected to (no user interaction).
    * 2. If that fails and allowSpecifier is set, ask the system to connect to the first
    *    SSID via WifiNetworkSpecifier (Android 10+, shows a system dialog).
    *
    * All callbacks are invoked on the main thread.
    */
    fun requestNetwork(
        ssids: String,
        password: String,
        allowSpecifier: Boolean,
        onSearching: (ssid: String) -> Unit,
        onConnected: () -> Unit,
        onFailed: (message: String) -> Unit
    ) {
        val cm = connectivityManager
        if (cm == null) {
            onFailed("Network request not supported on this device.")
            return
        }

        // stop any previous request
        releaseNetwork()
        val generation = ++requestGeneration
        val firstSSID = ssids.split(",").map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

        fun isCurrent() = (generation == requestGeneration)

        fun bind(network: Network) {
            if (!isCurrent() || boundNetwork != null) {
                return
            }
            cancelTimeout()
            if (!cm.bindProcessToNetwork(network)) {
                Log.w(TAG, "bindProcessToNetwork failed")
            }
            boundNetwork = network
            boundSSIDs = ssids
            onConnected()
        }

        fun fail(message: String) {
            if (!isCurrent()) {
                return
            }
            releaseNetwork()
            onFailed(message)
        }

        // Phase 2: let the system connect to the SSID
        fun requestWithSpecifier() {
            if (!isCurrent() || boundNetwork != null) {
                return
            }

            if (!allowSpecifier || firstSSID.isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                fail("Not connected to WiFi network '${firstSSID.ifEmpty { "(any)" }}'")
                return
            }

            unregisterCallback()
            onSearching(firstSSID)

            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(firstSSID)
                .apply { if (password.isNotEmpty()) setWpa2Passphrase(password) }
                .build()

            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.post { bind(network) }
                }

                override fun onUnavailable() {
                    mainHandler.post { fail("Unable to connect to WiFi network '$firstSSID'") }
                }

                override fun onLost(network: Network) {
                    mainHandler.post { onNetworkLost(network) }
                }
            }

            activeNetworkCallback = callback
            try {
                cm.requestNetwork(request, callback, SPECIFIER_TIMEOUT_MS)
            } catch (e: Exception) {
                activeNetworkCallback = null
                fail("WiFi request failed: ${e.message}")
            }
        }

        // Phase 1: use a WiFi network we are already connected to.
        // Not requiring NET_CAPABILITY_INTERNET makes this match WiFi networks without
        // internet access, even if they are not the default network.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        fun tryBind(network: Network) {
            if (!isCurrent() || boundNetwork != null) {
                return
            }
            if (ssids.isEmpty()) {
                bind(network)
                return
            }
            val ssid = getNetworkSSID(network)
            if (ssid == null) {
                // cannot verify the SSID (no location permission), use the WiFi anyway
                Log.w(TAG, "Cannot determine SSID of WiFi network, assuming it matches.")
                bind(network)
            } else if (matchSSID(ssids, ssid)) {
                bind(network)
            } else {
                Log.d(TAG, "WiFi network '$ssid' does not match '$ssids'")
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post { tryBind(network) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                // the SSID might not be known yet in onAvailable
                mainHandler.post { tryBind(network) }
            }

            override fun onLost(network: Network) {
                mainHandler.post { onNetworkLost(network) }
            }
        }

        activeNetworkCallback = callback
        try {
            cm.requestNetwork(request, callback)
        } catch (e: Exception) {
            // e.g. SecurityException if CHANGE_NETWORK_STATE is missing
            activeNetworkCallback = null
            fail("WiFi request failed: ${e.message}")
            return
        }

        val runnable = Runnable { requestWithSpecifier() }
        timeoutRunnable = runnable
        mainHandler.postDelayed(runnable, EXISTING_NETWORK_TIMEOUT_MS)
    }

    private fun onNetworkLost(network: Network) {
        if (network == boundNetwork) {
            Log.d(TAG, "bound network lost")
            releaseNetwork()
        }
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    private fun unregisterCallback() {
        val cm = connectivityManager ?: return
        activeNetworkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        activeNetworkCallback = null
    }

    // Cancel any pending request, release the requested network and unbind the process.
    fun releaseNetwork() {
        // invalidate callbacks of pending requests
        requestGeneration += 1
        cancelTimeout()
        unregisterCallback()
        if (boundNetwork != null) {
            runCatching { connectivityManager?.bindProcessToNetwork(null) }
        }
        boundNetwork = null
        boundSSIDs = null
    }
}
