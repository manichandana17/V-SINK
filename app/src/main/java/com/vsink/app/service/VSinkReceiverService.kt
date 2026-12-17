package com.vsink.app.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.vsink.app.model.VSinkProtocol
import com.vsink.app.model.VSinkRepository
import com.vsink.app.p2p.NetworkBinder
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.PriorityBlockingQueue
import kotlin.math.sqrt

class VSinkReceiverService : Service() {

    private data class AudioFrame(val seq: Int, val pcm: ByteArray) : Comparable<AudioFrame> {
        override fun compareTo(other: AudioFrame): Int = this.seq.compareTo(other.seq)
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var udpSocket: DatagramSocket? = null
    private var ctrlSocket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    private val jitterQueue = PriorityBlockingQueue<AudioFrame>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val channelId = "vsink_rx"
        val channel = NotificationChannel(channelId, "V-SINK Receiver", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("V-SINK Offline Listener Active")
            .setContentText("Playing synchronized audio to Bluetooth earbuds")
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(102, notification)
        }

        startReceiving()
        return START_NOT_STICKY
    }

    private fun startReceiving() {
        val minBuf = AudioTrack.getMinBufferSize(
            VSinkProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VSinkProtocol.BYTES_PER_FRAME * 4)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(VSinkProtocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack?.play()
        udpSocket = DatagramSocket(VSinkProtocol.AUDIO_PORT).apply { broadcast = true }
        ctrlSocket = DatagramSocket(VSinkProtocol.CONTROL_PORT).apply { broadcast = true }
        NetworkBinder.forceBindProcessAndSocket(this, udpSocket)
        NetworkBinder.forceBindProcessAndSocket(this, ctrlSocket)

        VSinkRepository.update {
            it.copy(mode = "RECEIVER", isStreaming = true, statusLog = "Listening on Offline Wi-Fi/P2P...")
        }

        // Send periodic HELLO & listen for Host VOL / KICK commands
        scope.launch {
            val bcast = InetAddress.getByName("255.255.255.255")
            val p2pOwner = InetAddress.getByName("192.168.49.1")
            while (isActive) {
                try {
                    val btName = VSinkRepository.state.value.activeBtOutput
                    val payload = "HELLO|${Build.MODEL}|$btName".toByteArray()
                    ctrlSocket?.send(DatagramPacket(payload, payload.size, p2pOwner, VSinkProtocol.CONTROL_PORT))
                    ctrlSocket?.send(DatagramPacket(payload, payload.size, bcast, VSinkProtocol.CONTROL_PORT))
                } catch (_: Exception) { }
                delay(1500)
            }
        }

        scope.launch {
            val cmdBuf = ByteArray(256)
            while (isActive) {
                try {
                    val pkt = DatagramPacket(cmdBuf, cmdBuf.size)
                    ctrlSocket?.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length)
                    if (msg.startsWith("VOL|")) {
                        val v = msg.substringAfter("VOL|").toFloatOrNull()?.coerceIn(0f, 1f)
                        if (v != null) VSinkRepository.update { it.copy(listenerVolume = v) }
                    } else if (msg == "KICK") {
                        VSinkRepository.update { it.copy(statusLog = "Removed by Master Host") }
                        stopSelf()
                    }
                } catch (_: Exception) { }
            }
        }

        scope.launch {
            val rxBuf = ByteArray(VSinkProtocol.HEADER_SIZE + VSinkProtocol.BYTES_PER_FRAME)
            var rxCount = 0L
            while (isActive) {
                try {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    udpSocket?.receive(pkt)
                    if (pkt.length == rxBuf.size) {
                        val bb = ByteBuffer.wrap(rxBuf)
                        if (bb.int == 0x56534E4B) {
                            val seq = bb.int
                            val pcm = ByteArray(VSinkProtocol.BYTES_PER_FRAME)
                            System.arraycopy(rxBuf, VSinkProtocol.HEADER_SIZE, pcm, 0, pcm.size)
                            if (jitterQueue.size < 100) {
                                jitterQueue.offer(AudioFrame(seq, pcm))
                            }
                            rxCount++
                            if (rxCount % 15 == 0L) {
                                VSinkRepository.update {
                                    it.copy(packetsCount = rxCount, statusLog = "Receiving Offline Live Audio")
                                }
                            }
                        }
                    }
                } catch (_: Exception) { }
            }
        }

        scope.launch {
            while (isActive) {
                val targetFrames = (VSinkRepository.state.value.syncDelayMs / 10).coerceIn(2, 60)
                if (jitterQueue.size >= targetFrames) {
                    val frame = jitterQueue.poll() ?: continue
                    audioTrack?.setVolume(VSinkRepository.state.value.listenerVolume)
                    audioTrack?.write(frame.pcm, 0, frame.pcm.size)

                    var sum = 0.0
                    for (i in frame.pcm.indices step 2) {
                        val s = ((frame.pcm[i + 1].toInt() shl 8) or (frame.pcm[i].toInt() and 0xFF)).toShort()
                        sum += s * s
                    }
                    val rms = (sqrt(sum / (frame.pcm.size / 2)) / 32768.0).toFloat().coerceIn(0f, 1f)
                    VSinkRepository.update { it.copy(rmsAmplitude = rms) }
                } else {
                    delay(5)
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        audioTrack?.stop()
        audioTrack?.release()
        udpSocket?.close()
        ctrlSocket?.close()
        jitterQueue.clear()
        VSinkRepository.update {
            it.copy(mode = "IDLE", isStreaming = false, rmsAmplitude = 0f, statusLog = "Disconnected.")
        }
        super.onDestroy()
    }
}