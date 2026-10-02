# WG Tunnel — 设置、兼容模式与内置 Shizuku 服务

基于 WG Tunnel 5.2.2 的私有修改版。本轮新增内置 Shizuku 协议服务端和第三方授权管理，可通过既有 Root/无线 ADB 启动。提供 Debug 和普通 Release 两种构建，以及独立官方 API 客户端 Probe。

主要入口：设置 → 系统权限服务 → 内置 Shizuku 服务与应用授权。第三方应用自行请求授权；本软件负责显示申请、保存授权和撤销。

请阅读 [服务操作与边界](EMBEDDED_SHIZUKU_SERVER_CN.md)、[设置与兼容方案](SETTINGS_AND_COMPATIBILITY_CN.md)。本轮 Debug、普通版与源码见 [GitHub 预发布](https://github.com/q527584278-rgb/wgtunnel-compatibility-private/releases/tag/v5.2.2-shizuku-server.3)；此前 compat-ui.1 附件没有完整内置 Shizuku 服务端。

已完成部分 Android 16 USB 真机验收，结果见 [真机验证记录](DEVICE_VALIDATION_CN.md)。无线配对、重启恢复和全部第三方客户端尚未验收，万达电影后台退出/重启仍未解决。现代 Provider/Binder 客户端是主兼容目标。

源码保留上游 LICENSE 和第三方许可。签名密钥、ADB 私钥、个人数据不上传。

原项目说明见 [README_UPSTREAM.md](README_UPSTREAM.md)。
