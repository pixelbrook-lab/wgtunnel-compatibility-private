# WG Tunnel 内置无线调试配对修复说明（2026-08-19）

本次只修复内置 ADB / 无线调试配对相关问题，不修改 VPN、兼容模式状态机、AutoTunnel、Accessibility 前台判定或 Shizuku/系统特权监控语义。

## 实机日志确认的问题

日志 `wg_tunnel_logs_2026-08-19_13-21-19_5.2.2_standalone.zip` 中自动发现本身正常：

- `PAIR_DISCOVERY_FOUND host=192.168.0.60 port=33667`
- `PAIR_OVERLAY_SHOWN port=33667`

真正失败发生在 TLS/RSA 私钥操作：

- `android.security.KeyStoreException: Incompatible padding mode`
- `Could not find provider for algorithm: RSA/ECB/NoPadding`
- 随后 `PAIR_HOST_FAILED` / `PAIR_FAILED`

因此不是“手机不在同一网络”，也不是 mDNS 没找到端口，而是旧版内置 ADB 密钥只授权了签名用途，Conscrypt 在无线调试 TLS 握手时请求 `RSA/ECB/NoPadding` 私钥操作，被 AndroidKeyStore 拒绝。

## 修复

1. `EmbeddedAdbConnectionManager`
   - ADB RSA KeyStore 密钥增加 `PURPOSE_DECRYPT`。
   - 显式允许 `ENCRYPTION_PADDING_NONE` 与 `RSA_PKCS1`。
   - 增加 SHA-1 / SHA-384 digest 兼容范围。
   - 启动时主动测试 `RSA/ECB/NoPadding` 私钥能力。
   - 只在发现旧密钥确实不兼容时自动删除并重建，避免无条件破坏已工作的配对。

2. 无障碍配对输入浮层
   - 从屏幕底部移动到顶部，避免盖住 Android 自己的“与设备配对”底部弹窗。
   - “配对端口”和“6 位配对码”使用独立永久标签，不再让光标和提示文字重叠。
   - 自动弹出数字键盘。
   - 配对端口自动填充，但允许直接修改。

3. 配对端口保存
   - 自动发现到的端口会保存。
   - 用户手动修改端口后，点击“立即配对”即保存，即使本次配对失败也保留。
   - 下次配对会预填上次保存的端口。
   - “手动配对（备用）”始终可见，不再必须等自动发现失败才出现。

## 仍需实机验证

请在 Xiaomi/HyperOS 实机重新安装或覆盖安装后：

1. 打开 WG Tunnel → 兼容模式 → 高级兼容模式。
2. 点“一键无线调试配对”。
3. 系统无线调试页面点“使用配对码配对设备”。
4. 确认 WG Tunnel 输入框位于系统配对窗口上方。
5. 确认端口已自动填入，可编辑。
6. 输入 6 位码并点“立即配对”。
7. 日志应出现 `PAIR_SUCCEEDED`，且不再出现：
   - `Incompatible padding mode`
   - `RSA/ECB/NoPadding`
   - `PAIR_HOST_FAILED`（相同原因）
8. 配对后应自动连接为 ADB Shell UID 2000。
