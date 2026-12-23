package com.teslaaa.aap.session

import com.teslaaa.aap.channel.AapChannels
import com.teslaaa.aap.channel.ControlChannel
import com.teslaaa.aap.channel.InputSourceChannel
import com.teslaaa.aap.channel.SensorChannel
import com.teslaaa.aap.channel.VideoSinkChannel
import com.teslaaa.aap.transport.AapMessage
import oaa.proto.ids.AVChannelMessageIdsEnum.AVChannelMessage
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.ids.InputChannelMessageIdsEnum.InputChannelMessage
import oaa.proto.ids.SensorChannelMessageIdsEnum.SensorChannelMessage
import oaa.proto.messages.ChannelOpenRequestMessage.ChannelOpenRequest
import org.slf4j.LoggerFactory

class ChannelRouter(
    private val controlChannel: ControlChannel,
    private val sensorChannel: SensorChannel,
    private val videoChannel: VideoSinkChannel,
    private val inputChannel: InputSourceChannel,
    private val onVersionResponse: suspend (ControlChannel.VersionResponse) -> Unit,
    private val onSslHandshake: suspend (ByteArray) -> Unit,
    private val onServiceDiscoveryRequest: suspend (String?) -> Unit,
    private val onChannelOpened: (Int) -> Unit,
    private val onPongReceived: () -> Unit,
    private val onShutdownRequested: suspend () -> Unit,
) {
    private val logger = LoggerFactory.getLogger(ChannelRouter::class.java)

    suspend fun route(message: AapMessage) {
        val msgId = message.messageId
        // Handle CHANNEL_OPEN_REQUEST whether sent on the target channel ID or on channel 0.
        if (message.isControl && msgId == ControlMessage.Enum.CHANNEL_OPEN_REQUEST_VALUE) {
            handleChannelOpenRequest(message)
            return
        }

        when (message.channelId) {
            AapChannels.CONTROL -> routeControl(message, msgId)
            AapChannels.SENSOR -> routeSensor(message, msgId)
            AapChannels.VIDEO -> routeVideo(message, msgId)
            AapChannels.INPUT -> routeInput(message, msgId)
            else -> logger.warn("Ignoring message 0x{} on unknown channel {}", msgId.toString(16), message.channelId)
        }
    }

    private suspend fun handleChannelOpenRequest(message: AapMessage) {
        val req = ChannelOpenRequest.parseFrom(message.body)
        val targetChannel = if (message.channelId != AapChannels.CONTROL) message.channelId else req.channelId
        val replyChannel = message.channelId

        when (targetChannel) {
            AapChannels.SENSOR -> sensorChannel.sendChannelOpenResponse(replyChannel)
            AapChannels.VIDEO -> videoChannel.sendChannelOpenResponse(replyChannel)
            AapChannels.INPUT -> inputChannel.sendChannelOpenResponse(replyChannel)
            else -> {
                logger.warn("Unknown channel open request for channel {}", targetChannel)
                return
            }
        }
        onChannelOpened(targetChannel)
    }

    private suspend fun routeControl(message: AapMessage, msgId: Int) {
        when (msgId) {
            ControlMessage.Enum.VERSION_RESPONSE_VALUE -> {
                onVersionResponse(controlChannel.parseVersionResponse(message.body))
            }

            ControlMessage.Enum.SSL_HANDSHAKE_VALUE -> {
                onSslHandshake(message.body)
            }

            ControlMessage.Enum.SERVICE_DISCOVERY_REQUEST_VALUE -> {
                val req = controlChannel.handleServiceDiscoveryRequest(message.body)
                val brand = req.deviceBrand.takeIf { it.isNotBlank() }
                val name = req.deviceName.takeIf { it.isNotBlank() }
                val display = listOfNotNull(brand, name).joinToString(" ").ifBlank { null }
                onServiceDiscoveryRequest(display)
            }

            ControlMessage.Enum.AUDIO_FOCUS_REQUEST_VALUE -> {
                controlChannel.handleAudioFocusRequest(message.body)
            }

            ControlMessage.Enum.NAVIGATION_FOCUS_REQUEST_VALUE -> {
                controlChannel.handleNavigationFocusRequest(message.body)
            }

            ControlMessage.Enum.PING_REQUEST_VALUE -> {
                controlChannel.handlePingRequest(message.body, message.isEncrypted)
            }

            ControlMessage.Enum.PING_RESPONSE_VALUE -> {
                controlChannel.parsePingResponse(message.body)
                onPongReceived()
            }

            ControlMessage.Enum.SHUTDOWN_REQUEST_VALUE -> {
                controlChannel.handleShutdownRequest(message.body)
                onShutdownRequested()
            }

            ControlMessage.Enum.CHANNEL_CLOSE_NOTIFICATION_VALUE -> {
                logger.info("Received CHANNEL_CLOSE_NOTIFICATION")
            }

            else -> logger.debug("Unhandled control msg 0x{}", msgId.toString(16))
        }
    }

    private suspend fun routeSensor(message: AapMessage, msgId: Int) {
        when (msgId) {
            SensorChannelMessage.Enum.SENSOR_REQUEST_VALUE -> {
                sensorChannel.handleSensorRequest(message.body)
            }

            else -> logger.debug("Unhandled sensor msg 0x{}", msgId.toString(16))
        }
    }

    private suspend fun routeVideo(message: AapMessage, msgId: Int) {
        when (msgId) {
            AVChannelMessage.Enum.SETUP_REQUEST_VALUE -> {
                videoChannel.handleSetupRequest(message.body)
            }

            AVChannelMessage.Enum.START_INDICATION_VALUE -> {
                videoChannel.handleStartIndication(message.body)
            }

            AVChannelMessage.Enum.STOP_INDICATION_VALUE -> {
                logger.info("Video STOP_INDICATION received")
            }

            AVChannelMessage.Enum.VIDEO_FOCUS_REQUEST_VALUE -> {
                videoChannel.handleVideoFocusRequest()
            }

            AVChannelMessage.Enum.AV_MEDIA_WITH_TIMESTAMP_INDICATION_VALUE -> {
                videoChannel.handleMediaWithTimestamp(message.body)
            }

            AVChannelMessage.Enum.AV_MEDIA_INDICATION_VALUE -> {
                videoChannel.handleMediaRaw(message.body)
            }

            else -> logger.debug("Unhandled video msg 0x{}", msgId.toString(16))
        }
    }

    private suspend fun routeInput(message: AapMessage, msgId: Int) {
        when (msgId) {
            InputChannelMessage.Enum.BINDING_REQUEST_VALUE -> {
                inputChannel.handleBindingRequest(message.body)
            }

            else -> logger.debug("Unhandled input msg 0x{}", msgId.toString(16))
        }
    }
}
