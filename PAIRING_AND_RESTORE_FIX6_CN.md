# Fix6：一键配对返回即解锁 + 高级监控去重

日期：2026-08-19

本次只处理两项实机问题，不改变 VPN backend、Compatibility 状态机、1500ms Candidate timeout、恢复流程或内置 ADB TCP 5555。

## 1. 从无线调试马上返回后“一键无线调试配对”长时间变灰

原因：`pairingDiscoveryActive` 会一直保持到 mDNS discovery timeout；原来的 `onPairingUiResumed()` 只处理已经进入 `pairingAwaitingCode` 的情况，用户在发现端口前直接返回 WG Tunnel 时不会取消 discovery。

修复：
- 页面返回时，如仅处于 discovery 且尚未开始 TLS pair，立即停止 discovery/capture 并恢复按钮；
- 一键配对入口不再因为 discovery 本身变灰，只有真正的 TLS `pair()` 进行中才禁用；
- discovery 期间再次点击会安全地停止旧 session 并重新开始。

## 2. 划掉万达后台后 VPN 恢复，马上又断，再恢复

15:42 日志证明第二次断开不是万达重新启动，而是 Launcher Accessibility 误触发：

`PREEMPTIVE_HIGH_CONFIDENCE target=com.sinovatech.unicom.ui label=中国联通 via=event_same eventType=1`

它发生在万达离开并成功恢复 VPN 后约 0.69 秒。当前机器此时内置 ADB ActivityController monitor 已经稳定工作，因此没有必要再让 Launcher/Recents 的启发式 Accessibility Candidate 同时拥有“立即断 VPN”的权限。

修复：
- 内置 Root/ADB ActivityController monitor 真正处于 `ready + monitorRunning + activityWatcherGranted` 时，它是 STARTING/RESUMING 的权威提前信号；
- 此时 Accessibility 仍负责正常 FG/LEAVE 确认，但不再从 Launcher/Recents icon evidence 触发 preemptive stop；
- privileged monitor 一旦退出或连接断开，`monitorRunning=false`，Accessibility preemptive 自动恢复为 fallback，无需轮询。

这避免了 Shizuku/内置 ADB 已正常工作的情况下，Accessibility 的 Launcher 误点击造成二次 VPN bounce，同时保留特权层失效时的原有兜底能力。
