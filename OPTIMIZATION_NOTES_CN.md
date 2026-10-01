# WG Tunnel 5.2.2 兼容模式代码优化说明

本轮只做内部低风险优化，目标是降低无障碍/Shizuku 热路径的无效分配、Binder/PackageManager 调用和资源泄漏风险；不修改设置层级、兼容模式状态机、VPN 行为、Shizuku 触发条件、恢复延迟、Retry/Engine Ready、AutoTunnel、WireGuard/AWG、DNS/Proxy/Split Tunnel。

## 修改范围

仅修改 4 个 Kotlin 文件：

- `CompatibilityModeManager.kt`
- `ForegroundAppAccessibilityService.kt`
- `ShizukuCompatibilityManager.kt`
- `SystemPrivilegeServiceManager.kt`

## 主要优化

1. **无障碍事件快速过滤提前**：非 Launcher/Recents 事件不再创建 Probe key、读取 text/description/source，减少无关事件开销。
2. **Accessibility Binder 读取去重**：`event.source` 与 `rootInActiveWindow` 在单次事件中只读取一次并复用。
3. **兼容应用 Label 匹配收敛**：每个相关事件对每个包只读取一次 applicationLabel；多个兼容应用时，source subtree 从“每个包各遍历一次”改为“最多遍历一次”，同时保留原有“包顺序优先、desc → text → source”的匹配语义。
4. **Regex 复用**：最近任务 label 后缀正则改为静态复用，避免热点路径重复编译。
5. **删除未调用的旧 Node Tree helper**：不影响现有调用路径。
6. **Evidence Job 生命周期收敛**：500ms evidence timeout 使用 AccessibilityService 自身 scope；Service 销毁时统一取消，避免孤立短任务残留。
7. **Shizuku Monitor 状态去重**：移除与 `monitorConfig.packages` 重复的 `targetPackages` 副本，处理事件时读取单个不可变 config 快照。
8. **Shizuku Stream 读取简化**：减少 Reader 包装层代码，不改变 stdout/stderr 处理逻辑。
9. **Shizuku Shell 资源释放增强**：无论命令成功、读取失败还是异常，remote process 与 ParcelFileDescriptor 都在 `finally` 中释放。
10. **无障碍 ComponentName 缓存**：系统特权管理器不再重复构造相同组件字符串。
11. **配置 JSON 解析 helper 化、预判 timeout 常量化**：仅代码收敛，不改变数据格式或时间值。

## 明确保留不变

- 设置首页 → 兼容模式 → 无障碍 / 兼容应用 / 高级兼容模式（Shizuku）层级
- `ACTIVITY_STARTING` / `ACTIVITY_RESUMING` 行为
- Candidate / Confirmed / Timeout / Rollback
- 1500ms Preemptive confirmation timeout
- 用户设置的 VPN restore delay
- Shizuku 离开目标后的 immediate restore 语义
- BASE/RICH Accessibility 模式
- UsageStats fallback
- Engine Ready (`interfaceName != null`)
- Retry / suppression / AutoTunnel 行为
- WireGuard / AmneziaWG backend
- 路由、DNS、Proxy、Split Tunnel

## 验证

- 变更范围检查：仅上述 4 个 Kotlin 文件 + 本说明。
- Kotlin 语法级检查：未发现 `expecting` / `unexpected tokens` 等解析错误。
- Gradle 完整 Android 构建未能在当前环境执行：Gradle Wrapper 需要下载 9.6.1，但当前环境无法访问 `services.gradle.org`。因此本包不虚构 `BUILD SUCCESSFUL`，仍需在可联网 Android 构建环境执行 Release 构建与实机回归。
