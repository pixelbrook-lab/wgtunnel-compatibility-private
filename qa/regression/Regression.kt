@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
import android.content.Context
import android.app.Application
import android.net.ConnectivityManager
import android.net.nsd.*
import android.net.wifi.WifiManager
import android.os.*
import com.zaneschepke.wireguardautotunnel.core.privilege.AdbPairingDiscovery
import com.zaneschepke.wireguardautotunnel.core.compatibility.*
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.domain.repository.*
import com.zaneschepke.wireguardautotunnel.domain.model.*
import com.zaneschepke.wireguardautotunnel.domain.state.*
import com.zaneschepke.wireguardautotunnel.domain.events.AutoTunnelEvent
import com.zaneschepke.wireguardautotunnel.service.autotunnel.*
import com.zaneschepke.wireguardautotunnel.util.extensions.*
import com.zaneschepke.wireguardautotunnel.util.permission.LocalNetworkPermissionHelper
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.tunnel.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

private var passed=0
private val failures=mutableListOf<String>()
private fun test(name: String, block: () -> Unit) {
    try { block(); passed++; println("PASS $name") }
    catch(e: Throwable) { failures.add(name); println("FAIL $name: ${e.message}"); e.printStackTrace() }
}
private fun assertMatch(pattern: String, value: String, expected: Boolean) {
    check(pattern.transformWildcardsToRegex().matches(value)==expected) { "pattern=$pattern value=$value expected=$expected" }
}
private class PairFixture {
    val context=Context(); val nsd=NsdManager(); val wifi=WifiManager()
    val found=mutableListOf<AdbPairingDiscovery.Endpoint>(); val errors=mutableListOf<String>()
    val discovery: AdbPairingDiscovery
    init {
        Handler.reset(); LocalNetworkPermissionHelper.allowed=true
        context.services[NsdManager::class.java]=nsd; context.services[WifiManager::class.java]=wifi
        discovery=AdbPairingDiscovery(context)
    }
    fun start()=discovery.discover(onFound={found.add(it)}, onError={errors.add(it)})
    fun find() { nsd.discoveries.last().onServiceFound(NsdServiceInfo()) }
    fun success(info: NsdServiceInfo=NsdServiceInfo()) { nsd.resolves.last().onServiceResolved(info) }
    fun clean() { check(wifi.locks.none { it.isHeld }); check(Handler.delayed.isEmpty()) }
}
private class CompatFixture {
    val app=Application(); val net=ConnectivityManager(); val coordinator=TunnelCoordinator()
    val repository=TunnelRepository(); val settings=GeneralSettingRepository()
    val prefs=CompatibilityPreferences(); val holder=AutoTunnelStateHolder()
    val manager: CompatibilityModeManager
    init {
        app.services[ConnectivityManager::class.java]=net
        manager=CompatibilityModeManager(app,ForegroundAppDetector(),coordinator,repository,holder,settings,prefs)
        CompatibilityModeManager.init(manager)
    }
    suspend fun enable() { manager.setEnabled(true); manager.updatePackages(setOf("bank")) }
}
private fun CompatibilityModeManager.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible=true }.get(this)
private fun CompatibilityModeManager.setField(name: String,value: Any?) = javaClass.getDeclaredField(name).apply { isAccessible=true }.set(this,value)
private suspend fun CompatibilityModeManager.callSuspend(name: String, vararg args: Any?): Unit = suspendCoroutine { cont ->
    val method=javaClass.declaredMethods.first { it.name==name && it.parameterCount==args.size+1 }
    method.isAccessible=true
    try { val result=method.invoke(this,*args,cont); if(result!==COROUTINE_SUSPENDED) cont.resume(Unit) }
    catch(e: java.lang.reflect.InvocationTargetException) { cont.resumeWithException(e.targetException) }
}
private fun TestScope.drainRealIo(predicate: () -> Boolean) {
    repeat(100) { runCurrent(); if(predicate()) return; Thread.sleep(2) }
    runCurrent(); check(predicate()) { "IO work did not complete" }
}
private fun compatTest(name: String, block: suspend TestScope.() -> Unit) = test(name) {
    runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { block() } finally { Dispatchers.resetMain() }
    }
}
fun main() {
    compatTest("explicit launch refuses an unselected target") {
        val f=CompatFixture(); f.enable(); var opened=false
        check(!CompatibilityModeManager.launchAfterVpnPause("other") { opened=true })
        check(!opened && f.coordinator.stops==0); f.manager.destroy()
    }
    compatTest("explicit launch does not dispatch while VPN is still visible") {
        val f=CompatFixture(); f.enable(); var opened=false; var result:Boolean?=null
        CompatibilityModeManager.onPrivilegedMonitorStateChanged("test",true); runCurrent()
        val job=launch { result=CompatibilityModeManager.launchAfterVpnPause("bank") { opened=true } }
        runCurrent(); check(!opened && f.holder.compatibilityModePaused.value)
        advanceTimeBy(3100); runCurrent()
        check(job.isCompleted && result==false && !opened)
        advanceTimeBy(5000); runCurrent()
        drainRealIo { !f.holder.compatibilityModePaused.value }
        f.manager.destroy()
    }
    compatTest("disabling compatibility aborts explicit launch") {
        val f=CompatFixture(); f.enable(); var opened=false; var result:Boolean?=null
        CompatibilityModeManager.onPrivilegedMonitorStateChanged("test",true); runCurrent()
        val job=launch { result=CompatibilityModeManager.launchAfterVpnPause("bank") { opened=true } }
        runCurrent(); f.manager.setEnabled(false)
        drainRealIo { f.coordinator.starts==1 && !f.holder.compatibilityModePaused.value }
        advanceTimeBy(4100); runCurrent()
        check(job.isCompleted && result==false && !opened); f.manager.destroy()
    }
    compatTest("explicit launch requires a foreground detector for later recovery") {
        val f=CompatFixture(); f.enable(); var opened=false
        check(!CompatibilityModeManager.launchAfterVpnPause("bank") { opened=true })
        check(!opened && f.coordinator.stops==0); f.manager.destroy()
    }
    compatTest("late own activity cannot cancel a pending explicit target") {
        val f=CompatFixture(); f.enable()
        f.manager.setField("explicitLaunchPreparing",false)
        f.manager.setField("explicitLaunchCandidate","bank")
        f.manager.setField("preemptivePackage","bank")
        f.manager.setField("confirmedForegroundPackage","desktop")
        val method=f.manager.javaClass.getDeclaredMethod("handleForegroundAppChanged",String::class.java,Boolean::class.javaPrimitiveType)
        method.isAccessible=true
        method.invoke(f.manager,f.app.packageName,false)
        check(f.manager.field("confirmedForegroundPackage")=="desktop")
        check(f.manager.field("explicitLaunchCandidate")=="bank")
        f.manager.destroy()
    }
    compatTest("own activity remains a real foreground transition without an explicit target") {
        val f=CompatFixture(); f.enable()
        f.manager.setField("confirmedForegroundPackage","desktop")
        val method=f.manager.javaClass.getDeclaredMethod("handleForegroundAppChanged",String::class.java,Boolean::class.javaPrimitiveType)
        method.isAccessible=true
        method.invoke(f.manager,f.app.packageName,false)
        check(f.manager.field("confirmedForegroundPackage")==f.app.packageName)
        f.manager.destroy()
    }
    compatTest("system panel keeps the compatibility foreground beyond a fixed grace period") {
        val f=CompatFixture(); f.enable(); f.manager.setField("confirmedForegroundPackage","bank")
        val m=f.manager.javaClass.getDeclaredMethod("handleForegroundAppChanged",String::class.java,Boolean::class.javaPrimitiveType);m.isAccessible=true
        m.invoke(f.manager,"com.android.systemui",false)
        advanceTimeBy(60000);runCurrent()
        check(f.manager.field("confirmedForegroundPackage")=="bank" && f.coordinator.starts==0)
        f.manager.destroy()
    }
    compatTest("default SMS remains an adjunct of the compatibility app") {
        val f=CompatFixture(); f.enable(); f.manager.setField("confirmedForegroundPackage","bank")
        val m=f.manager.javaClass.getDeclaredMethod("handleForegroundAppChanged",String::class.java,Boolean::class.javaPrimitiveType);m.isAccessible=true
        m.invoke(f.manager,"com.android.mms",false)
        advanceTimeBy(60000);runCurrent()
        check(f.manager.field("confirmedForegroundPackage")=="bank" && f.coordinator.starts==0)
        f.manager.destroy()
    }
    compatTest("desktop is a real exit after a system panel") {
        val f=CompatFixture(); f.enable(); f.manager.setField("confirmedForegroundPackage","bank")
        val m=f.manager.javaClass.getDeclaredMethod("handleForegroundAppChanged",String::class.java,Boolean::class.javaPrimitiveType);m.isAccessible=true
        m.invoke(f.manager,"com.android.systemui",false);m.invoke(f.manager,"com.miui.home",true)
        check(f.manager.field("confirmedForegroundPackage")=="com.miui.home")
        f.manager.destroy()
    }
    test("glob literal regex metacharacters") {
        listOf("Cafe[5G]","Office(A)","A+B","a.b","x|y","a^b$","{wifi}").forEach { assertMatch(it,it,true) }
        assertMatch("a.b","axb",false); assertMatch("Office(A)","OfficeA",false)
    }
    test("glob stars and question marks") { assertMatch("Office-*","Office-5G",true); assertMatch("Wi?i","Wifi",true); assertMatch("Wi?i","Wii",false) }
    test("glob escaped wildcards and backslashes") { assertMatch("a\\*b","a*b",true); assertMatch("a\\?b","a?b",true); assertMatch("a\\\\b","a\\b",true); assertMatch("end\\","end\\",true) }
    test("glob exclusion wins regardless of rule order") {
        check(!listOf("*","!Guest*").isMatchingToWildcardList("Guest-5G"))
        check(!listOf("!Guest*","*").isMatchingToWildcardList("Guest-5G"))
        check(listOf("*","!Guest*").isMatchingToWildcardList("Home"))
        check(!listOf("!Guest*").isMatchingToWildcardList("Home"))
        check(!emptyList<String>().isMatchingToWildcardList("Home"))
    }
    test("glob cache reuse eviction and concurrent access") {
        val a="cached-*".transformWildcardsToRegex(); check(a === "cached-*".transformWildcardsToRegex())
        repeat(200) { "rule-$it".transformWildcardsToRegex() }
        val errors=java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads=List(8) { Thread { try { repeat(200) { assertMatch("[$it]*","[$it]wifi",true) } } catch(e: Throwable) { errors.add(e) } } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        check(errors.isEmpty()) { errors.toString() }
        check(a !== "cached-*".transformWildcardsToRegex())
    }
    val engine=AutoTunnelEngine()
    fun state(ssid: String="wifi", bssid: String="aa:bb", rules: List<TunnelConfig>, settings: AutoTunnelSettings=AutoTunnelSettings()) =
        AutoTunnelState(networkState=NetworkState(ActiveNetwork.Wifi(ssid,bssid)),settings=settings,tunnels=rules)
    fun starts(state: AutoTunnelState) = (engine.evaluate(state) as AutoTunnelEvent.Sync).start.map { it.id }
    test("auto tunnel BSSID priority above SSID and default") {
        check(starts(state(rules=listOf(TunnelConfig(1,isPrimaryTunnel=true),TunnelConfig(2,tunnelNetworks=listOf("wifi")),TunnelConfig(3,tunnelBSSIDs=listOf("aa:bb")))))==listOf(3))
    }
    test("auto tunnel first exact SSID match preserves ordering") { check(starts(state(rules=listOf(TunnelConfig(1,tunnelNetworks=listOf("wifi")),TunnelConfig(2,tunnelNetworks=listOf("wifi")))))==listOf(1)) }
    test("auto tunnel most specific wildcard and exclusions") {
        val rules=listOf(TunnelConfig(1,tunnelNetworks=listOf("Office-*")),TunnelConfig(2,tunnelNetworks=listOf("Office-5*")))
        check(starts(state("Office-5G",rules=rules,settings=AutoTunnelSettings(isWildcardsEnabled=true)))==listOf(2))
        val excluded=listOf(TunnelConfig(1,isPrimaryTunnel=true),TunnelConfig(2,tunnelNetworks=listOf("*","!Guest*")))
        check(starts(state("Guest",rules=excluded,settings=AutoTunnelSettings(isWildcardsEnabled=true)))==listOf(1))
    }
    test("trusted literal network does not match another SSID") {
        val settings=AutoTunnelSettings(isWildcardsEnabled=true,trustedNetworkSSIDs=listOf("a.b"))
        check(engine.evaluate(state("a.b",rules=listOf(TunnelConfig()),settings=settings))==AutoTunnelEvent.DoNothing)
        check(starts(state("axb",rules=listOf(TunnelConfig()),settings=settings))==listOf(1))
    }
    test("auto tunnel no internet captive portal and empty configs") {
        check(engine.evaluate(AutoTunnelState(networkState=NetworkState(hasUsableNetwork=false),settings=AutoTunnelSettings(isStopOnNoInternetEnabled=true)))==AutoTunnelEvent.StopAllDueToNoInternet)
        val captive=AutoTunnelState(networkState=NetworkState(ActiveNetwork.Wifi(requiresCaptivePortalLogin=true)),settings=AutoTunnelSettings(disableTunnelOnCaptivePortal=true),backendStatus=BackendStatus(mapOf(1 to ActiveTunnel())))
        check((engine.evaluate(captive) as AutoTunnelEvent.Sync).stop==setOf(1))
        check(engine.evaluate(AutoTunnelState())==AutoTunnelEvent.DoNothing)
    }
    test("pairing success releases timeout and lock exactly once") {
        val f=PairFixture(); f.start(); f.find(); f.success(); f.success(); f.clean()
        check(f.found.size==1 && f.errors.isEmpty()); check(f.wifi.locks.single().releases==1)
    }
    test("pairing old resolve cannot complete replacement session") {
        val f=PairFixture(); f.start(); f.find(); val old=f.nsd.resolves.last(); f.start()
        old.onServiceResolved(NsdServiceInfo()); check(f.found.isEmpty() && f.wifi.locks.last().isHeld)
        f.find(); f.success(); check(f.found.size==1); f.clean()
    }
    test("pairing old start failure cannot stop replacement session") {
        val f=PairFixture(); f.start(); val old=f.nsd.discoveries.last(); f.start()
        old.onStartDiscoveryFailed("old",3); check(f.errors.isEmpty() && f.wifi.locks.last().isHeld)
        f.find(); f.success(); f.clean()
    }
    test("pairing cancellation rejects late success") {
        val f=PairFixture(); f.start(); f.find(); f.discovery.stop(); f.success()
        check(f.found.isEmpty() && f.errors.isEmpty()); f.clean()
    }
    test("pairing timeout reports once then ignores callbacks") {
        val f=PairFixture(); f.start(); f.find(); Handler.timeout(); f.success(); Handler.timeout()
        check(f.errors.size==1 && f.found.isEmpty()); f.clean()
    }
    test("pairing invalid port and unusable address cleanup") {
        for(port in listOf(0,65536)) { val f=PairFixture(); f.start(); f.find(); f.success(NsdServiceInfo().apply { this.port=port }); check(f.errors.size==1); f.clean() }
        val f=PairFixture(); f.start(); f.find(); f.success(NsdServiceInfo().apply { host=null; hostAddresses=emptyList() }); check(f.errors.size==1); f.clean()
    }
    test("pairing synchronous start failure leaves no timer") {
        val f=PairFixture(); f.nsd.synchronousFailure=true; f.start(); f.clean(); Handler.timeout(); check(f.errors.size==1)
    }
    test("pairing start exception cleanup") { val f=PairFixture(); f.nsd.startError=true; f.start(); check(f.errors.size==1); f.clean() }
    test("pairing permission failure allocates no resources") { val f=PairFixture(); LocalNetworkPermissionHelper.allowed=false; f.start(); check(f.errors.size==1 && f.wifi.locks.isEmpty() && f.nsd.discoveries.isEmpty()); f.clean() }
    test("pairing missing discovery service") { val f=PairFixture(); f.context.services.remove(NsdManager::class.java); val d=AdbPairingDiscovery(f.context); d.discover(onFound={},onError={f.errors.add(it)}); check(f.errors.size==1); f.clean() }
    test("pairing exact service type filter") { val f=PairFixture(); f.start(); f.nsd.discoveries.last().onServiceFound(NsdServiceInfo().apply { serviceType="_adb-tls-pairing._tcp.fake" }); check(f.nsd.resolves.isEmpty()); f.discovery.stop(); f.clean() }
    test("pairing resolution failure permits subsequent retry") { val f=PairFixture(); f.start(); f.find(); f.nsd.resolves.last().onResolveFailed(NsdServiceInfo(),3); f.find(); f.success(); check(f.found.size==1); f.clean() }
    test("pairing background callbacks serialized after cancellation") {
        val f=PairFixture(); f.start(); f.find(); Looper.background { f.discovery.stop(); f.success() }; Handler.flush()
        check(f.found.isEmpty()); f.clean()
    }
    compatTest("disable cancels formal pause waiting for VPN disappearance") {
        val f=CompatFixture(); f.enable(); CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        check(f.holder.compatibilityModePaused.value && f.net.callbacks.isNotEmpty())
        f.manager.setEnabled(false); drainRealIo { f.coordinator.starts==1 }
        advanceTimeBy(2000); runCurrent()
        check(f.manager.compatState.value==CompatibilityModeManager.CompatState.DISABLED)
        check(!f.manager.isPaused.value && !f.holder.compatibilityModePaused.value && f.net.callbacks.isEmpty()); f.manager.destroy()
    }
    compatTest("disable cancels preemptive pause without clearing saved recovery") {
        val f=CompatFixture(); f.enable(); CompatibilityModeManager.onPreemptiveEnter("bank"); runCurrent()
        check(f.holder.compatibilityModePaused.value)
        f.manager.setEnabled(false); drainRealIo { f.coordinator.starts==1 }; advanceTimeBy(2000); runCurrent()
        check(f.manager.compatState.value==CompatibilityModeManager.CompatState.DISABLED && !f.holder.compatibilityModePaused.value); f.manager.destroy()
    }
    compatTest("mode change joins formal pause before EXCLUDE_ONLY restoration") {
        val f=CompatFixture(); f.enable(); CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        f.manager.callSuspend("updateHandlingMode",CompatibilityHandlingMode.EXCLUDE_ONLY)
        drainRealIo { f.coordinator.starts==1 && f.manager.compatState.value==CompatibilityModeManager.CompatState.IDLE }
        advanceTimeBy(2000); runCurrent(); check(!f.manager.isPaused.value && !f.holder.compatibilityModePaused.value); f.manager.destroy()
    }
    compatTest("old EXCLUDE_ONLY finally preserves a newer pause session") {
        val f=CompatFixture(); f.enable(); f.net.visible=false
        f.manager.setField("savedTunnelConfig",TunnelConfig()); f.manager.setField("savedTunnelId",1); f.manager.setField("pausedByCompat",true)
        val started=CompletableDeferred<Unit>(); val release=CompletableDeferred<Unit>()
        f.coordinator.startHook={ started.complete(Unit); release.await() }
        val method=f.manager.javaClass.getDeclaredMethod("restorePausedTunnelForExcludeOnly").apply { isAccessible=true }
        method.invoke(f.manager); drainRealIo { started.isCompleted }
        f.manager.setField("sessionGeneration",1L); f.manager.setField("savedTunnelId",99); f.holder.setCompatibilityModePaused(true)
        release.complete(Unit); drainRealIo { f.coordinator.backendStatus.value.activeTunnels.containsKey(1) }
        repeat(5) { Thread.sleep(2); runCurrent() }
        check(f.manager.field("savedTunnelId")==99 && f.holder.compatibilityModePaused.value); f.manager.destroy()
    }
    compatTest("disable clears an already confirmed paused state") {
        val f=CompatFixture(); f.enable(); f.net.visible=false
        CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        check(f.manager.isPaused.value)
        f.manager.setEnabled(false); drainRealIo { f.coordinator.starts==1 }
        check(!f.manager.isPaused.value && !f.holder.compatibilityModePaused.value)
        f.manager.destroy()
    }
    compatTest("route settings do not restart a paused tunnel") {
        val f=CompatFixture(); f.enable()
        f.manager.setField("pausedByCompat",true); f.holder.setCompatibilityModePaused(true)
        f.settings.flow.value=GeneralSettings(compatibilityModeEnabled=true,compatibilityPackages="bank,bank2")
        f.manager.startSettingsSync(); runCurrent()
        check(f.coordinator.starts==0 && f.holder.compatibilityModePaused.value)
        f.manager.destroy()
    }
    compatTest("destroy releases static singleton and cancels callbacks") {
        val f=CompatFixture(); f.enable(); f.manager.destroy()
        val companion=CompatibilityModeManager::class.java.getDeclaredField("instance").apply { isAccessible=true }
        check(companion.get(null)==null); CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent(); check(f.coordinator.stops==0)
    }
    compatTest("leaving during PAUSING restores without another foreground event") {
        val f=CompatFixture(); f.enable(); f.manager.updateRestoreDelay(0)
        CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        check(f.net.callbacks.isNotEmpty())
        CompatibilityModeManager.onForegroundAppDetected("home"); runCurrent()
        f.net.visible=false; f.net.callbacks.toList().forEach { it.onLost(android.net.Network()) }
        drainRealIo { f.coordinator.starts==1 && !f.holder.compatibilityModePaused.value }
        check(f.manager.field("confirmedForegroundPackage")=="home")
        check(f.manager.compatState.value==CompatibilityModeManager.CompatState.IDLE); f.manager.destroy()
    }
    compatTest("leaving during config lookup does not stop the VPN") {
        val f=CompatFixture(); f.enable(); val gate=CompletableDeferred<Unit>()
        f.repository.getHook={ gate.await() }
        CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        CompatibilityModeManager.onForegroundAppDetected("home"); runCurrent()
        gate.complete(Unit); runCurrent()
        check(f.coordinator.stops==0 && !f.holder.compatibilityModePaused.value); f.manager.destroy()
    }
    compatTest("delayed resume rejects the generation captured by its scheduler") {
        val f=CompatFixture(); f.enable(); f.manager.updateRestoreDelay(100)
        f.manager.setField("savedTunnelConfig",TunnelConfig()); f.manager.setField("savedTunnelId",1)
        f.manager.setField("pausedByCompat",true); f.holder.setCompatibilityModePaused(true)
        val method=f.manager.javaClass.getDeclaredMethod("scheduleResumeOnce",java.lang.Long::class.java).apply { isAccessible=true }
        method.invoke(f.manager,null); runCurrent(); f.manager.setField("sessionGeneration",10L)
        advanceTimeBy(100); runCurrent()
        check(f.coordinator.starts==0 && f.holder.compatibilityModePaused.value); f.manager.destroy()
    }
    compatTest("preemptive retry keeps VPN paused after reentering a compatibility app") {
        val f=CompatFixture(); f.enable()
        f.manager.setField("savedTunnelConfig",TunnelConfig()); f.manager.setField("savedTunnelId",1)
        f.manager.setField("pausedByCompat",true); f.manager.setField("confirmedForegroundPackage","home")
        (f.manager.field("_isPaused") as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value=true
        (f.manager.field("_compatState") as kotlinx.coroutines.flow.MutableStateFlow<CompatibilityModeManager.CompatState>).value=CompatibilityModeManager.CompatState.PAUSED
        f.holder.setCompatibilityModePaused(true)
        f.coordinator.startHook={ throw IllegalStateException("temporary failure") }
        val job=launch { f.manager.callSuspend("restoreVpnAfterTimeout","bank") }
        drainRealIo { timber.log.Timber.logs.any { it.contains("PREEMPTIVE_RESTORE_RETRY_DELAY attempt=2") } }
        CompatibilityModeManager.onForegroundAppDetected("bank"); runCurrent()
        advanceTimeBy(3000); runCurrent(); job.join()
        check(f.coordinator.starts==1 && f.holder.compatibilityModePaused.value && f.manager.isPaused.value)
        f.manager.destroy()
    }
    test("pairing success with connection failure asks for reconnect instead of re-pair") {
        val parent=SupervisorJob()
        val subject=qa.system.SystemPrivilegeSubject(CoroutineScope(parent+Dispatchers.IO))
        subject.blockPair=false; subject.pairResult=true; subject.connectionResult=false; subject.trigger()
        check(subject.pairEntered.await(2,java.util.concurrent.TimeUnit.SECONDS))
        repeat(100) { if(subject.failureNotifications.get()==0) Thread.sleep(2) }
        parent.cancel(); runBlocking { withTimeout(2000) { parent.join() } }
        check(subject._state.value.pairedOnce && !subject._state.value.manualPairingSuggested)
        check(subject._state.value.lastAction?.contains("配对已成功")==true)
    }
    test("system pairing cancellation stops address retries and failure notification") {
        val parent=SupervisorJob()
        val subject=qa.system.SystemPrivilegeSubject(CoroutineScope(parent+Dispatchers.IO))
        subject.trigger()
        check(subject.pairEntered.await(2,java.util.concurrent.TimeUnit.SECONDS))
        parent.cancel()
        runBlocking { withTimeout(2000) { parent.join() } }
        check(subject.managerRequests.get()==1) { "cancelled pairing retried other hosts" }
        check(subject.failureNotifications.get()==0) { "cancellation misreported as pairing failure" }
        check(!subject._state.value.pairingInProgress)
    }
    println("RESULT passed=$passed failed=${failures.size}")
    check(failures.isEmpty()) { failures.joinToString() }
}
