# 低功耗系统 Activity 信号兼容方案

本版继续基于“前台会话兼容模式”修改。没有恢复独立兼容空间、Profile、应用分身等功能。

## 设计优先级

1. 稳定优先：不在系统 Activity 启动链路安装全局控制器，不使用隐藏 Binder transaction code。
2. 低功耗：正常路径没有 50ms/100ms/1s 的持续轮询；仅在所有事件源都不可用时保留原有 UsageStats 1 秒兜底。
3. 早期信号：Shizuku/Sui 已授权时，由 UserService 以 shell/root 身份被动读取系统 events buffer 中的 Activity/WindowManager 事件。
4. 前台会话语义：后台进程、缓存进程、最近任务都不拥有“暂停 VPN”的资格。

## 为什么不再使用 am monitor

上一版的 `am monitor -c` 会通过系统 ActivityManager 安装全局 ActivityController。它不仅能收到 ActivityStarting/ActivityResuming，还介入 crash/ANR/system-not-responding 等系统路径。为了降低 ROM 差异、异常退出和全局控制器互相覆盖带来的风险，本版完全移除实际 `am monitor` 使用。

## 新的事件源

Shizuku UserService（优先）或现有 Root/ADB 通道（回退）只启动一个过滤后的阻塞 logcat：

- `wm_create_activity` / `wm_new_intent`：作为 STARTING 预判，尽快锁 AutoTunnel 并开始停止 VPN。
- `wm_restart_activity` / `wm_resume_activity` / `wm_relaunch_resume_activity` / `wm_set_resumed_activity`：作为 RESUMING 前台确认。
- `wm_task_to_front`：已知 task 的 warm launch 预判。
- `wm_task_removed`：清除 task -> package 缓存。
- 同时保留对应 legacy `am_*` tag，兼容旧 Android。

logcat 使用 `-T <当前时间>`，不会把 ring buffer 里启动 monitor 之前的旧 Activity 事件误当成新的启动信号。

整个流是阻塞等待系统事件，不执行 `dumpsys`，不周期查询 top activity。

## 信号优先级

1. Shizuku/Sui UserService 系统 events 流。
2. 内置 Root / ADB 系统 events 流。
3. Accessibility 的基础前台窗口事件。
4. UsageStats 1 秒轮询，仅在以上事件驱动源全部不可用时启动。

Shizuku 流成功启动后才暂停内置重复流，避免切换过程出现盲区；Shizuku 异常退出后立即释放优先权并恢复内置通道。

## VPN 停止确认

收到兼容 App 的 STARTING 后：

1. 先设置 AutoTunnel compatibility pause，防止 stop 后被自动策略抢先重连；
2. `stopTunnel()`；
3. 使用 Android 公共 `ConnectivityManager.NetworkCallback` 监听 `TRANSPORT_VPN` 消失；
4. NetworkRequest 显式移除默认的 `NET_CAPABILITY_NOT_VPN`，否则 VPN request 无法匹配；
5. 只有极少数 ROM 拒绝 callback 注册时，才在最多 1.5 秒窗口里以 150ms 间隔进行有限兜底检查。

## 前台状态规则

- 兼容 App A -> 兼容 App B：VPN 保持暂停。
- 兼容 App -> 微信/浏览器/其他普通 App：进入恢复流程。
- 兼容 App 退后台但进程仍存在：不影响 VPN。
- SystemUI/权限/生物识别等瞬态系统界面：保留短暂恢复保护，避免 VPN ON/OFF 抖动。
- STARTING 预判后目标 App 没有真正到前台：事件式等待确认超时后回滚，不使用 50ms 轮询。

## 功耗边界

正常工作时只有一个过滤后的系统事件流处于阻塞等待；没有高频 shell、dumpsys 或前台查询。Activity 切换时才产生少量解析和 Binder 回调。UsageStats 持续轮询只作为没有 Accessibility、Shizuku、Root/ADB 事件源时的最后安全兜底。
