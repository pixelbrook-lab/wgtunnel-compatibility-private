package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.NetworkInterface
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One-shot, user-triggered VPN visibility diagnostic using ordinary application APIs.
 *
 * Nothing here runs in the background. It deliberately does not use root/ADB so the result is close
 * to what a normal third-party application can observe through public Android networking APIs.
 */
object VpnDetectionDiagnostics {
    data class Snapshot(
        val activeNetworkIsVpn: Boolean,
        val visibleNetworkCount: Int,
        val visibleVpnNetworkCount: Int,
        val activeTransports: List<String>,
        val activeDnsServers: List<String>,
        val activeProxy: String?,
        val vpnLikeInterfaces: List<String>,
    )

    suspend fun capture(context: Context): Snapshot =
        withContext(Dispatchers.IO) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val activeNetwork = cm.activeNetwork
            val activeCaps = activeNetwork?.let(cm::getNetworkCapabilities)
            val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
            val vpnNetworks =
                networks.count { network ->
                    runCatching {
                            cm.getNetworkCapabilities(network)
                                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                        }
                        .getOrDefault(false)
                }

            val transports = buildList {
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
            }

            val linkProperties = activeNetwork?.let(cm::getLinkProperties)
            val dns = linkProperties?.dnsServers.orEmpty().map { it.hostAddress ?: it.toString() }
            val proxy =
                linkProperties?.httpProxy?.let { proxyInfo ->
                    buildString {
                        append(proxyInfo.host ?: "")
                        if (proxyInfo.port > 0) append(':').append(proxyInfo.port)
                    }.takeIf { it.isNotBlank() }
                }
            val interfaceHints =
                runCatching {
                        Collections.list(NetworkInterface.getNetworkInterfaces())
                            .mapNotNull { it.name }
                            .filter { name ->
                                val lower = name.lowercase()
                                lower.startsWith("tun") ||
                                    lower.startsWith("wg") ||
                                    lower.contains("vpn") ||
                                    lower.startsWith("ppp")
                            }
                    }
                    .getOrDefault(emptyList())

            Snapshot(
                activeNetworkIsVpn =
                    activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
                visibleNetworkCount = networks.size,
                visibleVpnNetworkCount = vpnNetworks,
                activeTransports = transports,
                activeDnsServers = dns,
                activeProxy = proxy,
                vpnLikeInterfaces = interfaceHints,
            )
        }
}
