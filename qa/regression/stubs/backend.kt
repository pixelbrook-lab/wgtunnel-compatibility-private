package com.zaneschepke.tunnel.state
data class ActiveTunnel(val interfaceName: String? = "wg0")
data class BackendStatus(val activeTunnels: Map<Int, ActiveTunnel> = emptyMap())
