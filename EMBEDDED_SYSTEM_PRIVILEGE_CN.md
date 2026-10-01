# WG Tunnel 内置系统特权服务

本版本不依赖另外安装 Shizuku 管理器应用。为了保持单 APK、减少重复造轮子，WG Tunnel 使用成熟的 `libadb-android` 作为本机 ADB 客户端，并继续复用项目已有的 `libsu` Root 能力。

## 启动顺序

1. 已获得 Root：直接使用 Root Shell。
2. 开启“离线持续运行”且本次开机已建立固定 ADB TCP：优先连接 `127.0.0.1:<端口>`。
3. Android 11+ 无线调试可用：通过 mDNS 自动发现并连接系统 adbd。
4. 第一次非 Root 使用且从未配对：用户只需在 Android“无线调试 → 使用配对码配对设备”中取得配对端口和 6 位配对码，并在 WG Tunnel 的“兼容模式 → 高级兼容模式”里完成一次配对。

ADB 密钥由 WG Tunnel 自己生成并保存在 AndroidKeyStore，因此不需要安装第二个管理器应用。

## 高级兼容

系统特权连接可用时，WG Tunnel 直接运行系统 `am monitor -s -c` 并处理 Activity starting/resuming 事件：

- 目标兼容应用 STARTING：走现有 Preemptive Candidate，尽早关闭 VPN。
- 目标兼容应用 RESUMING：补充 Preemptive 并确认系统级前台。
- 普通应用 RESUMING：用于确认离开兼容应用并恢复 VPN。

原有 Accessibility + UsageStats fallback 完整保留，因此内置特权服务不可用时不会让普通兼容模式失效。

## 开机、后台与离线

- `BOOT_COMPLETED` 时自动尝试 Root / 本机 ADB TCP / 无线调试恢复。
- 使用轻量 `START_STICKY` 前台守护，不做高频轮询。
- 自动恢复失败时发送中文通知，引导用户打开无线调试完成系统要求的步骤。
- “离线持续运行”是显式可选功能。启用后会请求 adbd 切换到固定 TCP 端口并本机重连，从而在同一次开机离开 Wi-Fi 后仍有恢复通道。

### 安全边界

非 Root 手机在“整机刚重启 + 系统无线调试/ADB 完全不可用”的情况下，普通 APK 无法合法凭空重新取得 shell UID。此时 WG Tunnel 会通知用户，而不是伪造所谓静默授权。

固定 ADB TCP 可能让 ADB 端口暴露给当前局域网，因此默认关闭，设置页会显示中文安全提示。

## 开源组件

- `libadb-android` 3.1.1：本机 ADB 配对、发现、连接和服务流，按其 Apache-2.0 / GPL-3.0-or-later 双许可证条款使用。
- `libsu`：项目原有 Root Shell 支持。

内部历史字段/枚举中仍保留少量 `Shizuku` 命名（例如数据库字段 `shizuku_compatibility_enabled`、Wi-Fi 检测枚举），仅用于兼容旧设置和避免数据库迁移；用户界面及运行时不再要求外部 Shizuku。
