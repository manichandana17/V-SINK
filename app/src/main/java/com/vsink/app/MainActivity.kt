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
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.ui.viewinterop.AndroidView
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
    private var wifiLock: WifiManager.WifiLock? = null
    lateinit var p2pManager: VSinkP2pManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("vsink_lock").apply {
            setReferenceCounted(true)
            acquire()
        }
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifi.createWifiLock(lockMode, "vsink_low_latency").apply {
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
        wifiLock?.release()
        super.onDestroy()
    }
}

@SuppressLint("MissingPermission", "SetJavaScriptEnabled")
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
            NetworkBinder.forceBindProcessAndSocket(context)
            VSinkRepository.update { it.copy(activeBtOutput = btLabel, localIp = getLocalIpAddress()) }
            delay(2000)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0D1117)) {
        Column(modifier = Modifier.padding(14.dp).fillMaxSize()) {
            // Top Bar + Spotify Web Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("V-SINK v3.0", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color(0xFF58A6FF))
                    Text("Offline Wi-Fi Direct + Spotify Web Hub", fontSize = 11.sp, color = Color.Gray)
                }
                Button(
                    onClick = { VSinkRepository.update { it.copy(showSpotifyTab = !it.showSpotifyTab) } },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.showSpotifyTab) Color(0xFF1DB954) else Color(0xFF21262D)
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (state.showSpotifyTab) "Back to Hub" else "Spotify Web",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // Protected App Warning Banner (when official Spotify APK blocks capture)
            if (state.isCaptureBlocked && !state.showSpotifyTab) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1D1D)),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable {
                        VSinkRepository.update { it.copy(showSpotifyTab = true) }
                    }
                ) {
                    Text(
                        text = "Spotify APK blocks audio capture! Tap here to play Spotify inside V-SINK's built-in Web Player.",
                        color = Color(0xFFFF7B72),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Built-in Spotify Web Player (Desktop Mode WebView -> ALLOW_CAPTURE_BY_ALL)
            if (state.showSpotifyTab) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                CookieManager.getInstance().setAcceptCookie(true)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                settings.userAgentString =
                                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                                webViewClient = WebViewClient()
                                webChromeClient = WebChromeClient()
                                loadUrl("https://spotify.com")
                            }
                        }
                    )
                }
                return@Surface
            }

            // Diagnostics Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(10.dp)) {
                    Text("IP: ${state.localIp}  |  Wi-Fi Bound: ${if (state.wifiBound) "LOCKED" else "Auto"}", color = Color.White, fontSize = 12.sp)
                    Text("Bluetooth Output: ${state.activeBtOutput}", color = Color(0xFF3FB950), fontSize = 12.sp)
                    Text("Wi-Fi Direct: ${state.p2pStatus}", color = Color(0xFF79C0FF), fontSize = 12.sp)
                    Text(
                        text = if (state.isCallPaused) "Call Privacy: PAUSED (In Call)" else "Call Privacy: Armed & Active",
                        color = if (state.isCallPaused) Color(0xFFF85149) else Color(0xFF8B949E),
                        fontSize = 11.sp
                    )
                    Text("Status: ${state.statusLog}", color = Color(0xFFD2A8FF), fontSize = 11.sp)
                }
            }

            Spacer(Modifier.height(8.dp))

            // Offline Wi-Fi Direct Quick Setup
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { p2pManager.createOfflineGroup() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("1. Create P2P Group", fontSize = 11.sp, color = Color(0xFF3FB950))
                }
                OutlinedButton(
                    onClick = { p2pManager.discoverPeers() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("1. Scan P2P Hosts", fontSize = 11.sp, color = Color(0xFF58A6FF))
                }
            }

            if (state.discoveredP2pDevices.isNotEmpty() && state.mode == "IDLE") {
                Spacer(Modifier.height(4.dp))
                state.discoveredP2pDevices.forEach { dev ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2937)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .clickable { p2pManager.connectToPeer(dev.macAddress) }
                    ) {
                        Row(
                            modifier = Modifier.padding(8.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(dev.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Text(dev.status, color = Color(0xFF3FB950), fontSize = 11.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Live Waveform
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .background(Color(0xFF161B22), RoundedCornerShape(10.dp))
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

            Spacer(Modifier.height(10.dp))

            if (state.mode == "IDLE") {
                Button(
                    onClick = {
                        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        projectionLauncher.launch(mgr.createScreenCaptureIntent())
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF238636))
                ) {
                    Text("2. START AS MASTER HOST (Share Audio)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }

                Spacer(Modifier.height(6.dp))

                Button(
                    onClick = {
                        context.startForegroundService(Intent(context, VSinkReceiverService::class.java))
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB))
                ) {
                    Text("2. JOIN AS LISTENER (Receive Audio)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            } else {
                Button(
                    onClick = {
                        context.stopService(Intent(context, VSinkHostService::class.java))
                        context.stopService(Intent(context, VSinkReceiverService::class.java))
                        p2pManager.removeGroup()
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDA3633))
                ) {
                    Text("STOP ${state.mode} (${state.packetsCount} pkts)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }

            Spacer(Modifier.height(10.dp))

            if (state.mode == "RECEIVER") {
                Text("Lip-Sync Buffer Delay: ${state.syncDelayMs} ms", color = Color.White, fontSize = 12.sp)
                Slider(
                    value = state.syncDelayMs.toFloat(),
                    onValueChange = { v -> VSinkRepository.update { it.copy(syncDelayMs = v.toInt()) } },
                    valueRange = 20f..500f
                )
                Text("Listener Output Volume: ${(state.listenerVolume * 100).toInt()}%", color = Color.White, fontSize = 12.sp)
                Slider(
                    value = state.listenerVolume,
                    onValueChange = { v -> VSinkRepository.update { it.copy(listenerVolume = v) } },
                    valueRange = 0f..1f
                )
            }

            // Master Host Per-Listener Volume & Kick Dashboard
            if (state.mode == "HOST") {
                Text("Connected Listeners (${state.connectedPeers.size})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                LazyColumn {
                    items(state.connectedPeers) { peer ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text("${peer.deviceName} (${peer.ip})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        Text("Playing on: ${peer.btDeviceName}", color = Color(0xFF3FB950), fontSize = 11.sp)
                                    }
                                    TextButton(
                                        onClick = {
                                            context.startService(
                                                Intent(context, VSinkHostService::class.java).apply {
                                                    action = "KICK_PEER"
                                                    putExtra("IP", peer.ip)
                                                }
                                            )
                                        }
                                    ) {
                                        Text("Remove", color = Color(0xFFF85149), fontSize = 11.sp)
                                    }
                                }
                                Text("Remote Volume: ${(peer.remoteVolume * 100).toInt()}%", color = Color.LightGray, fontSize = 11.sp)
                                Slider(
                                    value = peer.remoteVolume,
                                    onValueChange = { v ->
                                        context.startService(
                                            Intent(context, VSinkHostService::class.java).apply {
                                                action = "SET_PEER_VOL"
                                                putExtra("IP", peer.ip)
                                                putExtra("VOL", v)
                                            }
                                        )
                                    },
                                    valueRange = 0f..1f
                                )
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
        allIps.firstOrNull { it.startsWith("192.168.49.") } ?: allIps.firstOrNull() ?: "Offline Ready"
    } catch (_: Exception) {
        "Unknown"
    }
}