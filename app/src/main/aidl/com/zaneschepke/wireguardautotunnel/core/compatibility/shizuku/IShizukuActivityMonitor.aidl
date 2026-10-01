package com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku;

import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.IShizukuActivityCallback;

interface IShizukuActivityMonitor {
    void destroy() = 16777114;
    void setCallback(IShizukuActivityCallback callback) = 1;
    void startMonitor() = 2;
    void stopMonitor() = 3;
    boolean isRunning() = 4;
}
