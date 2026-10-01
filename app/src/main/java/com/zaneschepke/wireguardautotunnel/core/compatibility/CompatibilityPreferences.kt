package com.zaneschepke.wireguardautotunnel.core.compatibility

import androidx.datastore.preferences.core.stringPreferencesKey
import com.zaneschepke.wireguardautotunnel.data.DataStoreManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class CompatibilityHandlingMode {
    SMART_PAUSE,
    EXCLUDE_ONLY;

    companion object {
        fun fromStored(value: String?): CompatibilityHandlingMode =
            entries.firstOrNull { it.name == value } ?: SMART_PAUSE
    }
}

/**
 * Small compatibility-only preference store.
 *
 * Kept outside the Room GeneralSettings table so changing handling mode does not require a database
 * migration and cannot cause an upgrade-time destructive fallback. Reads are event-driven through
 * DataStore; there is no polling or background timer.
 */
class CompatibilityPreferences(
    private val dataStoreManager: DataStoreManager,
) {
    val handlingMode: Flow<CompatibilityHandlingMode> =
        dataStoreManager
            .getFromStoreFlow(HANDLING_MODE)
            .map { CompatibilityHandlingMode.fromStored(it) }
            .distinctUntilChanged()

    suspend fun setHandlingMode(mode: CompatibilityHandlingMode) {
        dataStoreManager.saveToDataStore(HANDLING_MODE, mode.name)
    }

    companion object {
        private val HANDLING_MODE = stringPreferencesKey("COMPATIBILITY_HANDLING_MODE")
    }
}
