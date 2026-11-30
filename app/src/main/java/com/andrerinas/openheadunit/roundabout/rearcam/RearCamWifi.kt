package com.andrerinas.openheadunit.roundabout.rearcam

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import javax.net.SocketFactory

// joins the camera ap on wlan0
// android auto wireless = wifi direct (p2p0) => wlan0 free in the car -> both at once
// camera ap stays saved ; on close other saved networks re-enabled (home wifi back @ home)
@SuppressLint("MissingPermission")
class RearCamWifi(private val context: Context, private val onState: (State) -> Unit) {
    enum class State { SEARCHING, NEED_PASSWORD, CONNECTING, CONNECTED, NO_WIFI }

    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
    private var receiver: BroadcastReceiver? = null
    private var state: State? = null
    var pendingSsid: String? = null
        private set

    private val rescan = object : Runnable {
        override fun run() {
            if (state == State.CONNECTED) return
            try { wifi.startScan() } catch (e: Exception) { }
            main.postDelayed(this, 4000)
        }
    }

    fun start() {
        if (!wifi.isWifiEnabled) {
            try { wifi.isWifiEnabled = true } catch (e: Exception) { set(State.NO_WIFI); return }
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = check()
        }.also {
            context.registerReceiver(it, IntentFilter().apply {
                addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
                addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            })
        }
        check()
        rescan.run()
    }

    fun stop() {
        main.removeCallbacks(rescan)
        receiver?.let { try { context.unregisterReceiver(it) } catch (e: Exception) { } }
        receiver = null
        // others back on, camera stays saved ; android picks what is in range
        try {
            wifi.configuredNetworks?.forEach { if (!HnCamProtocol.isCameraSsid(it.SSID)) wifi.enableNetwork(it.networkId, false) }
            wifi.saveConfiguration()
        } catch (e: Exception) { }
    }

    val connected: Boolean get() = HnCamProtocol.isCameraSsid(wifi.connectionInfo?.ssid) &&
        (wifi.connectionInfo?.ipAddress ?: 0) != 0

    // sockets over wlan0 even if another network is default (sim data)
    fun socketFactory(): SocketFactory {
        if (Build.VERSION.SDK_INT >= 21) {
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { n: Network ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }?.let { return it.socketFactory }
        }
        return SocketFactory.getDefault()
    }

    private fun check() {
        if (!wifi.isWifiEnabled) { set(State.SEARCHING); return }
        if (connected) { set(State.CONNECTED); return }
        val cam = wifi.scanResults?.filter { HnCamProtocol.isCameraSsid(it.SSID) }?.maxByOrNull { it.level }
        if (cam == null) { set(State.SEARCHING); return }
        if (state == State.CONNECTING || state == State.NEED_PASSWORD) return
        val saved = wifi.configuredNetworks?.firstOrNull { it.SSID == "\"${cam.SSID}\"" }
        val open = !secured(cam)
        val pass = prefs.getString(PASS_KEY + cam.SSID, null)
        when {
            saved != null -> join(saved.networkId)
            open -> join(wifi.addNetwork(config(cam.SSID, null)))
            pass != null -> join(wifi.addNetwork(config(cam.SSID, pass)))
            else -> { pendingSsid = cam.SSID; set(State.NEED_PASSWORD) }
        }
    }

    fun usePassword(pass: String) {
        val ssid = pendingSsid ?: return
        prefs.edit().putString(PASS_KEY + ssid, pass).apply()
        pendingSsid = null
        state = null
        join(wifi.addNetwork(config(ssid, pass)))
    }

    private fun join(id: Int) {
        if (id < 0) { set(State.SEARCHING); return }
        AppLog.i("RearCam: joining camera network $id")
        set(State.CONNECTING)
        wifi.enableNetwork(id, true)
        try { wifi.saveConfiguration() } catch (e: Exception) { }
        // stuck connecting -> try again later
        main.postDelayed({ if (state == State.CONNECTING) { state = null; check() } }, 15000)
    }

    private fun secured(r: ScanResult) = r.capabilities.contains("WPA") || r.capabilities.contains("WEP")

    private fun config(ssid: String, pass: String?) = WifiConfiguration().apply {
        SSID = "\"$ssid\""
        if (pass == null) {
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        } else {
            preSharedKey = "\"$pass\""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        }
    }

    private fun set(s: State) {
        if (s == state) return
        state = s
        onState(s)
    }

    companion object {
        private const val PASS_KEY = "rb-rearcam-pass-"
    }
}
