package com.zaneschepke.networkmonitor
sealed interface ActiveNetwork {
    data class Wifi(val ssid: String="wifi",val bssid: String="aa:bb",val requiresCaptivePortalLogin: Boolean=false): ActiveNetwork
    data object Cellular: ActiveNetwork
    data object Ethernet: ActiveNetwork
    data object Disconnected: ActiveNetwork
}
