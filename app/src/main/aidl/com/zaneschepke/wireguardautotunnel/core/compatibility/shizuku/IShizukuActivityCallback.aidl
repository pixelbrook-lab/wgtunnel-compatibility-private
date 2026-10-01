package com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku;

interface IShizukuActivityCallback {
    void onMonitorReady();
    void onActivityEvent(String event, String packageName, long elapsedRealtimeMs);
    void onMonitorError(String message);
}
