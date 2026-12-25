package com.teslaaa.aap

import com.teslaaa.aap.channel.AapChannels
import com.teslaaa.aap.channel.ControlChannel
import com.teslaaa.aap.crypto.AapTlsEngine
import com.teslaaa.aap.crypto.HeadUnitCertProvider
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.SessionState
import com.teslaaa.aap.model.TouchAction
import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VideoResolutionProfile
import com.teslaaa.aap.session.AapSessionStateMachine
import com.teslaaa.aap.transport.AapFrameCodec
import com.teslaaa.aap.transport.AapMessage
import com.teslaaa.aap.transport.TcpAapTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import oaa.proto.enums.AVChannelSetupStatusEnum.AVChannelSetupStatus
import oaa.proto.enums.AudioFocusStateEnum.AudioFocusState
import oaa.proto.enums.AudioFocusTypeEnum.AudioFocusType
import oaa.proto.enums.DrivingStatusEnum.DrivingStatus as DrivingStatusEnum
import oaa.proto.enums.MediaCodecTypeEnum.MediaCodecType
import oaa.proto.enums.SensorTypeEnum.SensorType
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.enums.TouchActionEnum.TouchAction as ProtoTouchAction
import oaa.proto.enums.VideoFocusModeEnum.VideoFocusMode
import oaa.proto.ids.AVChannelMessageIdsEnum.AVChannelMessage
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.ids.InputChannelMessageIdsEnum.InputChannelMessage
import oaa.proto.ids.SensorChannelMessageIdsEnum.SensorChannelMessage
import oaa.proto.messages.AVChannelSetupRequestMessage.AVChannelSetupRequest
import oaa.proto.messages.AVChannelSetupResponseMessage.AVChannelSetupResponse
import oaa.proto.messages.AVChannelStartIndicationMessage.AVChannelStartIndication
import oaa.proto.messages.AVMediaAckIndicationMessage.AVMediaAckIndication
import oaa.proto.messages.AudioFocusRequestMessage.AudioFocusRequest
import oaa.proto.messages.AudioFocusResponseMessage.AudioFocusResponse
import oaa.proto.messages.AuthCompleteIndicationMessage.AuthCompleteIndication
import oaa.proto.messages.ChannelOpenRequestMessage.ChannelOpenRequest
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse
import oaa.proto.messages.InputEventIndicationMessage.InputEventIndication
import oaa.proto.messages.PingRequestMessage.PingRequest
import oaa.proto.messages.PingResponseMessage.PingResponse
import oaa.proto.messages.SensorEventIndicationMessage.SensorEventIndication
import oaa.proto.messages.SensorRequestMessage.SensorRequest
import oaa.proto.messages.SensorStartResponseMessageOuterClass.SensorStartResponseMessage
import oaa.proto.messages.ServiceDiscoveryRequestMessage.ServiceDiscoveryRequest
import oaa.proto.messages.ServiceDiscoveryResponseMessage.ServiceDiscoveryResponse
import oaa.proto.messages.VideoFocusIndicationMessage.VideoFocusIndication
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import kotlin.random.Random

class MockAaServerIntegrationTest {
    private val certPem by lazy {
        javaClass.getResourceAsStream("/hu_cert.pem")!!.bufferedReader().use { it.readText() }
    }
    private val keyPem by lazy {
        javaClass.getResourceAsStream("/hu_key.pem")!!.bufferedReader().use { it.readText() }
    }

    @Test
    fun `completes full AAP handshake streaming ACK touch and keyframe refresh`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val receivedVideoFrame = CompletableDeferred<Pair<ByteArray, Long>>()
        val serverDone = CompletableDeferred<Unit>()
        val readyForTouch = CompletableDeferred<Unit>()
        val expectedAnnexB = Random(123).nextBytes(22_000)
        val expectedTimestampUs = 123_456_789L

        val serverJob = launch(Dispatchers.IO) {
            try {
                serverSocket.accept().use { socket ->
                    val serverTls = AapTlsEngine(
                        HeadUnitCertProvider.createSslContext(certPem, keyPem),
                        useClientMode = false,
                        needClientAuth = true,
                    )
                    val reassembler = AapFrameCodec.Reassembler(decrypt = { serverTls.decrypt(it) })
                    fun send(msg: AapMessage) {
                        AapFrameCodec.writeMessage(socket.getOutputStream(), msg, encrypt = { serverTls.encrypt(it) })
                    }

                    // 1. VERSION_REQUEST (1.6) -> VERSION_RESPONSE (1.7 MATCH)
                    val verReq = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(ControlMessage.Enum.VERSION_REQUEST_VALUE, verReq.messageId)
                    assertFalse(verReq.isEncrypted)
                    assertEquals(1, ((verReq.body[0].toInt() and 0xFF) shl 8) or (verReq.body[1].toInt() and 0xFF))
                    assertEquals(6, ((verReq.body[2].toInt() and 0xFF) shl 8) or (verReq.body[3].toInt() and 0xFF))
                    send(
                        AapMessage.of(
                            AapChannels.CONTROL,
                            ControlMessage.Enum.VERSION_RESPONSE_VALUE,
                            byteArrayOf(0, 1, 0, 7, 0, 0),
                            isEncrypted = false,
                        ),
                    )

                    // 2. Mutual TLS 1.2 handshake
                    while (!serverTls.isHandshakeComplete) {
                        val hsMsg = reassembler.readNextMessage(socket.getInputStream())!!
                        assertEquals(ControlMessage.Enum.SSL_HANDSHAKE_VALUE, hsMsg.messageId)
                        assertFalse(hsMsg.isEncrypted)
                        val out = serverTls.processHandshake(hsMsg.body)
                        if (out.isNotEmpty()) {
                            send(
                                AapMessage.of(
                                    AapChannels.CONTROL,
                                    ControlMessage.Enum.SSL_HANDSHAKE_VALUE,
                                    out,
                                    isEncrypted = false,
                                ),
                            )
                        }
                    }

                    // 3. AUTH_COMPLETE (PLAIN)
                    val authMsg = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(ControlMessage.Enum.AUTH_COMPLETE_VALUE, authMsg.messageId)
                    assertFalse(authMsg.isEncrypted)
                    assertEquals(0, AuthCompleteIndication.parseFrom(authMsg.body).status)

                    // 4. Service Discovery
                    val sdReq = ServiceDiscoveryRequest.newBuilder()
                        .setDeviceBrand("Samsung")
                        .setDeviceName("Galaxy S24")
                        .build()
                    send(
                        AapMessage.of(
                            AapChannels.CONTROL,
                            ControlMessage.Enum.SERVICE_DISCOVERY_REQUEST_VALUE,
                            sdReq.toByteArray(),
                            isEncrypted = true,
                        ),
                    )
                    val sdRespMsg = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(ControlMessage.Enum.SERVICE_DISCOVERY_RESPONSE_VALUE, sdRespMsg.messageId)
                    val sdResp = ServiceDiscoveryResponse.parseFrom(sdRespMsg.body)
                    assertEquals(7, sdResp.channelsCount)
                    assertEquals("Tesla", sdResp.headunitInfo.make)
                    assertEquals(ControlChannel.VEHICLE_TYPE_CAR, sdResp.headunitInfo.vehicleType)
                    val videoDesc = sdResp.channelsList.first { it.channelId == AapChannels.VIDEO }
                    assertEquals(MediaCodecType.Enum.MEDIA_CODEC_VIDEO_H264_BP, videoDesc.avChannel.streamType)
                    assertEquals(
                        VideoResolutionProfile.HD_720P.protoEnum,
                        videoDesc.avChannel.getVideoConfigs(0).videoResolution,
                    )
                    val inputDesc = sdResp.channelsList.first { it.channelId == AapChannels.INPUT }
                    assertFalse(inputDesc.inputChannel.getTouchScreenConfigs(0).hasDisplayType())
                    val micDesc = sdResp.channelsList.first { it.channelId == AapChannels.MIC }
                    assertEquals(MediaCodecType.Enum.MEDIA_CODEC_AUDIO_PCM, micDesc.avInputChannel.streamType)

                    // 5. Open channels Sensor, Video, Input, System Audio, and Mic — omit priority=0
                    for (ch in listOf(
                        AapChannels.SENSOR,
                        AapChannels.VIDEO,
                        AapChannels.INPUT,
                        AapChannels.SYSTEM_AUDIO,
                        AapChannels.MIC,
                    )) {
                        val openReqBytes = ChannelOpenRequest.newBuilder()
                            .setChannelId(ch)
                            .buildPartial()
                            .toByteArray()
                        send(
                            AapMessage.of(
                                ch,
                                ControlMessage.Enum.CHANNEL_OPEN_REQUEST_VALUE,
                                openReqBytes,
                                isEncrypted = true,
                                isControl = true,
                            ),
                        )
                        val openRespMsg = reassembler.readNextMessage(socket.getInputStream())!!
                        assertEquals(ch, openRespMsg.channelId)
                        assertTrue(openRespMsg.isControl)
                        assertEquals(ControlMessage.Enum.CHANNEL_OPEN_RESPONSE_VALUE, openRespMsg.messageId)
                        assertEquals(Status.Enum.OK, ChannelOpenResponse.parseFrom(openRespMsg.body).status)
                    }

                    // 6. Sensor subscription (DRIVING_STATUS + NIGHT_DATA) — omit refresh_interval=0
                    send(
                        AapMessage.of(
                            AapChannels.SENSOR,
                            SensorChannelMessage.Enum.SENSOR_REQUEST_VALUE,
                            SensorRequest.newBuilder()
                                .setSensorType(SensorType.Enum.DRIVING_STATUS)
                                .buildPartial()
                                .toByteArray(),
                        ),
                    )
                    val sensorStart = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(Status.Enum.OK, SensorStartResponseMessage.parseFrom(sensorStart.body).status)
                    val drivingEvent = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(
                        DrivingStatusEnum.Enum.UNRESTRICTED_VALUE,
                        SensorEventIndication.parseFrom(drivingEvent.body).getDrivingStatus(0).status,
                    )

                    send(
                        AapMessage.of(
                            AapChannels.SENSOR,
                            SensorChannelMessage.Enum.SENSOR_REQUEST_VALUE,
                            SensorRequest.newBuilder()
                                .setSensorType(SensorType.Enum.NIGHT_DATA)
                                .setRefreshInterval(1000)
                                .build()
                                .toByteArray(),
                        ),
                    )
                    val nightStart = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(Status.Enum.OK, SensorStartResponseMessage.parseFrom(nightStart.body).status)
                    val nightEvent = reassembler.readNextMessage(socket.getInputStream())!!
                    assertTrue(SensorEventIndication.parseFrom(nightEvent.body).getNightMode(0).isNight)

                    // 7. Video SETUP_REQUEST -> SETUP_RESPONSE(OK=2, maxUnacked=10) + VideoFocus(PROJECTED)
                    send(
                        AapMessage.of(
                            AapChannels.VIDEO,
                            AVChannelMessage.Enum.SETUP_REQUEST_VALUE,
                            AVChannelSetupRequest.newBuilder()
                                .setMediaCodecType(MediaCodecType.Enum.MEDIA_CODEC_VIDEO_H264_BP)
                                .build()
                                .toByteArray(),
                        ),
                    )
                    val setupResp = AVChannelSetupResponse.parseFrom(
                        reassembler.readNextMessage(socket.getInputStream())!!.body,
                    )
                    assertEquals(AVChannelSetupStatus.Enum.OK, setupResp.mediaStatus)
                    assertEquals(2, setupResp.mediaStatus.number)
                    assertEquals(10, setupResp.maxUnacked)

                    val focusInit = VideoFocusIndication.parseFrom(
                        reassembler.readNextMessage(socket.getInputStream())!!.body,
                    )
                    assertEquals(VideoFocusMode.Enum.PROJECTED, focusInit.focusMode)

                    // 8. AV START_INDICATION (omit config=0) + fragmented 22KB H.264 frame -> ACK
                    send(
                        AapMessage.of(
                            AapChannels.VIDEO,
                            AVChannelMessage.Enum.START_INDICATION_VALUE,
                            AVChannelStartIndication.newBuilder().setSession(7).buildPartial().toByteArray(),
                        ),
                    )
                    val tsPrefix = ByteBuffer.allocate(8).putLong(expectedTimestampUs).array()
                    send(
                        AapMessage.of(
                            AapChannels.VIDEO,
                            AVChannelMessage.Enum.AV_MEDIA_WITH_TIMESTAMP_INDICATION_VALUE,
                            tsPrefix + expectedAnnexB,
                        ),
                    )
                    val ackMsg = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(AVChannelMessage.Enum.AV_MEDIA_ACK_INDICATION_VALUE, ackMsg.messageId)
                    val ack = AVMediaAckIndication.parseFrom(ackMsg.body)
                    assertEquals(7, ack.sessionId)
                    assertEquals(1, ack.ackCount)

                    // 9. AudioFocus + Ping
                    send(
                        AapMessage.of(
                            AapChannels.CONTROL,
                            ControlMessage.Enum.AUDIO_FOCUS_REQUEST_VALUE,
                            AudioFocusRequest.newBuilder()
                                .setAudioFocusType(AudioFocusType.Enum.GAIN)
                                .build()
                                .toByteArray(),
                        ),
                    )
                    val afResp = AudioFocusResponse.parseFrom(
                        reassembler.readNextMessage(socket.getInputStream())!!.body,
                    )
                    assertEquals(AudioFocusState.Enum.GAIN, afResp.audioFocusState)
                    assertTrue(afResp.granted)

                    send(
                        AapMessage.of(
                            AapChannels.CONTROL,
                            ControlMessage.Enum.PING_REQUEST_VALUE,
                            PingRequest.newBuilder().setTimestamp(9999L).build().toByteArray(),
                            isEncrypted = false,
                        ),
                    )
                    var pongMsg = reassembler.readNextMessage(socket.getInputStream())!!
                    while (pongMsg.channelId != AapChannels.CONTROL || pongMsg.messageId != ControlMessage.Enum.PING_RESPONSE_VALUE) {
                        pongMsg = reassembler.readNextMessage(socket.getInputStream())!!
                    }
                    assertFalse(pongMsg.isEncrypted)
                    assertEquals(9999L, PingResponse.parseFrom(pongMsg.body).timestamp)

                    readyForTouch.complete(Unit)
                    // 10. Touch events (single + second pointer down)
                    val touch1 = reassembler.readNextMessage(socket.getInputStream())!!
                    assertEquals(InputChannelMessage.Enum.INPUT_EVENT_INDICATION_VALUE, touch1.messageId)
                    val ind1 = InputEventIndication.parseFrom(touch1.body)
                    assertEquals(ProtoTouchAction.Enum.PRESS, ind1.touchEvent.touchAction)
                    assertEquals(640, ind1.touchEvent.getTouchLocation(0).x)
                    assertEquals(360, ind1.touchEvent.getTouchLocation(0).y)

                    val touch2 = reassembler.readNextMessage(socket.getInputStream())!!
                    val ind2 = InputEventIndication.parseFrom(touch2.body)
                    assertEquals(ProtoTouchAction.Enum.POINTER_DOWN, ind2.touchEvent.touchAction)
                    assertEquals(2, ind2.touchEvent.touchLocationCount)

                    // 11. Keyframe refresh toggle (NATIVE -> PROJECTED)
                    val kf1 = VideoFocusIndication.parseFrom(
                        reassembler.readNextMessage(socket.getInputStream())!!.body,
                    )
                    val kf2 = VideoFocusIndication.parseFrom(
                        reassembler.readNextMessage(socket.getInputStream())!!.body,
                    )
                    assertEquals(VideoFocusMode.Enum.NATIVE, kf1.focusMode)
                    assertEquals(VideoFocusMode.Enum.PROJECTED, kf2.focusMode)

                    serverDone.complete(Unit)
                }
            } finally {
                serverSocket.close()
            }
        }

        val session = AapSessionStateMachine(
            sslContextProvider = { HeadUnitCertProvider.createSslContext(certPem, keyPem) },
            videoConfigProvider = { BridgeVideoConfig(resolution = VideoResolutionProfile.HD_720P) },
            isNightModeProvider = { true },
            onVideoFrame = { bytes, ts -> receivedVideoFrame.complete(bytes to ts) },
            transportFactory = { TcpAapTransport.connect("127.0.0.1", port) },
            retryBackoffMs = 200L,
            pingIntervalMs = 30_000L,
        )

        session.start(this)
        withTimeout(10_000L) {
            val (frame, ts) = receivedVideoFrame.await()
            assertEquals(expectedTimestampUs, ts)
            assertArrayEquals(expectedAnnexB, frame)

            session.status.first { it.state == SessionState.STREAMING }
            readyForTouch.await()
            session.sendTouch(TouchInput(TouchAction.DOWN, pointerId = 0, x = 640, y = 360))
            session.sendTouch(TouchInput(TouchAction.DOWN, pointerId = 1, x = 800, y = 400))
            assertTrue(session.requestKeyframe(force = true))

            serverDone.await()
        }
        session.stop()
        serverJob.join()
    }

    @Test
    fun `retries gracefully without crashing when AA server is not yet listening`() = runBlocking {
        // Reserve and immediately release an ephemeral port so connect fails with ConnectException.
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

        val session = AapSessionStateMachine(
            sslContextProvider = { HeadUnitCertProvider.createSslContext(certPem, keyPem) },
            videoConfigProvider = { BridgeVideoConfig() },
            onVideoFrame = { _, _ -> },
            transportFactory = { TcpAapTransport.connect("127.0.0.1", closedPort, connectTimeoutMs = 300) },
            retryBackoffMs = 100L,
        )

        session.start(this)
        withTimeout(5_000L) {
            val status = session.status.first { it.state == SessionState.RETRY_WAIT }
            assertTrue(status.detail.contains("AA 헤드유닛 서버를 시작해 주세요"))
        }
        delay(50L)
        session.stop()
        assertEquals(SessionState.IDLE, session.status.value.state)
    }
}
