package com.zaneschepke.wireguardautotunnel.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.function.Supplier;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;
import org.junit.Test;

/** Startup contract for a test-owned package. The fake framework never installs a hook. */
public class CompatModuleStartupTest {
    private static final String PACKAGE = "test.wgtunnel.fixture";
    private int preferenceRequests;
    private int hookRequests;
    private int diagnosticWarnings;

    @Test
    public void unavailablePreferencesLeaveTheFixtureUntouched() {
        start(() -> { throw new IllegalStateException("Fixture preferences unavailable"); });
        assertEquals(0, hookRequests);
        assertTrue("Missing diagnostic for failed configuration", diagnosticWarnings > 0);
    }

    @Test
    public void disabledPolicyLeavesEvenASelectedFixtureUntouched() {
        start(() -> preferences(false, Set.of(PACKAGE)));
        assertEquals(0, hookRequests);
    }

    @Test
    public void unselectedFixtureRemainsUntouchedWhenPolicyIsEnabled() {
        start(() -> preferences(true, Set.of("test.wgtunnel.other")));
        assertEquals(0, hookRequests);
    }

    @Test
    public void unavailableRegistrationIsReportedWithoutAbortingTheFixture() {
        start(() -> preferences(true, Set.of(PACKAGE)));
        assertTrue("The framework never received a registration", hookRequests > 0);
        assertTrue("Missing diagnostic for rejected registration", diagnosticWarnings > 0);
    }

    @Test
    public void moduleLoadedInitializesEarlyAndPackageReadyStaysIdempotent() {
        XposedInterface framework = fakeFramework(() -> preferences(true, Set.of(PACKAGE)));
        ModuleLoadedParam loaded = fake(ModuleLoadedParam.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "isSystemServer": return false;
                case "getProcessName": return PACKAGE + ":worker";
                default: throw new AssertionError("Unexpected module query: " + method.getName());
            }
        });
        PackageReadyParam ready = fake(PackageReadyParam.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getPackageName": return PACKAGE;
                case "isFirstPackage": return true;
                default: throw new AssertionError("Unexpected package query: " + method.getName());
            }
        });
        CompatNetworkXposedModule module = new CompatNetworkXposedModule();
        module.attachFramework(framework, () -> {});
        module.onModuleLoaded(loaded);
        int hooksAfterLoad = hookRequests;
        int prefsAfterLoad = preferenceRequests;
        assertTrue("Expected early registration during onModuleLoaded", hooksAfterLoad > 0);
        module.onPackageReady(ready);
        assertEquals("onPackageReady must not duplicate hook registration", hooksAfterLoad, hookRequests);
        assertEquals("onPackageReady must not re-read preferences once initialized", prefsAfterLoad, preferenceRequests);
    }

    @Test
    public void stringSanitizersStripVpnIndicatorsWithoutBreakingNormalFields() {
        String caps = "[ Transports: WIFI|VPN Capabilities: INTERNET&NOT_VPN&VALIDATED ]";
        String cleanedCaps = CompatNetworkXposedModule.sanitizeCapabilitiesString(caps);
        assertEquals("[ Transports: WIFI Capabilities: INTERNET&NOT_VPN&VALIDATED ]", cleanedCaps);

        String vpnOnlyCaps = "[ Transports: VPN Capabilities: INTERNET ]";
        assertEquals("[ Transports: NONE Capabilities: INTERNET ]",
                CompatNetworkXposedModule.sanitizeCapabilitiesString(vpnOnlyCaps));

        String tunProps = "{InterfaceName: tun0 LinkAddresses: [ 10.0.0.2/32 ]}";
        assertEquals("{InterfaceName: null LinkAddresses: [ 10.0.0.2/32 ]}",
                CompatNetworkXposedModule.sanitizeLinkPropertiesString(tunProps));

        String wifiProps = "{InterfaceName: wlan0 LinkAddresses: [ 192.168.1.2/24 ]}";
        assertEquals(wifiProps, CompatNetworkXposedModule.sanitizeLinkPropertiesString(wifiProps));
    }

    private void start(Supplier<SharedPreferences> prefs) {
        XposedInterface framework = fakeFramework(prefs);
        PackageReadyParam ready = fake(PackageReadyParam.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getPackageName": return PACKAGE;
                case "isFirstPackage": return true;
                default: throw new AssertionError("Unexpected package query: " + method.getName());
            }
        });
        CompatNetworkXposedModule module = new CompatNetworkXposedModule();
        module.attachFramework(framework, () -> {});
        module.onPackageReady(ready);
        assertTrue("The test package never reached the configuration check", preferenceRequests > 0);
    }

    private XposedInterface fakeFramework(Supplier<SharedPreferences> prefs) {
        return fake(XposedInterface.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getRemotePreferences":
                    preferenceRequests++;
                    return prefs.get();
                case "hook":
                case "hookClassInitializer":
                    hookRequests++;
                    throw new UnsupportedOperationException("Fixture has no hook engine");
                case "log":
                    if ((int) args[0] >= Log.WARN) diagnosticWarnings++;
                    return null;
                default:
                    throw new AssertionError("Unexpected framework request: " + method.getName());
            }
        });
    }

    private static SharedPreferences preferences(boolean enabled, Set<String> selected) {
        return fake(SharedPreferences.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getBoolean": return "enabled".equals(args[0]) ? enabled : args[1];
                case "getStringSet": return "eligiblePackages".equals(args[0]) ? selected : args[1];
                case "registerOnSharedPreferenceChangeListener":
                case "unregisterOnSharedPreferenceChangeListener":
                    return null;
                default: throw new AssertionError("Unexpected preference query: " + method.getName());
            }
        });
    }

    private static <T> T fake(Class<T> api, InvocationHandler handler) {
        return api.cast(Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api}, handler));
    }
}
