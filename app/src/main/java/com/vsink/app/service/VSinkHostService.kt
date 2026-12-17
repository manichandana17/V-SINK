package com.vsink.app.service

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.vsink.app.model.ConnectedPeer
import com.vsink.app.model.VSinkProtocol
import com.vsink.app.model.VSinkRepository
import com.vsink.app.p2p.NetworkBinder
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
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
        when (intent?.action) {
            "STOP" -> { stopSelf(); return START_NOT_STICKY }
            "SET_PEER_VOL" -> {
                val ip = intent.getStringExtra("IP") ?: return START_NOT_STICKY
                val vol = intent.getFloatExtra("VOL", 1.0f).coerceIn(0f, 1f)
                peers[ip]?.let { peers[ip] = it.copy(remoteVolume = vol) }
                syncPeersToUi()
                sendControlCommand(ip, "VOL|$vol")
                return START_NOT_STICKY
            }
            "KICK_PEER" -> {
                val ip = intent.getStringExtra("IP") ?: return START_NOT_STICKY
                peers.remove(ip)
                syncPeersToUi()
                sendControlCommand(ip, "KICK")
                return START_NOT_STICKY
            }
        }

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        val channelId = "vsink_host"
        val channel = NotificationChannel(channelId, "V-SINK Host", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("V-SINK Offline Host Active")
            .setContentText("Streaming synchronized audio over Wi-Fi Direct")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notification)
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(resultCode, data)
            startBroadcasting()
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun sendControlCommand(targetIp: String, cmd: String) {
        scope.launch {
            try {
                val bytes = cmd.toByteArray()
                controlSocket?.send(
                    DatagramPacket(bytes, bytes.size, InetAddress.getByName(targetIp), VSinkProtocol.CONTROL_PORT)
                )
            } catch (_: Exception) { }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBroadcasting() {
        val projection = mediaProjection ?: return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(VSinkProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            VSinkProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VSinkProtocol.BYTES_PER_FRAME * 4)

        audioRecord = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        udpSocket = DatagramSocket().apply { broadcast = true }
        controlSocket = DatagramSocket(VSinkProtocol.CONTROL_PORT).apply { broadcast = true }

        NetworkBinder.forceBindProcessAndSocket(this, udpSocket)
        NetworkBinder.forceBindProcessAndSocket(this, controlSocket)

        audioRecord?.startRecording()
        VSinkRepository.update {
            it.copy(mode = "HOST", isStreaming = true, statusLog = "Broadcasting Offline Audio...")
        }

        scope.launch {
            val buf = ByteArray(512)
            while (isActive) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    controlSocket?.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length)
                    if (msg.startsWith("HELLO|")) {
                        val parts = msg.split("|")
                        val devName = parts.getOrElse(1) { "Listener" }
                        val btName = parts.getOrElse(2) { "Bluetooth Audio" }
                        val ip = pkt.address.hostAddress ?: continue
                        val existingVol = peers[ip]?.remoteVolume ?: 1.0f
                        peers[ip] = ConnectedPeer(ip, devName, btName, System.currentTimeMillis(), existingVol)
                        syncPeersToUi()
                    }
                } catch (_: Exception) { }
            }
        }

        scope.launch {
            val pcmBuffer = ByteArray(VSinkProtocol.BYTES_PER_FRAME)
            val packetBytes = ByteArray(VSinkProtocol.HEADER_SIZE + VSinkProtocol.BYTES_PER_FRAME)
            val headerBuf = ByteBuffer.wrap(packetBytes)
            val globalBcast = InetAddress.getByName("255.255.255.255")
            val p2pSubnetBcast = InetAddress.getByName("192.168.49.255")
            var seq = 0
            var silentFramesWithMusic = 0

            while (isActive) {
                val mode = audioManager.mode
                val inCall = mode == AudioManager.MODE_IN_CALL ||
                             mode == AudioManager.MODE_IN_COMMUNICATION ||
                             mode == AudioManager.MODE_RINGTONE

                if (inCall) {
                    if (!VSinkRepository.state.value.isCallPaused) {
                        VSinkRepository.update {
                            it.copy(isCallPaused = true, rmsAmplitude = 0f, statusLog = "Paused for Call Privacy")
                        }
                    }
                    delay(150)
                    continue
                } else if (VSinkRepository.state.value.isCallPaused) {
                    VSinkRepository.update {
                        it.copy(isCallPaused = false, statusLog = "Call ended. Resumed sharing.")
                    }
                }

                val read = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: -1
                if (read == VSinkProtocol.BYTES_PER_FRAME) {
                    var sum = 0.0
                    for (i in 0 until read step 2) {
                        val sample = ((pcmBuffer[i + 1].toInt() shl 8) or (pcmBuffer[i].toInt() and 0xFF)).toShort()
                        sum += sample * sample
                    }
                    val rms = (sqrt(sum / (read / 2)) / 32768.0).toFloat().coerceIn(0f, 1f)

                    // Detect if Spotify/Netflix is playing but Android blocks capture (zeroes PCM)
                    if (rms < 0.0001f && audioManager.isMusicActive) {
                        silentFramesWithMusic++
                        if (silentFramesWithMusic == 150) { // ~1.5 seconds of blocked audio
                            VSinkRepository.update {
                                it.copy(
                                    isCaptureBlocked = true,
                                    statusLog = "Protected App (Spotify) blocked capture! Tap 'Spotify Web' tab."
                                )
                            }
                        }
                    } else if (rms >= 0.0005f) {
                        silentFramesWithMusic = 0
                        if (VSinkRepository.state.value.isCaptureBlocked) {
                            VSinkRepository.update { it.copy(isCaptureBlocked = false) }
                        }
                    }

                    headerBuf.clear()
                    headerBuf.putInt(0x56534E4B)
                    headerBuf.putInt(seq++)
                    headerBuf.putLong(System.nanoTime())
                    System.arraycopy(pcmBuffer, 0, packetBytes, VSinkProtocol.HEADER_SIZE, read)

                    try { udpSocket?.send(DatagramPacket(packetBytes, packetBytes.size, p2pSubnetBcast, VSinkProtocol.AUDIO_PORT)) } catch (_: Exception) { }
                    try { udpSocket?.send(DatagramPacket(packetBytes, packetBytes.size, globalBcast, VSinkProtocol.AUDIO_PORT)) } catch (_: Exception) { }

                    peers.keys.forEach { peerIp ->
                        try {
                            udpSocket?.send(
                                DatagramPacket(packetBytes, packetBytes.size, InetAddress.getByName(peerIp), VSinkProtocol.AUDIO_PORT)
                            )
                        } catch (_: Exception) { }
                    }

                    if (seq % 15 == 0) {
                        syncPeersToUi()
                        VSinkRepository.update {
                            it.copy(rmsAmplitude = rms, packetsCount = seq.toLong())
                        }
                    }
                }
            }
        }
    }

    private fun syncPeersToUi() {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.lastSeenMs > 5000 }
        VSinkRepository.update { it.copy(connectedPeers = peers.values.toList()) }
    }

    override fun onDestroy() {
        scope.cancel()
        audioRecord?.stop()
        audioRecord?.release()
        mediaProjection?.stop()
        udpSocket?.close()
        controlSocket?.close()
        VSinkRepository.update {
            it.copy(mode = "IDLE", isStreaming = false, isCallPaused = false, isCaptureBlocked = false, rmsAmplitude = 0f, connectedPeers = emptyList(), statusLog = "Sharing stopped.")
        }
        super.onDestroy()
    }
}