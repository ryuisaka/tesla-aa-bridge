package com.teslaaa.web

import com.teslaaa.aap.model.TouchAction
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.media.StreamConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class WsProtocolTest {
    @Test
    fun `decodes valid 10-byte touch packet and clamps coordinates`() {
        val bytes = ByteBuffer.allocate(10)
            .put(WsProtocol.CLIENT_TOUCH_PACKET)
            .put(1) // MOVE
            .put(3) // pointerId
            .put(0) // reserved
            .putShort(2000) // out of bounds X -> clamps to 1279
            .putShort(360)
            .putShort(42)
            .array()

        val touch = WsProtocol.decodeTouchPacket(bytes, maxWidth = 1280, maxHeight = 720)
        assertNotNull(touch)
        assertEquals(TouchAction.MOVE, touch!!.action)
        assertEquals(3, touch.pointerId)
        assertEquals(1279, touch.x)
        assertEquals(360, touch.y)
        assertEquals(42, touch.sequence)
    }

    @Test
    fun `rejects malformed touch packets`() {
        assertNull(WsProtocol.decodeTouchPacket(byteArrayOf(0x10, 0, 0), 1280, 720))
        assertNull(WsProtocol.decodeTouchPacket(ByteArray(10) { 0x99.toByte() }, 1280, 720))
    }

    @Test
    fun `encodes config status health and binary headers`() {
        val init = WsProtocol.encodeInitSegment(byteArrayOf(0x66, 0x74))
        assertEquals(WsProtocol.SERVER_INIT_SEGMENT, init[0])
        assertEquals(3, init.size)

        val media = WsProtocol.encodeMediaFragment(byteArrayOf(0x6D, 0x6F))
        assertEquals(WsProtocol.SERVER_MEDIA_FRAGMENT, media[0])
        assertEquals(3, media.size)

        val cfg = WsProtocol.encodeConfigJson(StreamConfig("avc1.42E01F", 1280, 720))
        assertTrue(cfg.contains(""""codec":"avc1.42E01F""""))
        assertTrue(cfg.contains(""""width":1280"""))

        val health = WsProtocol.encodeHealthJson(aaConnected = true, fps = 29.95, clients = 2)
        assertTrue(health.contains(""""aaConnected":true"""))
        assertTrue(health.contains(""""clients":2"""))
    }

    @Test
    fun `parses JSON control commands`() {
        assertEquals(
            ClientControlCommand.RequestKeyframe,
            WsProtocol.parseControlJson("""{"type":"request_keyframe"}"""),
        )
        assertEquals(
            ClientControlCommand.KeyPress(VirtualKey.BACK),
            WsProtocol.parseControlJson("""{"type":"key","keycode":"BACK"}"""),
        )
        assertNull(WsProtocol.parseControlJson("""{"type":"unknown"}"""))
    }
}
