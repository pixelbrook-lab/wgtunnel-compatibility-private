# WG Tunnel 5.2.2 兼容模式菜单整合与处理方式

本版基于 `fix6-arm64-monitor-health-low-overhead`，继续保持 Android `arm64-v8a` only。

## 兼容模式首页

默认只保留五个核心入口：

1. 兼容模式总开关
2. 兼容应用
3. 兼容处理方式
4. 权限与授权
5. 高级设置

无障碍和使用情况访问被合并到“权限与授权”弹窗；恢复延迟、内置系统特权服务和诊断移入“高级设置”。

## 兼容处理方式

### 自动兼容（推荐，内部仍使用 SMART_PAUSE 枚举）

- 兼容应用始终从 VPN 路由中排除；
- **只有真实前台兼容应用**可以暂停 VPN，后台进程、最近任务、缓存进程均不参与判断；
- 切到微信、浏览器等普通应用后按恢复策略重新启动 VPN；
- 兼容应用 A -> 兼容应用 B 视为同一兼容前台会话，不反复恢复/暂停；
- SystemUI / 权限 / 文档选择器等短暂系统界面使用短保护窗；
- AutoTunnel suppression 在 stopTunnel() 之前生效，并等待 VPN Network 消失，避免兼容应用启动过程中 VPN 被抢先重建；
- UsageStats fallback 仅接受真实 foreground/resume 事件，不再使用 lastTimeUsed 或运行进程推断。

### 仅排除应用流量

- VPN 不因兼容应用前后台切换而暂停；
- 兼容应用继续通过现有 `VpnService.Builder.addDisallowedApplication()` / include-list 过滤逻辑直连；
- 自动停止 Accessibility RICH 兼容探测、UsageStats polling 和系统 Activity Monitor；
- 因此该模式后台开销最低；
- 但如果目标应用主动枚举 Android 所有 Network，仍可能看到设备存在 VPN，这不是 Hook/伪造环境。

处理方式存储在 Preferences DataStore，不修改 Room 数据库版本，避免升级迁移风险。

## VPN 检测诊断

高级设置增加一次性“VPN 检测诊断”。只有用户点击时才运行，使用普通应用公开 API 检查：

- 当前 activeNetwork 是否是 VPN；
- 可枚举 Network 中有多少带 `TRANSPORT_VPN`；
- 当前网络 transport；
- 常见 VPN 风格网络接口名；
- DNS；
- HTTP Proxy。

该诊断不常驻、不轮询、不使用 Root/ADB，也不会 Hook 或注入目标应用。

## 系统特权菜单收敛

“内置系统特权服务”页面默认展示：

- 服务状态；
- 自动连接/恢复；
- 一键无线调试配对；
- 开机自动恢复；
- 后台保活守护；
- 离线持续运行；
- 电池优化入口。

手动配对、Root 启动、刷新、TCP 检测、恢复测试、无线调试手动入口统一折叠在“更多维护选项”中。

## 后台性能约束

本版没有新增：

- 定时器；
- 高频轮询；
- 常驻 mDNS 扫描；
- 新的常驻线程；
- 后台 VPN 诊断。

在“仅排除应用流量”模式下，兼容前台检测和系统 Activity Monitor 会主动停止，后台开销最低。自动兼容模式即使兼容应用进程留在后台，也不会因为进程存在而维持 VPN 暂停。

## 尚未伪装的能力

本版没有对第三方应用 Hook/注入，也没有伪造 `ConnectivityManager` 返回值。所谓“隔离兼容环境/Profile”尚未自动创建，因为 MIUI/HyperOS 对用户/Profile 管理差异较大，直接自动创建并迁移应用会显著增加回归风险。先通过“仅排除应用流量 + VPN 检测诊断”判断目标应用实际检测方式。
