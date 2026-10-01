# 兼容模式：前台会话重构（2026-08-19）

本版删除“独立兼容空间 / Profile”功能，回到 WG Tunnel 原生的“应用排除 + 自动暂停/恢复 VPN”架构，并把行为统一为**只认真实前台，不认后台进程**。

## 核心规则

1. 兼容应用真正进入前台时，自动兼容才暂停 VPN。
2. 兼容应用退到后台后，其进程、Service、最近任务、缓存进程均不再影响 VPN。
3. 当前前台切换为微信、浏览器等普通应用后，按恢复延迟自动恢复 VPN。
4. 兼容应用 A -> 兼容应用 B 时保持同一兼容会话，VPN 不做 ON/OFF 抖动。
5. SystemUI、权限控制器、安装器、DocumentsUI 等短暂系统界面使用 1.8 秒保护窗，避免系统弹窗造成 VPN 瞬时恢复再暂停。
6. 高级系统 Activity 监控、无障碍、UsageEvents fallback 的状态变更统一串行到 Main.immediate，减少竞态。

## 重要修复：AutoTunnel 抢跑

旧流程：

    stopTunnel()
      -> 网络状态变化
      -> AutoTunnel 可能先触发 reconciliation 并重新启动 VPN
      -> stopTunnel() 返回
      -> 才 setCompatibilityModePaused(true)

新流程：

    setCompatibilityModePaused(true)
      -> stopTunnel()
      -> 等待普通 Android 网络 API 不再看到 TRANSPORT_VPN（最多 1.5 秒）
      -> 进入兼容前台会话

因此兼容应用启动阶段不会再留出 AutoTunnel 自动重建 VPN 的时间窗。

## UsageStats fallback 收紧

`ForegroundAppDetector` 已删除：

- `queryUsageStats().maxBy(lastTimeUsed)`
- running process / task fallback

只接受 `UsageEvents` 的真实 foreground/resume 事件。宁可短暂没有结果，也不会把后台仍存活的兼容应用误判成前台。

## 已删除

- CompatibilitySpaceManager
- CompatibilitySpaceViewModel
- CompatibilitySpaceScreen
- CompatibilitySpace Route / DI / strings / docs
- Profile 创建、install-existing、分身启动相关逻辑

## 保留

- 自动兼容（内部仍使用 SMART_PAUSE 枚举，避免数据库迁移）
- 仅排除应用流量
- 高级兼容模式独立页面
- 内置系统特权服务独立页面
- Root / ADB / 无线调试 Activity monitor
- VPN 检测诊断
