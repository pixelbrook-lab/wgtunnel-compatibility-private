# WG Kernel Split-DNS Guard

专为 Android **内核态分应用 WireGuard**（如 WG Tunnel Kernel Stealth 模式）设计的轻量 Root 伴生模块，彻底消除外出 5G / 公共 Wi-Fi 下因 Android `netd` 绕过 UID 规则导致的 DNS 泄露与域名污染。

## 它解决什么痛点

在 Android 上以「内核态 + 分应用白名单」运行 WireGuard 时，常见方案只用 `iptables --uid-owner` 劫持 App 的 53 端口，但 Android 90% 以上的 App（包括 Telegram、X、ChatGPT、YouTube、Discord 及多数原生/Java 应用）并不是自己发 UDP 53 包，而是经 `/dev/socket/dnsproxyd` 交给系统进程 `netd`（`uid=0`）代发查询。

结果就是：手机一旦离开家庭 Wi-Fi，切到 5G 蜂窝或外部 Wi-Fi，**纳管海外 App 的域名解析会直接经 `netd` 明文发给运营商 DNS 或公共 Wi-Fi DNS**，既泄露访问记录，又直接遭遇国内 DNS 污染，导致连回家里或远端 WG 也打不开网页。

## 装完之后的直观变化

- **零泄露、零污染**：所有被 WireGuard 纳管的海外 App，其系统 DNS 解析（`getaddrinfo`、`gethostbyname`、`resnsend`）全部自动从 WireGuard 隧道网卡加密发往隧道指定的 DNS 服务器，且支持上游超时 Fail-Closed（绝不悄悄回退运营商 DNS）。
- **国内直连 App 零影响**：未纳入 WireGuard 分应用列表的国产、银行、系统 App 与 WireGuard 自身解析端点，100% 原样透传系统原生 `netd`，不绕路、不增加延迟、不产生死锁。
- **保持完全隐身与零炸机设计**：不创建 `VpnService`（无状态栏 VPN 钥匙图标、不触发 `TRANSPORT_VPN` 检测），不注入 `netd` 内存（免疫系统与 APEX 更新），进程停止或模块卸载瞬间原子还原原生 `/dev/socket/dnsproxyd`。
- **开箱自动联动，免维护**：每 2 秒自动感知内核 WireGuard 接口启停、路由表、隧道 DNS 与分应用 UID 列表变化；隧道活跃时同步补防纳管 App 绕道偷跑 DoT（853）、IPv6 53 与常见公共 DoH 裸 IP，隧道关闭即自动撤防。

## 适用环境与安装方式

- **系统与配套要求**：Android 12–17（64 位 `arm64-v8a`），已获取 KernelSU 或 Magisk Root，且使用内核态分应用 WireGuard（如 WG Tunnel Kernel Stealth 模式或同类原生 `wg` 分应用路由方案）。本模块为独立伴生模块，不修改也不依赖特定 WireGuard 客户端的包名或签名。
- **安装与覆盖升级**：下载 Release 中的免解压刷机包 `wg-dns-guard-v1.0.0-arm64.zip`，直接在 KernelSU / Magisk 管理器中刷入并重启即可生效（或通过模块 Action 按钮查看实时运行状态）。后续升级可直接覆盖刷入，`/data/adb/wg-dns-guard/config.conf` 自定义配置自动保留；禁用或卸载模块时会自动清理规则并瞬时还原系统原生 DNS 代理。
- **可选配置**：首次运行会在 `/data/adb/wg-dns-guard/config.conf` 生成默认配置（默认全部自动探测，无需手填），可按需指定 `WG_IFACE`、`UPSTREAM_DNS`、`FAIL_CLOSED`、`BLOCK_DOH_BYPASS` 等参数。

## 从源码编译

需要 Python 3 与 Android NDK（r25+，含 `aarch64-linux-android31-clang`）：

```bash
export ANDROID_NDK_HOME=/path/to/android-ndk
python3 build.py
```

编译产物位于 `dist/wg-dns-guard-v1.0.0-arm64.zip` 与 `dist/SHA256SUMS.txt`。

<details>
<summary>技术实现细节与 SELinux 边界说明</summary>

1. **原子接管与零间隙还原**：启动时先在仅 root 可访问的 `/dev/socket/.wgdns_priv/dnsproxyd_orig` 对原生 `/dev/socket/dnsproxyd` 建立硬链接（不修改原 inode 权限），再将新监听的 Unix Stream Socket（`0660 root:inet`、`u:object_r:dnsproxyd_socket:s0`）在同一 `tmpfs` 内原子 `rename()` 覆盖至 `/dev/socket/dnsproxyd`，跨所有 mount namespace 即刻生效且不重启 `netd`；退出或看门狗捕获异常退出时原子切回原生 socket。
2. **内核认证 UID 分流**：对每个连接调用 `getsockopt(SO_PEERCRED)` 获取内核认证的 `caller_uid`。仅当活跃内核 WG 路由表包含该 UID 时截获 `getaddrinfo` / `gethostbyname` / `resnsend`（对无 IPv6 路由的隧道直接屏蔽 `AAAA`，拦截 `gethostbyaddr` 防 PTR 泄露），并使用 `SO_BINDTODEVICE(<wg_iface>)` + 绑定隧道源 IP 直发 `<upstream_dns>:53`（UDP 遇 `TC=1` 自动回退 TCP 53）。其余 UID 零解析双向 `poll` 透传原 `netd`。
3. **SELinux 最小权限策略**：整机维持 `SELinux Enforcing`，通过 `sepolicy.rule` 定义独立进程域 `wg_dnsguard_t`，仅放行 `domain -> wg_dnsguard_t:unix_stream_socket { connectto read write getattr getopt setopt shutdown }`，不向任何普通 App 暴露 `su`/`ksu` 域权限。
4. **防绕过补防链**：隧道激活期间动态加载 `WG_DNSGUARD`（IPv4）与 `WG_DNSGUARD6`（IPv6）独立链，仅对纳管 UID 封堵 TCP/UDP 853、IPv6 53 及常见公共 DoH/HttpDNS 裸 IP 443，隧道停止即自动清空。

</details>
