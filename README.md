# WG Tunnel · Android 内核隐身与 DNS 防泄露分支

基于开源项目 [WG Tunnel 5.9.1](https://github.com/wgtunnel/android) 维护的 Android 分支。面向需要长期挂着 WireGuard 回家或分应用代理、同时又不想被金融/票务应用弹窗风控、不想在外出 5G 时悄悄泄露 DNS 的用户。

**当前版本：[v5.9.1-compat.2-fix5](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/tag/v5.9.1-compat.2-fix5)** · Android ARM64 · `versionCode 50905`

[下载安装 APK](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/WG-Tunnel-5.9.1-compat.2-fix5-arm64.apk) · [下载配套 DNS 防泄露模块（KernelSU / Magisk）](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/WG-Tunnel-DNS-Guard-v1.0.0-arm64.zip) · [SHA256SUMS.txt](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix5/SHA256SUMS.txt) · [全部版本](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases)

> **能不能直接覆盖安装、会不会丢旧数据？**
> - **从同签名 `fix4` 升级 `fix5`**：**可直接覆盖安装**，无需卸载。现有隧道配置、分应用名单及定位、电池白名单、Root 等授权全部保留。
> - **从原版 WG Tunnel 或本分支旧签名 `fix3` 及更早版本升级**：因签名不同无法直接覆盖，请先按下方[换签迁移说明](#换签迁移说明)做好备份再换装。
> - 应用内检查更新仍指向上游仓库，请勿直接点击更新以免因签名冲突安装失败；本分支升级请从 [Releases](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases) 获取。

---

## 原版有什么痛点，这个版本改完后有什么变化

日常在 Android 上长期使用 WireGuard，通常绕不开四个烦人的问题，这个分支逐一做了针对性解决：

1. **打开银行、票务或政务应用就提示异常或直接闪退**
   - **变化**：在已 Root 的设备上启用「内核态隐身隧道」后，WireGuard 直接由手机内核承载，状态栏不再出现系统 VPN 钥匙图标，也不再创建常见的 `tun0` 虚拟网卡。绝大多数排斥 VPN 的应用无需再折腾 Xposed 注入就能正常打开，未选入隧道的国内应用照常走本地网络。
   - 若设备没有 Root，也可在「兼容模式」里借助 Shizuku 或无障碍服务，在打开指定应用时自动暂停并在切回后恢复。
2. **离开家里的 Wi-Fi 切到 5G 或公共 Wi-Fi 后，国外应用打不开或偷偷泄露域名**
   - **变化**：Android 的分应用路由只管应用自身流量，不管系统替应用代发的域名查询，外出时国外应用的域名解析很容易直接发给运营商 DNS 并遭到污染。
   - 刷入本版本附带的配套 Root 模块 `WG-Tunnel-DNS-Guard-v1.0.0-arm64.zip` 后，只有走隧道的应用会自动把域名解析一并送进隧道，微信、银行等直连应用完全不受影响；进入应用内 **设置 → 兼容模式** 即可直观看到防护状态，并一键开关「断流拒退运营商 DNS」与「拦截绕道 DoT / DoH」，关闭或卸载模块时瞬间恢复系统默认。
3. **Wi-Fi 与 5G 来回切换，或者家里宽带换公网 IP 后隧道假死断网**
   - **变化**：自动识别「看起来连着但其实已经发不出包」的无声断流，重新解析动态域名并在网络恢复后自动重连；平时不强开常驻心跳保活，息屏时暂停后台界面轮询、仅由内核维持转发，日常续航负担更低。
4. **担心隧道意外掉线时，选中的应用悄悄切回本地网络裸连**
   - **变化**：提供可选的 **「分应用断线保护」**（默认关闭）。打开后，如果隧道路由意外丢失，只暂停名单内应用的联网直到隧道恢复，名单外的日常应用依然可以正常上网；手动关闭隧道会自动解除保护。

---

## 快速上手

### 1. 基础使用（内核态分应用隧道）

1. 下载并安装本页顶部的 `WG-Tunnel-5.9.1-compat.2-fix5-arm64.apk`，按需授予 Root、定位（用于识别 Wi-Fi 名称自动切网）与忽略电池优化权限。
2. 导入你的 WireGuard 配置，在隧道的分应用设置中勾选需要走隧道的应用。
3. 打开 **设置 → 兼容模式**，启用 **内核态 WireGuard 隐身隧道** 后连接隧道，确认页面显示「正在使用内核态 WireGuard」。
4. 如需防掉线直连，可在隧道稳定运行后按需打开 **分应用断线保护**。

### 2. 开启外出 5G / 公共 Wi-Fi 防 DNS 泄露（可选，推荐）

1. 下载本版本附带的 `WG-Tunnel-DNS-Guard-v1.0.0-arm64.zip`（免解压刷机包，支持 Android 12–17 `arm64-v8a`）。
2. 在 KernelSU 或 Magisk 管理器中直接刷入该 ZIP 并重启手机。
3. 重新打开 WG Tunnel，进入 **设置 → 兼容模式 → 内核态隐身隧道**，确认页面显示「内核 DNS 防护运行中」以及当前接管的网卡、上游 DNS 和应用区间数；之后可直接在设置页随时启停或切换断流拒退（Fail-Closed）与 DoT / DoH 拦截开关。

> 不刷入该模块也不影响 WG Tunnel 本体使用，设置页仅会显示「未安装配套模块」提示。

---

## 换签迁移说明

仅当你的手机此前安装的是**原版 WG Tunnel** 或本分支**旧签名 `fix3` 及更早版本**时才需要执行；已安装同签名 `fix4` 的用户直接覆盖安装即可。

1. 在旧版应用中导出加密备份文件到应用目录以外（如 `Download`），记好备份密码并确认文件可读。
2. 记录你当前的兼容模式设置、分应用名单和系统权限（数据库备份不包含系统级权限）。
3. 先断开隧道并关闭自动连接，卸载旧版，再安装 `fix5` 并导入备份。
4. 按需重新授予定位、自启动、忽略电池优化和 Root 权限，复核握手与切网恢复正常后再按需开启断线保护。

> **小米 / HyperOS 用户小提示**：正常递增版本号覆盖升级（例如 `fix4` 升 `fix5`）会完整保留全部配置与权限；请避免对**完全相同的版本号**反复使用 `adb install -r` 重复覆盖，否则系统可能重置运行时定位与自启动权限。

---

## 实测范围与边界

- **已真机验证**：在 Android 16 / HyperOS 3 ARM64 设备（KernelSU，整机维持 SELinux Enforcing）完成 `fix4 -> fix5` 同签名无损覆盖升级、数据库与偏好零丢失核对、纯 5G 脱机下纳管应用 0 运营商 DNS 泄露、非纳管国内应用直连不绕路、断流窗口 Fail-Closed 拦截、DoT / DoH 绕过拦截、设置页启停与配置热切换，以及 Wi-Fi 与 5G 切换恢复测试；通过代码格式校验与 75 项本地单元测试。
- **未完全覆盖**：未覆盖全部 Android 机型与 ROM、整夜长待机极端场景及冷重启开机首启的全组合回归；若设备未开启内核 WireGuard 支持或使用多跳配置，将自动回退至标准 Android VPN 后端。

---

<details>
<summary>开发者信息：架构实现、仓内模块、版本记录与源码编译</summary>

### 与上游及仓库模块的关系

- 本仓库基于 [wgtunnel/android](https://github.com/wgtunnel/android) `5.9.1` 维护（分支 `v5.9.1-compat`，沿用 MIT License），核心改造暂未向上游提交 PR。
- 配套内核 DNS 防泄露守护模块源码整合在仓内 [dns-guard/](dns-guard/) 目录（纯 C11 零依赖守护进程 `wg_dnsproxyd.c` + KernelSU / Magisk 模块脚本与独立最小权限 `sepolicy.rule`）。
- **核心机制要点**：
  - **内核隐身隧道**：使用内置 `libwg.so` 创建非 `tun0` 接口（默认 `rmnet_data9` 并在冲突时自动顺延），按分应用 UID 批量维护策略路由、NAT 与 MSS 规则，息屏停止状态轮询；
  - **分应用断线保护**：在主隧道路由后挂接按 UID 限定的独立 IPv4 / IPv6 `unreachable` 路由表，主动停止隧道或关闭开关时自动回收；
  - **内核 DNS 防泄露与设置页联动**：守护进程将原生 `/dev/socket/dnsproxyd` 硬链接移入 `0700` 目录并用同 `tmpfs` 原子 `rename()` 接管，依 `SO_PEERCRED` 仅对纳管 UID 经隧道查上游 DNS（使用原生 `SYS_socket` / `SYS_connect` 与 `pref 11050` oif 规则绕开 `fwmarkd`），非纳管 UID 零解析透传原生 `netd`；`wg_dnsguard_t` 策略域包含 `mlstrustedsubject` / `mlstrustedobject` 保持整机 Enforcing 且零 AVC 拒绝；应用设置页（`DnsGuardController.kt`）仅通过 Root 读写 `/data/adb/wg-dns-guard/config.conf` 与 `status.json`，不改动 Room 数据库 Schema，并通过 `setsid` 与短轮询完成平滑启停。

### 版本记录

| 标签 | 版本号 | 主要变化 |
| --- | --- | --- |
| `v5.9.1-compat.2-fix5` | 50905 | 整合内核 DNS 泄露防护模块（`dns-guard/`）与兼容模式设置页状态检测、一键启停、Fail-Closed 及 DoT / DoH 拦截开关；同签名免卸载直接覆盖 `fix4` |
| `v5.9.1-compat.2-fix4` | 50904 | 新增可选分应用断线保护、恢复状态和规则清理入口，启用新签名证书 |
| `v5.9.1-compat.2-fix3` | 50903 | 检测单向无声断流，支持双栈端点轮换、临时保活复位和降频重试 |
| `v5.9.1-compat.2-fix2` | 50902 | 批量处理路由和防火墙规则，改进开关反馈及备份校验 |
| `v5.9.1-compat.2-fix1` | 50901 | 修正 UID 规则匹配、会话清理及后端切换 |
| `v5.9.1-compat.2` | 50901 | 新增内核隐身隧道及息屏轮询控制 |
| `v5.9.1-compat.1` | 50901 | 优化分应用兼容与作用域动态刷新 |

### 从源码编译

- **编译 Android APK**：需要 JDK 21、Android SDK Platform 37.1、Build Tools 37.0.0（Windows 将 `./gradlew` 换为 `gradlew.bat`）：
  ```sh
  ./gradlew :formatCheck :app:testStandaloneDebugUnitTest
  ./gradlew :app:assembleStandaloneDebug
  ./gradlew :app:assembleStandaloneRelease
  ```
  Release 构建需通过环境变量提供签名参数：`KEY_STORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。切勿将密钥库、密码或个人配置提交到仓库。
- **编译配套 DNS 防泄露模块 ZIP**：需要 Python 3 与 Android NDK（r25+，含 `aarch64-linux-android31-clang`）：
  ```sh
  export ANDROID_NDK_HOME=/path/to/android-ndk
  python3 dns-guard/build.py
  ```
  产物生成在 `dns-guard/dist/` 目录。

</details>
