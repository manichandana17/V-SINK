package com.vsink.app.p2p

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.vsink.app.model.VSinkRepository
import java.net.DatagramSocket

object NetworkBinder {
    @Suppress("DEPRECATION")
    fun findWifiOrP2pNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    fun forceBindProcessAndSocket(context: Context, socket: DatagramSocket? = null): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val wifiNet = findWifiOrP2pNetwork(context)
            if (wifiNet != null) {
                cm.bindProcessToNetwork(wifiNet)
                socket?.let { wifiNet.bindSocket(it) }
                VSinkRepository.update { it.copy(wifiBound = true) }
                true
            } else {
                VSinkRepository.update { it.copy(wifiBound = false) }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun releaseBinding(context: Context) {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.bindProcessToNetwork(null)
            VSinkRepository.update { it.copy(wifiBound = false) }
        } catch (_: Exception) { }
    }
}