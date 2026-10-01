package com.zaneschepke.wireguardautotunnel.domain.model
data class TunnelConfig(val id: Int=1, val name: String="one", val isEthernetTunnel: Boolean=false,
 val isMobileDataTunnel: Boolean=false, val isPrimaryTunnel: Boolean=false,
 val tunnelBSSIDs: List<String> = emptyList(), val tunnelNetworks: List<String> = emptyList())
data class AutoTunnelSettings(val disableTunnelOnCaptivePortal: Boolean=false, val isStopOnNoInternetEnabled: Boolean=false,
 val isTunnelOnEthernetEnabled: Boolean=false, val isTunnelOnMobileDataEnabled: Boolean=false,
 val isTunnelOnWifiEnabled: Boolean=true, val isWildcardsEnabled: Boolean=false,
 val trustedNetworkSSIDs: List<String> = emptyList(), val trustedNetworkBSSIDs: List<String> = emptyList())
data class GeneralSettings(val compatibilityModeEnabled: Boolean=false, val compatibilityPackages: String="",
 val restoreDelayMs: Long=0, val hideFromRecents: Boolean=false)
