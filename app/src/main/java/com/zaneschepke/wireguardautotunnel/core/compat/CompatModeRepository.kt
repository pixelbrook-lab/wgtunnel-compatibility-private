package com.zaneschepke.wireguardautotunnel.core.compat

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.zaneschepke.wireguardautotunnel.data.DataStoreManager
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import timber.log.Timber

class CompatModeRepository(private val dataStore: DataStoreManager) {
    internal companion object {
        val key = stringPreferencesKey("APP_COMPATIBILITY")
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    val settings =
        dataStore
            .getFromStoreFlow(key)
            .catch { failure ->
                if (failure !is IOException) throw failure
                Timber.w(failure, "Could not read app compatibility preferences")
                emit(null)
            }
            .map(::decode)

    suspend fun current(): CompatSettings = decode(dataStore.getFromStore(key))

    suspend fun update(transform: (CompatSettings) -> CompatSettings) {
        dataStore.dataStore.edit { preferences ->
            preferences[key] = json.encodeToString(transform(decode(preferences[key])))
        }
    }

    private fun decode(value: String?): CompatSettings {
        val settings =
            value?.let { runCatching { json.decodeFromString<CompatSettings>(it) }.getOrNull() }
                ?: CompatSettings()
        return if (settings.resumeDelaySeconds in CompatSettings.resumeDelays) settings
        else settings.copy(resumeDelaySeconds = 5)
    }
}
