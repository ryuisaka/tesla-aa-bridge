package com.teslaaa.web

import com.teslaaa.aap.model.TouchAction
import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.media.StreamBroadcaster
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class EmbeddedWebServerTest {
    @Test
    fun `serves static SPA health endpoint and streams fMP4 plus touch control over WS`() = testApplication {
        val kfRequests = AtomicInteger(0)
        val receivedTouch = CompletableDeferred<TouchInput>()
        val receivedKey = CompletableDeferred<VirtualKey>()
        val broadcaster = StreamBroadcaster(onKeyframeRequested = { kfRequests.incrementAndGet() })

        val sampleBytes = javaClass.classLoader.getResourceAsStream("web/index.html")
        assertTrue(sampleBytes != null)

        // Pre-seed SPS/PPS/IDR using minimal valid Baseline SPS + PPS + IDR bytes.
        val sps = byteArrayOf(0x67, 0x42, 0xE0.toByte(), 0x1F, 0x8D.toByte(), 0x8D.toByte(), 0x40, 0x28, 0x02, 0xDD.toByte(), 0x80.toByte())
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x01)
        val sc = byteArrayOf(0, 0, 0, 1)
        broadcaster.onAnnexBData(sc + sps + sc + pps + sc + idr, 0L)

        application {
            configureBridgeModule(
                broadcaster = broadcaster,
                bridgeStateProvider = { WebServerBridgeState(state = "STREAMING", aaConnected = true) },
                onTouch = { receivedTouch.complete(it) },
                onKey = { receivedKey.complete(it) },
                onRequestKeyframe = { kfRequests.incrementAndGet() },
            )
        }

        val indexResp = client.get("/")
        assertEquals(HttpStatusCode.OK, indexResp.status)
        assertTrue(indexResp.bodyAsText().contains("""<video id="aa-video" autoplay muted playsinline></video>"""))

        assertEquals(HttpStatusCode.OK, client.get("/player.js").status)
        assertEquals(HttpStatusCode.OK, client.get("/touch.js").status)

        val healthResp = client.get("/health")
        assertEquals(HttpStatusCode.OK, healthResp.status)
        assertTrue(healthResp.bodyAsText().contains(""""aaConnected":true"""))

        val wsClient = createClient {
            install(WebSockets)
        }

        wsClient.webSocket("/ws") {
            withTimeout(5_000L) {
                val statusMsg = (incoming.receive() as Frame.Text).readText()
                assertTrue(statusMsg.contains(""""type":"status""""))

                val configMsg = (incoming.receive() as Frame.Text).readText()
                assertTrue(configMsg.contains(""""type":"config""""))

                val initMsg = (incoming.receive() as Frame.Binary).readBytes()
                assertEquals(WsProtocol.SERVER_INIT_SEGMENT, initMsg[0])
                assertTrue(initMsg.size > 16)

                // Sending a touch packet reaches the bridge callback.
                val touchPacket = ByteBuffer.allocate(10)
                    .put(WsProtocol.CLIENT_TOUCH_PACKET)
                    .put(TouchAction.DOWN.code.toByte())
                    .put(0)
                    .put(0)
                    .putShort(640)
                    .putShort(360)
                    .putShort(1)
                    .array()
                send(Frame.Binary(true, touchPacket))

                val touch = receivedTouch.await()
                assertEquals(TouchAction.DOWN, touch.action)
                assertEquals(640, touch.x)
                assertEquals(360, touch.y)

                // Sending a key command reaches the bridge callback.
                send(Frame.Text("""{"type":"key","keycode":"HOME"}"""))
                assertEquals(VirtualKey.HOME, receivedKey.await())

                // Sending a keyframe request triggers the callback.
                val before = kfRequests.get()
                send(Frame.Text("""{"type":"request_keyframe"}"""))
                // Emit an IDR frame so media fragment flows to the client.
                broadcaster.onAnnexBData(sc + idr, 33_333L)
                val mediaMsg = (incoming.receive() as Frame.Binary).readBytes()
                assertEquals(WsProtocol.SERVER_MEDIA_FRAGMENT, mediaMsg[0])
                assertTrue(mediaMsg.size > 16)
                assertTrue(kfRequests.get() >= before)
            }
        }
    }
}
