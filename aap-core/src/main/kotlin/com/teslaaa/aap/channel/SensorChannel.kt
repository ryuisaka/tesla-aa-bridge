package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage
import oaa.proto.data.DrivingStatusData.DrivingStatus
import oaa.proto.data.NightModeData.NightMode
import oaa.proto.enums.DrivingStatusEnum.DrivingStatus as DrivingStatusEnum
import oaa.proto.enums.SensorTypeEnum.SensorType
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.ids.SensorChannelMessageIdsEnum.SensorChannelMessage
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse
import oaa.proto.messages.SensorEventIndicationMessage.SensorEventIndication
import oaa.proto.messages.SensorRequestMessage.SensorRequest
import oaa.proto.messages.SensorStartResponseMessageOuterClass.SensorStartResponseMessage

class SensorChannel(
    private val sender: MessageSender,
    private val initialNightModeProvider: () -> Boolean = { false },
) {
    @Volatile
    private var nightModeEnabled: Boolean = false

    @Volatile
    private var nightSensorSubscribed: Boolean = false

    suspend fun sendChannelOpenResponse(targetChannelId: Int = AapChannels.SENSOR) {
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

    suspend fun handleSensorRequest(body: ByteArray) {
        val req = SensorRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = SensorStartResponseMessage.newBuilder()
            .setStatus(Status.Enum.OK)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.SENSOR,
                messageId = SensorChannelMessage.Enum.SENSOR_START_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )

        when (req.sensorType) {
            SensorType.Enum.DRIVING_STATUS -> sendDrivingStatusUnrestricted()
            SensorType.Enum.NIGHT_DATA -> {
                nightSensorSubscribed = true
                nightModeEnabled = initialNightModeProvider()
                sendNightMode(nightModeEnabled)
            }
            else -> Unit
        }
    }

    suspend fun sendDrivingStatusUnrestricted() {
        val event = SensorEventIndication.newBuilder()
            .addDrivingStatus(
                DrivingStatus.newBuilder()
                    .setStatus(DrivingStatusEnum.Enum.UNRESTRICTED_VALUE)
                    .build(),
            )
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.SENSOR,
                messageId = SensorChannelMessage.Enum.SENSOR_EVENT_INDICATION_VALUE,
                body = event.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun updateNightMode(isNight: Boolean) {
        nightModeEnabled = isNight
        if (nightSensorSubscribed) {
            sendNightMode(isNight)
        }
    }

    private suspend fun sendNightMode(isNight: Boolean) {
        val event = SensorEventIndication.newBuilder()
            .addNightMode(
                NightMode.newBuilder()
                    .setIsNight(isNight)
                    .build(),
            )
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.SENSOR,
                messageId = SensorChannelMessage.Enum.SENSOR_EVENT_INDICATION_VALUE,
                body = event.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }
}
