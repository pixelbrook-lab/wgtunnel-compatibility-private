# WG DNS Guard v1.0.1

为 Android 内核 WireGuard 分应用模式提供系统 DNS 分流。模块单独安装，配套设置页位于 WG Tunnel 的 **设置 → 兼容模式**。

## 安装与升级

1. 使用支持内核 WireGuard 的 ARM64 设备。客户端需要建立按 UID 选择的 IPv4 默认路由，并提供隧道内可达的 DNS。
2. 在 KernelSU 或 Magisk 管理器中选择 [v1.0.1 ZIP](https://github.com/pixelbrook-lab/wgtunnel-compatibility-private/releases/download/v5.9.1-compat.2-fix6/WG-Tunnel-DNS-Guard-v1.0.1-arm64.zip)。若提示待重启，完成重启后再检查状态。升级会保留 `/data/adb/wg-dns-guard/config.conf`。
3. 查看管理器的模块操作页，或在 WG Tunnel 中点按状态行。隧道启用时应显示有效接口、DNS 和非零 UID 区间。用名单内应用发起新查询并刷新计数，再核对名单外应用仍能访问网络。

### 隧道已连接但应用无法解析域名

先看运行状态。v1.0.0 在部分管理器解压后，`bin/wg-dnsproxyd` 可能丢失执行权限。v1.0.1 使用 `customize.sh` 在安装阶段明确设置权限，并在开机和手动启动时复核。启动失败会保留简短的原因，操作页只显示已核实的进程和状态。

以下是只读检查命令，需在设备的 Root 终端运行。

```sh
cd /data/adb/modules/wg_dns_guard
ls -l bin/wg-dnsproxyd
sh action.sh
```

正常安装后守护程序具有执行权限。管理器显示的版本号可能先于实际程序更新。若启动失败，先检查文件完整性、执行权限和模块策略。手动停用模块前请了解系统默认 DNS 可能重新接管查询。

## 分流与恢复

- 守护程序保存原生 `dnsproxyd` 套接字，按 `SO_PEERCRED` 提供的调用方 UID 匹配当前隧道规则。名单内的系统解析请求从隧道接口发往指定 DNS，其他请求交给原生解析服务。
- 默认每两秒检查一次隧道。读取 NAT 规则时会短暂等待锁。如接口、源地址和表号不变，默认最多沿用两轮已知 DNS，应用名单仍按本轮读取。超过两轮后，若已知名单仍在且 `FAIL_CLOSED=1`，名单内应用的解析请求会收到错误。没有活动隧道或没有名单时按系统路径处理。
- 进程启动后，状态文件含本次 PID。监督脚本用文件锁避免重复启动，平滑退出和进程崩溃时尝试还原系统解析套接字。移除策略路由时会检查本模块的接口和表号。
- 可在配置文件中指定 `WG_IFACE`、`UPSTREAM_DNS`、`POLL_SEC` 和 `DNS_TIMEOUT_MS`。配置样例见 [config.conf.example](module/config.conf.example)。`BLOCK_DOH_BYPASS` 仅覆盖指定端口和内置的常见公共 DNS 地址。应用自带的加密解析、没有对应 UID 规则的请求，以及防护进程未运行的时间段均存在覆盖限制。

## 适用边界

本版用 Android 16、HyperOS 3、KernelSU Next 验证。需要系统提供 `runcon` 和 `flock`，进程使用独立的 [SELinux 域](module/sepolicy.rule)。该域使用 permissive 模式，系统全局仍可保持 Enforcing。无法进入目标域时脚本会报错。未对 Magisk、所有 Android 版本、整机冷启动和长期待机作完整验证。

## 构建

需要 Python 3 和提供 `aarch64-linux-android31-clang` 的 Android NDK。在此目录运行下列命令。

```sh
export ANDROID_NDK_HOME=/path/to/android-ndk
python3 build.py
python3 -m unittest discover -s tests
```

产物位于 `dist/`，包括模块 ZIP 和 SHA-256 校验值。构建脚本只打包列出的模块文件，在 Windows 上也会写入 Unix 文件模式。
