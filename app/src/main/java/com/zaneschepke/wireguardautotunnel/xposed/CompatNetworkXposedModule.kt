package com.zaneschepke.wireguardautotunnel.xposed

import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.Proxy
import android.util.Log
import com.zaneschepke.wireguardautotunnel.BuildConfig
import com.zaneschepke.wireguardautotunnel.core.compat.COMPAT_PREFS
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
class CompatNetworkXposedModule : XposedModule() {
    private data class Flags(val enabled: Boolean = false, val proxy: Boolean = false)

    @Volatile private var flags = Flags()
    private var systemServer = false
    private var initialized = false
    private val refreshing = Executors.newSingleThreadExecutor()
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var preferences: SharedPreferences? = null
    private var registeredMethods = 0
    private var unavailableMethods = 0

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        systemServer = param.isSystemServer
        if (systemServer) return
        val pkg = param.processName.substringBefore(':').trim()
        if (pkg.isNotEmpty()) {
            initializeForPackage(pkg, "module")
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (!param.isFirstPackage) return
        initializeForPackage(param.packageName, "loaded")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        initializeForPackage(param.packageName, "ready")
    }

    private fun initializeForPackage(pkg: String, stage: String) {
        if (apiVersion < 102 || initialized || systemServer || pkg in excludedPackages) return
        initialized = true
        val prefs = runCatching {
            getRemotePreferences(COMPAT_PREFS)
        }
            .getOrElse {
                startupLog(
                    Log.WARN,
                    "Configuration unavailable ($stage): " + it.javaClass.simpleName,
                )
                return
            }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            refreshing.execute {
                flags = runCatching { readFlags(prefs, pkg) }.getOrDefault(Flags())
            }
        }
        // Subscribe before reading so a simultaneous change cannot be missed. No methods
        // should be registered if the framework cannot supply a usable, enabled policy.
        val configured = runCatching {
            prefs.registerOnSharedPreferenceChangeListener(listener)
            flags = readFlags(prefs, pkg)
        }
        if (configured.isFailure || !flags.enabled) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            val error = configured.exceptionOrNull()
            if (error == null)
                startupLog(Log.INFO, "Policy inactive ($stage); skipped initialization")
            else
                startupLog(
                    Log.WARN,
                    "Configuration unavailable ($stage): " + error.javaClass.simpleName,
                )
            return
        }
        preferences = prefs
        preferenceListener = listener
        installHooks()
        startupLog(
            if (unavailableMethods == 0) Log.INFO else Log.WARN,
            "Method registration finished ($stage): registered=$registeredMethods unavailable=$unavailableMethods",
        )
    }

    private fun readFlags(prefs: SharedPreferences, pkg: String): Flags =
        Flags(
            prefs.getBoolean("enabled", false) &&
                pkg in prefs.getStringSet("eligiblePackages", emptySet()).orEmpty() &&
                pkg !in prefs.getStringSet("forcePausePackages", emptySet()).orEmpty(),
            prefs.getBoolean("excludeProxyProps", true),
        )

    private fun startupLog(priority: Int, message: String) {
        runCatching { log(priority, "WGCompatInit", message) }
    }

    private fun installHooks() {
        val int = Int::class.javaPrimitiveType!!
        val string = String::class.java
        val caps = NetworkCapabilities::class.java
        val manager = ConnectivityManager::class.java
        val linkProps = LinkProperties::class.java
        val netIface = NetworkInterface::class.java

        install(caps, "hasTransport", int) {
            if (
                flags.enabled &&
                    observing.get() != true &&
                    it.getArg(0) == NetworkCapabilities.TRANSPORT_VPN
            )
                false
            else it.proceed()
        }
        install(caps, "hasCapability", int) {
            if (flags.enabled && it.getArg(0) == NetworkCapabilities.NET_CAPABILITY_NOT_VPN) true
            else it.proceed()
        }
        install(caps, "getTransportTypes") {
            val result = it.proceed() as? IntArray
            if (flags.enabled && observing.get() != true)
                result?.filter { id -> id != NetworkCapabilities.TRANSPORT_VPN }?.toIntArray()
            else result
        }
        install(caps, "toString") {
            val result = it.proceed() as? String
            if (flags.enabled && result != null) sanitizeCapabilitiesString(result) else result
        }
        install(manager, "getAllNetworks") {
            @Suppress("UNCHECKED_CAST") val result = it.proceed() as? Array<Network>
            val cm = it.thisObject as? ConnectivityManager
            if (flags.enabled && result != null && cm != null && observing.get() != true) {
                observing.set(true)
                try {
                    result
                        .filterNot { net ->
                            runCatching {
                                    cm.getNetworkCapabilities(net)
                                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                                }
                                .getOrDefault(false)
                        }
                        .toTypedArray()
                } finally {
                    observing.remove()
                }
            } else result
        }
        install(manager, "getActiveNetworkInfo") {
            val info = it.proceed() as? NetworkInfo
            if (flags.enabled && info?.type == ConnectivityManager.TYPE_VPN) null else info
        }
        install(manager, "getNetworkInfo", int) {
            if (flags.enabled && it.getArg(0) == ConnectivityManager.TYPE_VPN) null
            else it.proceed()
        }
        install(manager, "getAllNetworkInfo") {
            @Suppress("UNCHECKED_CAST") val result = it.proceed() as? Array<NetworkInfo>
            if (flags.enabled)
                result
                    ?.filterNot { info -> info.type == ConnectivityManager.TYPE_VPN }
                    ?.toTypedArray()
            else result
        }
        install(linkProps, "getInterfaceName") {
            val result = it.proceed() as? String
            if (flags.enabled && isVirtual(result)) null else result
        }
        install(linkProps, "toString") {
            val result = it.proceed() as? String
            if (flags.enabled && result != null) sanitizeLinkPropertiesString(result) else result
        }
        install(netIface, "getNetworkInterfaces") {
            @Suppress("UNCHECKED_CAST")
            val result = it.proceed() as? java.util.Enumeration<NetworkInterface>
            if (flags.enabled && result != null)
                Collections.enumeration(
                    result.asSequence().filterNot { iface -> isVirtual(iface.name) }.toList(),
                )
            else result
        }
        install(netIface, "getByName", string) {
            if (flags.enabled && isVirtual(it.getArg(0) as? String)) null else it.proceed()
        }
        install(netIface, "getByInetAddress", InetAddress::class.java) {
            val iface = it.proceed() as? NetworkInterface
            if (flags.enabled && isVirtual(iface?.name)) null else iface
        }

        install(System::class.java, "getProperty", string) {
            if (flags.enabled && flags.proxy && it.getArg(0) in proxyKeys) null else it.proceed()
        }
        install(System::class.java, "getProperty", string, string) {
            if (flags.enabled && flags.proxy && it.getArg(0) in proxyKeys) it.getArg(1)
            else it.proceed()
        }
        install(Proxy::class.java, "getDefaultHost") {
            if (flags.enabled && flags.proxy) null else it.proceed()
        }
        install(Proxy::class.java, "getDefaultPort") {
            if (flags.enabled && flags.proxy) -1 else it.proceed()
        }
    }

    private fun install(
        type: Class<*>,
        name: String,
        vararg parameters: Class<*>,
        interceptor: (Chain) -> Any?,
    ) {
        runCatching {
            hook(type.getDeclaredMethod(name, *parameters)).intercept { interceptor(it) }
        }
            .onSuccess { registeredMethods++ }
            .onFailure { unavailableMethods++ }
    }

    private fun isVirtual(name: String?) = name != null && virtualInterface.matches(name)

    companion object {
        private val excludedPackages =
            setOf(
                BuildConfig.APPLICATION_ID,
                "android",
                "com.android.systemui",
                "system_server",
            )
        val virtualInterface = Regex("^(tun|wg|ppp|ipsec|tap)\\d*$")
        private val transportsVpnRegex = Regex("Transports:\\s*([^\\s\\]]+)")
        private val linkVirtualIfaceRegex =
            Regex("InterfaceName:\\s*(?:tun|wg|ppp|ipsec|tap)\\d*\\b")
        val proxyKeys =
            setOf<Any>(
                "http.proxyHost",
                "http.proxyPort",
                "https.proxyHost",
                "https.proxyPort",
                "socksProxyHost",
                "socksProxyPort",
            )
        val observing = ThreadLocal<Boolean>()

        @JvmStatic
        fun sanitizeCapabilitiesString(raw: String): String {
            if (!raw.contains("VPN")) return raw
            return transportsVpnRegex.replace(raw) { match ->
                val kept = match.groupValues[1].split('|').filter { it.isNotEmpty() && it != "VPN" }
                "Transports: " + if (kept.isEmpty()) "NONE" else kept.joinToString("|")
            }
        }

        @JvmStatic
        fun sanitizeLinkPropertiesString(raw: String): String =
            if (linkVirtualIfaceRegex.containsMatchIn(raw)) {
                linkVirtualIfaceRegex.replace(raw, "InterfaceName: null")
            } else raw
    }
}
