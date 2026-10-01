package com.zaneschepke.wireguardautotunnel.core.compatibility

import org.json.JSONArray

/**
 * Single parser for the persisted compatibility package list.
 *
 * GeneralSettings stores this value as a JSON array. Keeping one implementation prevents the
 * foreground monitor, privileged monitor, and VPN routing layer from silently disagreeing about
 * which packages are enabled. Invalid persisted data is treated as an empty set, matching the
 * existing fail-safe behavior.
 *
 * The repository emits the whole settings object when any setting changes. A one-entry cache avoids
 * reparsing the same JSON in several managers for unrelated settings updates. The returned set is
 * never mutated by callers.
 */
object CompatibilityPackageParser {
    @Volatile private var cachedRaw: String? = null
    private var cachedValue: Set<String> = emptySet()

    fun parse(raw: String): Set<String> {
        if (cachedRaw == raw) return cachedValue
        return synchronized(this) {
            if (cachedRaw == raw) {
                cachedValue
            } else {
                parseUncached(raw).also { parsed ->
                    cachedValue = parsed
                    // Publish the key last. A matching volatile read then sees cachedValue too.
                    cachedRaw = raw
                }
            }
        }
    }

    private fun parseUncached(raw: String): Set<String> =
        try {
            val array = JSONArray(raw)
            buildSet(array.length()) {
                for (index in 0 until array.length()) {
                    val packageName = array.optString(index).trim()
                    if (packageName.isNotEmpty()) add(packageName)
                }
            }
        } catch (_: Exception) {
            emptySet()
        }
}
