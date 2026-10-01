# APK 体积优化（Android arm64 专用）

本源码只支持 Android `arm64-v8a`。运行时功能与 Fix6 保持一致。

## 构建产物

不再生成 armv7 / x86 / x86_64 / universal 多 ABI 包。`app`、`tunnel`、`hevtunnel` 均通过 `ndk.abiFilters` 固定为 `arm64-v8a`。

为了保持应用内 GitHub 更新逻辑完全兼容，Standalone APK 继续使用原来的无 ABI 后缀文件名，例如：

```text
wgtunnel-standalone-v5.2.2.apk
```

APK 内实际只包含 arm64 native libraries。

Debug：

```bash
./gradlew :app:assembleStandaloneDebug
```

Release：

```bash
./gradlew clean :app:assembleStandaloneRelease
```

## 功能保持

VPN、WireGuard/AmneziaWG、HEV、AutoTunnel、内置 ADB、无线调试配对、离线 TCP 5555、Activity Monitor、Accessibility、Compatibility Candidate/Confirmed/Timeout/Rollback/Retry、设置 UI 均不改变。
