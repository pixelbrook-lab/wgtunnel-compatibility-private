# 内置 Shizuku 服务与第三方应用授权

本版补齐 Shizuku 协议服务端，目标是让支持现代 Shizuku API 的第三方应用连接 WG Tunnel 内置服务并请求授权。不是用 `pm grant` 模拟 Shizuku 授权。

## 操作

1. 打开「设置 → 系统权限服务 → 内置 Shizuku 服务与应用授权」。
2. 点击「一键启动内置服务」。无 Root 首次使用会进入现有无线调试配对流程，Android 首次开启无线调试等系统确认仍需本人完成。Root 使用现有 Root 通道。
3. 服务状态显示「内置服务已运行」后，在第三方应用中选择 Shizuku 并申请权限。
4. WG Tunnel 弹出申请应用名称、包名和 UID；选择始终允许、本次允许或拒绝。
5. 在内置服务列表查看授权，撤销后停止对应已连接应用并清理其 UserService；拒绝状态可重置，使应用重新申请。
6. 停止按钮同时取消此内置服务的恢复启动偏好，避免连接恢复时再次启动。不是停止 VPN。

## 集成与边界

- 复用 RikkaApps/Shizuku 官方 server/common/starter 与官方 Shizuku-API aidl/shared/api/provider/server-shared/rish 源码。Apache-2.0 许可文件保留。
- 管理端使用 WG Tunnel 自己的包名和签名权限，不声明官方 `moe.shizuku.manager.permission.*` 权限、不冒用官方管理器 ID 或图标。
- 保留 Binder descriptor、事务号、现代客户端 Provider 发现协议和 UserService token 回调；客户端的 API_V23 **uses-permission** 字符串只用于发现，不作为本服务授权依据。
- 管理端操作核验 Binder 调用 UID。授权弹窗由 INTERACT_ACROSS_USERS_FULL 保护，并核对请求应用包名与 UID。
- 授权独立保存在 shell/root 可访问的专用配置中。不导入官方管理器授权，也不修改其他应用的官方 API_V23 Android runtime permission。
- 授权按 UID 生效，同 UID 应用共享权限。单次授权仅对已有连接生效；新进程需要重新申请。授权列表能撤销单次连接。
- 配置查询核对 UID 对应包名，避免卸载后 UID 被分配给另一应用时继承旧授权。
- 现有已连接外部 Shizuku 时拒绝再启动内置服务。不要同时运行官方服务、Sui 和内置服务；本服务不会向官方管理器注入 Binder。
- 当前从主用户启动；工作资料/其他用户授权 UI 未验收。系统重启后，无 Root 恢复仍受 ADB 可用性约束，不能承诺无需系统条件永久运行。
- 硬编码官方管理器包名/检测安装情况、依赖旧 Android runtime permission 授权或直接打开官方授权页的应用，可能不能识别此内置管理器。不能承诺所有标称 Shizuku 的应用兼容。
- 内置高权限服务不会让异步应用检测必然早于目标 onCreate。VPN 检测闪退仍需前述显式兼容启动及目标应用真机验证。

## 两种 APK

- Debug：独立包名 `com.zaneschepke.wireguardautotunnel.debug`，用于调试和验收。
- 普通版：Fdroid Release，包名 `com.zaneschepke.wireguardautotunnel`，启用 R8/资源压缩，以本次本地自有 Release 密钥签名。
- 两版可同时安装，但勿同时启动两个内置服务。自有普通版签名不同于官方版本，不能当作官方签名升级包。
- 签名密钥及其配置留在本地，不包含于源码包或 GitHub。重建普通版需自行配置 KEY_STORE_PATH、SIGNING_STORE_PASSWORD、SIGNING_KEY_ALIAS、SIGNING_KEY_PASSWORD 环境变量。

## 独立客户端验收

`WG-Shizuku-Protocol-Probe-debug.apk` 的源码在 shizukuprobe，使用未修改的官方 dev.rikka.shizuku API/Provider 13.1.5，不链接内置服务端模块。

在同一 Android 手机安装主 APK 和 Probe APK，启动内置服务后打开 Probe：

1. 应显示 Binder received。点击 Request Shizuku authorization，应出现 WG Tunnel 的申请弹窗。
2. 先拒绝，确认 Probe 显示 DENIED，权限测试不执行。回 WG Tunnel 重置后重试。
3. 允许后点击 Check permission and start UserService。应显示独立 UserService UID=2000（无 Root）或 UID=0（Root）。
4. 回 WG Tunnel 撤销授权，确认 Probe 进程或 UserService 被停止，再开 Probe 不得执行高权限测试。
5. 停止服务后客户端 Binder 应断开，重新启动后可再次发现；单次授权不能在新进程/服务重启后自动变为永久授权。

已在小米 17 Pro Android 16 通过 USB ADB 验证 Binder 发现、授权、UID=2000 UserService 和撤销后拒绝操作；完整结果见 DEVICE_VALIDATION_CN.md。无线配对、一键启动、重启恢复及所有第三方客户端仍未验收。

## 构建

Android SDK/NDK 与 JDK 配置完成后运行：

```text
gradlew :app:assembleFdroidDebug :shizukuserver:testDebugUnitTest :app:testFdroidDebugUnitTest :shizukuprobe:assembleDebug
gradlew :app:assembleFdroidRelease
```

服务需要 Android boot-classpath 隐藏 API；使用官方 Refine 4.4.0 处理。只对 Android 提供的具体隐藏类配置 R8 dontwarn，不打包假 Android stub。Bouncy Castle 签名 jar 排除字节码 instrumentation，保留其 JVM 签名有效性。

完整 Lint 仍需单独查看记录。Release lintVital 与完整 Lint 覆盖范围不同，构建成功不能表述为完整 Lint 无错误。
