package com.teslaaa.aap.model

import oaa.proto.enums.VideoResolutionEnum.VideoResolution

enum class VideoResolutionProfile(
    val width: Int,
    val height: Int,
    val protoEnum: VideoResolution.Enum,
    val label: String,
) {
    HD_720P(1280, 720, VideoResolution.Enum.VIDEO_1280x720, "1280×720 (720p)"),
    SD_480P(800, 480, VideoResolution.Enum.VIDEO_800x480, "800×480 (480p)"),
}

enum class NightModeSetting(val label: String) {
    AUTO("Auto"),
    DAY("Day"),
    NIGHT("Night"),
}

data class BridgeVideoConfig(
    val resolution: VideoResolutionProfile = VideoResolutionProfile.HD_720P,
    val dpi: Int = 160,
    val marginWidth: Int = 0,
    val marginHeight: Int = 0,
    val nightMode: NightModeSetting = NightModeSetting.AUTO,
    val includeMediaAudioSink: Boolean = true,
)
