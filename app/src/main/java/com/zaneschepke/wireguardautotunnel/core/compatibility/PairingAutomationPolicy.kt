package com.zaneschepke.wireguardautotunnel.core.compatibility

/** A short-lived, user-requested Settings workflow. Never used outside pairing. */
class PairingAutomationPolicy(private val startMs: Long) {
    enum class Action { OPEN_WIRELESS, ENABLE_WIRELESS, CONFIRM_NETWORK, OPEN_PAIRING }
    private val attempted = mutableSetOf<Action>()
    fun permit(action: Action, nowMs: Long): Boolean =
        nowMs >= startMs && nowMs - startMs <= 60000 && attempted.add(action)
    fun expired(nowMs: Long): Boolean = nowMs < startMs || nowMs - startMs > 60000
    companion object {
        fun pairingEntry(text: String): Boolean = text.trim().lowercase() in setOf(
            "pair device with pairing code", "使用配对码配对设备", "通过配对码配对设备", "使用配对码配对")
        fun wirelessEntry(text: String): Boolean = text.trim().lowercase() in setOf("wireless debugging", "无线调试")
        fun wirelessToggle(text: String): Boolean = text.trim().lowercase() in setOf(
            "use wireless debugging", "使用无线调试", "wireless debugging", "无线调试")
        fun networkConfirmation(texts: Collection<String>): Boolean = texts.any {
            val text = it.lowercase()
            "allow wireless debugging on this network" in text || "允许通过此网络进行无线调试" in text || "允许在此网络上进行无线调试" in text
        }
    }
}
