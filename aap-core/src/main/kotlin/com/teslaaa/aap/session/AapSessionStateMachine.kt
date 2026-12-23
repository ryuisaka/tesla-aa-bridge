package com.teslaaa.aap.session

import com.teslaaa.aap.channel.ControlChannel
import com.teslaaa.aap.channel.InputSourceChannel
import com.teslaaa.aap.channel.MessageSender
import com.teslaaa.aap.channel.SensorChannel
import com.teslaaa.aap.channel.VideoSinkChannel
import com.teslaaa.aap.crypto.AapTlsEngine
import com.teslaaa.aap.model.AapSessionStatus
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.SessionState
import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.aap.transport.AapFrameCodec
import com.teslaaa.aap.transport.AapMessage
import com.teslaaa.aap.transport.AapTransport
import com.teslaaa.aap.transport.TcpAapTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext

class AapSessionStateMachine(
    private val sslContextProvider: () -> SSLContext,
    private val videoConfigProvider: () -> BridgeVideoConfig,
    private val isNightModeProvider: () -> Boolean = { false },
    private val onVideoFrame: (h264AnnexB: ByteArray, timestampUs: Long) -> Unit,
    private val transportFactory: () -> AapTransport = { TcpAapTransport.connect() },
    private val retryBackoffMs: Long = 2_000L,
    private val pingIntervalMs: Long = 5_000L,
    private val pingTimeoutMs: Long = 15_000L,
) {
    private val logger = LoggerFactory.getLogger(AapSessionStateMachine::class.java)

    private val _status = MutableStateFlow(AapSessionStatus())
    val status: StateFlow<AapSessionStatus> = _status.asStateFlow()

    private val writeMutex = Mutex()
    private val framesReceived = AtomicLong(0L)
    private val lastActivityMs = AtomicLong(0L)

    @Volatile
    private var running = false

    @Volatile
    private var activeTransport: AapTransport? = null

    @Volatile
    private var activeTls: AapTlsEngine? = null

    @Volatile
    private var activeSensorChannel: SensorChannel? = null

    @Volatile
    private var activeVideoChannel: VideoSinkChannel? = null

    @Volatile
    private var activeInputChannel: InputSourceChannel? = null

    private var sessionJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (running) return
        running = true
        sessionJob = scope.launch(Dispatchers.IO) {
            runLoop()
        }
    }

    suspend fun stop() {
        running = false
        val transport = activeTransport
        activeTransport = null
        activeTls = null
        activeSensorChannel = null
        activeVideoChannel = null
        activeInputChannel?.clearPointers()
        activeInputChannel = null
        runCatching { transport?.close() }
        sessionJob?.cancel()
        sessionJob?.join()
        sessionJob = null
        _status.value = AapSessionStatus(state = SessionState.IDLE, detail = "Stopped")
    }

    suspend fun sendTouch(input: TouchInput) {
        val channel = activeInputChannel ?: return
        runCatching { channel.sendTouch(input) }
            .onFailure { logger.debug("Touch send ignored: {}", it.message) }
    }

    suspend fun sendVirtualKey(key: VirtualKey) {
        val channel = activeInputChannel ?: return
        runCatching { channel.sendVirtualKey(key) }
            .onFailure { logger.debug("Key send ignored: {}", it.message) }
    }

    suspend fun requestKeyframe(force: Boolean = false): Boolean {
        val channel = activeVideoChannel ?: return false
        return runCatching { channel.requestKeyframe(force) }
            .onFailure { logger.debug("Keyframe request ignored: {}", it.message) }
            .getOrDefault(false)
    }

    suspend fun updateNightMode(isNight: Boolean) {
        val channel = activeSensorChannel ?: return
        runCatching { channel.updateNightMode(isNight) }
            .onFailure { logger.debug("Night mode update ignored: {}", it.message) }
    }

    private suspend fun runLoop() {
        while (running) {
            var pingJob: Job? = null
            var transport: AapTransport? = null
            try {
                updateState(SessionState.TCP_CONNECTING, "Connecting to Android Auto (127.0.0.1:5277)...")
                transport = transportFactory()
                activeTransport = transport
                framesReceived.set(0L)
                lastActivityMs.set(System.currentTimeMillis())

                val tls = AapTlsEngine(
                    sslContext = sslContextProvider(),
                    useClientMode = true,
                )
                activeTls = tls

                val sender = object : MessageSender {
                    override suspend fun send(message: AapMessage) {
                        val currentTransport = activeTransport ?: throw IllegalStateException("Transport closed")
                        writeMutex.withLock {
                            withContext(Dispatchers.IO) {
                                AapFrameCodec.writeMessage(
                                    output = currentTransport.outputStream,
                                    message = message,
                                    encrypt = { plain -> tls.encrypt(plain) },
                                )
                            }
                        }
                    }
                }

                val controlChannel = ControlChannel(
                    sender = sender,
                    videoConfigProvider = videoConfigProvider,
                )
                val sensorChannel = SensorChannel(
                    sender = sender,
                    initialNightModeProvider = isNightModeProvider,
                )
                val videoChannel = VideoSinkChannel(
                    sender = sender,
                    onVideoFrame = { annexB, timestampUs ->
                        val count = framesReceived.incrementAndGet()
                        onVideoFrame(annexB, timestampUs)
                        if (count == 1L || count % 30L == 0L) {
                            _status.value = _status.value.copy(framesReceived = count)
                        }
                    },
                    onSessionStarted = { sid ->
                        _status.value = _status.value.copy(videoSessionId = sid)
                    },
                    onVideoFocusActivated = {
                        updateState(SessionState.STREAMING, "Streaming H.264")
                    },
                )
                val inputChannel = InputSourceChannel(sender = sender)

                activeSensorChannel = sensorChannel
                activeVideoChannel = videoChannel
                activeInputChannel = inputChannel

                val openedChannels = HashSet<Int>()
                var shutdownReceived = false

                val router = ChannelRouter(
                    controlChannel = controlChannel,
                    sensorChannel = sensorChannel,
                    videoChannel = videoChannel,
                    inputChannel = inputChannel,
                    onVersionResponse = { ver ->
                        if (!ver.isMatch) {
                            throw IllegalStateException("Version mismatch: ${ver.major}.${ver.minor} status=${ver.status}")
                        }
                        _status.value = _status.value.copy(
                            protocolVersion = "${ver.major}.${ver.minor}",
                            state = SessionState.TLS_HANDSHAKE,
                            detail = "TLS 1.2 handshake...",
                        )
                        val clientHello = tls.beginHandshake()
                        controlChannel.sendSslHandshake(clientHello)
                    },
                    onSslHandshake = { incoming ->
                        val outgoing = tls.processHandshake(incoming)
                        if (outgoing.isNotEmpty()) {
                            controlChannel.sendSslHandshake(outgoing)
                        }
                        if (tls.isHandshakeComplete) {
                            controlChannel.sendAuthComplete(status = 0)
                            updateState(SessionState.SERVICE_DISCOVERY, "Authenticated, awaiting SDP...")
                        }
                    },
                    onServiceDiscoveryRequest = { phoneName ->
                        _status.value = _status.value.copy(
                            phoneName = phoneName,
                            state = SessionState.CHANNEL_OPENING,
                            detail = "Opening channels...",
                        )
                    },
                    onChannelOpened = { channelId ->
                        openedChannels.add(channelId)
                        logger.info("Opened channel {} (total={})", channelId, openedChannels.size)
                    },
                    onPongReceived = {
                        lastActivityMs.set(System.currentTimeMillis())
                    },
                    onShutdownRequested = {
                        shutdownReceived = true
                    },
                )

                val reassembler = AapFrameCodec.Reassembler(
                    decrypt = { cipher -> tls.decrypt(cipher) },
                )

                updateState(SessionState.VERSION_EXCHANGE, "Negotiating protocol version...")
                controlChannel.sendVersionRequest(major = 1, minor = 6)

                pingJob = kotlinx.coroutines.coroutineScope {
                    val pinger = launch {
                        while (isActive && running && !shutdownReceived) {
                            delay(pingIntervalMs)
                            if (_status.value.state == SessionState.STREAMING ||
                                _status.value.state == SessionState.CHANNEL_OPENING
                            ) {
                                val idle = System.currentTimeMillis() - lastActivityMs.get()
                                if (idle > pingTimeoutMs) {
                                    logger.warn("AA ping timeout after {}ms", idle)
                                    runCatching { transport.close() }
                                    break
                                }
                                runCatching { controlChannel.sendPingRequest(System.currentTimeMillis()) }
                            }
                        }
                    }

                    try {
                        while (isActive && running && !shutdownReceived) {
                            val msg = reassembler.readNextMessage(transport.inputStream) ?: break
                            lastActivityMs.set(System.currentTimeMillis())
                            router.route(msg)
                        }
                    } finally {
                        pinger.cancel()
                    }
                    pinger
                }

                if (running) {
                    val reason = if (shutdownReceived) {
                        "Android Auto requested shutdown"
                    } else {
                        "Connection closed by Android Auto"
                    }
                    updateState(SessionState.RETRY_WAIT, reason)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConnectException) {
                if (running) {
                    updateState(
                        SessionState.RETRY_WAIT,
                        "AA 헤드유닛 서버를 시작해 주세요 (127.0.0.1:5277 연결 대기 중)",
                    )
                }
            } catch (e: Exception) {
                if (running) {
                    logger.warn("AAP session error: {}", e.message)
                    updateState(SessionState.RETRY_WAIT, e.message ?: "Session error")
                }
            } finally {
                pingJob?.cancel()
                activeTransport = null
                activeTls = null
                activeSensorChannel = null
                activeVideoChannel = null
                activeInputChannel?.clearPointers()
                activeInputChannel = null
                runCatching { transport?.close() }
            }

            if (running) {
                delay(retryBackoffMs)
            }
        }
    }

    private fun updateState(state: SessionState, detail: String) {
        _status.value = _status.value.copy(
            state = state,
            detail = detail,
        )
    }
}
