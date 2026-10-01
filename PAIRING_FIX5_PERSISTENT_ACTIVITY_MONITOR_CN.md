# Fix5：内置 ADB Activity Monitor 持久化修复

实机 2026-08-19 15:16 日志确认：

- 无线调试配对成功：`PAIR_SUCCEEDED`
- ADB Shell UID 2000 成功：`EMBEDDED_READY mode=ADB_WIRELESS`
- 离线 TCP 5555 成功：`OFFLINE_TCP_READY port=5555`
- 但 `MONITOR_STARTED` 后立即 `Stream closed / MONITOR_FAILED`
- 整份日志没有任何 `CompatEmbedded ACTIVITY_STARTING/ACTIVITY_RESUMING`

因此之前的“已连接”只代表 ADB 特权传输可用，并不代表高级兼容 Activity 监控实际存活。

## 根因

AOSP `am monitor` 的 `MyActivityController.run()` 会持续读取 raw stdin；stdin 一旦 EOF，就会在 `finally` 中调用 `setActivityController(null, ...)` 注销控制器并退出。

旧代码直接打开：

`openStream("shell:am monitor -s -c")`

在当前 MIUI/libadb 组合上，该长命令的 stdin 很快成为 EOF，所以 monitor 在约 0.1 秒内退出。

## 修复

改为真正的双向交互 Shell：

1. `openStream("shell:")`
2. 同时打开 InputStream 与 OutputStream
3. 向 shell stdin 写入 `exec am monitor -s -c\n`
4. 整个 monitor 生命周期保持 writable stdin 打开
5. stop/reconfigure 时统一关闭 AdbStream

另外在执行 `tcpip:<port>` 前主动 `stopMonitor("tcpip_switch")`，因为切换 adbd TCP 模式本来就会故意断开当前 transport，避免把正常切换误判为 monitor 故障并触发多余恢复。

## 不修改

- 无线调试配对流程
- RSA/KeyStore Fix4
- 离线 TCP 5555 设计
- Candidate/Confirmed/Timeout/Rollback 状态机
- Accessibility/UsageStats fallback
- VPN backend
- 1500ms Candidate timeout

## 下一轮关键日志

应看到：

`MONITOR_COMMAND_SENT`
`MONITOR_STARTED`
`CompatEmbedded ACTIVITY_STARTING pkg=com.wandafilm.app`
`CompatEmbedded ACTIVITY_RESUMING pkg=com.wandafilm.app`

且不应再在启动后几百毫秒内出现：

`MONITOR_STREAM_EOF`
`MONITOR_FAILED java.io.IOException: Stream closed`
