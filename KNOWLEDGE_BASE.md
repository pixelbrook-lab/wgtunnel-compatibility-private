# WG Tunnel 5.2.2 兼容模式 — 完整开发知识库

> 基于 WG Tunnel 5.2.1 (`f585050b`) 修改，添加兼容模式（前台应用检测 + VPN 自动暂停/恢复）和从最近任务中隐藏。
> 目标设备：小米 17 Pro，HyperOS。自签名 APK。

---

## 一、项目架构概览

```
WireGuardAutoTunnel (Application)
├── TunnelCoordinator          — 协调 VPN 启停（mutex 保护）
├── AutoTunnelService          — 后台网络监控，自动切换隧道
├── AutoTunnelStateHolder      — 保存 AutoTunnel 运行状态
├── CompatibilityModeManager   — 【新增】兼容模式核心状态机
├── ForegroundAppDetector      — 【新增】多层前台应用检测
│   ├── ForegroundAppAccessibilityService  — 【新增】无障碍服务（最可靠）
│   ├── UsageEvents (appops)              — 备选方案
│   ├── UsageStats                        — 备选方案
│   └── RunningProcesses                  — 最后备选
├── SettingsViewModel          — 设置 UI 逻辑
├── GeneralSettings (Room DB)  — 持久化设置
└── MainActivity               — 生命周期管理
```

### 关键设计决策

| 决策 | 原因 |
|------|------|
| AccessibilityService 作为首选 | HyperOS 上 UsageEvents 被系统限制，AccessibilityService 最可靠 |
| Application 级 CoroutineScope | Activity 销毁不应中断后台恢复任务 |
| `confirmedForegroundPackage` 单一数据源 | 避免 resume 时重新查询 UsageEvents 导致不一致 |
| `sessionGeneration` 防止过时 resume | 每次 pause 递增，resume job 捕获创建时的值，跳过过时任务 |
| `pausedByCompat` 标志位 | 防止 AutoTunnel 在兼容模式期间重启 VPN |

---

## 二、核心状态机（CompatibilityModeManager）

### 状态流转

```
DISABLED → IDLE → PAUSING → PAUSED → EXIT_DELAY → RESUMING → IDLE
                                                    ↑
                                             （可被 RE-ENTER 取消）
```

### 状态说明

| 状态 | 含义 |
|------|------|
| `DISABLED` | 兼容模式未启用 |
| `IDLE` | 已启用，空闲，等待前台变化 |
| `PAUSING` | 正在暂停 VPN |
| `PAUSED` | VPN 已暂停，等待离开兼容应用 |
| `EXIT_DELAY` | 已离开兼容应用，等待延迟后恢复 |
| `RESUMING` | 正在恢复 VPN |

### 关键规则

1. **进入兼容 App**：`IDLE → PAUSING → PAUSED`
2. **离开兼容 App**：`PAUSED → EXIT_DELAY → RESUMING → IDLE`
3. **延迟期间重新进入兼容 App**：`EXIT_DELAY → PAUSED`（取消 pending resume）
4. **resume 期间重新进入**：`RESUMING → PAUSED`（取消 resume job）
5. **同一包名不重复处理**：`confirmedForegroundPackage` 检查
6. **EXIT_DELAY 期间再次离开**：不重复调度（已是 EXIT_DELAY）

---

## 三、前台检测三层降级

### 优先级

```
AccessibilityService（最可靠）
    ↓ 未运行
UsageEvents（appops API）
    ↓ 无权限
UsageStats（需手动授权）
    ↓ 无权限
RunningProcesses（最不精确）
```

### AccessibilityService 过滤规则

```kotlin
// 系统包（默认忽略，除 Home Launcher 外）
SYSTEM_PACKAGES = setOf(
    "com.android.systemui",
    "com.miui.home",           // 动态排除
    "com.android.quicksearchbox",
    "com.android.launcher",
    // ... IME, overlay 等
)

// 动态获取默认 Home
fun getDefaultHomePackage(context: Context): String {
    val intent = Intent(ACTION_MAIN).addCategory(CATEGORY_HOME)
    val resolveInfo = context.packageManager.resolveActivity(intent, MATCH_DEFAULT_ONLY)
    return resolveInfo?.activityInfo?.packageName ?: "com.miui.home"
}

// 判断逻辑
if (pkg in SYSTEM_PACKAGES) {
    if (pkg == defaultHomePackage) → HOME_FOREGROUND_ACCEPTED（放行）
    else → FG_SYSTEM_IGNORED（忽略）
}
```

### Overlay 过滤

```kotlin
val rootPkg = rootInActiveWindow?.packageName
if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
    // rootInActiveWindow 是真实前台
    confirmedPkg = rootPkg
}
```

### 忽略的包（overlay/IME）

```kotlin
IGNORED_PACKAGES = setOf(
    "com.miui.securitycenter", "com.lbe.security.miui",
    "com.android.inputmethod.latin", "com.google.android.inputmethod.latin",
    "com.sohu.inputmethod.sogouoem", "com.iflytek.inputmethod.miui",
    "com.baidu.input_mi", "com.android.quicksearchbox",
    // ...
)
```

---

## 四、VPN 暂停/恢复机制

### 暂停流程

```
1. 获取当前活跃隧道 ID 和配置
2. 保存到 savedTunnelId / savedTunnelConfig
3. 设置 pausedByCompat = true
4. sessionGeneration++
5. 调用 tunnelCoordinator.stopTunnel()
6. AutoTunnelService 监测到停止，设置 compatibilityModePaused = true
7. 状态 → PAUSED
```

### 恢复流程

```
1. 等待 restoreDelayMs（默认 1000ms）
2. 验证 confirmedForegroundPackage 不在兼容列表
3. 验证 pausedByCompat == true && savedTunnelId != null
4. 调用 tunnelCoordinator.startTunnel(savedTunnelConfig!!)
5. 清除 pausedByCompat、savedTunnelId、savedTunnelConfig
6. 状态 → IDLE
```

### AutoTunnelService 的配合

```kotlin
// AutoTunnelStateHolder 新增字段
var compatibilityModePaused: Boolean = false

// AutoTunnelService.startChecking() 中
if (stateHolder.compatibilityModePaused) {
    Timber.i("AutoTunnel: VPN paused by compatibility mode, skipping start")
    return
}

// AutoTunnelService 检测到 VPN 停止时
if (stateHolder.compatibilityModePaused) {
    Timber.i("AutoTunnel: VPN stopped by compatibility mode, not restarting")
    return
}
```

### MainActivity 生命周期

```kotlin
// onDestroy() 不再调用 compatibilityModeManager.destroy()
override fun onDestroy() {
    super.onDestroy()
    // NOOP — 不破坏后台恢复任务
    compatibilityModeManager.onActivityDestroyed()
}

// onResume() 同步配置
override fun onResume() {
    super.onResume()
    val settings = settingsRepository.getGeneralSettings().first()
    if (settings.compatibilityModeEnabled) {
        compatibilityModeManager.setEnabled(true)
        compatibilityModeManager.updatePackages(
            settings.compatibilityPackages.map { Json.decodeFromString<List<String>>(it) }.flatten().toSet()
        )
        compatibilityModeManager.updateRestoreDelay(settings.restoreDelayMs)
    }
    compatibilityModeManager.setUseAccessibility(true) // AccessibilityService 已运行
}
```

---

## 五、关键 Bug 和解决方案

### Bug 1: 恢复 VPN 阻塞主线程（v13）

**症状**：VPN 恢复后 UI 冻结

**原因**：`restoreVpn()` 直接调用 `tunnelCoordinator.startTunnel()`（mutex 操作）在 Main thread

**解决**：
```kotlin
scope.launch(Dispatchers.IO) {
    restoreVpn()
}
```

### Bug 2: cancelRestore 竞态条件（v14）

**症状**：VPN 永远不恢复

**原因**：`handleForegroundAppChanged()` 每次检测到离开兼容 App 都调用 `cancelRestore()`。用户快速切换 App 时，每个新事件取消上一个 restore，导致 VPN 永远不恢复。

**解决**：`cancelRestore()` 只在**进入**兼容 App 时调用，不在离开时调用。restore job 允许完成。

### Bug 3: Activity 销毁取消后台任务（v16）

**症状**：VPN 恢复过程中旋转屏幕或切换 Activity，VPN 永远不恢复

**原因**：`onDestroy()` 调用 `compatibilityModeManager.destroy()`，取消了所有协程

**解决**：
- `destroy()` 改为 `onActivityDestroyed()`（no-op 日志）
- Application 级 `CoroutineScope(SupervisorJob() + Dispatchers.Main)`，不被 Activity 销毁

### Bug 4: 过时的 resume job（v15-v16）

**症状**：旧的 resume job 在新 session 后仍然执行

**原因**：没有机制区分不同 pause session 的 resume job

**解决**：`sessionGeneration` 递增机制
```kotlin
// 创建 resume job 时捕获当前 generation
val gen = sessionGeneration
scope.launch {
    delay(delayMs)
    if (sessionGeneration != gen) {
        Timber.i("CompatFix: STALE_RESUME gen=$gen current=${sessionGeneration}")
        return@launch
    }
    // 执行恢复...
}
```

### Bug 5: UsageEvents 查询不一致（v17）

**症状**：resume 时查询到的前台包名与 AccessibilityService 检测到的不同

**原因**：resume 时重新查询 UsageEvents，结果与之前确认的不一致

**解决**：`confirmedForegroundPackage` 单一数据源
```kotlin
// AccessibilityService 设置
confirmedForegroundPackage = packageName
confirmedForegroundAt = SystemClock.elapsedRealtime()

// resume 时使用
if (confirmedForegroundPackage in enabledPackages) {
    // 仍在兼容 App，不恢复
    return
}
```

### Bug 6: Home Launcher 被过滤（v18）

**症状**：从兼容 App 按 Home 键，VPN 不恢复

**原因**：`com.miui.home` 在 `IGNORED_PACKAGES` 中被过滤

**解决**：
- 动态获取默认 Home：`PackageManager.resolveActivity(ACTION_MAIN + CATEGORY_HOME)`
- `SYSTEM_PACKAGES` 中 Home 包获得特殊通过
- 缓存 Home 包名，不重复查询 PackageManager

### Bug 7: 重复 UI 元素（v20）

**症状**：远程控制开关显示两次，两个开关同步

**原因**：`AndroidIntegrationsScreen.kt` 中有两个完全相同的 `SurfaceRow` 块，都绑定同一个 state key

**解决**：删除第二个重复的 `SurfaceRow` 块

---

## 六、日志分析指南

### 正常工作日志

```
CompatFix: MANAGER_ENABLED
CompatFix: CONFIG_UPDATE packages=[cn.hsa.app, com.wandafilm.app]
CompatFix: FG pkg=cn.hsa.app shouldPause=true state=IDLE
CompatFix: ENTERING pkg=cn.hsa.app gen=1
CompatFix: PAUSE_ATTEMPT tunnelId=42
CompatFix: PAUSED tunnelId=42 savedConfig=true
CompatFix: FG pkg=com.miui.home shouldPause=false state=PAUSED
CompatFix: LEAVE_SCHEDULING pkg=com.miui.home gen=1
CompatFix: RESUME_SCHEDULED delay=1000ms gen=1
CompatFix: RESUME_VERIFYING pkg=com.miui.home inCompat=false pausedByCompat=true savedId=42
CompatFix: RESUME_ATTEMPT tunnelId=42
CompatFix: RESUME_SUCCESS tunnelId=42
CompatFix: IDLE after resume
```

### 常见问题日志

| 日志 | 含义 | 解决方案 |
|------|------|---------|
| `STALE_RESUME gen=X` | resume job 过时，正常跳过 | 无需处理 |
| `REENTER_COMPAT_CANCEL_RESUME` | 延迟期间重新进入兼容 App | 正确行为 |
| `FG_SYSTEM_IGNORED pkg=X` | 系统包被忽略 | 正常 |
| `HOME_FOREGROUND_ACCEPTED pkg=X` | Home Launcher 被放行 | 正常 |
| `ENTER_ABORTED reason=no_active_tunnel` | 没有活跃隧道 | 检查 VPN 是否已连接 |
| `ENTER_ABORTED reason=config_null` | 隧道配置为空 | 检查数据库 |
| `DESTROY full teardown` | 完整销毁（不应发生） | 检查 MainActivity 生命周期 |
| `CONFIG_NOOP enabledAlready=true` | 启用时已是启用状态 | 正常，幂等操作 |

---

## 七、构建环境

### 前置条件

```bash
# JDK 21
sdk install java 21.0.6-tem

# Android SDK（手动放置）
export ANDROID_HOME=/tmp/android-sdk

# Gradle
export GRADLE_USER_HOME=$HOME/.gradle
```

### 构建命令

```bash
cd wgtunnel-android

export JAVA_HOME="$HOME/.sdkman/candidates/java/current"
export ANDROID_HOME="/tmp/android-sdk"
export GRADLE_USER_HOME="$HOME/.gradle"

# 签名配置
export KEY_STORE_PATH="keystore/release.jks"
export SIGNING_STORE_PASSWORD="wgtunnel123"
export SIGNING_KEY_ALIAS="wgtunnel"
export SIGNING_KEY_PASSWORD="wgtunnel123"

# 构建
./gradlew assembleStandaloneRelease -x lint --no-daemon \
  -Dorg.gradle.jvmargs="-Xmx4g -XX:MaxMetaspaceSize=1g"
```

### 输出

```
app/build/outputs/apk/standalone/release/wgtunnel-standalone-v5.2.2-arm64.apk
```

### 注意事项

- 使用 `standalone` flavor（单 APK，无 ABI split）
- `-x lint` 跳过 lint 检查加速构建
- ReleaseTree 不输出 `Timber.d()`，所有关键日志必须用 `Timber.i()`
- DB version 36，AutoMigrations 兼容新列（有默认值）

---

## 八、文件修改清单

### 核心逻辑

| 文件 | 作用 |
|------|------|
| `CompatibilityModeManager.kt` | 状态机、暂停/恢复、配置管理 |
| `ForegroundAppDetector.kt` | 多层前台检测降级 |
| `ForegroundAppAccessibilityService.kt` | 无障碍服务实现 |
| `accessibility_service_config.xml` | 无障碍服务配置 |
| `AutoTunnelStateHolder.kt` | 新增 `compatibilityModePaused` 标志 |
| `AutoTunnelService.kt` | 检查 compat 模式，跳过自动重启 |
| `MainActivity.kt` | 生命周期同步、初始化 |

### 数据层

| 文件 | 作用 |
|------|------|
| `GeneralSettings.kt` (domain) | 设置模型 |
| `GeneralSettings.kt` (entity) | Room DB 实体 |
| `AppDatabase.kt` | 数据库版本 |
| `SettingsMapper.kt` | domain ↔ entity 映射 |

### UI 层

| 文件 | 作用 |
|------|------|
| `AndroidIntegrationsScreen.kt` | 兼容模式 UI、恢复延迟选择器、从最近任务中隐藏 |
| `CompatibilityAppsScreen.kt` | 兼容应用选择 |
| `DebugScreen.kt` | 调试信息 |
| `SettingsViewModel.kt` | 设置操作 |
| `Route.kt` | 导航路由 |
| `strings.xml` (values) | 英文字符串 |
| `strings.xml` (values-zh-rCN) | 中文字符串 |

### 构建配置

| 文件 | 作用 |
|------|------|
| `Constants.kt` (buildSrc) | 版本号、version code |
| `AndroidManifest.xml` | 权限、服务注册 |

---

## 九、调试技巧

### 1. 实时日志

```bash
adb logcat | grep CompatFix
```

### 2. 查看无障碍服务状态

```bash
adb shell settings get secure enabled_accessibility_services
```

### 3. 查看 UsageStats 权限

```bash
adb shell appops get <package> GET_USAGE_STATS
```

### 4. 强制停止后重启

```bash
adb shell am force-stop com.zaneschepke.wireguardautotunnel
adb shell am start -n com.zaneschepke.wireguardautotunnel/.MainActivity
```

### 5. 查看数据库

```bash
adb shell run-as com.zaneschepke.wireguardautotunnel cat databases/wg_tunnel.db | sqlite3 -header -column -
```

### 6. 常见问题排查

| 问题 | 检查 |
|------|------|
| VPN 不暂停 | 检查 `shouldPause` 是否为 true，兼容应用列表是否正确 |
| VPN 不恢复 | 检查日志中是否有 `STALE_RESUME`、`ENTER_COMPAT_CANCEL_RESUME` |
| Home 后不恢复 | 检查 `HOME_FOREGROUND_ACCEPTED` 是否出现 |
| 无障碍服务不工作 | 检查 `enabled_accessibility_services` 设置 |
| Activity 销毁后不恢复 | 检查是否有 `DESTROY full teardown`（不应出现） |

---

## 十、需求-实现映射表

### 用户原始诉求 → 技术实现

| 用户诉求 | 实现位置 | 关键代码 |
|---------|---------|----------|
| 打开兼容 App 自动断 VPN | `CompatibilityModeManager.handleEnteringCompat()` | `pausedByCompat=true`, `tunnelCoordinator.stopTunnel()` |
| 关闭/离开兼容 App 自动恢复 VPN | `CompatibilityModeManager.handleLeavingCompat()` | `scheduleResumeOnce()`, `restoreVpn()` |
| 回桌面也能恢复 | `ForegroundAppAccessibilityService.getDefaultHomePackage()` | `PackageManager.resolveActivity(ACTION_MAIN + CATEGORY_HOME)` |
| 切换 App 期间 VPN 不会反复开关 | `sessionGeneration` + `cancelRestore()` 只在进入时调用 | 每次 pause 递增 generation，resume job 跳过过时任务 |
| 从最近任务回到同一兼容 App 再次暂停 | `FG_CONFIRMED` → `shouldPause=true` → `ENTERING` | `confirmedForegroundPackage` 更新触发状态机 |
| 无障碍服务比 UsageEvents 更可靠 | `ForegroundAppAccessibilityService` 作为首选 | HyperOS 上 UsageEvents 被系统限制 |
| VPN 恢复延迟可配置 | `restoreDelayMs` 设置项 | `CompatibilityModeManager.updateRestoreDelay()` |
| 输入法不触发恢复 | `WindowClassification.IME` → 忽略 | className 含 SoftInputWindow/InputMethod |
| 截图不触发恢复 | `WindowClassification.SCREENSHOT_OVERLAY` → 忽略 | className 含 Screenshot/ScreenCapture |
| 通知不触发恢复 | `WindowClassification.SYSTEM_UI_OVERLAY` → 忽略 | `com.android.systemui` + rootPkg 是真实 App |
| 权限弹窗不触发恢复 | `WindowClassification.PERMISSION_DIALOG` → 忽略 | permissioncontroller/packageinstaller |
| 从最近任务中隐藏应用 | `setExcludeFromRecents()` 运行时调用 | `AndroidIntegrationsScreen` toggle |

---

## 十一、调试决策树

### 问题：VPN 不暂停

```
VPN 不暂停
├── 检查日志: CompatFix: FG pkg=X shouldPause=?
│   ├── shouldPause=false → 兼容应用列表不包含该 App
│   │   └── 检查: CONFIG_UPDATE packages=[...]
│   └── shouldPause=true → 进入下一级
├── 检查日志: CompatFix: ENTERING pkg=X gen=?
│   ├── 没有 ENTERING → handleForegroundAppChanged 被 early return
│   │   ├── isEnabled=false → 兼容模式未启用
│   │   ├── enabledPackages.isEmpty() → 兼容应用列表为空
│   │   └── packageName == oldConfirmed → 同一包名不重复处理
│   └── 有 ENTERING → 进入下一级
├── 检查日志: CompatFix: ENTER_ABORTED reason=?
│   ├── no_active_tunnel → VPN 未连接
│   └── config_null → 隧道配置丢失
└── 检查日志: CompatFix: PAUSE_ATTEMPT → PAUSE_SUCCESS
    └── 成功，问题可能在 VPN 层
```

### 问题：VPN 不恢复

```
VPN 不恢复
├── 检查日志: CompatFix: LEAVE_SCHEDULING pkg=X gen=?
│   ├── 没有 LEAVE_SCHEDULING → confirmedForegroundPackage 未更新
│   │   └── 检查 AccessibilityService 是否运行
│   │       adb shell settings get secure enabled_accessibility_services
│   └── 有 LEAVE_SCHEDULING → 进入下一级
├── 检查日志: CompatFix: RESUME_SCHEDULED delay=Xms gen=?
│   ├── 没有 RESUME_SCHEDULED → scheduleResumeOnce() 未执行
│   │   └── 检查: pausedByCompat=? savedId=?
│   └── 有 RESUME_SCHEDULED → 进入下一级
├── 检查日志: CompatFix: STALE_RESUME gen=X current=?
│   ├── 有 STALE_RESUME → 旧 session 的 resume job，正常跳过
│   │   └── 检查: 是否有新的 pause/resume 循环
│   └── 没有 STALE_RESUME → 进入下一级
├── 检查日志: CompatFix: REENTER_COMPAT_CANCEL_RESUME
│   ├── 有 → 延迟期间重新进入兼容 App，正确取消
│   │   └── 检查: 用户是否在延迟期间切回了兼容 App
│   └── 没有 → 进入下一级
├── 检查日志: CompatFix: RESUME_VERIFYING pkg=X inCompat=?
│   ├── inCompat=true → confirmedForegroundPackage 仍在兼容列表
│   │   └── 检查: 是否有浮层被误判为前台切换
│   │       搜索: FG_CONFIRMED 查看最近的前台确认
│   └── inCompat=false → 进入下一级
└── 检查日志: CompatFix: RESUME_ATTEMPT → RESUME_SUCCESS
    └── 成功，问题可能在 VPN 层
```

### 问题：浮层误触发恢复

```
浮层误触发恢复
├── 搜索日志: FG_CONFIRMED 查看最近的前台确认
│   ├── newPkg 是浮层包名（如 com.android.systemui）
│   │   └── WindowClassification 分类失败
│   │       检查: WINDOW_CLASSIFICATION pkg=X classification=?
│   │       ├── classification=TRUSTED_ACTIVITY → 分类错误
│   │       │   └── 需要在 classifyWindow() 中添加过滤规则
│   │       └── classification=SYSTEM_UI_OVERLAY → 应该被忽略
│   │           └── 检查: 是否有 FG_EVENT_IGNORED 日志
│   └── newPkg 是真实 App → 不是浮层问题
├── 检查日志: FG_EVENT_IGNORED pkg=X reason=?
│   ├── 有 reason=IME → 输入法正确忽略
│   ├── 有 reason=SYSTEM_UI_OVERLAY → SystemUI 正确忽略
│   ├── 有 reason=UNKNOWN_TRANSIENT → 未知浮层已保守忽略
│   └── 没有 FG_EVENT_IGNORED → 分类未触发
└── 检查: classifyWindow() 返回值
    └── 确认 WindowClassification 枚举覆盖所有场景
```

---

## 十二、日志速查表

### 正常流程（compat → 非compat → 恢复）

```
RAW_EVENT eventPkg=cn.hsa.app rootPkg=cn.hsa.app
WINDOW_CLASSIFICATION pkg=cn.hsa.app classification=TRUSTED_ACTIVITY trustedForeground=true
FG_CONFIRMED oldPkg=null newPkg=cn.hsa.app
FG pkg=cn.hsa.app shouldPause=true state=IDLE
ENTERING pkg=cn.hsa.app gen=1
PAUSE_ATTEMPT tunnelId=42
PAUSED tunnelId=42 savedConfig=true

RAW_EVENT eventPkg=com.miui.home rootPkg=com.miui.home
WINDOW_CLASSIFICATION pkg=com.miui.home classification=HOME trustedForeground=true
FG_CONFIRMED oldPkg=cn.hsa.app newPkg=com.miui.home
FG pkg=com.miui.home shouldPause=false state=PAUSED
LEAVE_SCHEDULING pkg=com.miui.home gen=1
RESUME_SCHEDULED delay=1000ms gen=1

(1000ms 后)
RESUME_VERIFYING pkg=com.miui.home inCompat=false pausedByCompat=true savedId=42
RESUME_ATTEMPT tunnelId=42
RESUME_SUCCESS tunnelId=42
IDLE after resume
```

### 浮层被正确忽略

```
RAW_EVENT eventPkg=com.android.systemui rootPkg=cn.hsa.app
WINDOW_CLASSIFICATION pkg=com.android.systemui classification=SYSTEM_UI_OVERLAY trustedForeground=false
FG_EVENT_IGNORED pkg=com.android.systemui reason=SYSTEM_UI_OVERLAY confirmedForeground=cn.hsa.app
```

### 输入法被正确忽略

```
RAW_EVENT eventPkg=com.sohu.inputmethod.sogouoem className=android.inputmethodservice.SoftInputWindow
WINDOW_CLASSIFICATION pkg=com.sohu.inputmethod.sogouoem classification=IME trustedForeground=false
FG_EVENT_IGNORED pkg=com.sohu.inputmethod.sogouoem reason=IME confirmedForeground=cn.hsa.app
```

### 重新进入兼容 App 取消恢复

```
FG pkg=com.miui.home shouldPause=false state=PAUSED
LEAVE_SCHEDULING pkg=com.miui.home gen=1
RESUME_SCHEDULED delay=1000ms gen=1

RAW_EVENT eventPkg=cn.hsa.app rootPkg=cn.hsa.app
FG_CONFIRMED oldPkg=com.miui.home newPkg=cn.hsa.app
FG pkg=cn.hsa.app shouldPause=true state=EXIT_DELAY
REENTER_COMPAT_CANCEL_RESUME pkg=cn.hsa.app
PAUSED tunnelId=42 savedConfig=true
```

---

## 十三、关键陷阱和预防

### 陷阱 1: Timber.d() 在 Release 中不输出

**现象**: 代码中有日志但 release APK 看不到
**原因**: `ReleaseTree` 丢弃所有 `Timber.d()`
**预防**: 所有关键日志必须用 `Timber.i()`

### 陷阱 2: Activity 销毁取消后台任务

**现象**: VPN 恢复过程中切换 Activity，VPN 永远不恢复
**原因**: `onDestroy()` 调用 `destroy()` 取消协程
**预防**: 使用 Application 级 CoroutineScope，`onDestroy()` 只调用 no-op `onActivityDestroyed()`

### 陷阱 3: 主线程阻塞

**现象**: VPN 恢复后 UI 冻结
**原因**: `tunnelCoordinator.startTunnel()` 有 mutex，在 Main thread 调用
**预防**: 所有 VPN 操作用 `Dispatchers.IO`

### 陷阱 4: 竞态条件

**现象**: VPN 永远不恢复
**原因**: `cancelRestore()` 在每次离开事件都调用
**预防**: `cancelRestore()` 只在进入兼容 App 时调用

### 陷阱 5: 过时的 resume job

**现象**: 旧的 resume job 在新 session 后执行
**原因**: 没有机制区分不同 pause session
**预防**: `sessionGeneration` 递增机制

### 陷阱 6: 浮层误判

**现象**: 输入法/通知/截图触发 VPN 恢复
**原因**: AccessibilityService 将浮层事件报告为前台切换
**预防**: `WindowClassification` 统一分类，只确认 TRUSTED_ACTIVITY 和 HOME

### 陷阱 7: Home 被过滤

**现象**: 按 Home 键后 VPN 不恢复
**原因**: Home 包名在 SYSTEM_PACKAGES 中
**预防**: 动态解析默认 Home，给予特殊通过

### 陷阱 8: 同一包名不处理

**现象**: 第二次进入同一兼容 App 不触发暂停
**原因**: `confirmedForegroundPackage` 检查跳过同一包名
**预防**: 确保状态机在 IDLE 状态才能处理进入事件

### 陷阱 9: DB migration 失败

**现象**: 安装后崩溃
**原因**: 新列没有默认值
**预防**: 所有新列必须有默认值，使用 AutoMigrations

### 陷阱 10: 重复 UI 元素

**现象**: 同一个设置项显示两次
**原因**: Composable 中有重复的 SurfaceRow 块
**预防**: 搜索字符串资源 key 确认唯一性

---

## 十四、安全注意事项

1. **`setEnabled(true)` 是幂等的**：已启用时调用不会重置运行时状态
2. **`onActivityDestroyed()` 不取消后台任务**：只有 `destroy()` 才会完整销毁
3. **sessionGeneration 防止过时操作**：每次 pause 递增，确保 resume job 不会跨 session 执行
4. **confirmedForegroundPackage 防止竞态**：resume 时使用确认值，不重新查询
5. **pausedByCompat 防止 AutoTunnel 干扰**：VPN 停止后 AutoTunnel 不会自动重启
