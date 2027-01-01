# WG Tunnel · Android 维护分支

基于 [WG Tunnel 5.9.1](https://github.com/wgtunnel/android) 维护。可以指定哪些应用使用 WireGuard，其他应用沿用系统网络。支持内核隧道、Wi-Fi 与蜂窝网络自动切换、动态域名重连和可选的分应用断线保护。

**当前版本 [v5.9.1-compat.2-fix5](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/tag/v5.9.1-compat.2-fix5)** · Android ARM64 · `versionCode 50905`

> **覆盖安装说明**：fix5 沿用与 fix4 完全相同的包名与正式发布签名，**已安装同签名 fix4 的设备可直接覆盖安装升级，原有隧道配置、分应用名单与定位 / 电池 / Root 权限均完整保留，无需卸载**。仍在使用旧签名 fix3 及更早版本的设备请先按[换签迁移](#换签迁移)备份后再升级。

[下载签名版 APK](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/WG-Tunnel-5.9.1-compat.2-fix5-arm64.apk) · [下载配套 DNS 防护模块 ZIP](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/WG-Tunnel-DNS-Guard-v1.0.0-arm64.zip) · [SHA256SUMS.txt](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/SHA256SUMS.txt) · [全部版本](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases)

## 内核 DNS 泄露防护（fix5 新增）

在 Android 上以内核态分应用运行 WireGuard 时，大部分应用会经系统 `/dev/socket/dnsproxyd` 委托 `netd`（`uid=0`）代发域名解析。外出切到 5G 蜂窝或公共 Wi-Fi 后，这些请求会绕过分应用路由直发运营商 DNS，引发域名泄露与污染。

fix5 将配套 Root 守护模块（源码位于仓内 [dns-guard/](dns-guard/)）与应用内管理整合到同一维护分支：

- **外出 5G 零泄露、零污染**：刷入本版本附带的 `WG-Tunnel-DNS-Guard-v1.0.0-arm64.zip`（KernelSU / Magisk 免解压模块）后，被内核隧道纳管的应用其系统 DNS 解析会自动经隧道发往隧道上游 DNS；名单外国产与系统应用原样透传原生 `netd`，不绕路、无死锁；保持无 VPN 图标与整机 `SELinux Enforcing`。
- **设置页原生检测与一键控制**：进入 **设置 → 兼容模式 → 内核态隐身隧道** 即可直接查看模块运行状态、接管网卡、上游 DNS、纳管应用区间与解析统计，并支持一键启停防护、开关「断流拒退运营商 DNS（Fail-Closed）」与「拦截纳管应用绕道 DoT / DoH」，改动立即原子写入模块配置并生效。
- **不改数据库结构、卸载秒还原**：应用设置页仅通过 Root 联动模块配置文件，不改动应用本地数据库结构；未刷入模块时仅提示状态，不影响原有隧道与分流；关闭或卸载模块时瞬间原子还原系统原生 `/dev/socket/dnsproxyd`。

## 分应用断线保护

fix4 新增此开关，**默认关闭**。开启后，如果隧道路由丢失，选中的应用会暂停直接联网。隧道路由恢复后，原有转发规则重新生效。名单外的应用仍可使用 Wi-Fi 或移动网络。

1. 在支持 WireGuard 的 Android 设备上授予应用 Root 权限，进入 **设置 → 兼容模式**，启用内核 WireGuard。
2. 在应用分流中明确选定需要通过隧道联网的应用。隧道需包含 IPv4 默认路由。配置了可用的内层 IPv6 路由时，还需要 IPv6 默认路由。
3. 连接隧道，确认兼容模式页面显示内核 WireGuard 正在运行，再打开 **分应用断线保护**。以页面显示的实际保护状态为准。

| 场景 | 预期行为 |
| --- | --- |
| 隧道路由可用 | 选中的应用优先使用隧道 |
| 隧道接口或路由意外消失 | 已受保护的应用无法回落至物理默认路由 |
| 没有可用的内层 IPv6 路由 | 受保护应用的 IPv6 访问被阻止 |
| 手动停止隧道或关闭保护 | 清理专用规则，应用恢复正常选路 |
| 空名单、仅排除部分应用或普通 VPN 后端 | 不启用这项保护 |

内核先查询隧道路由，再按应用 UID 查询独立的 IPv4 和 IPv6 不可达路由表。后者不依赖隧道接口。内核会话替换期间暂时保留旧规则，应用重启后按本地记录检查规则是否仍存在。整个过程不额外增加常驻心跳或轮询。

该功能只覆盖已建立规则的 UID。开机到规则生效前、系统服务代办的 DNS 请求、应用重装后变化的 UID 和其他优先级更高的路由都需要单独核实。强行停止应用可能留下内核规则。日常请使用应用内开关停止隧道。若页面提示清理失败，确认 Root 权限后点击 **关闭保护并清理规则**。

## 换签迁移

1. 在旧版中导出加密数据库备份，将文件保存到应用目录以外。另行保管恢复密码，核对备份可读取后再继续。
2. 记录兼容模式、应用分流和系统授权。数据库备份不包含所有应用偏好及 Android 系统权限。
3. 在旧版中关闭自动连接和当前隧道，确认已断开。签名不同的设备需要卸载旧版，再安装 fix4 并导入备份。没有可用备份时请保留旧版。
4. 按原有需要恢复定位、通知、自启动、电池策略和 Root 等权限。复核应用名单、握手、内网服务和切网恢复。若需要断线保护，再单独打开开关。

后续升级前请核对签名和版本号。fix4 的应用内更新检查仍连接上游项目，可能提示其他签名的版本。安装本分支更新请使用本仓库的 [Releases](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases)。

## 连接与恢复

- 内核模式批量安装和清理分应用路由、DNS 转发规则。应用名单或安装状态变化后，可断开并重新连接隧道以刷新 UID。
- 动态域名恢复会结合收发计数和最近握手识别单向断流，重新解析端点并按可用网络重试。未配置常驻保活时，启动和恢复阶段的临时保活会自动关闭。
- 息屏时暂停应用层状态轮询，转发由内核维持。后台自动恢复需要系统允许应用在后台运行。
- 多跳或部分高级 DNS 配置可能使用 Android 系统 VPN 后端。切换后端后请重新确认保护状态。

## 验证范围

fix4 通过 68 项单元测试和 Kotlin 格式检查。已在 Android 16 ARM64 真机完成换签迁移、配置核对、保护开关回收、Wi-Fi 与 5G SA 往返切换，以及内网和外部 HTTPS 请求验证。路由丢失和接口删除使用真机上的隔离网络环境测试。

未覆盖整夜待机、设备重启、全部机型和所有应用的网络行为。完整 Android Lint 检查仍有历史报错，涉及翻译缺失、Compose 资源读取和格式字符串。

## 版本记录

| 标签 | 版本号 | 主要变化 |
| --- | --- | --- |
| `v5.9.1-compat.2-fix5` | 50905 | 整合内核 DNS 泄露防护模块（`dns-guard/`）及兼容模式设置页状态检测、一键启停、Fail-Closed 与 DoT/DoH 拦截联动控制（同签名免卸载直接覆盖 fix4） |
| `v5.9.1-compat.2-fix4` | 50904 | 新增可选分应用断线保护、恢复状态和清理入口，开始使用新签名 |
| `v5.9.1-compat.2-fix3` | 50903 | 检测单向断流，支持双栈端点轮换、临时保活复位和降频重试 |
| `v5.9.1-compat.2-fix2` | 50902 | 批量处理路由和防火墙规则，改进开关反馈及备份校验 |
| `v5.9.1-compat.2-fix1` | 50901 | 修正 UID 规则匹配、会话清理及后端切换 |
| `v5.9.1-compat.2` | 50901 | 新增内核隧道及息屏轮询控制 |
| `v5.9.1-compat.1` | 50901 | 优化分应用兼容和作用域刷新 |

## 从源码构建

使用 JDK 21、Android SDK Platform 37.1、Build Tools 37.0.0 和仓库自带的 Gradle Wrapper。Windows 下将 `./gradlew` 换成 `gradlew.bat`。

```sh
./gradlew :formatCheck :app:testStandaloneDebugUnitTest
./gradlew :app:assembleStandaloneDebug
./gradlew :app:assembleStandaloneRelease
```

Release 构建需要自行提供签名配置。可通过本地受保护的环境设置 `KEY_STORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS` 和 `SIGNING_KEY_PASSWORD`。请勿将签名库、密码、隧道配置或个人备份提交到仓库。自行签名的包通常不能覆盖这里发布的版本。

## 来源与许可

上游项目由 Zane Schepke 维护，沿用 [MIT License](LICENSE)。维护分支为 `v5.9.1-compat`。早期兼容性记录见 [验证文档](VECTOR_COMPAT_5.9.1_VALIDATION_CN.md)，配套补丁位于 [patches](patches/)。
