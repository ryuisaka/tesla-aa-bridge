package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage
import kotlinx.coroutines.delay
import oaa.proto.enums.AVChannelSetupStatusEnum.AVChannelSetupStatus
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.enums.VideoFocusModeEnum.VideoFocusMode
import oaa.proto.ids.AVChannelMessageIdsEnum.AVChannelMessage
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.messages.AVChannelSetupRequestMessage.AVChannelSetupRequest
import oaa.proto.messages.AVChannelSetupResponseMessage.AVChannelSetupResponse
import oaa.proto.messages.AVChannelStartIndicationMessage.AVChannelStartIndication
import oaa.proto.messages.AVMediaAckIndicationMessage.AVMediaAckIndication
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse
import oaa.proto.messages.VideoFocusIndicationMessage.VideoFocusIndication
import java.util.concurrent.atomic.AtomicLong

class VideoSinkChannel(
    private val sender: MessageSender,
    private val onVideoFrame: (h264AnnexB: ByteArray, timestampUs: Long) -> Unit,
    private val onSessionStarted: (sessionId: Int) -> Unit = {},
    private val onVideoFocusActivated: () -> Unit = {},
    private val keyframeDebounceMs: Long = 1_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile
    var activeSessionId: Int = 0
        private set

    private val lastKeyframeRequestMs = AtomicLong(0L)

    suspend fun sendChannelOpenResponse(targetChannelId: Int = AapChannels.VIDEO) {
        val resp = ChannelOpenResponse.newBuilder()
            .setStatus(Status.Enum.OK)
            .build()
        sender.send(
            AapMessage.of(
                channelId = targetChannelId,
                messageId = ControlMessage.Enum.CHANNEL_OPEN_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = true,
            ),
        )
    }

    suspend fun handleSetupRequest(body: ByteArray) {
        AVChannelSetupRequest.newBuilder().mergeFrom(body).buildPartial()
        // AVChannelSetupStatus.OK has wire value 2 (0 is invalid, 1 is FAIL).
        val resp = AVChannelSetupResponse.newBuilder()
            .setMediaStatus(AVChannelSetupStatus.Enum.OK)
            .setMaxUnacked(10)
            .addConfigs(0)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.VIDEO,
                messageId = AVChannelMessage.Enum.SETUP_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
        sendVideoFocusIndication(VideoFocusMode.Enum.PROJECTED, unrequested = false)
        onVideoFocusActivated()
    }

    suspend fun handleStartIndication(body: ByteArray) {
        val start = AVChannelStartIndication.newBuilder().mergeFrom(body).buildPartial()
        activeSessionId = start.session
        onSessionStarted(start.session)
    }

    suspend fun handleVideoFocusRequest() {
        sendVideoFocusIndication(VideoFocusMode.Enum.PROJECTED, unrequested = false)
        onVideoFocusActivated()
    }

    suspend fun handleMediaWithTimestamp(body: ByteArray) {
        if (body.size <= 8) return
        val timestampUs = readUInt64Be(body, 0)
        val annexB = body.copyOfRange(8, body.size)
        onVideoFrame(annexB, timestampUs)
        sendMediaAck()
    }

    suspend fun handleMediaRaw(body: ByteArray) {
        if (body.isEmpty()) return
        onVideoFrame(body, 0L)
        sendMediaAck()
    }

    suspend fun sendMediaAck(sessionId: Int = activeSessionId, ackCount: Int = 1) {
        val ack = AVMediaAckIndication.newBuilder()
            .setSessionId(sessionId)
            .setAckCount(ackCount)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.VIDEO,
                messageId = AVChannelMessage.Enum.AV_MEDIA_ACK_INDICATION_VALUE,
                body = ack.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun sendVideoFocusIndication(mode: VideoFocusMode.Enum, unrequested: Boolean) {
        val indication = VideoFocusIndication.newBuilder()
            .setFocusMode(mode)
            .setUnrequested(unrequested)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.VIDEO,
                messageId = AVChannelMessage.Enum.VIDEO_FOCUS_INDICATION_VALUE,
                body = indication.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    /**
     * Toggles VideoFocus NATIVE -> PROJECTED (debounced) to force the phone encoder
     * to emit an immediate SPS/PPS + IDR keyframe for newly joined browser clients.
     */
    suspend fun requestKeyframe(force: Boolean = false): Boolean {
        val now = clockMs()
        val prev = lastKeyframeRequestMs.get()
        if (!force && prev != 0L && (now - prev) < keyframeDebounceMs) {
            return false
        }
        if (!force && !lastKeyframeRequestMs.compareAndSet(prev, now)) {
            return false
        }
        if (force) {
            lastKeyframeRequestMs.set(now)
        }
        sendVideoFocusIndication(VideoFocusMode.Enum.NATIVE, unrequested = true)
        delay(50L)
        sendVideoFocusIndication(VideoFocusMode.Enum.PROJECTED, unrequested = true)
        return true
    }

    private fun readUInt64Be(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return value
    }
}
