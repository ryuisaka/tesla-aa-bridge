package com.teslaaa.aap.transport

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Reassembled AAP message carrying plaintext payload (`[msgId:2B BE][body]`).
 */
data class AapMessage(
    val channelId: Int,
    val isEncrypted: Boolean,
    val isControl: Boolean,
    val payload: ByteArray,
) {
    val messageId: Int
        get() {
            require(payload.size >= 2) { "AAP payload too short for messageId: ${payload.size}" }
            return ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        }

    val body: ByteArray
        get() = if (payload.size > 2) payload.copyOfRange(2, payload.size) else ByteArray(0)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AapMessage) return false
        return channelId == other.channelId &&
            isEncrypted == other.isEncrypted &&
            isControl == other.isControl &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = channelId
        result = 31 * result + isEncrypted.hashCode()
        result = 31 * result + isControl.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        fun of(
            channelId: Int,
            messageId: Int,
            body: ByteArray = ByteArray(0),
            isEncrypted: Boolean = true,
            isControl: Boolean = false,
        ): AapMessage {
            val payload = ByteArray(2 + body.size)
            payload[0] = ((messageId ushr 8) and 0xFF).toByte()
            payload[1] = (messageId and 0xFF).toByte()
            if (body.isNotEmpty()) {
                System.arraycopy(body, 0, payload, 2, body.size)
            }
            return AapMessage(
                channelId = channelId,
                isEncrypted = isEncrypted,
                isControl = isControl,
                payload = payload,
            )
        }
    }
}

/**
 * Big-endian AAP wire frame encoder/decoder verified against `f1xpl/aasdk`.
 *
 * Frame layout:
 *  - Byte 0: channelId
 *  - Byte 1: flags (`0x01=FIRST`, `0x02=LAST`, `0x04=CONTROL`, `0x08=ENCRYPTED`)
 *  - Bytes 2..3: current frame payload length (uint16 BE)
 *  - Bytes 4..7 (only when FT == FIRST): total unencrypted message length (uint32 BE)
 *  - Remainder: frame payload (encrypted per-frame when ENCRYPTED=1)
 */
object AapFrameCodec {
    const val FLAG_MIDDLE = 0x00
    const val FLAG_FIRST = 0x01
    const val FLAG_LAST = 0x02
    const val FLAG_BULK = FLAG_FIRST or FLAG_LAST // 0x03
    const val FLAG_CONTROL = 0x04
    const val FLAG_ENCRYPTED = 0x08

    const val MAX_FRAME_PAYLOAD_SIZE = 16_384

    fun encode(
        message: AapMessage,
        maxChunkSize: Int = MAX_FRAME_PAYLOAD_SIZE,
        encrypt: (ByteArray) -> ByteArray = { it },
    ): List<ByteArray> {
        require(maxChunkSize in 1..65_535) { "Invalid maxChunkSize: $maxChunkSize" }
        val payload = message.payload
        val baseFlags = (if (message.isControl) FLAG_CONTROL else 0) or
            (if (message.isEncrypted) FLAG_ENCRYPTED else 0)

        if (payload.size <= maxChunkSize) {
            val wirePayload = if (message.isEncrypted) encrypt(payload) else payload
            return listOf(
                buildRawFrame(
                    channelId = message.channelId,
                    flags = baseFlags or FLAG_BULK,
                    wirePayload = wirePayload,
                    totalLength = null,
                ),
            )
        }

        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset < payload.size) {
            val chunkLen = minOf(maxChunkSize, payload.size - offset)
            val chunk = payload.copyOfRange(offset, offset + chunkLen)
            val wirePayload = if (message.isEncrypted) encrypt(chunk) else chunk
            val frameType = when {
                offset == 0 -> FLAG_FIRST
                offset + chunkLen >= payload.size -> FLAG_LAST
                else -> FLAG_MIDDLE
            }
            frames.add(
                buildRawFrame(
                    channelId = message.channelId,
                    flags = baseFlags or frameType,
                    wirePayload = wirePayload,
                    totalLength = if (frameType == FLAG_FIRST) payload.size else null,
                ),
            )
            offset += chunkLen
        }
        return frames
    }

    fun writeMessage(
        output: OutputStream,
        message: AapMessage,
        maxChunkSize: Int = MAX_FRAME_PAYLOAD_SIZE,
        encrypt: (ByteArray) -> ByteArray = { it },
    ) {
        for (frame in encode(message, maxChunkSize, encrypt)) {
            output.write(frame)
        }
        output.flush()
    }

    private fun buildRawFrame(
        channelId: Int,
        flags: Int,
        wirePayload: ByteArray,
        totalLength: Int?,
    ): ByteArray {
        require(wirePayload.size <= 0xFFFF) { "Wire frame exceeds uint16 length: ${wirePayload.size}" }
        val headerSize = if (totalLength != null) 8 else 4
        val frame = ByteArray(headerSize + wirePayload.size)
        frame[0] = (channelId and 0xFF).toByte()
        frame[1] = (flags and 0xFF).toByte()
        frame[2] = ((wirePayload.size ushr 8) and 0xFF).toByte()
        frame[3] = (wirePayload.size and 0xFF).toByte()
        if (totalLength != null) {
            frame[4] = ((totalLength ushr 24) and 0xFF).toByte()
            frame[5] = ((totalLength ushr 16) and 0xFF).toByte()
            frame[6] = ((totalLength ushr 8) and 0xFF).toByte()
            frame[7] = (totalLength and 0xFF).toByte()
        }
        System.arraycopy(wirePayload, 0, frame, headerSize, wirePayload.size)
        return frame
    }

    /**
     * Stateful per-channel frame reader supporting interleaved fragmented channels.
     */
    class Reassembler(
        private val decrypt: (ByteArray) -> ByteArray = { it },
    ) {
        private data class Pending(
            val isEncrypted: Boolean,
            val isControl: Boolean,
            val expectedTotal: Int,
            val buffer: ByteArrayOutputStream,
        )

        private val pendingByChannel = HashMap<Int, Pending>()

        fun readNextMessage(input: InputStream): AapMessage? {
            val header = readExactlyOrNull(input, 4) ?: return null
            var channelId = header[0].toInt() and 0xFF
            var flags = header[1].toInt() and 0xFF
            var frameLen = readUInt16(header, 2)

            while (true) {
                val frameType = flags and FLAG_BULK
                val isControl = (flags and FLAG_CONTROL) != 0
                val isEncrypted = (flags and FLAG_ENCRYPTED) != 0

                val totalLen = if (frameType == FLAG_FIRST) {
                    val ext = readExactly(input, 4)
                    readUInt32(ext, 0)
                } else {
                    null
                }

                val wirePayload = readExactly(input, frameLen)
                val plainChunk = if (isEncrypted) decrypt(wirePayload) else wirePayload

                when (frameType) {
                    FLAG_BULK -> {
                        pendingByChannel.remove(channelId)
                        return AapMessage(channelId, isEncrypted, isControl, plainChunk)
                    }

                    FLAG_FIRST -> {
                        val expected = totalLen ?: plainChunk.size
                        val buf = ByteArrayOutputStream(expected.coerceIn(64, 16 * 1024 * 1024))
                        buf.write(plainChunk)
                        pendingByChannel[channelId] = Pending(isEncrypted, isControl, expected, buf)
                    }

                    FLAG_MIDDLE -> {
                        val pending = pendingByChannel[channelId]
                            ?: throw IllegalStateException("Received MIDDLE frame without FIRST on channel $channelId")
                        pending.buffer.write(plainChunk)
                    }

                    FLAG_LAST -> {
                        val pending = pendingByChannel.remove(channelId)
                            ?: throw IllegalStateException("Received LAST frame without FIRST on channel $channelId")
                        pending.buffer.write(plainChunk)
                        return AapMessage(
                            channelId = channelId,
                            isEncrypted = pending.isEncrypted,
                            isControl = pending.isControl,
                            payload = pending.buffer.toByteArray(),
                        )
                    }
                }

                val nextHeader = readExactlyOrNull(input, 4) ?: return null
                channelId = nextHeader[0].toInt() and 0xFF
                flags = nextHeader[1].toInt() and 0xFF
                frameLen = readUInt16(nextHeader, 2)
            }
        }

        fun clear() {
            pendingByChannel.clear()
        }

        private fun readExactlyOrNull(input: InputStream, count: Int): ByteArray? {
            if (count == 0) return ByteArray(0)
            val buf = ByteArray(count)
            val first = input.read(buf, 0, count)
            if (first == -1) return null
            var offset = first
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read == -1) throw IllegalStateException("Unexpected EOF after $offset/$count bytes")
                offset += read
            }
            return buf
        }

        private fun readExactly(input: InputStream, count: Int): ByteArray =
            readExactlyOrNull(input, count) ?: throw IllegalStateException("Unexpected EOF expecting $count bytes")

        private fun readUInt16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

        private fun readUInt32(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
    }
}
