package com.vsink.app
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.media.*
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.vsink.app.model.VSinkRepository
import com.vsink.app.service.*
import kotlinx.coroutines.delay
import java.net.*
class MainActivity : ComponentActivity() {
    private var lock: WifiManager.MulticastLock? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("vsink_lock").apply { setReferenceCounted(true); acquire() }
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { VSinkDashboard() } }
    }
    override fun onDestroy() { lock?.release(); super.onDestroy() }
}
@SuppressLint("MissingPermission")
@Composable
fun VSinkDashboard() {
    val ctx = LocalContext.current
    val state by VSinkRepository.state.collectAsState()
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    val projLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) ctx.startForegroundService(Intent(ctx, VSinkHostService::class.java).apply { putExtra("RESULT_CODE", res.resultCode); putExtra("DATA", res.data) })
    }
    LaunchedEffect(Unit) {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 31) p.add(Manifest.permission.BLUETOOTH_CONNECT)
        permLauncher.launch(p.toTypedArray())
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        while (true) {
            val bt = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            val ip = try { NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress ?: "Offline" } catch (_: Exception) { "Unknown" }
            VSinkRepository.update { it.copy(activeBtOutput = bt?.productName?.toString() ?: "Phone Speaker", localIp = ip) }
            delay(2000)
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0D1117)) {
        Column(modifier = Modifier.padding(16.dp).fillMaxSize()) {
            Text("V-SINK", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color(0xFF58A6FF))
            Text("Universal Multi-Device Synchronized Audio", fontSize = 13.sp, color = Color.Gray)
            Spacer(Modifier.height(14.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Local IP: ${state.localIp}", color = Color.White, fontSize = 14.sp)
                    Text("Bluetooth Output: ${state.activeBtOutput}", color = Color(0xFF3FB950), fontSize = 14.sp)
                    Text(if (state.isCallPaused) "Call Privacy: PAUSED (In Call)" else "Call Privacy: Armed & Active", color = if (state.isCallPaused) Color(0xFFF85149) else Color(0xFF8B949E), fontSize = 13.sp)
                    Text("Status: ${state.statusLog}", color = Color(0xFFD2A8FF), fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            Box(modifier = Modifier.fillMaxWidth().height(64.dp).background(Color(0xFF161B22), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val mid = size.height / 2f; val amp = (state.rmsAmplitude * size.height * 1.8f).coerceAtMost(mid)
                    drawLine(if (state.isCallPaused) Color.Red else Color(0xFF58A6FF), Offset(0f, mid), Offset(size.width, mid), 3f)
                    if (amp > 2f) drawLine(Color(0xFF3FB950), Offset(size.width * 0.2f, mid - amp), Offset(size.width * 0.8f, mid + amp), 6f)
                }
            }
            Spacer(Modifier.height(16.dp))
            if (state.mode == "IDLE") {
                Button(onClick = { projLauncher.launch((ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent()) }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF238636))) { Text("START AS MASTER HOST", fontWeight = FontWeight.Bold) }
                Spacer(Modifier.height(10.dp))
                Button(onClick = { ctx.startForegroundService(Intent(ctx, VSinkReceiverService::class.java)) }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB))) { Text("JOIN AS LISTENER", fontWeight = FontWeight.Bold) }
            } else {
                Button(onClick = { ctx.stopService(Intent(ctx, VSinkHostService::class.java)); ctx.stopService(Intent(ctx, VSinkReceiverService::class.java)) }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDA3633))) { Text("STOP ${state.mode} (${state.packetsCount} pkts)", fontWeight = FontWeight.Bold) }
            }
            Spacer(Modifier.height(16.dp))
            if (state.mode == "RECEIVER") {
                Text("Lip-Sync Buffer Delay: ${state.syncDelayMs} ms", color = Color.White, fontSize = 14.sp)
                Slider(value = state.syncDelayMs.toFloat(), onValueChange = { v -> VSinkRepository.update { it.copy(syncDelayMs = v.toInt()) } }, valueRange = 20f..500f)
                Text("Listener Volume: ${(state.listenerVolume * 100).toInt()}%", color = Color.White, fontSize = 14.sp)
                Slider(value = state.listenerVolume, onValueChange = { v -> VSinkRepository.update { it.copy(listenerVolume = v) } }, valueRange = 0f..1f)
            }
            if (state.mode == "HOST") {
                Text("Connected Listeners (${state.connectedPeers.size})", color = Color.White, fontWeight = FontWeight.Bold)
                LazyColumn { items(state.connectedPeers) { p -> Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) { Column(Modifier.padding(12.dp)) { Text("${p.deviceName} (${p.ip})", color = Color.White, fontWeight = FontWeight.Bold); Text("Playing on: ${p.btDeviceName}", color = Color(0xFF3FB950), fontSize = 13.sp) } } } }
            }
        }
    }
}