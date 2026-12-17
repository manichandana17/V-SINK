package com.vsink.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object VSinkProtocol {
    const val AUDIO_PORT = 50005
    const val CONTROL_PORT = 50006
    const val SAMPLE_RATE = 48000
    const val FRAME_SAMPLES = 480
    const val BYTES_PER_FRAME = FRAME_SAMPLES * 2
    const val HEADER_SIZE = 16
}

data class ConnectedPeer(
    val ip: String,
    val deviceName: String,
    val btDeviceName: String,
    val lastSeenMs: Long,
    val remoteVolume: Float = 1.0f
)

data class P2pDiscoveredDevice(
    val name: String,
    val macAddress: String,
    val status: String
)

data class VSinkUiState(
    val mode: String = "IDLE",
    val isStreaming: Boolean = false,
    val isCallPaused: Boolean = false,
    val isCaptureBlocked: Boolean = false,
    val showSpotifyTab: Boolean = false,
    val localIp: String = "0.0.0.0",
    val activeBtOutput: String = "Phone Speaker",
    val p2pStatus: String = "P2P Idle (Offline Ready)",
    val p2pGroupOwnerIp: String = "",
    val wifiBound: Boolean = false,
    val discoveredP2pDevices: List<P2pDiscoveredDevice> = emptyList(),
    val rmsAmplitude: Float = 0f,
    val syncDelayMs: Int = 110,
    val listenerVolume: Float = 1.0f,
    val packetsCount: Long = 0L,
    val connectedPeers: List<ConnectedPeer> = emptyList(),
    val statusLog: String = "Offline Ready. Create P2P Group or Scan Peers."
)

object VSinkRepository {
    private val _state = MutableStateFlow(VSinkUiState())
    val state: StateFlow<VSinkUiState> = _state

    fun update(block: (VSinkUiState) -> VSinkUiState) {
        _state.value = block(_state.value)
    }
}