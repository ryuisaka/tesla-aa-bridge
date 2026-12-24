package com.teslaaa.aap.model

enum class SessionState {
    IDLE,
    TCP_CONNECTING,
    VERSION_EXCHANGE,
    TLS_HANDSHAKE,
    SERVICE_DISCOVERY,
    CHANNEL_OPENING,
    STREAMING,
    RETRY_WAIT,
}

data class AapSessionStatus(
    val state: SessionState = SessionState.IDLE,
    val detail: String = "",
    val lastError: String? = null,
    val protocolVersion: String? = null,
    val videoSessionId: Int? = null,
    val phoneName: String? = null,
    val framesReceived: Long = 0L,
    val eventLog: List<String> = emptyList(),
) {
    val isConnected: Boolean
        get() = state == SessionState.STREAMING ||
            state == SessionState.CHANNEL_OPENING ||
            state == SessionState.SERVICE_DISCOVERY
}
