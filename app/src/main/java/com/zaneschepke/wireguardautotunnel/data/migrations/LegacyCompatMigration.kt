package com.zaneschepke.wireguardautotunnel.data.migrations

import androidx.datastore.preferences.core.edit
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.zaneschepke.wireguardautotunnel.core.compat.CompatAppPolicy
import com.zaneschepke.wireguardautotunnel.core.compat.CompatAppRule
import com.zaneschepke.wireguardautotunnel.core.compat.CompatDetectionMode
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeRepository
import com.zaneschepke.wireguardautotunnel.core.compat.CompatSettings
import com.zaneschepke.wireguardautotunnel.data.AppDatabase_AutoMigration_41_42_Impl
import com.zaneschepke.wireguardautotunnel.data.DataStoreManager
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

internal fun legacyCompatMigration(dataStore: DataStoreManager) =
    object : Migration(41, 42) {
        override fun migrate(connection: SQLiteConnection) {
            AppDatabase_AutoMigration_41_42_Impl().migrate(connection)
            val general = connection.columns("general_settings")
            val legacy =
                setOf(
                    "compatibility_mode_enabled",
                    "hide_from_recents",
                    "restore_delay_ms",
                    "shizuku_compatibility_enabled",
                    "compatibility_packages",
                )
            if (general.keys.containsAll(legacy)) {
                importLegacyPreferences(connection, dataStore)
            }
            if (general.keys.any { it in legacy }) {
                rebuildGeneralSettings(connection)
            }
            val proxy = connection.columns("proxy_settings")
            if (proxy["socks5_proxy_enabled"] != "1" || proxy["http_proxy_enable"] != "1") {
                rebuildProxySettings(connection)
            }
            val dns = connection.columns("dns_settings")
            for (name in listOf("foreign_dns_policy", "split_suffix_target")) {
                if (name !in dns) {
                    connection.execSQL(
                        "ALTER TABLE dns_settings ADD COLUMN `$name` INTEGER NOT NULL DEFAULT 0",
                    )
                }
            }
        }
    }

private fun importLegacyPreferences(connection: SQLiteConnection, dataStore: DataStoreManager) {
    val query =
        """
        SELECT compatibility_mode_enabled, hide_from_recents, restore_delay_ms,
            shizuku_compatibility_enabled, compatibility_packages
        FROM general_settings ORDER BY id LIMIT 1
        """
            .trimIndent()
    connection.prepare(query).use { row ->
        if (!row.step()) return
        val delay = row.getLong(2)
        val packages = Json.decodeFromString<List<String>>(row.getText(4))
        val settings =
            CompatSettings(
                enabled = row.getLong(0) != 0L,
                detectionMode =
                    if (row.getLong(3) != 0L) CompatDetectionMode.SHIZUKU_ONLY
                    else CompatDetectionMode.AUTO_TIERED,
                resumeDelaySeconds =
                    CompatSettings.resumeDelays.minWith(
                        compareBy<Int> { abs(it * 1_000L - delay) }.thenByDescending { it },
                    ),
                xposedCompatEnabled = false,
                excludeCompatAppsFromTunnel = false,
                appRules = packages.associateWith { CompatAppRule(CompatAppPolicy.FORCE_PAUSE) },
            )
        val hideFromRecents = row.getLong(1) != 0L
        runBlocking {
            dataStore.dataStore.edit { prefs ->
                if (prefs[CompatModeRepository.key] == null) {
                    prefs[CompatModeRepository.key] = Json.encodeToString(settings)
                }
                if (prefs[DataStoreManager.excludeFromRecents] == null) {
                    prefs[DataStoreManager.excludeFromRecents] = hideFromRecents
                }
            }
        }
    }
}

private fun SQLiteConnection.columns(table: String): Map<String, String?> =
    prepare("PRAGMA table_info(`$table`)").use { statement ->
        buildMap {
            while (statement.step()) {
                put(statement.getText(1), if (statement.isNull(4)) null else statement.getText(4))
            }
        }
    }

private fun rebuildGeneralSettings(connection: SQLiteConnection) {
    connection.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `_legacy_general_settings` (
            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `is_shortcuts_enabled` INTEGER NOT NULL DEFAULT 0,
            `is_restore_on_boot_enabled` INTEGER NOT NULL DEFAULT 0,
            `is_multi_tunnel_enabled` INTEGER NOT NULL DEFAULT 0,
            `global_split_tunnel_enabled` INTEGER NOT NULL DEFAULT 0,
            `app_mode` INTEGER NOT NULL DEFAULT 0,
            `theme` TEXT NOT NULL DEFAULT 'AUTOMATIC',
            `locale` TEXT,
            `remote_key` TEXT,
            `is_remote_control_enabled` INTEGER NOT NULL DEFAULT 0,
            `is_pin_lock_enabled` INTEGER NOT NULL DEFAULT 0,
            `is_always_on_vpn_enabled` INTEGER NOT NULL DEFAULT 0,
            `already_donated` INTEGER NOT NULL DEFAULT 0,
            `screen_recording_security` INTEGER NOT NULL DEFAULT 1,
            `global_amnezia_enabled` INTEGER NOT NULL DEFAULT 0,
            `tunnel_scripting_enabled` INTEGER NOT NULL DEFAULT 0,
            `seamless_recovery` INTEGER NOT NULL DEFAULT 1,
            `seamless_recovery_bounce_delay_sec` INTEGER NOT NULL DEFAULT 30,
            `live_updates_enabled` INTEGER NOT NULL DEFAULT 0,
            `notification_show_origin` INTEGER NOT NULL DEFAULT 0,
            `notification_show_transfer` INTEGER NOT NULL DEFAULT 0,
            `notification_show_recovery` INTEGER NOT NULL DEFAULT 0,
            `notification_failure_tint` INTEGER NOT NULL DEFAULT 0,
            `strict_split_tunnel_enabled` INTEGER NOT NULL DEFAULT 0
        )
        """
            .trimIndent(),
    )
    connection.execSQL(
        """
        INSERT INTO `_legacy_general_settings` (`id`, `is_shortcuts_enabled`, `is_restore_on_boot_enabled`, `is_multi_tunnel_enabled`, `global_split_tunnel_enabled`, `app_mode`, `theme`, `locale`, `remote_key`, `is_remote_control_enabled`, `is_pin_lock_enabled`, `is_always_on_vpn_enabled`, `already_donated`, `screen_recording_security`, `global_amnezia_enabled`, `tunnel_scripting_enabled`, `seamless_recovery`, `seamless_recovery_bounce_delay_sec`, `live_updates_enabled`, `notification_show_origin`, `notification_show_transfer`, `notification_show_recovery`, `notification_failure_tint`, `strict_split_tunnel_enabled`)
        SELECT `id`, `is_shortcuts_enabled`, `is_restore_on_boot_enabled`, `is_multi_tunnel_enabled`, `global_split_tunnel_enabled`, `app_mode`, `theme`, `locale`, `remote_key`, `is_remote_control_enabled`, `is_pin_lock_enabled`, `is_always_on_vpn_enabled`, `already_donated`, `screen_recording_security`, `global_amnezia_enabled`, `tunnel_scripting_enabled`, `seamless_recovery`, `seamless_recovery_bounce_delay_sec`, `live_updates_enabled`, `notification_show_origin`, `notification_show_transfer`, `notification_show_recovery`, `notification_failure_tint`, `strict_split_tunnel_enabled`
        FROM `general_settings`
        """
            .trimIndent(),
    )
    connection.execSQL("DROP TABLE `general_settings`")
    connection.execSQL("ALTER TABLE `_legacy_general_settings` RENAME TO `general_settings`")
}

private fun rebuildProxySettings(connection: SQLiteConnection) {
    connection.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `_legacy_proxy_settings` (
            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `socks5_proxy_enabled` INTEGER NOT NULL DEFAULT 1,
            `socks5_proxy_bind_address` TEXT,
            `http_proxy_enable` INTEGER NOT NULL DEFAULT 1,
            `allow_socks4` INTEGER NOT NULL DEFAULT 0,
            `http_proxy_bind_address` TEXT,
            `proxy_username` TEXT,
            `proxy_password` TEXT
        )
        """
            .trimIndent(),
    )
    connection.execSQL(
        """
        INSERT INTO `_legacy_proxy_settings` (`id`, `socks5_proxy_enabled`, `socks5_proxy_bind_address`, `http_proxy_enable`, `allow_socks4`, `http_proxy_bind_address`, `proxy_username`, `proxy_password`)
        SELECT `id`, `socks5_proxy_enabled`, `socks5_proxy_bind_address`, `http_proxy_enable`, `allow_socks4`, `http_proxy_bind_address`, `proxy_username`, `proxy_password`
        FROM `proxy_settings`
        """
            .trimIndent(),
    )
    connection.execSQL("DROP TABLE `proxy_settings`")
    connection.execSQL("ALTER TABLE `_legacy_proxy_settings` RENAME TO `proxy_settings`")
}
