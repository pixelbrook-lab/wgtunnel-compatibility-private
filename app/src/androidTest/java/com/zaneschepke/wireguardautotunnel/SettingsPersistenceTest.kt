package com.zaneschepke.wireguardautotunnel

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zaneschepke.wireguardautotunnel.data.AppDatabase
import com.zaneschepke.wireguardautotunnel.data.entity.GeneralSettings
import com.zaneschepke.wireguardautotunnel.data.repository.RoomSettingsRepository
import com.zaneschepke.wireguardautotunnel.ui.theme.Theme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsPersistenceTest {
    @Test
    fun compatibilityUpdatesPreserveNewerThemeAndUnrelatedPreferences() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            database.generalSettingsDao().upsert(GeneralSettings(id = 1))
            val repository = RoomSettingsRepository(database.generalSettingsDao())
            // The UI could still hold a snapshot from before these independent writes.
            repository.getGeneralSettings()
            repository.updateTheme(Theme.AMOLED)
            repository.updateHideFromRecents(true)
            repository.updateCompatibilityPackages("[\"com.example.app\"]")
            repository.updateRestoreDelayMs(1500)
            repository.enableCompatibilityPreparation()
            repository.updateShizukuCompatibilityEnabled(false)
            repository.updateCompatibilityModeEnabled(false)
            val saved = repository.getGeneralSettings()
            assertEquals(Theme.AMOLED, saved.theme)
            assertTrue(saved.hideFromRecents)
            assertEquals("[\"com.example.app\"]", saved.compatibilityPackages)
            assertEquals(1500L, saved.restoreDelayMs)
            assertFalse(saved.shizukuCompatibilityEnabled)
            assertFalse(saved.compatibilityModeEnabled)
        } finally {
            database.close()
        }
    }

    @Test
    fun preparationEnablesBothFlagsWithoutChangingSelectedApps() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            database.generalSettingsDao().upsert(GeneralSettings(id = 1))
            val repository = RoomSettingsRepository(database.generalSettingsDao())
            repository.updateCompatibilityPackages("[\"com.example.app\"]")
            repository.enableCompatibilityPreparation()
            val saved = repository.getGeneralSettings()
            assertTrue(saved.compatibilityModeEnabled)
            assertTrue(saved.shizukuCompatibilityEnabled)
            assertEquals("[\"com.example.app\"]", saved.compatibilityPackages)
        } finally {
            database.close()
        }
    }
}
