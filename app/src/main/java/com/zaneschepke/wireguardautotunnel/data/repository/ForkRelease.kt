package com.zaneschepke.wireguardautotunnel.data.repository

import com.zaneschepke.wireguardautotunnel.data.entity.GitHubRelease

/** The fork publishes an ARM64 standalone APK and a separate, optional root module. */
internal object ForkRelease {
    const val OWNER = "pixelbrook-lab"
    const val REPO = "wgtunnel-compatibility-private"
    const val URL = "https://github.com/$OWNER/$REPO/releases"

    private val versionPattern = Regex("""(\d+)\.(\d+)\.(\d+)-compat\.(\d+)(?:-fix(\d+))?""")

    private fun parts(value: String): List<Int>? {
        val match = versionPattern.matchEntire(value.removePrefix("v")) ?: return null
        return match.groupValues.drop(1).map {
            if (it.isEmpty()) 0 else it.toIntOrNull() ?: return null
        }
    }

    // In this branch fix10 is more recent than fix9, including in prerelease suffixes.
    fun isNewer(candidate: String, installed: String): Boolean {
        val next = parts(candidate) ?: return false
        val current = parts(installed) ?: return false
        for (i in next.indices) {
            if (next[i] != current[i]) return next[i] > current[i]
        }
        return false
    }

    fun select(release: GitHubRelease, abis: List<String>): ApkChoice? {
        if ("arm64-v8a" !in abis) return null
        val tag = release.tagName
        if (!tag.startsWith("v") || parts(tag) == null) return null
        val version = tag.removePrefix("v")
        val name = "WG-Tunnel-$version-arm64.apk"
        val asset =
            release.assets.singleOrNull {
                it.name == name && it.browserDownloadUrl == "$URL/download/$tag/$name"
            } ?: return null
        return ApkChoice(asset, version)
    }
}
