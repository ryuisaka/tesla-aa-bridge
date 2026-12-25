package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage

object AapChannels {
    const val CONTROL = 0
    const val SENSOR = 2
    const val VIDEO = 3
    const val INPUT = 1
    const val SYSTEM_AUDIO = 6
    const val SPEECH_AUDIO = 5
    const val MEDIA_AUDIO = 4
    const val MIC = 7
}

interface MessageSender {
    suspend fun send(message: AapMessage)
}
