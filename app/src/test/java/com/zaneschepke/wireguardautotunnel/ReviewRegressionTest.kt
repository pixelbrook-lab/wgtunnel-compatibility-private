package com.zaneschepke.wireguardautotunnel

import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.parser.Config
import com.wgtunnel.parser.InterfaceSection
import com.zaneschepke.wireguardautotunnel.core.orchestration.withResolverAccess
import com.zaneschepke.wireguardautotunnel.data.backup.BackupArchive
import com.zaneschepke.wireguardautotunnel.data.backup.DecodedBackup
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.util.extensions.generateUniquelyNamedConfigs
import org.junit.Assert.*
import org.junit.Test

class ReviewRegressionTest {
    @Test
    fun preserveUnusedNumberedName() {
        val cfg = TunnelConfig(name = "Tokyo (1)")
        val names = generateUniquelyNamedConfigs(listOf(cfg, cfg, cfg), emptyList()).map { it.name }
        assertEquals(listOf("Tokyo (1)", "Tokyo (2)", "Tokyo (3)"), names)
    }

    @Test
    fun rejectUnversionedSqliteBeforeRestore() {
        val bytes = ByteArray(4096)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        assertEquals(DecodedBackup.Invalid, BackupArchive.read(bytes, "sample.sqlite3", null, 42))
    }

    @Test
    fun addResolverUidToEncryptedAllowlistOnlyAtRuntime() {
        val iface = InterfaceSection(privateKey = "test", includedApplications = listOf("app"))
        val cfg = Config(`interface` = iface, peers = emptyList())
        val dns = TunnelDnsConfig(defaultTransport = "doh")
        val updated = cfg.withResolverAccess(dns, "owner")
        assertEquals(listOf("app", "owner"), updated.`interface`.allIncludedApps)
        assertSame(updated, updated.withResolverAccess(dns, "owner"))
        assertEquals(listOf("app"), cfg.`interface`.allIncludedApps)
        assertSame(cfg, cfg.withResolverAccess(null, "owner"))
        assertSame(
            cfg,
            cfg.withResolverAccess(TunnelDnsConfig(defaultTransport = "plain"), "owner"),
        )
        val all = cfg.copy(`interface` = iface.copy(includedApplications = null))
        assertSame(all, all.withResolverAccess(dns, "owner"))
    }
}
