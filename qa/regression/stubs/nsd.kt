package android.net.nsd
import java.net.InetAddress
class NsdServiceInfo {
    var serviceType: String = "_adb-tls-pairing._tcp."
    var serviceName: String? = "local"
    var port: Int = 12345
    var host: InetAddress? = InetAddress.getByName("192.168.1.7")
    var hostAddresses: List<InetAddress> = listOf(host!!)
}
class NsdManager {
    interface DiscoveryListener {
        fun onDiscoveryStarted(serviceType: String)
        fun onServiceFound(info: NsdServiceInfo)
        fun onServiceLost(info: NsdServiceInfo)
        fun onDiscoveryStopped(serviceType: String)
        fun onStartDiscoveryFailed(serviceType: String, errorCode: Int)
        fun onStopDiscoveryFailed(serviceType: String, errorCode: Int)
    }
    interface ResolveListener {
        fun onResolveFailed(info: NsdServiceInfo, errorCode: Int)
        fun onServiceResolved(info: NsdServiceInfo)
    }
    val discoveries=mutableListOf<DiscoveryListener>()
    val resolves=mutableListOf<ResolveListener>()
    val stopped=mutableListOf<DiscoveryListener>()
    var startError=false
    var synchronousFailure=false
    var resolveError=false
    fun discoverServices(type: String, protocol: Int, listener: DiscoveryListener) {
        discoveries.add(listener)
        if(startError) throw IllegalStateException("start failed")
        if(synchronousFailure) listener.onStartDiscoveryFailed(type, 3)
    }
    fun stopServiceDiscovery(listener: DiscoveryListener) { stopped.add(listener) }
    fun resolveService(info: NsdServiceInfo, listener: ResolveListener) {
        if(resolveError) throw IllegalStateException("resolve failed")
        resolves.add(listener)
    }
    companion object { const val PROTOCOL_DNS_SD=1 }
}
