package com.teslaaa.aap.session

import com.teslaaa.aap.channel.AapChannels
import com.teslaaa.aap.channel.ControlChannel
import com.teslaaa.aap.channel.DummyAudioSinkChannel
import com.teslaaa.aap.channel.DummyMicChannel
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
    private val audioChannels: Map<Int, DummyAudioSinkChannel> = emptyMap(),
    private val micChannel: DummyMicChannel? = null,
    private val onVersionResponse: suspend (ControlChannel.VersionResponse) -> Unit,
    private val onSslHandshake: suspend (ByteArray) -> Unit,
    private val onServiceDiscoveryRequest: suspend (String?) -> Unit,
    private val onChannelOpened: (Int) -> Unit,
    private val onPongReceived: () -> Unit,
    private val onShutdownRequested: suspend (String) -> Unit,
    private val onEvent: (String) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(ChannelRouter::class.java)

    suspend fun route(message: AapMessage) {
        val msgId = message.messageId
        // Handle CHANNEL_OPEN_REQUEST on any channel regardless of the control flag bit.
        if (msgId == ControlMessage.Enum.CHANNEL_OPEN_REQUEST_VALUE) {
            handleChannelOpenRequest(message)
            return
        }

        when (message.channelId) {
            AapChannels.CONTROL -> routeControl(message, msgId)
            AapChannels.SENSOR -> routeSensor(message, msgId)
            AapChannels.VIDEO -> routeVideo(message, msgId)
            AapChannels.INPUT -> routeInput(message, msgId)
            AapChannels.MIC -> micChannel?.let { routeMic(it, msgId, message.body) }
            else -> {
                val audio = audioChannels[message.channelId]
                if (audio != null) {
                    routeAudio(audio, msgId, message.body)
                } else {
                    val hex = msgId.toString(16)
                    logger.warn("Ignoring message 0x{} on unknown channel {}", hex, message.channelId)
                    onEvent("IGN ch=${message.channelId} msg=0x$hex")
                }
            }
        }
    }

    private suspend fun handleChannelOpenRequest(message: AapMessage) {
        val req = ChannelOpenRequest.newBuilder().mergeFrom(message.body).buildPartial()
        val targetChannel = if (message.channelId != AapChannels.CONTROL) message.channelId else req.channelId
        val replyChannel = message.channelId

        when (targetChannel) {
            AapChannels.SENSOR -> sensorChannel.sendChannelOpenResponse(replyChannel)
            AapChannels.VIDEO -> videoChannel.sendChannelOpenResponse(replyChannel)
            AapChannels.INPUT -> inputChannel.sendChannelOpenResponse(replyChannel)
            AapChannels.MIC -> {
                val mic = micChannel
                if (mic != null) {
                    mic.sendChannelOpenResponse(replyChannel)
                } else {
                    onEvent("CH_OPEN unknown ch=$targetChannel")
                    return
                }
            }
            else -> {
                val audio = audioChannels[targetChannel]
                if (audio != null) {
                    audio.sendChannelOpenResponse(replyChannel)
                } else {
                    logger.warn("Unknown channel open request for channel {}", targetChannel)
                    onEvent("CH_OPEN unknown ch=$targetChannel")
                    return
                }
            }
        }
        onEvent("CH_OPEN ok ch=$targetChannel (prio=${req.priority})")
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
                onEvent("SDP req=${display ?: "phone"} -> resp sent")
                onServiceDiscoveryRequest(display)
            }

            ControlMessage.Enum.AUDIO_FOCUS_REQUEST_VALUE -> {
                controlChannel.handleAudioFocusRequest(message.body)
                onEvent("AUDIO_FOCUS granted")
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
                val req = controlChannel.handleShutdownRequest(message.body)
                val reason = req.reason.name
                onEvent("SHUTDOWN_REQ reason=$reason")
                onShutdownRequested(reason)
            }

            ControlMessage.Enum.CHANNEL_CLOSE_NOTIFICATION_VALUE -> {
                logger.info("Received CHANNEL_CLOSE_NOTIFICATION")
                onEvent("CH_CLOSE_NOTIFY")
            }

            else -> {
                val hex = msgId.toString(16)
                logger.debug("Unhandled control msg 0x{}", hex)
                onEvent("CTRL unhandled 0x$hex")
            }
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
                onEvent("INPUT_BIND ok")
            }

            else -> logger.debug("Unhandled input msg 0x{}", msgId.toString(16))
        }
    }

    private suspend fun routeAudio(audio: DummyAudioSinkChannel, msgId: Int, body: ByteArray) {
        when (msgId) {
            AVChannelMessage.Enum.SETUP_REQUEST_VALUE -> {
                audio.handleSetupRequest(body)
                onEvent("AUDIO_SETUP ok ch=${audio.channelId}")
            }

            AVChannelMessage.Enum.START_INDICATION_VALUE -> {
                audio.handleStartIndication(body)
            }

            AVChannelMessage.Enum.STOP_INDICATION_VALUE -> Unit

            AVChannelMessage.Enum.AV_MEDIA_WITH_TIMESTAMP_INDICATION_VALUE,
            AVChannelMessage.Enum.AV_MEDIA_INDICATION_VALUE,
            -> audio.handleMediaFrame()

            else -> logger.debug("Unhandled audio msg 0x{} on ch {}", msgId.toString(16), audio.channelId)
        }
    }

    private suspend fun routeMic(mic: DummyMicChannel, msgId: Int, body: ByteArray) {
        when (msgId) {
            AVChannelMessage.Enum.SETUP_REQUEST_VALUE -> {
                mic.handleSetupRequest(body)
                onEvent("MIC_SETUP ok")
            }

            AVChannelMessage.Enum.AV_INPUT_OPEN_REQUEST_VALUE -> {
                mic.handleInputOpenRequest(body)
                onEvent("MIC_OPEN ok")
            }

            else -> logger.debug("Unhandled mic msg 0x{}", msgId.toString(16))
        }
    }
}
