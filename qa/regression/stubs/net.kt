package android.net
class Network
class NetworkCapabilities {
    fun hasTransport(transport: Int) = true
    companion object { const val NET_CAPABILITY_NOT_VPN=1; const val TRANSPORT_VPN=4 }
}
class NetworkRequest {
    class Builder {
        fun removeCapability(value: Int)=this
        fun addTransportType(value: Int)=this
        fun build()=NetworkRequest()
    }
}
class ConnectivityManager {
    var visible=true
    val allNetworks: Array<Network> get() = if (visible) arrayOf(Network()) else emptyArray()
    val callbacks=mutableListOf<NetworkCallback>()
    fun getNetworkCapabilities(network: Network)=NetworkCapabilities()
    fun registerNetworkCallback(request: NetworkRequest, callback: NetworkCallback) { callbacks.add(callback) }
    fun unregisterNetworkCallback(callback: NetworkCallback) { callbacks.remove(callback) }
    open class NetworkCallback {
        open fun onLost(network: Network) {}
        open fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {}
    }
}
