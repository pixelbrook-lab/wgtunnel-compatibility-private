> **已被新版方案替代**：本文件记录的是上一版 `am monitor -c` 方案。当前源码已经彻底移除实际 `am monitor` / 全局 ActivityController，改用被动 WindowManager events 流。请以 `LOW_POWER_SYSTEM_ACTIVITY_SIGNAL_CN.md` 为准。

# Shizuku 快速 Activity 信号整合说明

本版基于 `wgtunnel-source-v5.2.2-foreground-compatibility` 继续修改，没有恢复已经删除的“独立兼容空间/Profile/分身”功能。

## 目标

- 兼容 App 只有真正处于前台时才控制 VPN；后台进程、缓存进程、最近任务不参与判断。
- 当用户已经启动并授权 Shizuku/Sui 时，优先使用 Shizuku UserService（shell/root 身份）在本地运行系统 `am monitor -c`，直接接收 `ActivityStarting` / `ActivityResuming` 事件。
- 避免原先“WG Tunnel -> libadb -> 无线 ADB -> shell -> am monitor”的额外传输层，减少启动预判延迟和 ADB Stream 故障面。
- Shizuku 不可用、未授权或异常退出时，自动恢复到原来的内置 Root / ADB Activity monitor；再失败时仍有 Accessibility / UsageStats 兜底。

## 关键 Bug 修复

### 1. 只允许一个 ActivityController 生效

Android 的 ActivityController 属于全局系统资源。如果两个 `am monitor` 同时切换，新 monitor 注册后旧 monitor 再退出，旧进程的清理可能执行 `setActivityController(null)` 并误伤刚注册的新 monitor。

本版切换顺序固定为：

1. 标记 Shizuku 快速路径接管；
2. 停止内置 Root/ADB monitor；
3. 等待 250ms 控制器清理窗口；
4. 再启动 Shizuku UserService monitor。

Shizuku 退出时反向执行：先停快速 monitor，等待清理窗口，再恢复内置 monitor。

### 2. Shizuku 开关初始化死循环

旧 UI 逻辑只有在 privilege `ready=true` 时才写入高级兼容开关；但快速 monitor 又只有在开关写入后才启动，形成循环依赖。

本版先持久化用户的开关意图，再发起 Shizuku 授权/连接；授权完成后 monitor 自动启动。

### 3. UserService `am monitor` stdin 生命周期

AOSP `am monitor` 的 ActivityController 生命周期依赖 stdin 保持打开。本版显式持有 `Process.outputStream`，停止 monitor 时再关闭，避免流对象被回收/关闭后 monitor 无故退出。

## 信号优先级

1. Shizuku/Sui UserService ActivityStarting / ActivityResuming（可用且授权时）
2. WG Tunnel 内置 Root / ADB Activity monitor
3. Accessibility
4. UsageStats 前台事件兜底

无论哪一种信号源，最终都进入同一个 `CompatibilityModeManager` 前台会话状态机。
