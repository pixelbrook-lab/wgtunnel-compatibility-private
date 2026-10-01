package com.zaneschepke.wireguardautotunnel.core.orchestration
import kotlinx.coroutines.flow.MutableStateFlow
import com.zaneschepke.tunnel.state.*
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
class TunnelCoordinator {
 val backendStatus=MutableStateFlow(BackendStatus(mapOf(1 to ActiveTunnel())))
 var stops=0; var starts=0
 var stopHook: suspend () -> Unit = {}
 var startHook: suspend () -> Unit = {}
 suspend fun stopTunnel(id: Int, source: TunnelActionSource) { stops++; stopHook(); backendStatus.value=BackendStatus() }
 suspend fun startTunnel(config: TunnelConfig, source: TunnelActionSource) { starts++; startHook(); backendStatus.value=BackendStatus(mapOf(config.id to ActiveTunnel())) }
}
