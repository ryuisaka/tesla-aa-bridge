package com.teslaaa.app.config

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.NightModeSetting
import com.teslaaa.aap.model.VideoResolutionProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.bridgeDataStore by preferencesDataStore(name = "bridge_preferences")

class BridgePreferences(private val context: Context) {
    val configFlow: Flow<BridgeVideoConfig> = context.bridgeDataStore.data.map { prefs ->
        val resName = prefs[KEY_RESOLUTION] ?: VideoResolutionProfile.HD_720P.name
        val resolution = runCatching { VideoResolutionProfile.valueOf(resName) }
            .getOrDefault(VideoResolutionProfile.HD_720P)
        val dpi = prefs[KEY_DPI] ?: 160
        val marginWidth = prefs[KEY_MARGIN_WIDTH] ?: 0
        val marginHeight = prefs[KEY_MARGIN_HEIGHT] ?: 0
        val nightName = prefs[KEY_NIGHT_MODE] ?: NightModeSetting.AUTO.name
        val nightMode = runCatching { NightModeSetting.valueOf(nightName) }
            .getOrDefault(NightModeSetting.AUTO)
        val includeMediaAudioSink = prefs[KEY_INCLUDE_MEDIA_AUDIO] ?: true
        BridgeVideoConfig(
            resolution = resolution,
            dpi = dpi,
            marginWidth = marginWidth,
            marginHeight = marginHeight,
            nightMode = nightMode,
            includeMediaAudioSink = includeMediaAudioSink,
        )
    }

    suspend fun setResolution(resolution: VideoResolutionProfile) {
        context.bridgeDataStore.edit { it[KEY_RESOLUTION] = resolution.name }
    }

    suspend fun setDpi(dpi: Int) {
        context.bridgeDataStore.edit { it[KEY_DPI] = dpi }
    }

    suspend fun setNightMode(mode: NightModeSetting) {
        context.bridgeDataStore.edit { it[KEY_NIGHT_MODE] = mode.name }
    }

    suspend fun setIncludeMediaAudioSink(enabled: Boolean) {
        context.bridgeDataStore.edit { it[KEY_INCLUDE_MEDIA_AUDIO] = enabled }
    }

    companion object {
        private val KEY_RESOLUTION = stringPreferencesKey("resolution")
        private val KEY_DPI = intPreferencesKey("dpi")
        private val KEY_MARGIN_WIDTH = intPreferencesKey("margin_width")
        private val KEY_MARGIN_HEIGHT = intPreferencesKey("margin_height")
        private val KEY_NIGHT_MODE = stringPreferencesKey("night_mode")
        private val KEY_INCLUDE_MEDIA_AUDIO = booleanPreferencesKey("include_media_audio_sink")
    }
}
