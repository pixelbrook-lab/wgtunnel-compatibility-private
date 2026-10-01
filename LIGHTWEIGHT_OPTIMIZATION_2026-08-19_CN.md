# WG Tunnel 5.2.2 低风险轻量化优化（2026-08-19）

本轮以“功能不裁剪、行为不改变、稳定优先”为约束，只优化兼容模式与 VPN 配置热路径中的重复解析、对象分配、Flow 无效分发和重复事件日志。

## 已做优化

1. **兼容应用列表统一解析并缓存**
   - 新增 `CompatibilityPackageParser`，统一 `CompatibilityModeManager`、`SystemPrivilegeServiceManager`、Shizuku 快速监听和 `TunnelCoordinator` 的包名解析。
   - 设置存储格式仍为原来的 JSON 数组，不改数据库、不改迁移。
   - 使用一项缓存：设置对象因其他字段变化而重复发射时，不再由多个模块反复解析同一份 JSON。
   - 同时修正上一版 Shizuku 快速监听把 JSON 当逗号文本拆分的问题，避免 Shizuku 路径与 VPN 排除列表对兼容包集合认知不一致。

2. **Shizuku Activity 热路径减少一次协程跳转**
   - UserService 本身由单线程事件读取器串行回调；App 端不再为每个 Activity 事件额外创建一次 `applicationScope.launch`。
   - 真正的兼容状态切换仍统一投递到 `CompatibilityModeManager` 的 `Main.immediate` scope，因此状态机仍是串行的。
   - 去掉未被任何 UI/逻辑读取的 `lastEventPackage` / `lastEventElapsedMs` 状态字段；首次验证后普通事件不再反复 copy `State`。

3. **Shizuku 回调/启停生命周期收紧**
   - App 侧 Binder callback 失效后，UserService 立即停止 logcat 进程并清理解析器。
   - 避免极端进程断开场景下 UserService 继续无消费者地读取系统 Activity 事件。
   - 单线程执行器改为可超时回收的 0~1 线程池；监听停止 15 秒后空闲线程自动释放，重新启用时仍保持串行执行。
   - 修正“刚请求启动又立即停止”时仍可能晚启动 reader 的竞态；停止后的迟到任务会在创建 reader 前/后再次校验状态并立即退出。
   - 配置更新与 Binder Activity 回调并发时增加快照校验，旧兼容包列表产生的迟到事件不会再进入状态机。

4. **Shizuku 聚合状态去重**
   - `ShizukuCompatibilityManager` 增加 `distinctUntilChanged()`，相同状态不再向 UI/观察者重复分发。

5. **Activity EventLog 解析减少临时字符串**
   - taskId 从原来的 `substring().trim().toIntOrNull()` 改为区间内直接解析。
   - 不改变 STARTING/RESUMING、task cache、warm launch 语义。

6. **VPN 网络确认对象复用**
   - `ConnectivityManager` 与固定 `TRANSPORT_VPN` `NetworkRequest` 延迟缓存，避免每次进入兼容应用都重新获取系统服务、重新构造请求对象。
   - 仍使用原来的事件驱动 `NetworkCallback`，超时与稀疏兜底参数不变。

7. **设置同步减少无效写入**
   - 兼容包集合和恢复延迟未变化时，不再重复更新内部字段/Accessibility 包集合。
   - `hideFromRecents` 仍按原逻辑每次应用，避免新 Task 创建后的重应用行为被破坏。

8. **前台重复事件减少无意义日志 I/O**
   - 同一包的重复 RESUME 仍会刷新前台时间并确认启动候选，但不再格式化/写入无状态变化日志。
   - 普通 App 前台且当前根本没有兼容暂停会话时，不再写 `LEAVE_IGNORED` 热路径日志。
   - 真正的进入、暂停、恢复、失败、重试日志全部保留。

9. **删除一个完全未使用的兼容状态 Flow**
   - 删除从未写入、也没有任何调用方订阅的字符串 `currentState` StateFlow。
   - 实际状态机继续使用原有 `CompatState` / `compatState`，行为不变。

10. **VPN 配置合并减少无效 copy**
   - 兼容应用已经全部处于 exclude-list 时直接复用原配置。
   - include-list 没有任何兼容应用需要移除时直接复用原配置。
   - 真正需要修改列表时仍保持原来的顺序与边界行为。

11. **Accessibility 常量/正则延迟静态化**
   - 系统包、IME 包集合移到 companion 并延迟创建：未使用 Accessibility 时不额外分配；Android 重建 Service 时也不重复构造。
   - 最近任务 Label 正则只在富事件回退路径真正使用时才编译；Shizuku/内置系统事件正常时不会为它付启动成本。

## 明确保留不变

- WireGuard / AmneziaWG / HEV / Proxy / Lockdown 功能
- AutoTunnel 的原有策略
- 兼容应用始终排除 VPN 路由
- “自动兼容（推荐）/仅排除 VPN”两种处理方式
- 前台兼容会话原则：后台兼容进程不控制 VPN
- Shizuku/Sui 优先、内置 Root/ADB 回退、Accessibility/UsageStats 最终回退
- `wm_*` 被动系统事件源，不恢复 `am monitor -c` / `IActivityController`
- 1500ms 启动确认、1500ms VPN Network 消失超时、150ms 异常 ROM 稀疏兜底
- 用户设置的恢复延迟
- SystemUI/权限页等临时界面的保护逻辑
- 数据库结构、设置字段、路由、备份恢复格式
- 所有现有 UI 功能

## 验证

- `ActivityEventLogParser` 优化前后使用相同测试输入做结果对比，输出一致。
- `CompatibilityPackageParser` 使用本机 Kotlin 编译器做语法/API 形状检查。
- 对全部改动执行 `git diff --check`，未发现空白/补丁格式问题。
- 对改动 Kotlin 文件执行语法级检查，未发现 `expecting` / `unexpected tokens` 等解析错误。
- 当前环境没有 Gradle 9.6.1 本地分发，且无法访问 `services.gradle.org`，因此无法在此环境完成 Android Gradle 全量构建；交付不声称 `BUILD SUCCESSFUL`。
