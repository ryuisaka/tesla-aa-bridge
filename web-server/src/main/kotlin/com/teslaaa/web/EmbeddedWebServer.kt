package com.teslaaa.web

import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.media.StreamBroadcaster
import com.teslaaa.media.StreamMessage
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

data class WebServerBridgeState(
    val state: String = "IDLE",
    val aaConnected: Boolean = false,
)

class EmbeddedWebServer(
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val broadcaster: StreamBroadcaster,
    private val bridgeStateProvider: () -> WebServerBridgeState,
    private val bridgeStateFlow: StateFlow<WebServerBridgeState>? = null,
    private val onTouch: suspend (TouchInput) -> Unit,
    private val onKey: suspend (VirtualKey) -> Unit,
    private val onRequestKeyframe: suspend () -> Unit,
    private val defaultWidthProvider: () -> Int = { 1280 },
    private val defaultHeightProvider: () -> Int = { 720 },
    private val onClientEvent: (String) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(EmbeddedWebServer::class.java)
    private var server: EmbeddedServer<*, *>? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        if (server != null) return
        val engine = embeddedServer(CIO, host = host, port = port) {
            configureBridgeModule(
                broadcaster = broadcaster,
                bridgeStateProvider = bridgeStateProvider,
                bridgeStateFlow = bridgeStateFlow,
                onTouch = onTouch,
                onKey = onKey,
                onRequestKeyframe = onRequestKeyframe,
                defaultWidthProvider = defaultWidthProvider,
                defaultHeightProvider = defaultHeightProvider,
                onClientEvent = onClientEvent,
            )
        }
        engine.start(wait = false)
        server = engine
        isRunning = true
        logger.info("Embedded web server started at http://{}:{}", host, port)
    }

    fun stop() {
        val current = server ?: return
        server = null
        isRunning = false
        runCatching { current.stop(gracePeriodMillis = 300L, timeoutMillis = 1_500L) }
        logger.info("Embedded web server stopped")
    }

    companion object {
        const val DEFAULT_HOST = "0.0.0.0"
        const val DEFAULT_PORT = 8080
    }
}

fun Application.configureBridgeModule(
    broadcaster: StreamBroadcaster,
    bridgeStateProvider: () -> WebServerBridgeState,
    bridgeStateFlow: StateFlow<WebServerBridgeState>? = null,
    onTouch: suspend (TouchInput) -> Unit,
    onKey: suspend (VirtualKey) -> Unit,
    onRequestKeyframe: suspend () -> Unit,
    defaultWidthProvider: () -> Int = { 1280 },
    defaultHeightProvider: () -> Int = { 720 },
    onClientEvent: (String) -> Unit = {},
) {
    val logger = LoggerFactory.getLogger("TeslaAaWebModule")

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            logger.warn("HTTP error: {}", cause.message)
            call.respondText(
                text = """{"error":"internal_error"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.InternalServerError,
            )
        }
    }

    install(WebSockets) {
        pingPeriod = 15.seconds
        timeout = 30.seconds
        maxFrameSize = 4L * 1024L * 1024L
        masking = false
    }

    val indexHtml = loadStaticResource("web/index.html")
    val playerJs = loadStaticResource("web/player.js")
    val touchJs = loadStaticResource("web/touch.js")

    routing {
        get("/") {
            onClientEvent("HTTP GET / from ${call.request.local.remoteAddress}")
            call.response.header(HttpHeaders.CacheControl, "no-cache, no-store, must-revalidate")
            call.respondText(indexHtml, ContentType.Text.Html)
        }

        get("/player.js") {
            call.response.header(HttpHeaders.CacheControl, "no-cache, no-store, must-revalidate")
            call.respondText(playerJs, ContentType.Application.JavaScript)
        }

        get("/touch.js") {
            call.response.header(HttpHeaders.CacheControl, "no-cache, no-store, must-revalidate")
            call.respondText(touchJs, ContentType.Application.JavaScript)
        }

        get("/health") {
            val stats = broadcaster.stats.value
            val bs = bridgeStateProvider()
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondText(
                WsProtocol.encodeHealthJson(
                    aaConnected = bs.aaConnected,
                    fps = stats.fps,
                    clients = stats.clients,
                ),
                ContentType.Application.Json,
            )
        }

        webSocket("/ws") {
            onClientEvent("WS /ws from ${call.request.local.remoteAddress}")
            val sub = broadcaster.subscribe()
            val wsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val initialState = bridgeStateProvider()
            send(Frame.Text(WsProtocol.encodeStatusJson(initialState.state, initialState.aaConnected)))

            val statusJob = bridgeStateFlow?.let { flow ->
                wsScope.launch {
                    flow.collect { bs ->
                        runCatching {
                            send(Frame.Text(WsProtocol.encodeStatusJson(bs.state, bs.aaConnected)))
                        }
                    }
                }
            }

            val controlJob = wsScope.launch {
                for (msg in sub.controlChannel) {
                    when (msg) {
                        is StreamMessage.Config -> {
                            send(Frame.Text(WsProtocol.encodeConfigJson(msg.config)))
                        }
                        is StreamMessage.InitSegment -> {
                            send(Frame.Binary(true, WsProtocol.encodeInitSegment(msg.bytes)))
                        }
                        is StreamMessage.MediaFragment -> Unit
                    }
                }
            }

            val mediaJob = wsScope.launch {
                for (frag in sub.mediaChannel) {
                    send(Frame.Binary(true, WsProtocol.encodeMediaFragment(frag.bytes)))
                }
            }

            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Binary -> {
                            val cfg = broadcaster.currentConfig
                            val w = cfg?.width ?: defaultWidthProvider()
                            val h = cfg?.height ?: defaultHeightProvider()
                            val touch = WsProtocol.decodeTouchPacket(frame.readBytes(), w, h)
                            if (touch != null) {
                                onTouch(touch)
                            }
                        }

                        is Frame.Text -> {
                            when (val cmd = WsProtocol.parseControlJson(frame.readText())) {
                                ClientControlCommand.RequestKeyframe -> onRequestKeyframe()
                                is ClientControlCommand.KeyPress -> onKey(cmd.key)
                                is ClientControlCommand.ClientLog -> onClientEvent("JS: ${cmd.message}")
                                null -> Unit
                            }
                        }

                        else -> Unit
                    }
                }
            } catch (_: CancellationException) {
                // Normal disconnect.
            } catch (e: Exception) {
                logger.debug("WebSocket session ended: {}", e.message)
            } finally {
                statusJob?.cancel()
                controlJob.cancel()
                mediaJob.cancel()
                wsScope.cancel()
                sub.close()
            }
        }
    }
}

private fun loadStaticResource(path: String): String {
    val stream = EmbeddedWebServer::class.java.classLoader.getResourceAsStream(path)
        ?: error("Missing classpath resource: $path")
    return stream.bufferedReader().use { it.readText() }
}
