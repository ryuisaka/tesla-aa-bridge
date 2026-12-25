package com.teslaaa.web

import com.teslaaa.aap.model.TouchAction
import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.media.StreamConfig

sealed interface ClientControlCommand {
    data object RequestKeyframe : ClientControlCommand
    data class KeyPress(val key: VirtualKey) : ClientControlCommand
    data class ClientLog(val message: String) : ClientControlCommand
}

/**
 * Binary and JSON wire framing for WS `/ws` between `:web-server` and the MCU2 browser.
 */
object WsProtocol {
    const val SERVER_INIT_SEGMENT: Byte = 0x01
    const val SERVER_MEDIA_FRAGMENT: Byte = 0x02
    const val CLIENT_TOUCH_PACKET: Byte = 0x10
    const val TOUCH_PACKET_SIZE = 10

    fun encodeInitSegment(payload: ByteArray): ByteArray = prependType(SERVER_INIT_SEGMENT, payload)

    fun encodeMediaFragment(payload: ByteArray): ByteArray = prependType(SERVER_MEDIA_FRAGMENT, payload)

    fun encodeConfigJson(config: StreamConfig): String =
        """{"type":"config","codec":"${escapeJson(config.codec)}","width":${config.width},"height":${config.height}}"""

    fun encodeStatusJson(state: String, aaConnected: Boolean): String =
        """{"type":"status","state":"${escapeJson(state)}","aaConnected":$aaConnected}"""

    fun encodeHealthJson(aaConnected: Boolean, fps: Double, clients: Int): String {
        val fpsFormatted = "%.1f".format(fps)
        return """{"aaConnected":$aaConnected,"fps":$fpsFormatted,"clients":$clients}"""
    }

    /**
     * Decodes a 10-byte client touch packet:
     * `[0x10][action][pointerId][reserved][x:u16BE][y:u16BE][seq:u16BE]`
     */
    fun decodeTouchPacket(
        bytes: ByteArray,
        maxWidth: Int,
        maxHeight: Int,
    ): TouchInput? {
        if (bytes.size != TOUCH_PACKET_SIZE) return null
        if (bytes[0] != CLIENT_TOUCH_PACKET) return null

        val action = TouchAction.fromCode(bytes[1].toInt() and 0xFF) ?: return null
        val pointerId = (bytes[2].toInt() and 0xFF).coerceIn(0, 9)
        val rawX = readUInt16Be(bytes, 4)
        val rawY = readUInt16Be(bytes, 6)
        val seq = readUInt16Be(bytes, 8)

        val clampedX = if (maxWidth > 0) rawX.coerceIn(0, maxWidth - 1) else rawX
        val clampedY = if (maxHeight > 0) rawY.coerceIn(0, maxHeight - 1) else rawY

        return TouchInput(
            action = action,
            pointerId = pointerId,
            x = clampedX,
            y = clampedY,
            sequence = seq,
        )
    }

    fun parseControlJson(text: String): ClientControlCommand? {
        val typeMatch = TYPE_REGEX.find(text) ?: return null
        return when (typeMatch.groupValues[1]) {
            "request_keyframe" -> ClientControlCommand.RequestKeyframe
            "key" -> {
                val keyMatch = KEYCODE_REGEX.find(text) ?: return null
                val key = VirtualKey.fromName(keyMatch.groupValues[1]) ?: return null
                ClientControlCommand.KeyPress(key)
            }
            "client_log" -> {
                val msgMatch = MSG_REGEX.find(text) ?: return null
                ClientControlCommand.ClientLog(msgMatch.groupValues[1].take(160))
            }
            else -> null
        }
    }

    private fun prependType(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(1 + payload.size)
        out[0] = type
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    private fun readUInt16Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private val TYPE_REGEX = Regex(""""type"\s*:\s*"([^"]+)"""")
    private val KEYCODE_REGEX = Regex(""""keycode"\s*:\s*"([^"]+)"""")
    private val MSG_REGEX = Regex(""""msg"\s*:\s*"([^"]+)"""")
}
