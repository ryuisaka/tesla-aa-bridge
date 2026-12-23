package com.teslaaa.aap

import com.teslaaa.aap.channel.AapChannels
import com.teslaaa.aap.transport.AapFrameCodec
import com.teslaaa.aap.transport.AapMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class AapFrameCodecTest {
    @Test
    fun `round-trips single plain and encrypted frames`() {
        val plain = AapMessage.of(
            channelId = AapChannels.CONTROL,
            messageId = 0x0001,
            body = byteArrayOf(0x00, 0x01, 0x00, 0x06),
            isEncrypted = false,
            isControl = false,
        )
        val enc = AapMessage.of(
            channelId = AapChannels.VIDEO,
            messageId = 0x8004,
            body = byteArrayOf(0x08, 0x01, 0x10, 0x01),
            isEncrypted = true,
            isControl = true,
        )

        val wire = ByteArrayOutputStream()
        AapFrameCodec.writeMessage(wire, plain)
        AapFrameCodec.writeMessage(
            wire,
            enc,
            encrypt = { bytes -> ByteArray(bytes.size) { i -> (bytes[i].toInt() xor 0x5A).toByte() } },
        )

        val reassembler = AapFrameCodec.Reassembler(
            decrypt = { bytes -> ByteArray(bytes.size) { i -> (bytes[i].toInt() xor 0x5A).toByte() } },
        )
        val input = ByteArrayInputStream(wire.toByteArray())
        assertEquals(plain, reassembler.readNextMessage(input))
        assertEquals(enc, reassembler.readNextMessage(input))
    }

    @Test
    fun `fragments and reassembles 45KB encrypted message across FIRST MIDDLE LAST`() {
        val largeBody = Random(42).nextBytes(45_000)
        val original = AapMessage.of(
            channelId = AapChannels.VIDEO,
            messageId = 0x0000,
            body = largeBody,
            isEncrypted = true,
            isControl = false,
        )

        // Simulated per-frame encryption that changes frame size (like TLS record overhead).
        val fakeEncrypt: (ByteArray) -> ByteArray = { chunk ->
            byteArrayOf(0xAA.toByte(), 0xBB.toByte()) +
                ByteArray(chunk.size) { i -> (chunk[i].toInt() xor 0x33).toByte() } +
                byteArrayOf(0xCC.toByte())
        }
        val fakeDecrypt: (ByteArray) -> ByteArray = { frame ->
            val inner = frame.copyOfRange(2, frame.size - 1)
            ByteArray(inner.size) { i -> (inner[i].toInt() xor 0x33).toByte() }
        }

        val frames = AapFrameCodec.encode(original, encrypt = fakeEncrypt)
        assertEquals(3, frames.size)
        // Verify FIRST header includes 4-byte total unencrypted message length.
        val firstFlags = frames[0][1].toInt() and 0xFF
        assertEquals(AapFrameCodec.FLAG_ENCRYPTED or AapFrameCodec.FLAG_FIRST, firstFlags)
        val totalLen = ((frames[0][4].toInt() and 0xFF) shl 24) or
            ((frames[0][5].toInt() and 0xFF) shl 16) or
            ((frames[0][6].toInt() and 0xFF) shl 8) or
            (frames[0][7].toInt() and 0xFF)
        assertEquals(original.payload.size, totalLen)
        assertEquals(AapFrameCodec.FLAG_ENCRYPTED or AapFrameCodec.FLAG_MIDDLE, frames[1][1].toInt() and 0xFF)
        assertEquals(AapFrameCodec.FLAG_ENCRYPTED or AapFrameCodec.FLAG_LAST, frames[2][1].toInt() and 0xFF)

        val wire = frames.fold(ByteArray(0)) { acc, f -> acc + f }
        val decoded = AapFrameCodec.Reassembler(decrypt = fakeDecrypt)
            .readNextMessage(ByteArrayInputStream(wire))
        assertEquals(original, decoded)
    }

    @Test
    fun `handles interleaved control message between fragmented video frames`() {
        val videoMsg = AapMessage.of(
            channelId = AapChannels.VIDEO,
            messageId = 0x0001,
            body = Random(99).nextBytes(40_000),
            isEncrypted = true,
            isControl = false,
        )
        val pingMsg = AapMessage.of(
            channelId = AapChannels.CONTROL,
            messageId = 0x000B,
            body = byteArrayOf(0x08, 0x7B),
            isEncrypted = false,
            isControl = false,
        )

        val videoFrames = AapFrameCodec.encode(videoMsg)
        val pingFrames = AapFrameCodec.encode(pingMsg)
        assertTrue(videoFrames.size == 3)

        val wire = ByteArrayOutputStream().apply {
            write(videoFrames[0])
            write(pingFrames[0])
            write(videoFrames[1])
            write(videoFrames[2])
        }.toByteArray()

        val reassembler = AapFrameCodec.Reassembler()
        val input = ByteArrayInputStream(wire)
        assertEquals(pingMsg, reassembler.readNextMessage(input))
        assertEquals(videoMsg, reassembler.readNextMessage(input))
    }
}
