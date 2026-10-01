# ARM64 专用版 Debug 检查记录

## 架构调整
- 仅支持 Android `arm64-v8a`。
- `app`、`tunnel`、`hevtunnel` 三个 Android/native 构建入口均限制为 arm64。
- 不再生成 ABI split；Standalone 仍输出原无 ABI 后缀 APK 文件名，保持应用内 GitHub 更新逻辑兼容。
- 不支持 armv7 / x86 / x86_64。

## 功能一致性核对
- 与 Fix6 瘦身版逐文件 SHA-256 对比：`app/src`、`tunnel/src`、`hevtunnel/src`、`networkmonitor/src`、`logcatter/src`、`pinger/src` 共 1082 个运行时源码/资源文件，修改 0、缺失 0。
- 本轮只修改 `app/build.gradle.kts`、`tunnel/build.gradle.kts`、`hevtunnel/build.gradle.kts` 和说明文档。
- Compatibility、内置 ADB/配对、离线 TCP 5555、Activity Monitor、Accessibility、VPN backend、AutoTunnel、设置 UI 均未修改。

## 静态 Debug
- 80 个 XML 全部可解析。
- TOML 可解析。
- 4 个 Gradle Kotlin DSL 文件做 Kotlin parser 级检查，未发现 `expecting / unexpected tokens / unclosed` 一类语法错误。
- 活跃 Gradle ABI 声明只剩 `arm64-v8a`。

## 实际 Debug 构建尝试
执行：

```bash
./gradlew :app:assembleStandaloneDebug --offline --stacktrace
```

当前机器未缓存 Gradle 9.6.1，Gradle Wrapper 在获取 `https://services.gradle.org/distributions/gradle-9.6.1-bin.zip` 时因 `UnknownHostException: services.gradle.org` 中止，因此没有进入 Android/Kotlin 编译阶段。

这属于构建环境网络/Gradle 分发缺失，不应表述为源码已编译通过。最终仍应在可访问 Gradle 或已缓存 Gradle 9.6.1 的 Android 构建环境执行 Debug，再执行 Release。
