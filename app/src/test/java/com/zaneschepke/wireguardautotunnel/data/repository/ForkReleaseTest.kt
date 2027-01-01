package com.zaneschepke.wireguardautotunnel.data.repository

import com.zaneschepke.wireguardautotunnel.data.entity.Asset
import com.zaneschepke.wireguardautotunnel.data.entity.GitHubRelease
import org.junit.Assert.*
import org.junit.Test

class ForkReleaseTest {
    private val version = "5.9.1-compat.2-fix6"
    private val name = "WG-Tunnel-$version-arm64.apk"
    private val apk =
        Asset(
            name,
            "https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v$version/$name",
        )
    private val release =
        GitHubRelease(
            "v$version",
            assets =
                listOf(
                    Asset("WG-Tunnel-DNS-Guard-v1.0.1-arm64.zip", ""),
                    apk,
                    Asset("SHA256SUMS.txt", ""),
                ),
        )
    private val arm = listOf("arm64-v8a", "armeabi-v7a")

    @Test
    fun selectsOnlyTheStandaloneForkApk() {
        val choice = ForkRelease.select(release, arm)
        assertEquals(apk, choice?.asset)
        assertEquals(version, choice?.version)
        assertNull(ForkRelease.select(release, listOf("x86_64", "armeabi-v7a")))
    }

    @Test
    fun rejectsForeignAndMismatchedAssets() {
        assertNull(ForkRelease.select(release.copy(tagName = "v5.9.1-compat.2-fix7"), arm))
        assertNull(
            ForkRelease.select(
                release.copy(
                    assets =
                        listOf(
                            apk.copy(
                                browserDownloadUrl =
                                    "https://github.com/wgtunnel/android/releases/download/v$version/$name",
                            ),
                        ),
                ),
                arm,
            ),
        )
        assertNull(
            ForkRelease.select(
                release.copy(
                    assets = listOf(apk.copy(name = "wgtunnel-standalone-v$version-arm64.apk")),
                ),
                arm,
            ),
        )
        assertNull(ForkRelease.select(release.copy(tagName = "nightly"), arm))
    }

    @Test
    fun comparesNumericFixAndBaseVersions() {
        assertTrue(ForkRelease.isNewer("v5.9.1-compat.2-fix10", "5.9.1-compat.2-fix9"))
        assertTrue(ForkRelease.isNewer(version, "5.9.1-compat.2-fix5"))
        assertTrue(ForkRelease.isNewer(version, "5.9.1-compat.2"))
        assertFalse(ForkRelease.isNewer(version, version))
        assertFalse(ForkRelease.isNewer(version, "5.9.1-compat.3"))
        assertFalse(ForkRelease.isNewer(version, "5.10.0-compat.1"))
        assertFalse(ForkRelease.isNewer("5.9.9", version))
        assertFalse(ForkRelease.isNewer("5.9.1-compat.2-fix999999999999", version))
    }
}
