package com.vsink.app.service
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import androidx.core.app.NotificationCompat
import com.vsink.app.model.*
import kotlinx.coroutines.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.PriorityBlockingQueue
import kotlin.math.sqrt
class VSinkReceiverService : Service() {
    private data class AudioFrame(val seq: Int, val pcm: ByteArray) : Comparable<AudioFrame> { override fun compareTo(other: AudioFrame) = this.seq.compareTo(other.seq) }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var udpSocket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    private val jitterQueue = PriorityBlockingQueue<AudioFrame>()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        val ch = NotificationChannel("vsink_rx", "V-SINK Receiver", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val notif = NotificationCompat.Builder(this, "vsink_rx").setContentTitle("V-SINK Listener Active").setContentText("Playing synchronized audio").setSmallIcon(android.R.drawable.ic_lock_silent_mode_off).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(102, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(102, notif)
        startReceiving()
        return START_NOT_STICKY
    }
    private fun startReceiving() {
        val minBuf = AudioTrack.getMinBufferSize(VSinkProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(VSinkProtocol.BYTES_PER_FRAME * 4)
        audioTrack = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(VSinkProtocol.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).setBufferSizeInBytes(minBuf).setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
        audioTrack?.play()
        udpSocket = DatagramSocket(VSinkProtocol.AUDIO_PORT).apply { broadcast = true }
        VSinkRepository.update { it.copy(mode = "RECEIVER", isStreaming = true, statusLog = "Listening for Host...") }
        scope.launch {
            val cs = DatagramSocket().apply { broadcast = true }; val bcast = InetAddress.getByName("255.255.255.255")
            while (isActive) {
                try { val payload = "HELLO|${Build.MODEL}|${VSinkRepository.state.value.activeBtOutput}".toByteArray(); cs.send(DatagramPacket(payload, payload.size, bcast, VSinkProtocol.CONTROL_PORT)) } catch (_: Exception) {}
                delay(1500)
            }
            cs.close()
        }
        scope.launch {
            val rxBuf = ByteArray(VSinkProtocol.HEADER_SIZE + VSinkProtocol.BYTES_PER_FRAME); var rxCount = 0L
            while (isActive) {
                try {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size); udpSocket?.receive(pkt)
                    if (pkt.length == rxBuf.size) {
                        val bb = ByteBuffer.wrap(rxBuf)
                        if (bb.int == 0x56534E4B) {
                            val seq = bb.int; val pcm = ByteArray(VSinkProtocol.BYTES_PER_FRAME); System.arraycopy(rxBuf, VSinkProtocol.HEADER_SIZE, pcm, 0, pcm.size)
                            if (jitterQueue.size < 100) jitterQueue.offer(AudioFrame(seq, pcm))
                            if (++rxCount % 15 == 0L) VSinkRepository.update { it.copy(packetsCount = rxCount, statusLog = "Receiving Live Audio") }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        scope.launch {
            while (isActive) {
                val target = (VSinkRepository.state.value.syncDelayMs / 10).coerceIn(2, 60)
                if (jitterQueue.size >= target) {
                    val frame = jitterQueue.poll() ?: continue
                    audioTrack?.setVolume(VSinkRepository.state.value.listenerVolume)
                    audioTrack?.write(frame.pcm, 0, frame.pcm.size)
                    var sum = 0.0
                    for (i in frame.pcm.indices step 2) { val s = ((frame.pcm[i + 1].toInt() shl 8) or (frame.pcm[i].toInt() and 0xFF)).toShort(); sum += s * s }
                    val rms = (sqrt(sum / (frame.pcm.size / 2)) / 32768.0).toFloat().coerceIn(0f, 1f)
                    VSinkRepository.update { it.copy(rmsAmplitude = rms) }
                } else delay(5)
            }
        }
    }
    override fun onDestroy() { scope.cancel(); audioTrack?.stop(); audioTrack?.release(); udpSocket?.close(); jitterQueue.clear(); VSinkRepository.update { it.copy(mode = "IDLE", isStreaming = false, rmsAmplitude = 0f, statusLog = "Disconnected.") }; super.onDestroy() }
}