package com.teslaaa.aap.channel

import com.teslaaa.aap.transport.AapMessage

object AapChannels {
    const val CONTROL = 0
    const val SENSOR = 1
    const val VIDEO = 2
    const val INPUT = 3
    const val SYSTEM_AUDIO = 4
    const val SPEECH_AUDIO = 5
    const val MEDIA_AUDIO = 6
}

interface MessageSender {
    suspend fun send(message: AapMessage)
}
