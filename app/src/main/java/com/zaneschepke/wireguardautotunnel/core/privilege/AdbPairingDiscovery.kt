package com.zaneschepke.wireguardautotunnel.core.privilege

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.zaneschepke.wireguardautotunnel.util.permission.LocalNetworkPermissionHelper
import java.net.InetAddress
import timber.log.Timber

/** Short-lived mDNS discovery, scoped to one Wireless Debugging pairing attempt. */
class AdbPairingDiscovery(context: Context) {
    data class Endpoint(val host: String, val port: Int, val serviceName: String)

    private class Session {
        var listener: NsdManager.DiscoveryListener? = null
        var timeout: Runnable? = null
        var multicastLock: WifiManager.MulticastLock? = null
        var resolving = false
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    // All ownership changes and callbacks are serialized on Main. Late callbacks only carry
    // their own session and can never stop or publish a result for a newer attempt.
    private var activeSession: Session? = null

    fun discover(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        onFound: (Endpoint) -> Unit,
        onError: (String) -> Unit,
    ) = onMain {
        stopCurrentSession()
        if (!LocalNetworkPermissionHelper.isPermissionGranted(appContext)) {
            onError("需要允许“附近设备/本地网络”权限才能自动发现无线调试配对端口")
            return@onMain
        }
        if (nsdManager == null) {
            onError("系统不支持无线调试自动发现，请使用手动配对")
            return@onMain
        }
        val session = Session()
        activeSession = session
        acquireMulticastLock(session)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) = onMain {
                if (activeSession !== session) return@onMain
                if (serviceInfo.serviceType.removeSuffix(".") != PAIRING_SERVICE_TYPE) return@onMain
                resolve(session, serviceInfo, onFound, onError)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = onMain {
                finishWithError(session, "无法启动无线调试自动发现（错误 $errorCode）", onError)
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.w("SystemPrivilege PAIR_DISCOVERY_STOP_FAILED code=$errorCode")
            }
        }
        session.listener = listener
        // Install timeout before discovery: even a synchronous failure/result can clean it up.
        session.timeout = Runnable {
            finishWithError(
                session,
                "未自动发现配对端口，请在系统页面点“使用配对码配对设备”后重试，或使用手动配对",
                onError,
            )
        }
        mainHandler.postDelayed(session.timeout!!, timeoutMs.coerceAtLeast(1L))
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Timber.w(e, "SystemPrivilege PAIR_DISCOVERY_START_EXCEPTION")
            finishWithError(session, "无法启动无线调试自动发现：${e.message ?: "未知错误"}", onError)
        }
    }

    fun stop() = onMain { stopCurrentSession() }

    @Suppress("DEPRECATION")
    private fun resolve(
        session: Session,
        serviceInfo: NsdServiceInfo,
        onFound: (Endpoint) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (session.resolving || activeSession !== session) return
        session.resolving = true
        try {
            nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = onMain {
                    if (activeSession !== session) return@onMain
                    session.resolving = false
                    Timber.w("SystemPrivilege PAIR_DISCOVERY_RESOLVE_FAILED code=$errorCode")
                }
                override fun onServiceResolved(resolved: NsdServiceInfo) = onMain {
                    if (activeSession !== session) return@onMain
                    session.resolving = false
                    val address = resolved.preferredAddress()
                    val port = resolved.port
                    if (address.isNullOrBlank() || port !in 1..65535) {
                        finishWithError(session, "已发现无线调试，但无法读取配对地址", onError)
                        return@onMain
                    }
                    val endpoint = Endpoint(address, port, resolved.serviceName.orEmpty())
                    stopCurrentSession()
                    onFound(endpoint)
                }
            })
        } catch (e: Exception) {
            session.resolving = false
            Timber.w(e, "SystemPrivilege PAIR_DISCOVERY_RESOLVE_EXCEPTION")
        }
    }

    private fun finishWithError(session: Session, message: String, onError: (String) -> Unit) {
        if (activeSession !== session) return
        stopCurrentSession()
        onError(message)
    }

    private fun stopCurrentSession() {
        val session = activeSession ?: return
        // Invalidate before releasing resources or invoking platform methods (which may callback).
        activeSession = null
        session.timeout?.let(mainHandler::removeCallbacks)
        session.listener?.let { listener -> runCatching { nsdManager?.stopServiceDiscovery(listener) } }
        runCatching { session.multicastLock?.takeIf { it.isHeld }?.release() }
    }

    private fun acquireMulticastLock(session: Session) {
        runCatching {
            val lock = wifiManager?.createMulticastLock("wgtunnel-adb-pairing") ?: return@runCatching
            session.multicastLock = lock
            lock.setReferenceCounted(false)
            lock.acquire()
        }.onFailure { Timber.w(it, "SystemPrivilege PAIR_DISCOVERY_MULTICAST_LOCK_FAILED") }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) action() else mainHandler.post { action() }
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.preferredAddress(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            hostAddresses.firstOrNull(::isUsableAddress)?.hostAddress?.let { return it }
        }
        return host?.takeIf(::isUsableAddress)?.hostAddress
    }

    private fun isUsableAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isMulticastAddress

    companion object {
        private const val PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp"
        private const val SERVICE_TYPE = "$PAIRING_SERVICE_TYPE."
        const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}
