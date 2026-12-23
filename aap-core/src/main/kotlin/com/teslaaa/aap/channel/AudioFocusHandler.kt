package com.teslaaa.aap.channel

import oaa.proto.enums.AudioFocusStateEnum.AudioFocusState
import oaa.proto.enums.AudioFocusTypeEnum.AudioFocusType
import oaa.proto.messages.AudioFocusRequestMessage.AudioFocusRequest
import oaa.proto.messages.AudioFocusResponseMessage.AudioFocusResponse

/**
 * Grants audio focus requests immediately so Android Auto keeps navigation/media
 * playback active over the vehicle Bluetooth (A2DP/HFP) link.
 */
class AudioFocusHandler {
    fun handle(request: AudioFocusRequest): AudioFocusResponse {
        val state = when (request.audioFocusType) {
            AudioFocusType.Enum.RELEASE -> AudioFocusState.Enum.LOSS
            AudioFocusType.Enum.GAIN_TRANSIENT,
            AudioFocusType.Enum.GAIN_TRANSIENT_MAY_DUCK,
            -> AudioFocusState.Enum.GAIN_TRANSIENT
            AudioFocusType.Enum.GAIN,
            AudioFocusType.Enum.NONE,
            null,
            -> AudioFocusState.Enum.GAIN
            else -> AudioFocusState.Enum.GAIN
        }
        return AudioFocusResponse.newBuilder()
            .setAudioFocusState(state)
            .setGranted(true)
            .build()
    }
}
