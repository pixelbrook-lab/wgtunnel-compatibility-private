# 高级兼容 Monitor 健康判定与低后台开销修复

基线：WG Tunnel 5.2.2 Fix6 arm64-only。

## 本轮修复目标

修复“ADB/Root monitor shell 仍存活，但没有任何 ActivityController 事件时，程序却误认为系统 Activity 监听可用，从而过早关闭 Accessibility 预判兜底”的问题。

## 行为变化

- `monitorRunning=true`：仅表示 monitor 进程/ADB shell 流仍存活。
- `monitorVerified=true`：当前 monitor 实例已经至少收到一条真实的 `Activity starting` 或 `Activity resuming`。
- Accessibility Launcher/Recents 预判只有在 `ready && monitorRunning && monitorVerified && activityWatcherGranted` 时才会被抑制。
- monitor 启动、重启、停止、传输断开时，`monitorVerified` 都会立即归零。
- `am monitor` 改为 `am monitor -c`，保留 AOSP 正常的 monitor-ready 输出，便于区分“shell 已启动”和“ActivityController 已实际产生事件”。
- 解析器用 `indexOf` + ASCII/包名字符扫描，不使用正则；能容忍交互 shell 前缀、ANSI/控制字符出现在 Activity 文本之前。
- 非目标 App 的 `RESUMING` 仍用于 LEAVE/恢复判断，但不再写 INFO 级事件日志，降低后台日志 I/O。

## 后台性能 / 内存约束

本轮没有新增：

- 周期轮询
- 定时扫描
- 高频 Handler/Timer
- 新常驻线程
- 节点树扫描
- PackageManager 周期查询

高级兼容 Monitor 仍然只有一个长连接 reader，线程/协程绝大多数时间阻塞等待系统输出，不消耗 CPU。每次 Activity 切换只做少量 `indexOf`、包名字符解析和 Set contains 判断。`monitorVerified` 只在第一条真实 Activity 事件到达时更新一次 StateFlow，不会每个事件都触发 UI 状态更新。

现有 `SystemPrivilegeWatchdogService` 仍保持无轮询设计；本轮没有提高其执行频率。

## 新增关键日志

```text
SystemPrivilege MONITOR_COMMAND_SENT
SystemPrivilege MONITOR_STARTED
SystemPrivilege MONITOR_SHELL_READY
SystemPrivilege MONITOR_FIRST_ACTIVITY_EVENT type=... pkg=...
SystemPrivilege MONITOR_CONTROLLER_READY proof=activity_event
```

只有出现 `MONITOR_FIRST_ACTIVITY_EVENT` 后，兼容模式页面才显示“系统 Activity 监听已验证”。此前会显示“正在验证，无障碍继续兜底”。

## Debug 检查

- Android XML：全部可解析。
- 新增 string resource：无重复 name。
- Kotlin 修改文件执行语法导向 `kotlinc` 检查：未发现 parser error。
- Monitor parser 独立 Kotlin 样例测试：`monitor-parser-ok`。
- ABI 配置：app/tunnel/hevtunnel 均保持 `arm64-v8a` only。
- 实际 `:app:assembleStandaloneDebug --offline` 已执行，但本环境没有 Gradle 9.6.1 缓存，并且无法访问 `services.gradle.org`，因此 Wrapper 在下载 Gradle 阶段因 `UnknownHostException` 终止，未进入 Android/Kotlin 编译任务。
