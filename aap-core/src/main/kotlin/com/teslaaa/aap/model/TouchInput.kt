package com.teslaaa.aap.model

import oaa.proto.enums.ButtonCodeEnum.ButtonCode

enum class TouchAction(val code: Int) {
    DOWN(0),
    MOVE(1),
    UP(2),
    CANCEL(3),
    ;

    companion object {
        fun fromCode(code: Int): TouchAction? = entries.firstOrNull { it.code == code }
    }
}

data class TouchInput(
    val action: TouchAction,
    val pointerId: Int,
    val x: Int,
    val y: Int,
    val sequence: Int = 0,
)

enum class VirtualKey(val keycode: Int) {
    HOME(ButtonCode.Enum.HOME_VALUE),
    BACK(ButtonCode.Enum.BACK_VALUE),
    SEARCH(ButtonCode.Enum.SEARCH_VALUE),
    MEDIA_PLAY_PAUSE(ButtonCode.Enum.MEDIA_PLAY_PAUSE_VALUE),
    VOICE(ButtonCode.Enum.VOICE_ASSIST_VALUE),
    ;

    companion object {
        fun fromName(name: String): VirtualKey? = entries.firstOrNull {
            it.name.equals(name.trim(), ignoreCase = true)
        }
    }
}
