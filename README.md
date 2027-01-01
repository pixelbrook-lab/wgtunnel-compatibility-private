# WG Tunnel · Android 内核分应用分支

基于 [WG Tunnel 5.9.1](https://github.com/wgtunnel/android) 维护。支持内核 WireGuard、按应用选择隧道、自动切网恢复和可选的 DNS 防护。应用和配套模块各自安装、分别更新。

**v5.9.1-compat.2-fix6** · ARM64 · `versionCode 50906` · [版本说明](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/tag/v5.9.1-compat.2-fix6) · [全部版本](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases)

| 下载 | 适用情况 |
| --- | --- |
| [WG Tunnel fix6 APK](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix6/WG-Tunnel-5.9.1-compat.2-fix6-arm64.apk) | 本分支的 Android 客户端。已用同签名 fix4 或 fix5 的设备可直接覆盖安装 |
| [DNS Guard v1.0.1 ZIP](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix6/WG-Tunnel-DNS-Guard-v1.0.1-arm64.zip) | 使用内核分应用 DNS 防护时，在 KernelSU 或 Magisk 中单独安装 |
| [SHA256SUMS.txt](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix6/SHA256SUMS.txt) | 核对 APK 和 ZIP 的 SHA-256 |

## 从 fix5 升级

配套模块 v1.0.0 在部分设备上会以 `0644` 权限安装守护程序。开机时隧道可以建立，名单内应用却可能无法解析域名。**已启用 DNS 防护的用户需要同时更新 APK 和模块**。仅安装 APK 无法替换 Root 管理器中的启动脚本。

1. 保留原应用，覆盖安装上方 APK。若签名不匹配，先看[换签迁移](#换签迁移)。
2. 在 Root 管理器中直接选择 v1.0.1 ZIP，无需解压。按管理器提示完成更新。提示待重启时，当前运行文件可能仍是旧版。
3. 在系统设置中核对定位、后台定位、自启动和电池策略。部分 HyperOS 版本在递增版本号覆盖安装后仍会重置定位和自启动权限，只恢复原先使用的授权。
4. 打开 **设置 → 兼容模式**，确认内核隧道和 DNS 防护的状态。访问名单内的应用后点按状态行刷新，检查应用区间和隧道解析计数。若应用仍停留在原来的错误页，返回后重新进入该页面。

从 fix6 起，独立版从[本仓库的正式 Release](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/latest)检查更新，匹配标签、下载地址和 ARM64 安装包。模块仍需手动更新。fix5 及之前的版本请从本页下载。

## 使用方式

- **内核分应用隧道**需要 Root 和内核 WireGuard 支持。在隧道配置中选择应用名单，配置可经隧道访问的 IPv4 DNS，再到兼容模式中开启内核后端。客户端按应用 UID 设置路由和 DNS 规则，无需占用 Android 的 VpnService 槽位。
- **DNS 防护**由可选的 [dns-guard](dns-guard/) 模块提供。Android 代应用发起的系统解析请求按调用方 UID 分流。当前隧道名单内的查询经隧道发出，其他请求交给系统处理。未启用内核分应用模式时，可保留常规 VPN 后端。
- **分应用断线保护**默认关闭。对显式指定应用、覆盖默认路由的内核隧道，可配置备用不可达路由。隧道路由意外丢失时阻止名单内应用改走物理网络，主动停用时清理规则。此开关与 DNS 防护分开控制。
- **自动隧道**可在 Wi-Fi 和移动网络切换时按已有配置重连。支持端点域名重新解析和隧道失联恢复。兼容模式还支持借助 Shizuku 或无障碍服务按应用暂停和恢复。

## 此版修复

- 安装模块时显式设置执行权限，启动时再次核对。应用能识别缺少执行权限、启动失败和状态未就绪，开启防护时会尝试恢复可执行权限。
- 运行状态比对可执行文件、进程号、系统解析套接字和当前状态文件。重复启动由文件锁串行处理，停止时先核实进程归属。
- 同一接口、源地址和路由表下，默认最多用最近一次有效的隧道 DNS 度过两次规则读取空档。后续仍无 DNS 且 UID 名单有效时，默认返回解析错误。更换路由表后不沿用旧 DNS。
- 退出时按接口、UID 和路由表清理模块创建的策略路由，保留同优先级的其他规则。

## 换签迁移

原版 WG Tunnel 和旧签名 fix3 及更早版本无法直接覆盖。先将加密备份导出到应用私有目录以外，确认备份可读取并保存密码。记录名单、自动连接和权限，停用隧道与自动连接后再卸载旧应用。安装新版、导入备份并恢复授权，确认握手、路由和应用访问后再启用可选保护。

## 验证范围与限制

- Android 16、HyperOS 3、KernelSU Next 的 ARM64 真机完成同签名 fix5 → fix6 覆盖安装，核对数据库、偏好、应用名单和授权。家庭 Wi-Fi 下通过内核隧道打开并刷新 GitHub 官方应用的仓库详情页，验证名单内外的 HTTPS 请求。
- 在真机隔离的挂载和网络命名空间中，测试了权限重置、启动脚本、重复启动、崩溃恢复、应用启停、DNS 规则短时缺失与路由表切换。通过 82 项 Android 单元测试、3 项模块打包测试、格式检查及 Release 构建的必要 Lint 检查。
- 本轮未做整机冷启动、5G 切换、整夜待机或 Magisk 真机回归。模块主要处理 Android 系统 DNS，无法保证覆盖所有应用自带的加密解析。守护进程或名单规则不存在时，不能依赖此模块保证解析始终留在隧道内。
- 模块沿用独立的 SELinux 宽容域 `wg_dnsguard_t`。系统全局可保持 Enforcing，但该进程域的访问控制较宽。安装前请查看[策略文件](dns-guard/module/sepolicy.rule)。

<details>
<summary>开发与版本记录</summary>

本仓库在 `v5.9.1-compat` 分支维护上游 5.9.1 的改动，保留 [MIT 许可](LICENSE)。模块的代码、构建入口和许可在 [dns-guard](dns-guard/)。

### 版本记录

| 标签 | 版本号 | 主要变化 |
| --- | --- | --- |
| `v5.9.1-compat.2-fix6` | 50906 | 修复配套模块启动权限和运行状态校验，增加 DNS 规则短时缺失保护，检查更新切换到本仓库 |
| `v5.9.1-compat.2-fix5` | 50905 | 整合内核 DNS 泄露防护模块（`dns-guard/`）与兼容模式设置页状态检测、一键启停、Fail-Closed 及 DoT / DoH 拦截开关；同签名免卸载直接覆盖 `fix4` |
| `v5.9.1-compat.2-fix4` | 50904 | 新增可选分应用断线保护、恢复状态和规则清理入口，启用新签名证书 |
| `v5.9.1-compat.2-fix3` | 50903 | 检测单向无声断流，支持双栈端点轮换、临时保活复位和降频重试 |
| `v5.9.1-compat.2-fix2` | 50902 | 批量处理路由和防火墙规则，改进开关反馈及备份校验 |
| `v5.9.1-compat.2-fix1` | 50901 | 修正 UID 规则匹配、会话清理及后端切换 |
| `v5.9.1-compat.2` | 50901 | 新增内核隐身隧道及息屏轮询控制 |
| `v5.9.1-compat.1` | 50901 | 优化分应用兼容与作用域动态刷新 |

### 从源码编译

- 编译 Android APK 需要 JDK 21、Android SDK Platform 37.1、Build Tools 37.0.0（Windows 将 `./gradlew` 换为 `gradlew.bat`）。
  ```sh
  ./gradlew :formatCheck :app:testStandaloneDebugUnitTest
  ./gradlew :app:assembleStandaloneDebug
  ./gradlew :app:assembleStandaloneRelease
  ```
  Release 签名参数通过 `KEY_STORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD` 提供。切勿将密钥库、密码或个人配置提交到仓库。
- 编译配套 DNS 模块需要 Python 3 与 Android NDK（含 `aarch64-linux-android31-clang`）。
  ```sh
  export ANDROID_NDK_HOME=/path/to/android-ndk
  python3 dns-guard/build.py
  python3 -m unittest discover -s dns-guard/tests
  ```
  产物生成在 `dns-guard/dist/` 目录。

</details>
