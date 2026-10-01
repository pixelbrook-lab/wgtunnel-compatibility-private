# 验证范围

`run_regression.py` 编译实际生产 Kotlin 文件，用显式 Android／协调器模拟依赖验证状态、取消、配对、路由及启动拒绝行为；不是 Android 真机测试。

运行需要 Kotlin 编译器、与编译器自带 coroutines-core 兼容的 coroutines-test，以及 Java。示例：

```
python qa/run_regression.py --kotlin-home <kotlinc目录> --coroutines-test <coroutines-test.jar> --java <java.exe> --output <结果目录>
```

修改版共 40 项。`--baseline-archive <原ZIP>` 对比原有相同 36 项；原包没有新兼容启动 API，所以仅在修改版验证新增 4 项启动拒绝用例，不将不存在的 API 编译失败混作旧逻辑失败。原版结果为 16 通过、20 失败。

Android 项目测试：`:app:testStandaloneDebugUnitTest`，19 项（17 项新兼容工作流测试、1 项共享加密测试、1 项原示例测试）。构建：`:app:assembleStandaloneDebug`。Lint：`:app:lintStandaloneDebug`。

调试 APK 的系统配对、无障碍节点、Shizuku Binder、真实 VPN 网络与接口、OEM 权限限制、目标应用闪退及耗电均需要真机验证。签名检查或测试通过不证明这些行为已经在小米设备验收。
