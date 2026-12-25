package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage
import oaa.proto.enums.AVChannelSetupStatusEnum.AVChannelSetupStatus
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.ids.AVChannelMessageIdsEnum.AVChannelMessage
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.messages.AVChannelSetupRequestMessage.AVChannelSetupRequest
import oaa.proto.messages.AVChannelSetupResponseMessage.AVChannelSetupResponse
import oaa.proto.messages.AVInputOpenRequestMessage.AVInputOpenRequest
import oaa.proto.messages.AVInputOpenResponseMessage.AVInputOpenResponse
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse

/**
 * Lightweight no-op microphone (AVInput) channel that satisfies Android Auto's
 * mandatory audio/mic SDP validation for car head units (`vehicle_type = 1`).
 */
class DummyMicChannel(
    val channelId: Int = AapChannels.MIC,
    private val sender: MessageSender,
) {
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
            .setMaxUnacked(1)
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

    suspend fun handleInputOpenRequest(body: ByteArray) {
        AVInputOpenRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = AVInputOpenResponse.newBuilder()
            .setSession(0)
            .setValue(0)
            .build()
        sender.send(
            AapMessage.of(
                channelId = channelId,
                messageId = AVChannelMessage.Enum.AV_INPUT_OPEN_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }
}
