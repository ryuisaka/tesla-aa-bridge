package com.teslaaa.app.service

import com.teslaaa.aap.model.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class BridgeRuntimeSnapshot(
    val bridgeRunning: Boolean = false,
    val vpnActive: Boolean = false,
    val vpnAddress: String = LocalAddressVpnService.LOCAL_ADDRESS,
    val webServerActive: Boolean = false,
    val webPort: Int = 8080,
    val aaState: SessionState = SessionState.IDLE,
    val aaDetail: String = "Stopped",
    val aaLastError: String? = null,
    val phoneName: String? = null,
    val clients: Int = 0,
    val fps: Double = 0.0,
    val droppedFrames: Long = 0L,
    val framesReceived: Long = 0L,
    val codec: String? = null,
    val eventLog: List<String> = emptyList(),
    val netLog: List<String> = emptyList(),
)

object BridgeRuntimeState {
    private val _state = MutableStateFlow(BridgeRuntimeSnapshot())
    val state: StateFlow<BridgeRuntimeSnapshot> = _state.asStateFlow()

    fun update(transform: (BridgeRuntimeSnapshot) -> BridgeRuntimeSnapshot) {
        _state.update(transform)
    }

    fun setVpnActive(active: Boolean) {
        _state.update { it.copy(vpnActive = active) }
    }

    fun appendNetLog(line: String) {
        _state.update { snap ->
            val updated = (snap.netLog + line).takeLast(12)
            snap.copy(netLog = updated)
        }
    }
}
