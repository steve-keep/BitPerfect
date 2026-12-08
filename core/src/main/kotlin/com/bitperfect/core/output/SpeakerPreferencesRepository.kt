package com.bitperfect.core.output

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SpeakerPreferences(
    val deviceId: String,
    val customName: String? = null,
    val audioDelayMs: Int = 0,
    val preferredGroupId: String? = null
)

open class SpeakerPreferencesRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "bitperfect_speaker_preferences"
        private const val KEY_PREFS_MAP = "speaker_prefs_json"
        const val MIN_AUDIO_DELAY_MS = -500
        const val MAX_AUDIO_DELAY_MS = 500
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _preferences = MutableStateFlow(loadPreferences())
    open val preferences: StateFlow<Map<String, SpeakerPreferences>> = _preferences.asStateFlow()

    private fun loadPreferences(): Map<String, SpeakerPreferences> {
        val raw = prefs.getString(KEY_PREFS_MAP, null) ?: return emptyMap()
        return try {
            val decoded = json.decodeFromString<Map<String, SpeakerPreferences>>(raw)
            decoded.mapValues { (id, entry) ->
                entry.copy(
                    deviceId = id,
                    audioDelayMs = entry.audioDelayMs.coerceIn(MIN_AUDIO_DELAY_MS, MAX_AUDIO_DELAY_MS)
                )
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persist(updated: Map<String, SpeakerPreferences>) {
        _preferences.value = updated
        prefs.edit().putString(KEY_PREFS_MAP, json.encodeToString(updated)).apply()
    }

    open fun getPreferences(deviceId: String): SpeakerPreferences {
        return _preferences.value[deviceId] ?: SpeakerPreferences(deviceId = deviceId)
    }

    open fun resolveDisplayName(device: OutputDevice): String {
        val custom = _preferences.value[device.id]?.customName?.trim()
        return if (!custom.isNullOrEmpty()) custom else device.displayName
    }

    open fun getAudioDelayMs(deviceId: String): Int {
        return _preferences.value[deviceId]?.audioDelayMs ?: 0
    }

    open fun setCustomName(deviceId: String, customName: String?) {
        val normalized = customName?.trim()?.takeIf { it.isNotEmpty() }
        val current = _preferences.value[deviceId] ?: SpeakerPreferences(deviceId = deviceId)
        val next = current.copy(customName = normalized)
        val mutable = _preferences.value.toMutableMap()
        if (next.customName == null && next.audioDelayMs == 0 && next.preferredGroupId == null) {
            mutable.remove(deviceId)
        } else {
            mutable[deviceId] = next
        }
        persist(mutable)
    }

    open fun setAudioDelayMs(deviceId: String, delayMs: Int) {
        val clamped = delayMs.coerceIn(MIN_AUDIO_DELAY_MS, MAX_AUDIO_DELAY_MS)
        val current = _preferences.value[deviceId] ?: SpeakerPreferences(deviceId = deviceId)
        val next = current.copy(audioDelayMs = clamped)
        val mutable = _preferences.value.toMutableMap()
        if (next.customName == null && next.audioDelayMs == 0 && next.preferredGroupId == null) {
            mutable.remove(deviceId)
        } else {
            mutable[deviceId] = next
        }
        persist(mutable)
    }

    open fun setPreferredGroupId(deviceId: String, groupId: String?) {
        val current = _preferences.value[deviceId] ?: SpeakerPreferences(deviceId = deviceId)
        val next = current.copy(preferredGroupId = groupId)
        val mutable = _preferences.value.toMutableMap()
        if (next.customName == null && next.audioDelayMs == 0 && next.preferredGroupId == null) {
            mutable.remove(deviceId)
        } else {
            mutable[deviceId] = next
        }
        persist(mutable)
    }

    open fun resetDevicePreferences(deviceId: String) {
        if (!_preferences.value.containsKey(deviceId)) return
        val mutable = _preferences.value.toMutableMap()
        mutable.remove(deviceId)
        persist(mutable)
    }
}
