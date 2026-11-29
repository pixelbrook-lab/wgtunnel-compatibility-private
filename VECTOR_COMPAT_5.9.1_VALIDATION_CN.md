# WG Tunnel 5.9.1 + Vector 3119 兼容修复与实机验收交付包

本目录收录针对 **小米 17 Pro（Android 16 / HyperOS 3.0，KernelSU Next 3.4.2 + NeoZygisk 301 + Vector 2.2 build 3119 API 102）** 在「优先 Root + 模块持续兼容（VPN 不断连）」场景下的完整根因排查、源码修复、编译产物与实机验收结果。

---

## 一、核心根因与修复项

### 1. WG Tunnel 5.9.1 模块与兼容路由修复
- **BUG-WG-1（漏注入修复）**：原 `CompatNetworkXposedModule.kt` 仅在 `onPackageReady` 安装 Hook，实机证实部分应用（如中国联通主进程）加载模块类后不触发 `dispatchPackageReady`，导致实际注册 `0` 个 Hook。现改为 `onModuleLoaded` 按主进程名提前初始化，并保留 `onPackageLoaded` / `onPackageReady` 幂等兜底，实测恢复 **`17/17`** 全量 Hook 注册。
- **BUG-WG-2（冷启动竞态与检测点补齐）**：移除 `Application.attach` 异步 `NetworkCallback` 竞态，改为在 `ConnectivityManager.getAllNetworks()` 内受 `ThreadLocal` 保护同步过滤 `TRANSPORT_VPN`；补齐 `getActiveNetworkInfo()`、`NetworkCapabilities.toString()`、`LinkProperties.toString()`、`NetworkInterface.getByInetAddress()`。
- **BUG-WG-3（外部修改作用域后缓存滞后误断 VPN 修复）**：新增 `XposedCompatBridge.refreshScopeNow()`；`CompatModeCoordinator` 在准备对 `PAUSE_FALLBACK_PENDING_SCOPE` 应用暂停 VPN 前实时同步一次框架作用域并即时重算计划，避免外部（Vector Manager / CLI）新增作用域后后台 WG 误断连。
- **新增「仅分流排除（不断连）」策略（`CompatAppPolicy.SPLIT_ONLY`）**：适用于带有底层 Native 反注入加固壳、但在仅走 Android VPN 分流排除（不注入模块、不暂停 VPN）下即可正常运行的银行/业务应用（如中国工商银行 11.1.1.0.0），同时将 R8 ProGuard 规则补全对 `core.compat.**` 的保护。

### 2. Vector 3119 框架层 C++ 修复（彻底解决爱加密壳闪退）
- **根因**：官方 Vector 3119 Debug 版（3.36 MB，`DOBBY_DEBUG=ON`）在 `ElfSymbolCache::GetArt()` 中对磁盘 `/apex/com.android.art/lib64/libart.so` 调用 `mmap(PROT_READ, MAP_SHARED)` 后全工程从未调用 `ClearCache()`，在每个被注入进程的 `/proc/self/maps` 真实 `libart.so` 前永久残留 12.3 MB `r--s` 映射。吉林银行（爱加密企业版壳）取首条 `libart.so` 基址对 `_ZN3art3Dbg12DdmConnectedEv` 调用 `mprotect(..., RWX)` 遭内核拒绝返回 `-1`，直接写入触发 `SIGSEGV (SEGV_ACCERR)`。
- **修复**：在 `zygisk/src/main/cpp/module.cpp`、`native/src/jni/hook_bridge.cpp`、`native/src/core/native_api.cpp` 补全 `ElfSymbolCache::ClearCache()`，同时去除 `Vector_` / `Dobby` 代理类名与调试日志，以 Release 模式（`DOBBY_DEBUG=OFF`，16 KB 页对齐）编译产出 `vector-3119-arm64-v8a-fixed.so`（1.16 MB）。
- **免重启热部署**：替换 `/data/adb/modules/zygisk_vector/zygisk/arm64-v8a.so`（保留 `0644` 与 `u:object_r:system_file:s0`）后，执行 `/data/adb/modules/zygisksu/bin/zygisk-ptrace64 ctl rearm` 即可热刷新 `zygiskd64` 内存模块快照，不重启手机、不丢失临时 Root。

---

## 二、实机全量验收结果（小米 17 Pro / Android 16 / HyperOS 3.0）

- **单元测试**：Gradle JUnit XML **30/30** 通过（失败/错误/跳过均为 0）；`ktfmtCheck`、`licenseeStandaloneDebug`、`licenseeStandaloneRelease`、`lintVitalStandaloneRelease`、`minifyStandaloneReleaseWithR8` 全部通过。
- **装机验证**：已安装非 Debug 正式签名版 `com.zaneschepke.wireguardautotunnel`（19.1 MB），启用 Vector 正式版模块（8 个应用作用域）并停用旧 Debug 版模块，授予 KernelSU Next 超级用户、开启 HyperOS 自启动与省电策略「无限制」。

| 应用 | 最终兼容模式 | 实机验证结果 | VPN 连续性 |
| --- | --- | --- | --- |
| 招商银行 (`cmb.pb`) | Root + 模块持续兼容 | 正常进首页，Hook `17/17` | 全程不断连 |
| 掌上生活 (`com.cmbchina.ccd.pluto.cmbActivity`) | Root + 模块持续兼容 | 正常进发现页，Hook `17/17` | 全程不断连 |
| 联通小号 (`com.glhh.chinaunicom.wxh.android`) | Root + 模块持续兼容 | 正常进登录页，Hook `17/17` | 全程不断连 |
| 中国联通 (`com.sinovatech.unicom.ui`) | Root + 模块持续兼容 | 修复漏注入，进首页，Hook `17/17` | 全程不断连 |
| 云闪付 (`com.unionpay`) | Root + 模块持续兼容 | 正常进应用中心，Hook `17/17` | 全程不断连 |
| 国家医保服务平台 (`cn.hsa.app`) | Root + 模块持续兼容 | 已入作用域 + 实证 BUG-WG-3 零断连，Hook `17/17` | 全程不断连 |
| 吉林掌上社保 (`com.infohold.cordova.siperpage`) | Root + 模块持续兼容 | 已入作用域，截屏确认首页完整渲染，Hook `17/17` | 全程不断连 |
| **吉林银行 (`com.jlmobile`)** | Root + 模块持续兼容 | **Vector 补丁根治 `SEGV_ACCERR`**，进首页，Hook `17/17` | 全程不断连 |
| **中国工商银行 11.1 (`com.icbc`)** | **仅分流排除 (`SPLIT_ONLY`)** | 移出作用域避梆梆 `libart.so` CRC32 自毁，首页完整加载 | **全程不断连** |
| **万达电影 (`com.wandafilm.app`)** | 前台暂停 VPN (`FORCE_PAUSE`) | 移出作用域避 360 VIP 29ms `tgkill(9)` 及风控 `tun0` 退出，正常进主界面 | 离开后 1 秒自动恢复 |

---

## 三、交付文件与校验和（SHA-256）

| 文件 | 说明 | 大小 | SHA-256 |
| --- | --- | --- | --- |
| `WG-Tunnel-5.9.1-兼容与分流修复版-arm64-release.apk` | **主力装机非 Debug 正式版（arm64，R8 优化，V3 签名）** | 19,121,373 B | `f4593e11c572996e4f8f2fa037cd552a317a291a746d16160b8b2abddaa710f5` |
| `WG-Tunnel-5.9.1-兼容与分流修复版-universal-release.apk` | 非 Debug 通用架构正式版（arm64 + armv7） | 56,527,930 B | `33fdcdc00255494f877dabf6e51f46caf045e6a8e91f06e85a16b5889ad5249d` |
| `vector-3119-arm64-v8a-fixed.so` | Vector 2.2 (3119) Release 修复版（arm64，`ElfSymbolCache` 释放 + 16KB 对齐） | 1,222,272 B | `b6f34aa296c682c2f4cb2f7b9f51673b3d158451d37494a83fe5213a9fbf17e4` |
| `wg-5.9.1-debug-fixes.patch` | WG Tunnel 5.9.1 源码改动补丁 | — | 见同目录文件 |
| `vector-3119-fix.patch` | Vector 3119 `zygisk` / `native` 源码修复补丁 | — | 见同目录文件 |
| `lsplant-clang19.patch` | LSPlant 在 NDK 28 (Clang 19) 下的 C++23 编译兼容补丁 | — | 见同目录文件 |

---

## 四、回滚说明

- 手机原版 Vector 3119 Debug SO 已完整备份在 `/data/adb/wg-vector-repair-20261130-3119/arm64-v8a.so.orig-3119-debug`（SHA-256：`79e113056e642b76c962219e7d190c5ab083fa5cc2f94aa983d43c45a138c440`），如需还原覆盖回 `/data/adb/modules/zygisk_vector/zygisk/arm64-v8a.so` 后执行 `zygisk-ptrace64 ctl rearm` 即可。
- 手机上原 Debug 版 `com.zaneschepke.wireguardautotunnel.debug` 及其历史数据未删除，仅在 Vector 中停用模块勾选以防双 Hook 冲突。
