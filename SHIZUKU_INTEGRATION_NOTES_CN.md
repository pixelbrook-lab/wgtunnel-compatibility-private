# WG Tunnel 系统特权服务集成说明

本分支在现有 Shizuku 高级兼容检测基础上增加：

- 中文“设置 → Android 集成 → 系统特权服务”二级菜单；
- Shizuku Binder/授权/UID 真实状态；
- 开机检查与恢复提醒；
- START_STICKY 轻量前台 Watchdog（Binder 事件驱动，无高频轮询）；
- Shizuku 断开后的通知兜底；
- 显式用户操作下，通过 Shizuku Shell 尝试开启 WG Tunnel 自身无障碍；
- 通过 AppOps 授予 GET_USAGE_STATS；
- 电池优化、开发者选项/无线调试入口；
- 检查本次开机是否已有固定 ADB TCP 端口；
- Shizuku Activity Resuming 目标包也先走 Preemptive，补足 Warm Resume；
- Shizuku 确认离开兼容 App 时使用 0ms 恢复延迟，普通 Accessibility 路径仍保留用户原有 restoreDelay。

## 重要边界

这份源码没有伪造“冷重启后完全无 Wi-Fi 也能凭空获得 shell 权限”。Stock Android 非 Root 在 Shizuku server 已死亡且重启后没有合法 ADB bootstrap 时，普通 APK 无法自行创造 shell 权限。此时 WG Tunnel 会通过通知提醒人工恢复。

同一次开机中，只要 Shizuku server 仍在运行，它本身不依赖 Wi-Fi；若另有已建立的 ADB TCP 恢复端口，可在设置页检测。真正把本机 ADB 客户端与 Shizuku server starter 完整嵌入单一 APK，需要进一步引入并审计本机 ADB 客户端和完整 Shizuku server/starter 源码，本分支没有假装已经实现这一层。

用户提供的离线持续运行源码包已原样放在 `third_party/shizuku-offline-persistence-source/`，用于后续继续复用其上游设计与许可说明。
