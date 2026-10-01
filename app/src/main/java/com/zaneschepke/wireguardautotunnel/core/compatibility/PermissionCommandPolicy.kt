package com.zaneschepke.wireguardautotunnel.core.compatibility

/** Only explicit, typed operations reach the shell. No arbitrary permission/command input. */
object PermissionCommandPolicy {
    enum class Kind { RUNTIME, USAGE_ACCESS, OVERLAY, BATTERY }
    data class Request(val kind: Kind, val permission: String? = null)
    fun validPackage(value: String): Boolean =
        value.length in 3..255 && value.split('.').size >= 2 &&
            value.split('.').all { it.isNotEmpty() && it.first().let { ch -> ch.isLetter() || ch == '_' } &&
                it.all { ch -> ch.isLetterOrDigit() || ch == '_' } }
    fun command(packageName: String, request: Request, grant: Boolean, userId: Int): String {
        require(validPackage(packageName) && userId >= 0)
        val pkg = quote(packageName)
        return when (request.kind) {
            Kind.RUNTIME -> {
                val permission = requireNotNull(request.permission)
                require(permission.length in 3..255 && permission.all { it.isLetterOrDigit() || it == '.' || it == '_' })
                "pm ${if (grant) "grant" else "revoke"} --user $userId $pkg ${quote(permission)}"
            }
            Kind.USAGE_ACCESS, Kind.OVERLAY -> {
                val op = if (request.kind == Kind.USAGE_ACCESS) "GET_USAGE_STATS" else "SYSTEM_ALERT_WINDOW"
                "cmd appops set --user $userId $pkg $op ${if (grant) "allow" else "default"}"
            }
            Kind.BATTERY -> "dumpsys deviceidle whitelist ${if (grant) "+" else "-"}$packageName"
        }
    }
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
