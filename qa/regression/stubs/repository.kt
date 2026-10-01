package com.zaneschepke.wireguardautotunnel.domain.repository
import kotlinx.coroutines.flow.MutableStateFlow
import com.zaneschepke.wireguardautotunnel.domain.model.*
class GeneralSettingRepository { val flow=MutableStateFlow(GeneralSettings()) }
class TunnelRepository {
 var config: TunnelConfig? = TunnelConfig()
 var getHook: suspend () -> Unit = {}
 suspend fun getById(id: Int): TunnelConfig? { getHook(); return config }
}
