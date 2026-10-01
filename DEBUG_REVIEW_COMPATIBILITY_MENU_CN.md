# Debug 检查记录：兼容模式菜单整合版

基线：`wgtunnel-source-v5.2.2-fix6-arm64-monitor-health-low-overhead`

## 已执行

- Android 资源 XML：67 个，全部可解析。
- 默认 `values/strings.xml` 与 `values-zh-rCN/strings.xml`：无重复 string name。
- Kotlin `R.string.*` 默认资源引用检查：缺失 0。
- 新增/核心修改 Kotlin 文件使用本机 `kotlinc` 做 parser 级检查：未发现 `expecting` / `unexpected tokens` / `syntax error`。
- Koin 构造关系人工检查：
  - `CompatibilityPreferences -> DataStoreManager`
  - `CompatibilityModeManager -> CompatibilityPreferences`
  - `SystemPrivilegeServiceManager -> CompatibilityPreferences`
  - 未新增回指依赖，不形成循环。
- ABI 检查：`app`、`tunnel`、`hevtunnel` 均保持 `arm64-v8a` only。
- 新增后台机制检查：没有新增 Timer、周期任务、高频轮询、常驻 mDNS 或新的常驻线程。

## 处理方式行为检查

- `SMART_PAUSE`：继续走原 Fix6 Candidate / Confirmed / Timeout / Rollback / Engine Ready 状态机。
- `EXCLUDE_ONLY`：
  - 不再触发 `handlePreemptiveEnter` / `handleForegroundAppChanged` 的暂停逻辑；
  - Compatibility Accessibility RICH 模式关闭；
  - UsageStats polling 停止；
  - 内置特权 Activity Monitor 的 `MonitorConfig.shouldRun` 变为 false；
  - VPN 路由层仍沿用原 `TunnelCoordinator` 对兼容应用的 `excludedApplications` / include-list 过滤；
  - 若切换模式时 VPN 正由兼容模式暂停，会先取消 Candidate/恢复任务并恢复原 Tunnel，再释放 AutoTunnel suppression。

## 一次性 VPN 诊断

只在用户点击“VPN 检测诊断”时执行一次公开 Android API 检查。没有后台 collector、timer 或持续扫描。

## Gradle Debug

实际执行：

```bash
./gradlew :app:compileStandaloneDebugKotlin --offline --stacktrace
```

当前容器没有缓存 Gradle 9.6.1，Wrapper 仍尝试访问 `services.gradle.org`，随后报 `UnknownHostException`。因此本环境没有进入 Android/Kotlin 完整编译阶段，不能标记为 `BUILD SUCCESSFUL`。
