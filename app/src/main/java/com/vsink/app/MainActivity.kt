package com.vsink.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vsink.app.model.VSinkRepository
import com.vsink.app.p2p.NetworkBinder
import com.vsink.app.p2p.VSinkP2pManager
import com.vsink.app.service.VSinkHostService
import com.vsink.app.service.VSinkReceiverService
import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : ComponentActivity() {
    private var multicastLock: WifiManager.MulticastLock? = null
    lateinit var p2pManager: VSinkP2pManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("vsink_lock").apply {
            setReferenceCounted(true)
            acquire()
        }
        p2pManager = VSinkP2pManager(this).apply { register() }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VSinkDashboard(p2pManager)
            }
        }
    }

    override fun onDestroy() {
        p2pManager.unregister()
        multicastLock?.release()
        super.onDestroy()
    }
}

@SuppressLint("MissingPermission")
@Composable
fun VSinkDashboard(p2pManager: VSinkP2pManager) {
    val context = LocalContext.current
    val state by VSinkRepository.state.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(context, VSinkHostService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            context.startForegroundService(svc)
        }
    }

    LaunchedEffect(Unit) {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        permissionLauncher.launch(perms.toTypedArray())

        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        while (true) {
            val btDev = audioMgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            val btLabel = btDev?.productName?.toString() ?: "Phone Speaker (No BT)"
            NetworkBinder.bindWifi(context)
            VSinkRepository.update { it.copy(activeBtOutput = btLabel, localIp = getLocalIpAddress()) }
            delay(2000)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0D1117)) {
        Column(modifier = Modifier.statusBarsPadding().padding(16.dp).fillMaxSize()) {
            Text("V-SINK", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color(0xFF58A6FF))
            Text("Universal Multi-Device Synchronized Audio (Wi-Fi Direct)", fontSize = 12.sp, color = Color.Gray)

            Spacer(Modifier.height(12.dp))

            // Diagnostics Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("Local IP: ${state.localIp}  |  Wi-Fi Bound: ${if (state.wifiBound) "LOCKED" else "Auto"}", color = Color.White, fontSize = 13.sp)
                    Text("Bluetooth Output: ${state.activeBtOutput}", color = Color(0xFF3FB950), fontSize = 13.sp)
                    Text("Wi-Fi Direct: ${state.p2pStatus}", color = Color(0xFF79C0FF), fontSize = 13.sp)
                    Text(
                        text = if (state.isCallPaused) "Call Privacy: PAUSED (Call Active)" else "Call Privacy: Protected & Armed",
                        color = if (state.isCallPaused) Color(0xFFF85149) else Color(0xFF8B949E),
                        fontSize = 12.sp
                    )
                    Text("Status: ${state.statusLog}", color = Color(0xFFD2A8FF), fontSize = 12.sp)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Wi-Fi Direct Offline Controls
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { p2pManager.createOfflineGroup() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("1. Create P2P Group", fontSize = 12.sp, color = Color(0xFF3FB950))
                }
                OutlinedButton(
                    onClick = { p2pManager.discoverPeers() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("1. Scan P2P Hosts", fontSize = 12.sp, color = Color(0xFF58A6FF))
                }
            }

            if (state.discoveredP2pDevices.isNotEmpty() && state.mode == "IDLE") {
                Spacer(Modifier.height(6.dp))
                state.discoveredP2pDevices.forEach { dev ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2937)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clickable { p2pManager.connectToPeer(dev.macAddress) }
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(dev.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(dev.status, color = Color(0xFF3FB950), fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Live Waveform Visualizer
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .background(Color(0xFF161B22), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val midY = size.height / 2f
                    val amp = (state.rmsAmplitude * size.height * 1.8f).coerceAtMost(size.height / 2f)
                    drawLine(
                        color = if (state.isCallPaused) Color.Red else Color(0xFF58A6FF),
                        start = Offset(0f, midY),
                        end = Offset(size.width, midY),
                        strokeWidth = 3f
                    )
                    if (amp > 2f) {
                        drawLine(
                            color = Color(0xFF3FB950),
                            start = Offset(size.width * 0.2f, midY - amp),
                            end = Offset(size.width * 0.8f, midY + amp),
                            strokeWidth = 6f
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Mode Action Buttons
            if (state.mode == "IDLE") {
                Button(
                    onClick = {
                        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        projectionLauncher.launch(mgr.createScreenCaptureIntent())
                    },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF238636))
                ) {
                    Text("2. START AS MASTER HOST (Share Audio)", fontWeight = FontWeight.Bold)
                }

                Spacer(Modifier.height(8.dp))

                Button(
                    onClick = {
                        context.startForegroundService(Intent(context, VSinkReceiverService::class.java))
                    },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB))
                ) {
                    Text("2. JOIN AS LISTENER (Receive Audio)", fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = {
                        context.stopService(Intent(context, VSinkHostService::class.java))
                        context.stopService(Intent(context, VSinkReceiverService::class.java))
                        p2pManager.removeGroup()
                    },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDA3633))
                ) {
                    Text("STOP ${state.mode} (${state.packetsCount} pkts)", fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(12.dp))

            if (state.mode == "RECEIVER") {
                Text("Lip-Sync Buffer Delay: ${state.syncDelayMs} ms", color = Color.White, fontSize = 14.sp)
                Slider(
                    value = state.syncDelayMs.toFloat(),
                    onValueChange = { v -> VSinkRepository.update { it.copy(syncDelayMs = v.toInt()) } },
                    valueRange = 20f..500f
                )
                Text("Listener Output Volume: ${(state.listenerVolume * 100).toInt()}%", color = Color.White, fontSize = 14.sp)
                Slider(
                    value = state.listenerVolume,
                    onValueChange = { v -> VSinkRepository.update { it.copy(listenerVolume = v) } },
                    valueRange = 0f..1f
                )
            }

            if (state.mode == "HOST") {
                Text("Connected Listeners (${state.connectedPeers.size})", color = Color.White, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                LazyColumn {
                    items(state.connectedPeers) { peer ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text("${peer.deviceName} (${peer.ip})", color = Color.White, fontWeight = FontWeight.Bold)
                                Text("Playing on: ${peer.btDeviceName}", color = Color(0xFF3FB950), fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun getLocalIpAddress(): String {
    return try {
        val allIps = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && it is Inet4Address }
            .mapNotNull { it.hostAddress }
        allIps.firstOrNull { it.startsWith("192.168.49.") } ?: allIps.firstOrNull() ?: "Not Connected"
    } catch (_: Exception) {
        "Unknown"
    }
}