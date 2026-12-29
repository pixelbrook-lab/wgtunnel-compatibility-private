package com.zaneschepke.wireguardautotunnel.core.compat

/**
 * A second lookup after the real WG lookup, before Android's physical defaults. Its unreachable
 * routes are not bound to the device, so deleting the WG device or its routes cannot silently make
 * these UIDs follow the Wi-Fi/cellular default. This is not Android Lockdown. Never convert an
 * empty allowlist into all UIDs.
 */
internal object SelectedAppGuard {
    const val PRIORITY = KernelTunnelPlanBuilder.PREF_UID_INCLUDE + 1
    private const val OFFSET = 400_000_000
    private val tables = OFFSET..(OFFSET + 0x0fffffff)

    fun tableFor(resources: KernelTunnelResources): Int = OFFSET + resources.id.take(7).toInt(16)

    fun eligible(plan: KernelTunnelRoutePlan): Boolean =
        plan.explicitAllowlist &&
            plan.tunnelUidRanges.isNotEmpty() &&
            plan.ipv4Addresses.isNotEmpty() &&
            "0.0.0.0/0" in plan.ipv4AllowedIps &&
            (!plan.hasIpv6Route || "::/0" in plan.ipv6AllowedIps) &&
            plan.tunnelUidRanges.all { span ->
                !span.isEmpty() &&
                    span.first >= 10000 &&
                    span.first / 100000 == span.last / 100000 &&
                    span.first % 100000 >= 10000 &&
                    span.last % 100000 <= 29999
            }

    fun parseJournal(lines: List<String>): List<Int> =
        lines
            .map { it.toInt().also { table -> require(table in tables) } }
            .distinct()
            .also { require(it.size in 1..2) }

    fun vacant(table: Int): String = buildString {
        require(table in tables)
        appendLine("set -e")
        for (family in listOf("-4", "-6")) {
            appendLine("rules=$(ip $family rule show)")
            appendLine("routes=$(ip $family route show table all)")
            appendLine(
                "if printf '%s\\n' \"\$rules\" \"\$routes\" | " +
                    "grep -Eq '(lookup|table)[[:space:]]+$table([[:space:]]|$)'; then exit 1; fi",
            )
        }
    }

    fun present(table: Int): String = buildString {
        require(table in tables)
        appendLine("set -e")
        for (family in listOf("-4", "-6")) {
            appendLine(
                "ip $family rule show | grep -Eq '^$PRIORITY:.*iif lo uidrange .*lookup[[:space:]]+$table([[:space:]]|$)'",
            )
            appendLine(
                "ip $family route show table $table | grep -Eq '^unreachable default([[:space:]]|$)'",
            )
        }
    }

    fun install(plan: KernelTunnelRoutePlan): String = buildString {
        require(eligible(plan))
        val table = tableFor(plan.resources)
        appendLine("set -e")
        for (family in listOf("-4", "-6")) {
            appendLine("ip $family -batch - <<'WG_GUARD'")
            appendLine("route add unreachable default table $table")
            plan.tunnelUidRanges.forEach { span ->
                appendLine(
                    "rule add pref $PRIORITY iif lo uidrange ${span.first}-${span.last} lookup $table",
                )
            }
            appendLine("WG_GUARD")
            appendLine("rules=$(ip $family rule show)")
            appendLine(
                "test \"$(printf '%s\\n' \"\$rules\" | grep -Ec '^$PRIORITY:.*lookup[[:space:]]+$table([[:space:]]|$)')\" -eq ${plan.tunnelUidRanges.size}",
            )
        }
        append(present(table))
    }

    // Only touch the reserved priority, local traffic and this journal's unique table.
    // A missing half after a failed batch is expected. Never flush another table.
    fun remove(table: Int): String = buildString {
        require(table in tables)
        appendLine("set -e")
        for (family in listOf("-4", "-6")) {
            appendLine("rules=$(ip $family rule show)")
            appendLine(
                "printf '%s\\n' \"\$rules\" | awk '/^$PRIORITY:[[:space:]]/ && /iif lo uidrange/ && /lookup[[:space:]]+$table([[:space:]]|$)/ {print \"rule del pref $PRIORITY iif lo lookup $table\"}' | ip $family -batch -",
            )
            appendLine("rules=$(ip $family rule show)")
            appendLine(
                "if printf '%s\\n' \"\$rules\" | grep -Eq 'lookup[[:space:]]+$table([[:space:]]|$)'; then exit 1; fi",
            )
            appendLine("ip $family route del unreachable default table $table 2>/dev/null || true")
        }
        append(vacant(table))
    }
}
