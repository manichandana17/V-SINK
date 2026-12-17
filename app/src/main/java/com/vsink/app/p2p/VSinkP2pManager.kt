package com.vsink.app.p2p

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import com.vsink.app.model.P2pDiscoveredDevice
import com.vsink.app.model.VSinkRepository

class VSinkP2pManager(private val context: Context) {
    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? =
        manager?.initialize(context, Looper.getMainLooper(), null)

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    manager?.requestPeers(channel) { peers ->
                        val mapped = peers.deviceList.map { dev ->
                            P2pDiscoveredDevice(
                                name = dev.deviceName.ifBlank { "Android Phone" },
                                macAddress = dev.deviceAddress,
                                status = statusText(dev.status)
                            )
                        }
                        VSinkRepository.update {
                            it.copy(
                                discoveredP2pDevices = mapped,
                                p2pStatus = "Found ${mapped.size} P2P device(s)"
                            )
                        }
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    manager?.requestConnectionInfo(channel) { info ->
                        if (info != null && info.groupFormed) {
                            val ownerIp = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                            NetworkBinder.bindWifi(context)
                            val role = if (info.isGroupOwner) "Host Group ($ownerIp)" else "Connected ($ownerIp)"
                            VSinkRepository.update {
                                it.copy(
                                    p2pStatus = "P2P Linked: $role",
                                    statusLog = "Offline Wi-Fi Direct Linked ($role)"
                                )
                            }
                        } else {
                            VSinkRepository.update { it.copy(p2pStatus = "P2P Disconnected") }
                        }
                    }
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    fun unregister() {
        try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
    }

    @SuppressLint("MissingPermission")
    fun createOfflineGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { startGroupInternal() }
            override fun onFailure(reason: Int) { startGroupInternal() }
        })
    }

    @SuppressLint("MissingPermission")
    private fun startGroupInternal() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                NetworkBinder.bindWifi(context)
                VSinkRepository.update {
                    it.copy(
                        p2pStatus = "Host P2P Group Ready (192.168.49.1)",
                        statusLog = "Host Group Active! Friends can tap Scan P2P Hosts."
                    )
                }
            }
            override fun onFailure(reason: Int) {
                VSinkRepository.update {
                    it.copy(p2pStatus = "P2P Error ($reason) - Turn Wi-Fi ON")
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        VSinkRepository.update { it.copy(p2pStatus = "Scanning nearby P2P hosts...") }
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                VSinkRepository.update { it.copy(p2pStatus = "Scanning P2P peers...") }
            }
            override fun onFailure(reason: Int) {
                VSinkRepository.update {
                    it.copy(p2pStatus = "Scan failed ($reason) - Turn Wi-Fi ON")
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(macAddress: String) {
        val mgr = manager ?: return
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = macAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0
        }
        VSinkRepository.update { it.copy(p2pStatus = "Connecting to Host...") }
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                VSinkRepository.update { it.copy(p2pStatus = "Invited Host! Accept on Host if prompted.") }
            }
            override fun onFailure(reason: Int) {
                VSinkRepository.update { it.copy(p2pStatus = "Connect failed ($reason)") }
            }
        })
    }

    fun removeGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.removeGroup(ch, null)
        NetworkBinder.release(context)
        VSinkRepository.update {
            it.copy(p2pStatus = "P2P Idle", discoveredP2pDevices = emptyList())
        }
    }

    private fun statusText(status: Int): String = when (status) {
        WifiP2pDevice.AVAILABLE -> "Available (Tap to Connect)"
        WifiP2pDevice.INVITED -> "Invited"
        WifiP2pDevice.CONNECTED -> "Connected"
        WifiP2pDevice.FAILED -> "Failed"
        else -> "Unavailable"
    }
}