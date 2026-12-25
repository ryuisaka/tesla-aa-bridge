package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage
import oaa.proto.enums.AVChannelSetupStatusEnum.AVChannelSetupStatus
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.ids.AVChannelMessageIdsEnum.AVChannelMessage
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.messages.AVChannelSetupRequestMessage.AVChannelSetupRequest
import oaa.proto.messages.AVChannelSetupResponseMessage.AVChannelSetupResponse
import oaa.proto.messages.AVChannelStartIndicationMessage.AVChannelStartIndication
import oaa.proto.messages.AVMediaAckIndicationMessage.AVMediaAckIndication
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse

/**
 * Lightweight no-op audio sink channel that completes Android Auto's AV channel
 * setup and immediately ACKs incoming PCM frames while discarding audio bytes
 * (real audio stays on the vehicle's Bluetooth A2DP/HFP link).
 */
class DummyAudioSinkChannel(
    val channelId: Int,
    private val sender: MessageSender,
) {
    @Volatile
    private var activeSessionId: Int = 0

    suspend fun sendChannelOpenResponse(targetChannelId: Int = channelId) {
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
        val resp = AVChannelSetupResponse.newBuilder()
            .setMediaStatus(AVChannelSetupStatus.Enum.OK)
            .setMaxUnacked(30)
            .addConfigs(0)
            .build()
        sender.send(
            AapMessage.of(
                channelId = channelId,
                messageId = AVChannelMessage.Enum.SETUP_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun handleStartIndication(body: ByteArray) {
        val start = AVChannelStartIndication.newBuilder().mergeFrom(body).buildPartial()
        activeSessionId = start.session
    }

    suspend fun handleMediaFrame() {
        val ack = AVMediaAckIndication.newBuilder()
            .setSessionId(activeSessionId)
            .setAckCount(1)
            .build()
        sender.send(
            AapMessage.of(
                channelId = channelId,
                messageId = AVChannelMessage.Enum.AV_MEDIA_ACK_INDICATION_VALUE,
                body = ack.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }
}
