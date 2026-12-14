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
import android.os.Build
import android.os.Handler
import android.os.Looper

object WifiTools {
    private const val TAG = "WifiTools"
    // time to wait for an already connected WiFi network to show up
    private const val EXISTING_NETWORK_TIMEOUT_MS = 2_000L
    // Interval between retries while waiting for the device to join the WiFi.
    // Android allows 4 scans per 2 minutes, so the scans cover about 23 seconds.
    private const val RETRY_INTERVAL_MS = 7_000L
    // give up after about one minute
    private const val MAX_RETRIES = 9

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
    * 1. Use a WiFi network the device is already connected to (no user interaction).
    * 2. If there is none after a short delay and keepTrying is set, wait for the device
    *    to join the WiFi on its own (saved network): every RETRY_INTERVAL_MS the request
    *    is renewed and a WiFi scan is triggered, up to MAX_RETRIES times.
    *    If the device is not connected to any WiFi at all, the first scan is triggered
    *    right away. This matters in the background (Gearslip), where Android allows
    *    only one scan per 30 minutes.
    *
    * Note: WifiNetworkSpecifier is not used on purpose. While such a request is active,
    * Android stops auto-joining saved networks, so the device would not connect to the
    * (saved) door WiFi until the request times out.
    *
    * All callbacks are invoked on the main thread.
    */
    fun requestNetwork(
        ssids: String,
        keepTrying: Boolean,
        onSearching: (ssid: String) -> Unit,
        onRetry: (ssid: String, attempt: Int) -> Unit,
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
        val ssidLabel = firstSSID.ifEmpty { "(any)" }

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

        fun schedule(delayMs: Long, block: () -> Unit) {
            cancelTimeout()
            val runnable = Runnable {
                if (isCurrent() && boundNetwork == null) {
                    block()
                }
            }
            timeoutRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }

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

        // (Re-)register the network request, returns false on failure.
        fun registerRequest(): Boolean {
            unregisterCallback()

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
            return try {
                cm.requestNetwork(request, callback)
                true
            } catch (e: Exception) {
                // e.g. SecurityException if CHANGE_NETWORK_STATE is missing
                activeNetworkCallback = null
                fail("WiFi request failed: ${e.message}")
                false
            }
        }

        fun retry(attempt: Int) {
            if (attempt > MAX_RETRIES) {
                fail("WiFi network '$ssidLabel' not found")
                return
            }
            Log.d(TAG, "Waiting for WiFi '$ssidLabel', attempt $attempt")
            onRetry(ssidLabel, attempt)
            // a scan makes the device find and auto-join the saved WiFi sooner
            startScan()
            if (registerRequest()) {
                schedule(RETRY_INTERVAL_MS) { retry(attempt + 1) }
            }
        }

        // Not on any WiFi: scan right away instead of after EXISTING_NETWORK_TIMEOUT_MS.
        // If a WiFi is connected, do not waste a scan, it is most likely the door WiFi.
        val scannedEarly = keepTrying && !hasWifiNetwork()
        if (scannedEarly) {
            startScan()
        }

        if (!registerRequest()) {
            return
        }

        schedule(EXISTING_NETWORK_TIMEOUT_MS) {
            if (keepTrying) {
                onSearching(ssidLabel)
                if (!scannedEarly) {
                    startScan()
                }
                schedule(RETRY_INTERVAL_MS) { retry(1) }
            } else {
                fail("Not connected to WiFi network '$ssidLabel'")
            }
        }
    }

    // True if the device is connected to any WiFi network (with or without internet).
    @Suppress("DEPRECATION")
    private fun hasWifiNetwork(): Boolean {
        val cm = connectivityManager ?: return false
        return cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    // Ask for a WiFi scan. Android throttles this (4 scans per 2 minutes for
    // foreground apps), extra requests are ignored, which is fine.
    @Suppress("DEPRECATION")
    private fun startScan() {
        runCatching { wifiManager?.startScan() }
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
