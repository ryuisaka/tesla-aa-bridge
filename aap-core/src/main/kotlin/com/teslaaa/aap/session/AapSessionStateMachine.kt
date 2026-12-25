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
    private val onLogEvent: (String) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(AapSessionStateMachine::class.java)

    private val _status = MutableStateFlow(AapSessionStatus())
    val status: StateFlow<AapSessionStatus> = _status.asStateFlow()

    private val writeMutex = Mutex()
    private val framesReceived = AtomicLong(0L)
    private val lastActivityMs = AtomicLong(0L)
    private val logLock = Any()
    private val recentLogs = ArrayDeque<String>()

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
        appendLog("Bridge session loop started")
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
        appendLog("Bridge stopped")
        _status.value = _status.value.copy(state = SessionState.IDLE, detail = "Stopped")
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
                appendLog("TCP connected")

                val tls = AapTlsEngine(
                    sslContext = sslContextProvider(),
                    useClientMode = true,
                )
                activeTls = tls

                val sender = object : MessageSender {
                    override suspend fun send(message: AapMessage) {
                        val currentTransport = activeTransport ?: throw IllegalStateException("Transport closed")
                        traceFrame("TX", message)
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
                        if (count == 1L) {
                            appendLog("First H.264 frame (${annexB.size}B)")
                        }
                        onVideoFrame(annexB, timestampUs)
                        if (count == 1L || count % 30L == 0L) {
                            _status.value = _status.value.copy(framesReceived = count)
                        }
                    },
                    onSessionStarted = { sid ->
                        appendLog("VIDEO_START session=$sid")
                        _status.value = _status.value.copy(videoSessionId = sid)
                    },
                    onVideoFocusActivated = {
                        appendLog("VIDEO_FOCUS PROJECTED -> STREAMING")
                        _status.value = _status.value.copy(
                            state = SessionState.STREAMING,
                            detail = "Streaming H.264",
                            lastError = null,
                        )
                    },
                )
                val inputChannel = InputSourceChannel(sender = sender)
                val audioChannels = mapOf(
                    com.teslaaa.aap.channel.AapChannels.SYSTEM_AUDIO to
                        com.teslaaa.aap.channel.DummyAudioSinkChannel(com.teslaaa.aap.channel.AapChannels.SYSTEM_AUDIO, sender),
                    com.teslaaa.aap.channel.AapChannels.SPEECH_AUDIO to
                        com.teslaaa.aap.channel.DummyAudioSinkChannel(com.teslaaa.aap.channel.AapChannels.SPEECH_AUDIO, sender),
                    com.teslaaa.aap.channel.AapChannels.MEDIA_AUDIO to
                        com.teslaaa.aap.channel.DummyAudioSinkChannel(com.teslaaa.aap.channel.AapChannels.MEDIA_AUDIO, sender),
                )
                val micChannel = com.teslaaa.aap.channel.DummyMicChannel(
                    channelId = com.teslaaa.aap.channel.AapChannels.MIC,
                    sender = sender,
                )

                activeSensorChannel = sensorChannel
                activeVideoChannel = videoChannel
                activeInputChannel = inputChannel

                val openedChannels = HashSet<Int>()
                var shutdownReason: String? = null

                val router = ChannelRouter(
                    controlChannel = controlChannel,
                    sensorChannel = sensorChannel,
                    videoChannel = videoChannel,
                    inputChannel = inputChannel,
                    audioChannels = audioChannels,
                    micChannel = micChannel,
                    onVersionResponse = { ver ->
                        appendLog("VERSION_RESP ${ver.major}.${ver.minor} status=0x${ver.status.toString(16)}")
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
                            appendLog("TLS 1.2 complete -> AUTH_COMPLETE")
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
                    onShutdownRequested = { reason ->
                        shutdownReason = reason
                    },
                    onEvent = { ev -> appendLog(ev) },
                )

                val reassembler = AapFrameCodec.Reassembler(
                    decrypt = { cipher -> tls.decrypt(cipher) },
                )

                updateState(SessionState.VERSION_EXCHANGE, "Negotiating protocol version...")
                controlChannel.sendVersionRequest(major = 1, minor = 6)

                pingJob = kotlinx.coroutines.coroutineScope {
                    val pinger = launch {
                        while (isActive && running && shutdownReason == null) {
                            delay(pingIntervalMs)
                            if (_status.value.state == SessionState.STREAMING ||
                                _status.value.state == SessionState.CHANNEL_OPENING
                            ) {
                                val idle = System.currentTimeMillis() - lastActivityMs.get()
                                if (idle > pingTimeoutMs) {
                                    logger.warn("AA ping timeout after {}ms", idle)
                                    appendLog("PING timeout (${idle}ms)")
                                    runCatching { transport.close() }
                                    break
                                }
                                runCatching { controlChannel.sendPingRequest(System.currentTimeMillis()) }
                            }
                        }
                    }

                    try {
                        while (isActive && running && shutdownReason == null) {
                            val msg = reassembler.readNextMessage(transport.inputStream) ?: break
                            lastActivityMs.set(System.currentTimeMillis())
                            traceFrame("RX", msg)
                            router.route(msg)
                        }
                    } finally {
                        pinger.cancel()
                    }
                    pinger
                }

                if (running) {
                    val reason = if (shutdownReason != null) {
                        "AA ShutdownRequest ($shutdownReason)"
                    } else {
                        "Connection closed by Android Auto (EOF at ${_status.value.state})"
                    }
                    appendLog("DISCONNECT: $reason")
                    updateError(SessionState.RETRY_WAIT, reason)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConnectException) {
                if (running) {
                    val msg = "AA 헤드유닛 서버를 시작해 주세요 (127.0.0.1:5277 연결 대기 중)"
                    updateError(SessionState.RETRY_WAIT, msg)
                }
            } catch (e: Exception) {
                if (running) {
                    val errText = "${e.javaClass.simpleName}: ${e.message ?: "Session error"}"
                    logger.warn("AAP session error: {}", errText)
                    appendLog("ERROR: $errText")
                    updateError(SessionState.RETRY_WAIT, errText)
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

    private var traceCount = 0

    private fun traceFrame(dir: String, m: AapMessage) {
        if (m.channelId == com.teslaaa.aap.channel.AapChannels.VIDEO && traceCount > 40) return
        traceCount++
        val id = if (m.payload.size >= 2) "0x" + m.messageId.toString(16) else "?"
        appendLog("$dir ch=${m.channelId} id=$id len=${m.payload.size} enc=${m.isEncrypted} ctl=${m.isControl}")
    }

    private fun updateState(state: SessionState, detail: String) {
        _status.value = _status.value.copy(
            state = state,
            detail = detail,
        )
    }

    private fun updateError(state: SessionState, error: String) {
        _status.value = _status.value.copy(
            state = state,
            detail = error,
            lastError = error,
        )
    }

    private fun appendLog(message: String) {
        val nowMs = System.currentTimeMillis()
        val sec = (nowMs / 1000L) % 86_400L
        val h = (sec / 3600L).toInt()
        val m = ((sec % 3600L) / 60L).toInt()
        val s = (sec % 60L).toInt()
        val ms = (nowMs % 1000L).toInt()
        val entry = "%02d:%02d:%02d.%03d %s".format(h, m, s, ms, message)
        val snapshot = synchronized(logLock) {
            if (recentLogs.size >= MAX_LOG_LINES) {
                recentLogs.removeFirst()
            }
            recentLogs.addLast(entry)
            recentLogs.toList()
        }
        onLogEvent(entry)
        _status.value = _status.value.copy(eventLog = snapshot)
    }

    companion object {
        private const val MAX_LOG_LINES = 30
    }
}
