# WG Tunnel 5.2.2 兼容与设置优化版

这是基于用户提供 WG Tunnel 5.2.2 源码的修改版本，保留上游许可与归属。[上游项目](https://github.com/zaneschepke/wgtunnel)；原始 README 见 [README_UPSTREAM.md](README_UPSTREAM.md)。

## 下载

进入本仓库 **Releases** 下载 `v5.2.2-compat-ui.1` 的 APK、完整源码包与 SHA256SUMS。仓库为 Private，访问与下载需要有权限的 GitHub 账号。

APK 是 **ARM64 Debug** 构建，包名 `com.zaneschepke.wireguardautotunnel.debug`，版本 `5.2.2/50202`，最低 Android 8（API 26），目标 API 37。使用调试签名，与官方正式版签名、包名不同；未发布正式 Release 签名 APK，也未运行 Release R8。

## 本轮修改

- 设置首页集中“应用与授权”；兼容模式在一页选择应用、处理方式及一键准备，手动恢复与诊断收进高级项。
- 支持无障碍辅助无线调试配对与逐项权限配置；首次系统授权及 OEM 限制仍可能需要用户操作。
- 新增兼容启动及桌面快捷方式：确认 VPN 网络及隧道接口消失后再打开目标；无法确认时拒绝启动。
- 其他应用权限管理明确选择目标与声明权限，执行后回读；不是通用 Shizuku 服务端授权。
- 保留 Root 事件识别；提供外部 Root 隐藏方案文档入口，没有内置隐藏模块。
- 修复自动连接、兼容暂停恢复、配对取消、日志解析与 Windows 原生构建问题。

详细操作与方案比较：[SETTINGS_AND_COMPATIBILITY_CN.md](SETTINGS_AND_COMPATIBILITY_CN.md)。代码分析：[REVIEW_AND_OPERATION_CN.md](REVIEW_AND_OPERATION_CN.md)。

## 验证边界

本地后台 Android Debug 构建成功；19 项项目单元测试与 40 项模拟 Android 依赖回归通过；APK v2 签名有效。原有相同 36 项回归在原包上为 16 通过、20 失败。

Lint **未通过**：251 项错误（199 缺失翻译、52 Compose 资源读取问题），另有 206 警告、1 提示；没有关闭检查或添加 baseline。新界面主要提供中文与英文，其他语言翻译尚未补齐。

没有手机／模拟器运行验收、真实配对／Binder／VPN 行为或耗电测试。小米 17 Pro Android 16 上的万达电影、银行、国家医保服务平台、中国联通、联通小号仍待真机确认；**不能宣称闪退已经解决**。普通图标启动的异步识别不能保证总早于应用代码执行。

## 构建

准备 JDK 21、Android SDK 37、NDK 28.2.13676358 与 CMake 3.22.1，配置本地 `local.properties` 或进程环境变量。Windows 原生 Go 构建辅助脚本位于 `tunnel/tools/libwg-go/build-windows.ps1`。执行：

```powershell
.\gradlew.bat :app:testStandaloneDebugUnitTest :app:assembleStandaloneDebug --no-daemon --max-workers=2
```

源目录已包含原生子模块的实际文件，不需要上传原始签名密钥。回归说明：[qa/README_CN.md](qa/README_CN.md)。

上游 GitHub Actions 配置原样保留，仓库自动 Actions 暂停，避免直接使用上游发布、夜间构建与通知配置；本次发布 APK 来源于已经验证的本地构建。
