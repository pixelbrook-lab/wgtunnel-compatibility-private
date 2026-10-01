# WG Tunnel 一键无线调试配对 Fix4

## 实机日志根因（2026-08-19 14:21）

配对端点发现和 TLS 连接都已经进入实际握手，但 AndroidKeyStore 私钥在 Conscrypt 客户端认证阶段失败：

- `KeyStoreException: Incompatible digest`
- `Could not find provider for algorithm: RSA/ECB/NoPadding`
- `PAIR_HOST_FAILED ... Failure in SSL library`

Fix2 只补齐了 NoPadding / DECRYPT 权限，但没有把 `KeyProperties.DIGEST_NONE` 授权给 ADB TLS 私钥。Android TLS 栈可能先计算摘要，再让私钥执行 raw RSA，因此该 key 必须允许 `DIGEST_NONE`。

## Fix4 修改

1. ADB AndroidKeyStore RSA key 增加 `KeyProperties.DIGEST_NONE`。
2. 旧 key 迁移检查不再只测试 `RSA/ECB/NoPadding` 初始化；同时读取 `KeyInfo` 验证：
   - `DIGEST_NONE`
   - `PURPOSE_DECRYPT`
   - `ENCRYPTION_PADDING_NONE`
3. 不兼容的旧 key 自动删除并重新生成；无需清 WG Tunnel 应用数据，但需要重新完成一次系统无线调试配对。
4. 自动读取系统配对码增强：配对会话期间扫描 `AccessibilityService.windows` 中的 `com.android.settings` 窗口，而不仅依赖 `rootInActiveWindow`。这样即使 WG Tunnel 的 Accessibility Overlay 成为活动窗口，仍可读取下面的 Android `AdbWirelessDialog`。
5. 仍保留顶部手动端口 + 6 位码输入框作为 OEM 无障碍节点不可读时的兜底。
6. 配对码永不写日志。

## 期望实机日志

正常自动读取路径：

```
PAIR_SHEET_CAPTURE_STARTED
PAIR_DISCOVERY_FOUND ...
PAIR_SHEET_CAPTURED host=... port=... codeDigits=6
PAIR_AUTO_SUBMIT host=... port=...
PAIR_ATTEMPT_START ...
PAIR_SUCCEEDED ...
```

如果系统页面仍不可被无障碍读取，会看到：

```
PAIR_OVERLAY_SHOWN ...
PAIR_ATTEMPT_START ...
PAIR_SUCCEEDED ...
```

不应再出现：

```
KeyStoreException: Incompatible digest
Could not find provider for algorithm: RSA/ECB/NoPadding
```
