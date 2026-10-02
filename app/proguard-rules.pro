-dontwarn javax.lang.model.**
# Shizuku instantiates these services by reflection in a separate app_process.
-keep class com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.PrivilegeCommandsUserService { public <init>(); *; }
-keep class com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.ShizukuActivityMonitorUserService { public <init>(); *; }
