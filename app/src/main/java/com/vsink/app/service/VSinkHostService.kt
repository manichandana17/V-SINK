package com.vsink.app.service
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.*
import android.os.*
import androidx.core.app.NotificationCompat
import com.vsink.app.model.*
import kotlinx.coroutines.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt
class VSinkHostService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var udpSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private val peers = ConcurrentHashMap<String, ConnectedPeer>()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        val rc = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("DATA", Intent::class.java) else @Suppress("DEPRECATION") intent?.getParcelableExtra("DATA")
        val ch = NotificationChannel("vsink_host", "V-SINK Host", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val notif = NotificationCompat.Builder(this, "vsink_host").setContentTitle("V-SINK Host Active").setContentText("Broadcasting audio").setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(101, notif)
        if (rc == Activity.RESULT_OK && data != null) {
            mediaProjection = (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).getMediaProjection(rc, data)
            startBroadcasting()
        } else stopSelf()
        return START_NOT_STICKY
    }
    @SuppressLint("MissingPermission")
    private fun startBroadcasting() {
        val proj = mediaProjection ?: return
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cfg = AudioPlaybackCaptureConfiguration.Builder(proj).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(VSinkProtocol.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val minBuf = AudioRecord.getMinBufferSize(VSinkProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(VSinkProtocol.BYTES_PER_FRAME * 4)
        audioRecord = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(minBuf).setAudioPlaybackCaptureConfig(cfg).build()
        udpSocket = DatagramSocket().apply { broadcast = true }
        controlSocket = DatagramSocket(VSinkProtocol.CONTROL_PORT).apply { broadcast = true }
        audioRecord?.startRecording()
        VSinkRepository.update { it.copy(mode = "HOST", isStreaming = true, statusLog = "Broadcasting internal audio...") }
        scope.launch {
            val buf = ByteArray(512)
            while (isActive) {
                try {
                    val pkt = DatagramPacket(buf, buf.size); controlSocket?.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length)
                    if (msg.startsWith("HELLO|")) {
                        val p = msg.split("|"); val ip = pkt.address.hostAddress ?: continue
                        peers[ip] = ConnectedPeer(ip, p.getOrElse(1) { "Listener" }, p.getOrElse(2) { "BT" }, System.currentTimeMillis())
                        syncPeers()
                    }
                } catch (_: Exception) {}
            }
        }
        scope.launch {
            val pcm = ByteArray(VSinkProtocol.BYTES_PER_FRAME)
            val pktBytes = ByteArray(VSinkProtocol.HEADER_SIZE + VSinkProtocol.BYTES_PER_FRAME)
            val hdr = ByteBuffer.wrap(pktBytes)
            val bcast = InetAddress.getByName("255.255.255.255")
            var seq = 0
            while (isActive) {
                val inCall = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_RINGTONE
                if (inCall) {
                    if (!VSinkRepository.state.value.isCallPaused) VSinkRepository.update { it.copy(isCallPaused = true, rmsAmplitude = 0f, statusLog = "Paused for Call Privacy") }
                    delay(150); continue
                } else if (VSinkRepository.state.value.isCallPaused) VSinkRepository.update { it.copy(isCallPaused = false, statusLog = "Call ended. Resumed.") }
                val read = audioRecord?.read(pcm, 0, pcm.size) ?: -1
                if (read == VSinkProtocol.BYTES_PER_FRAME) {
                    var sum = 0.0
                    for (i in 0 until read step 2) { val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort(); sum += s * s }
                    val rms = (sqrt(sum / (read / 2)) / 32768.0).toFloat().coerceIn(0f, 1f)
                    hdr.clear(); hdr.putInt(0x56534E4B); hdr.putInt(seq++); hdr.putLong(System.nanoTime())
                    System.arraycopy(pcm, 0, pktBytes, VSinkProtocol.HEADER_SIZE, read)
                    udpSocket?.send(DatagramPacket(pktBytes, pktBytes.size, bcast, VSinkProtocol.AUDIO_PORT))
                    peers.keys.forEach { ip -> try { udpSocket?.send(DatagramPacket(pktBytes, pktBytes.size, InetAddress.getByName(ip), VSinkProtocol.AUDIO_PORT)) } catch (_: Exception) {} }
                    if (seq % 10 == 0) { syncPeers(); VSinkRepository.update { it.copy(rmsAmplitude = rms, packetsCount = seq.toLong()) } }
                }
            }
        }
    }
    private fun syncPeers() { val now = System.currentTimeMillis(); peers.entries.removeIf { now - it.value.lastSeenMs > 5000 }; VSinkRepository.update { it.copy(connectedPeers = peers.values.toList()) } }
    override fun onDestroy() { scope.cancel(); audioRecord?.stop(); audioRecord?.release(); mediaProjection?.stop(); udpSocket?.close(); controlSocket?.close(); VSinkRepository.update { it.copy(mode = "IDLE", isStreaming = false, isCallPaused = false, rmsAmplitude = 0f, connectedPeers = emptyList(), statusLog = "Stopped.") }; super.onDestroy() }
}