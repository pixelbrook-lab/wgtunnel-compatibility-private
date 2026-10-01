package com.zaneschepke.wireguardautotunnel.di

import android.app.Application
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityModeManager
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityPreferences
import com.zaneschepke.wireguardautotunnel.core.compatibility.ForegroundAppDetector
import com.zaneschepke.wireguardautotunnel.core.compatibility.ShizukuCompatibilityManager
import com.zaneschepke.wireguardautotunnel.core.compatibility.ShizukuFastActivityMonitor
import com.zaneschepke.wireguardautotunnel.core.compatibility.SystemPrivilegeServiceManager
import com.zaneschepke.wireguardautotunnel.core.orchestration.AppBoostrapCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.AutoTunnelCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.DnsSettingsCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.ShortcutCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.StartupCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelBackendCoordinator
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

val coordinatorModule = module {
    singleOf(::ShortcutCoordinator)
    singleOf(::TunnelBackendCoordinator)
    singleOf(::StartupCoordinator)
    singleOf(::AutoTunnelCoordinator)
    singleOf(::DnsSettingsCoordinator)
    single {
        TunnelCoordinator(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(named(Scope.APPLICATION)),
        )
    }
    singleOf(::AppBoostrapCoordinator)

    // CompatibilityModeManager — Application-level singleton (Modification 1)
    single { ForegroundAppDetector(androidContext()) }
    single { CompatibilityPreferences(get()) }
    single {
        SystemPrivilegeServiceManager(
            androidContext(),
            get(),
            get(),
            get(named(Scope.APPLICATION)),
            get(named(Dispatcher.IO)),
        )
    }
    single {
        ShizukuFastActivityMonitor(
            androidContext(),
            get(),
            get(),
            get(),
            get(named(Scope.APPLICATION)),
        )
    }
    single {
        ShizukuCompatibilityManager(
            get(),
            get(),
            get(named(Scope.APPLICATION)),
        )
    }
    single {
        CompatibilityModeManager(
            androidContext() as Application,
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }
}
