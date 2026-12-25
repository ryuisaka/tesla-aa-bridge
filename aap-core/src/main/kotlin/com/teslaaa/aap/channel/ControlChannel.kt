package com.teslaaa.aap.channel

import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.VideoResolutionProfile
import com.teslaaa.aap.transport.AapMessage
import oaa.proto.data.AVChannelData.AVChannel
import oaa.proto.data.AVInputChannelData.AVInputChannel
import oaa.proto.data.AudioConfigData.AudioConfig
import oaa.proto.data.ChannelDescriptorData.ChannelDescriptor
import oaa.proto.data.HeadUnitInfoData.HeadUnitInfo
import oaa.proto.data.InputChannelConfigData.InputChannelConfig
import oaa.proto.data.SensorChannelConfigData.SensorTypeEntry
import oaa.proto.data.SensorChannelData.SensorChannel
import oaa.proto.data.TouchScreenConfigData.TouchScreenConfig
import oaa.proto.data.VideoConfigData.VideoConfig
import oaa.proto.enums.AudioTypeEnum.AudioType
import oaa.proto.enums.ButtonCodeEnum.ButtonCode
import oaa.proto.enums.DisplayTypeEnum.DisplayType
import oaa.proto.enums.DriverPositionEnum.DriverPosition
import oaa.proto.enums.MediaCodecTypeEnum.MediaCodecType
import oaa.proto.enums.SensorTypeEnum.SensorType
import oaa.proto.enums.VideoFPSEnum.VideoFPS
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.messages.AudioFocusRequestMessage.AudioFocusRequest
import oaa.proto.messages.AuthCompleteIndicationMessage.AuthCompleteIndication
import oaa.proto.messages.ByeByeResponseMessage.ByeByeResponse
import oaa.proto.messages.NavigationFocusRequestMessage.NavigationFocusRequest
import oaa.proto.messages.NavigationFocusRequestMessage.NavigationFocusType
import oaa.proto.messages.NavigationFocusResponseMessage.NavigationFocusResponse
import oaa.proto.messages.PingRequestMessage.PingRequest
import oaa.proto.messages.PingResponseMessage.PingResponse
import oaa.proto.messages.ServiceDiscoveryRequestMessage.ServiceDiscoveryRequest
import oaa.proto.messages.ServiceDiscoveryResponseMessage.ServiceDiscoveryResponse
import oaa.proto.messages.ShutdownRequestMessage.ShutdownRequest

class ControlChannel(
    private val sender: MessageSender,
    private val audioFocusHandler: AudioFocusHandler = AudioFocusHandler(),
    private val videoConfigProvider: () -> BridgeVideoConfig,
) {
    data class VersionResponse(
        val major: Int,
        val minor: Int,
        val status: Int,
    ) {
        val isMatch: Boolean get() = status == VERSION_STATUS_MATCH
    }

    suspend fun sendVersionRequest(major: Int = 1, minor: Int = 6) {
        val body = byteArrayOf(
            ((major ushr 8) and 0xFF).toByte(),
            (major and 0xFF).toByte(),
            ((minor ushr 8) and 0xFF).toByte(),
            (minor and 0xFF).toByte(),
        )
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.VERSION_REQUEST_VALUE,
                body = body,
                isEncrypted = false,
                isControl = false,
            ),
        )
    }

    fun parseVersionResponse(body: ByteArray): VersionResponse {
        require(body.size >= 6) { "VERSION_RESPONSE body too short: ${body.size}" }
        val major = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        val minor = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
        val status = ((body[4].toInt() and 0xFF) shl 8) or (body[5].toInt() and 0xFF)
        return VersionResponse(major, minor, status)
    }

    suspend fun sendSslHandshake(tlsRecords: ByteArray) {
        if (tlsRecords.isEmpty()) return
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.SSL_HANDSHAKE_VALUE,
                body = tlsRecords,
                isEncrypted = false,
                isControl = false,
            ),
        )
    }

    /**
     * Sends `AUTH_COMPLETE` (0x0004) in plaintext as verified in both `f1xpl/aasdk`
     * and `opencardev/aasdk`.
     */
    suspend fun sendAuthComplete(status: Int = 0) {
        val msg = AuthCompleteIndication.newBuilder()
            .setStatus(status)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.AUTH_COMPLETE_VALUE,
                body = msg.toByteArray(),
                isEncrypted = false,
                isControl = false,
            ),
        )
    }

    suspend fun sendServiceDiscoveryResponse() {
        val cfg = videoConfigProvider()
        val response = buildServiceDiscoveryResponse(cfg)
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.SERVICE_DISCOVERY_RESPONSE_VALUE,
                body = response.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    fun buildServiceDiscoveryResponse(cfg: BridgeVideoConfig): ServiceDiscoveryResponse {
        val sensorDescriptor = ChannelDescriptor.newBuilder()
            .setChannelId(AapChannels.SENSOR)
            .setSensorChannel(
                SensorChannel.newBuilder()
                    .addSensors(
                        SensorTypeEntry.newBuilder()
                            .setSensorType(SensorType.Enum.DRIVING_STATUS)
                            .build(),
                    )
                    .addSensors(
                        SensorTypeEntry.newBuilder()
                            .setSensorType(SensorType.Enum.NIGHT_DATA)
                            .build(),
                    )
                    .build(),
            )
            .build()

        val avChannelBuilder = AVChannel.newBuilder()
            .setStreamType(MediaCodecType.Enum.MEDIA_CODEC_VIDEO_H264_BP)
            .setAudioType(AudioType.Enum.NONE)
            .addVideoConfigs(buildVideoConfig(cfg.resolution, cfg))

        if (cfg.resolution != VideoResolutionProfile.SD_480P) {
            avChannelBuilder.addVideoConfigs(buildVideoConfig(VideoResolutionProfile.SD_480P, cfg))
        }

        val videoDescriptor = ChannelDescriptor.newBuilder()
            .setChannelId(AapChannels.VIDEO)
            .setAvChannel(avChannelBuilder.build())
            .build()

        val inputDescriptor = ChannelDescriptor.newBuilder()
            .setChannelId(AapChannels.INPUT)
            .setInputChannel(
                InputChannelConfig.newBuilder()
                    .addAllSupportedKeycodes(
                        listOf(
                            ButtonCode.Enum.HOME_VALUE,
                            ButtonCode.Enum.BACK_VALUE,
                            ButtonCode.Enum.SEARCH_VALUE,
                            ButtonCode.Enum.MEDIA_PLAY_PAUSE_VALUE,
                            ButtonCode.Enum.VOICE_ASSIST_VALUE,
                        ),
                    )
                    .addTouchScreenConfigs(
                        TouchScreenConfig.newBuilder()
                            .setWidth(cfg.resolution.width)
                            .setHeight(cfg.resolution.height)
                            .build(),
                    )
                    .build(),
            )
            .build()

        val micDescriptor = ChannelDescriptor.newBuilder()
            .setChannelId(AapChannels.MIC)
            .setAvInputChannel(
                AVInputChannel.newBuilder()
                    .setStreamType(MediaCodecType.Enum.MEDIA_CODEC_AUDIO_PCM)
                    .setAudioConfig(
                        AudioConfig.newBuilder()
                            .setSampleRate(16_000)
                            .setBitDepth(16)
                            .setChannelCount(1)
                            .build(),
                    )
                    .build(),
            )
            .build()

        val builder = ServiceDiscoveryResponse.newBuilder()
            .addChannels(sensorDescriptor)
            .addChannels(videoDescriptor)
            .addChannels(inputDescriptor)
            .addChannels(buildAudioDescriptor(AapChannels.SYSTEM_AUDIO, AudioType.Enum.SYSTEM, 16_000, 1))
            .addChannels(buildAudioDescriptor(AapChannels.SPEECH_AUDIO, AudioType.Enum.SPEECH, 16_000, 1))

        if (cfg.includeMediaAudioSink) {
            builder.addChannels(buildAudioDescriptor(AapChannels.MEDIA_AUDIO, AudioType.Enum.MEDIA, 48_000, 2))
        }
        builder.addChannels(micDescriptor)

        return builder
            .setHeadUnitName("TeslaAABridge")
            .setCarModel("Model Y")
            .setCarYear("2021")
            .setCarSerial("TESLA-MCU2-BRIDGE")
            .setDriverPosition(DriverPosition.Enum.LEFT)
            .setHeadunitManufacturer("TeslaAABridge")
            .setHeadunitModel("MCU2 Web Bridge")
            .setSwBuild("1")
            .setSwVersion("0.1.0")
            .setCanPlayNativeMediaDuringVr(false)
            .setSessionConfiguration(0)
            .setDisplayName("Tesla Center Display")
            .setHeadunitInfo(
                HeadUnitInfo.newBuilder()
                    .setMake("Tesla")
                    .setModel("Model Y")
                    .setYear("2021")
                    .setVehicleId("TESLA-MCU2-BRIDGE")
                    .setHeadUnitMake("TeslaAABridge")
                    .setHeadUnitModel("MCU2 Web Bridge")
                    .setHeadUnitSoftwareBuild("1")
                    .setHeadUnitSoftwareVersion("0.1.0")
                    .setVehicleType(VEHICLE_TYPE_CAR)
                    .build(),
            )
            .build()
    }

    private fun buildAudioDescriptor(
        channelId: Int,
        audioType: AudioType.Enum,
        sampleRate: Int,
        channels: Int,
    ): ChannelDescriptor = ChannelDescriptor.newBuilder()
        .setChannelId(channelId)
        .setAvChannel(
            AVChannel.newBuilder()
                .setStreamType(MediaCodecType.Enum.MEDIA_CODEC_AUDIO_PCM)
                .setAudioType(audioType)
                .addAudioConfigs(
                    AudioConfig.newBuilder()
                        .setSampleRate(sampleRate)
                        .setBitDepth(16)
                        .setChannelCount(channels)
                        .build(),
                )
                .build(),
        )
        .build()

    private fun buildVideoConfig(
        profile: VideoResolutionProfile,
        cfg: BridgeVideoConfig,
    ): VideoConfig = VideoConfig.newBuilder()
        .setVideoResolution(profile.protoEnum)
        .setVideoFps(VideoFPS.Enum._30)
        .setMarginWidth(cfg.marginWidth)
        .setMarginHeight(cfg.marginHeight)
        .setDpi(cfg.dpi)
        .setPixelAspectRatioE4(10_000)
        .setCodec(MediaCodecType.Enum.MEDIA_CODEC_VIDEO_H264_BP)
        .build()

    suspend fun handleServiceDiscoveryRequest(body: ByteArray): ServiceDiscoveryRequest {
        val req = ServiceDiscoveryRequest.newBuilder().mergeFrom(body).buildPartial()
        sendServiceDiscoveryResponse()
        return req
    }

    suspend fun handleAudioFocusRequest(body: ByteArray) {
        val req = AudioFocusRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = audioFocusHandler.handle(req)
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.AUDIO_FOCUS_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun handleNavigationFocusRequest(body: ByteArray) {
        NavigationFocusRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = NavigationFocusResponse.newBuilder()
            .setType(NavigationFocusType.NAV_FOCUS_PROJECTED)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.NAVIGATION_FOCUS_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    /**
     * Replies to `PING_REQUEST` while preserving the incoming frame's encryption flag
     * so both plaintext GAL pings and encrypted control pings are handled cleanly.
     */
    suspend fun handlePingRequest(body: ByteArray, incomingEncrypted: Boolean) {
        val req = PingRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = PingResponse.newBuilder()
            .setTimestamp(req.timestamp)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.PING_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = incomingEncrypted,
                isControl = false,
            ),
        )
    }

    /**
     * Periodic HU keepalive ping sent in plaintext (`PLAIN | SPECIFIC`), matching `aasdk`.
     */
    suspend fun sendPingRequest(timestampMs: Long) {
        val req = PingRequest.newBuilder()
            .setTimestamp(timestampMs)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.PING_REQUEST_VALUE,
                body = req.toByteArray(),
                isEncrypted = false,
                isControl = false,
            ),
        )
    }

    fun parsePingResponse(body: ByteArray): PingResponse =
        PingResponse.newBuilder().mergeFrom(body).buildPartial()

    suspend fun handleShutdownRequest(body: ByteArray): ShutdownRequest {
        val req = ShutdownRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = ByeByeResponse.getDefaultInstance()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.CONTROL,
                messageId = ControlMessage.Enum.SHUTDOWN_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
        return req
    }

    companion object {
        const val VERSION_STATUS_MATCH = 0x0000
        const val VERSION_STATUS_MISMATCH = 0xFFFF
        const val VEHICLE_TYPE_CAR = 1
    }
}
