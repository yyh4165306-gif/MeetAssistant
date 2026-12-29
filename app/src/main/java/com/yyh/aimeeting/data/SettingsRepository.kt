package com.yyh.aimeeting.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** DataStore-backed settings for the meeting assistant. */
class SettingsRepository(context: Context) {

    private val dataStore = context.applicationContext.settingsDataStore

    val settings: Flow<AppSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) {
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map { preferences -> preferences.toAppSettings() }

    /** Empty string restores automatic flagship/mid-range detection. */
    suspend fun setMeetingDeviceTier(tier: String) {
        dataStore.edit { preferences ->
            if (tier.isBlank()) {
                preferences.remove(Keys.MEETING_DEVICE_TIER)
            } else {
                preferences[Keys.MEETING_DEVICE_TIER] = tier
            }
        }
    }

    /** Saves the OpenAI-compatible endpoint/model used for meeting minutes analysis. */
    suspend fun saveMeetingAiConfig(baseUrl: String, apiKey: String, model: String) {
        dataStore.edit { preferences ->
            preferences[Keys.MEETING_AI_BASE_URL] = baseUrl.trim()
            preferences[Keys.MEETING_AI_API_KEY] = apiKey.trim()
            preferences[Keys.MEETING_AI_MODEL] = model.trim()
        }
    }

    suspend fun setMeetingMinimalMode(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.MEETING_MINIMAL_MODE] = enabled
        }
    }

    /** Saves the cloud service URL and optional device token used by minimal mode. */
    suspend fun saveMeetingCloudConfig(baseUrl: String, token: String) {
        dataStore.edit { preferences ->
            preferences[Keys.MEETING_CLOUD_BASE_URL] = baseUrl.trim().trimEnd('/')
            preferences[Keys.MEETING_CLOUD_TOKEN] = token.trim()
        }
    }

    private fun Preferences.toAppSettings(): AppSettings = AppSettings(
        meetingDeviceTier = this[Keys.MEETING_DEVICE_TIER] ?: "",
        meetingAiBaseUrl = this[Keys.MEETING_AI_BASE_URL]
            ?: AppSettings.DEFAULT_MEETING_AI_BASE_URL,
        meetingAiApiKey = this[Keys.MEETING_AI_API_KEY]
            ?: AppSettings.DEFAULT_MEETING_AI_API_KEY,
        meetingAiModel = this[Keys.MEETING_AI_MODEL]
            ?: AppSettings.DEFAULT_MEETING_AI_MODEL,
        meetingMinimalMode = this[Keys.MEETING_MINIMAL_MODE] ?: false,
        meetingCloudBaseUrl = this[Keys.MEETING_CLOUD_BASE_URL]
            ?: AppSettings.DEFAULT_CLOUD_BASE_URL,
        meetingCloudToken = this[Keys.MEETING_CLOUD_TOKEN]
            ?: AppSettings.DEFAULT_CLOUD_TOKEN,
    )

    private object Keys {
        val MEETING_DEVICE_TIER = stringPreferencesKey("meeting_device_tier")
        val MEETING_AI_BASE_URL = stringPreferencesKey("meeting_ai_base_url")
        val MEETING_AI_API_KEY = stringPreferencesKey("meeting_ai_api_key")
        val MEETING_AI_MODEL = stringPreferencesKey("meeting_ai_model")
        val MEETING_MINIMAL_MODE = booleanPreferencesKey("meeting_minimal_mode")
        val MEETING_CLOUD_BASE_URL = stringPreferencesKey("meeting_cloud_base_url")
        val MEETING_CLOUD_TOKEN = stringPreferencesKey("meeting_cloud_token")
    }
}
