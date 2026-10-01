package com.zaneschepke.wireguardautotunnel.domain.state
import com.zaneschepke.wireguardautotunnel.domain.model.*
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.tunnel.state.BackendStatus
data class NetworkState(val activeNetwork: ActiveNetwork=ActiveNetwork.Wifi(), val hasUsableNetwork: Boolean=true)
data class AutoTunnelState(val networkState: NetworkState=NetworkState(), val settings: AutoTunnelSettings=AutoTunnelSettings(),
 val backendStatus: BackendStatus=BackendStatus(), val tunnels: List<TunnelConfig> = emptyList())
