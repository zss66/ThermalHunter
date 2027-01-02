# 热源猎手 ThermalHunter

一个 Android 工具，用来找出让手机发热、耗电的元凶。推荐 root（KernelSU）+ LSPosed 模块；没有 root 时也可以通过 **Shizuku（无线调试 / ADB）** 以 shell 权限运行基础功能。首个适配机型为 **iQOO Z10 Turbo+（天玑，GKI 6.6 内核）**，其他联发科 / 高通机型理论上也能用。

## 功能

| 模块 | 说明 |
|---|---|
| 顶部概览 | SoC / 机身 / 电池温度；放电功耗（电流 × 电压）；各 CPU 簇频率与限频；GPU 负载与频率（联发科 GED / Mali devfreq / 高通 Adreno） |
| 热源排行 | 按应用聚合进程；native 进程、内核线程按 CPU 排序（单核 %，15 秒平均），并按 CPU 占比估算功耗；标记后台高负载、缓存进程仍在跑、唤醒锁、频繁闹钟等异常 |
| KSU 模块 | 扫描 `/data/adb/modules`，通过 exe、cmdline、工作目录、覆盖的系统文件和父进程链把进程归属到模块；识别**替换温控配置、修改调度/频率、常驻循环脚本、持有内核唤醒锁、Zygisk 注入**的模块 |
| LSP 模块 | 读取 LSPosed 的 `modules_config.db`：每个模块的作用域、运行中的作用域应用数、作用域 CPU、是否注入系统框架、作用域内有哪些异常应用 |
| 耗电统计 | 读取系统 batterystats（自上次充满电以来的累计数据）：已耗电、亮屏 / 熄屏每小时掉电、熄屏深睡占比；每个应用的估算 mAh、前台时长、后台持锁、唤醒闹钟、CPU 时间、定位；内核唤醒来源与唤醒锁；按规则标出**长期后台耗电**的异常应用。Shizuku 模式也可用 |
| 后台耗电监测 | （root）约每小时用不唤醒设备的闹钟检查一次 batterystats，发现严重异常（后台长时间持锁、频繁唤醒、待机掉电过快等）时发通知，同一充电周期同一项只提醒一次；自动保存历史放电周期。可在设置中关闭 |
| 唤醒耗电 | 在 system_server 中 hook `PowerManagerService` / `AlarmManagerService`，统计每个应用的 PARTIAL 唤醒锁持有时长和唤醒型闹钟次数；同时显示内核 `/sys/class/wakeup` 唤醒源 |
| 一键清理 | 强行停止异常应用、杀死异常进程和模块进程；可在设置中开启"直接**禁用**异常的 KSU / LSP 模块" |
| 单项操作 | 应用：强行停止 / 停用（冻结）/ 重新启用；进程：杀死；KSU 模块：禁用 / 启用（优先 `ksud module disable`，失败则写 `disable` 标记文件）；LSP 模块：禁用 / 启用 |
| 悬浮窗 | 在任意界面上方实时显示温度、功耗和发热最高的 5 个进程 / 应用；可拖动，轻点展开 / 收起；通知栏常驻并可一键关闭，熄屏自动暂停采样 |
| 模块自动归因 | （root）用系统自带的 simpleperf 每 30 秒低频采样一次注入了模块且在占用 CPU 的进程（system_server、被作用的应用），解析模块 APK 的 dex 类名，按调用栈算出每个 LSPosed 模块实际消耗的 CPU，并据此判定异常；只在打开本应用界面时运行（只开悬浮窗时不运行），可在设置中关闭 |
| VPN 隐身 | 在 `system_server` 层对所选应用隐藏 VPN / 代理及 `LinkProperties` 网卡/路由痕迹（抹除 `NetworkCapabilities` 的 VPN 标志，隐藏默认代理、`HttpProxy` 与 `tun` 等接口/路由）。**只需在 App 中勾选一次即可生效，无需将金融/银行应用加入 LSPosed 作用域** |
| Root 隐身与体检 | （root）非注入式安全仪表盘（评分环 + 2×2 状态卡片）与诊断中心：在 `system_server` 内置敏感应用列表隐藏（Android 11+，按 LSPosed 真实启用状态自动避让 HMA-OSS）、**无障碍服务隐身**（在 `AccessibilityManagerService` 与 `SettingsProvider` 过滤 `hiddenPkgs` 中的无障碍服务如 GKD，同时保留非隐藏无障碍服务）、**ADB / 开发者选项隐身**（`adb_enabled` / `adb_wifi_enabled` / `development_settings_enabled`）；自动发现未受保护的金融与 RASP 应用（覆盖 Talsec freeRASP、DexProtector、VNPay RASP、Bangcle Risk、Promon、V-Key 等）并一键纳管同步至 VPN 隐身与 TrickyStore；执行 10 项实时体检并支持免冷重启一键修复（清理历史兼容修复挂载与残留、清理泄露的 LSPosed 作用域、在线 `resetprop -n`、开启 KSU `kernel_umount`/`selinux_hide`、检测 TrickyStore keybox 证书过期与失控守护进程堆叠并一键清理、检测 `keystore2` 崩溃导致的指纹/银行密钥库锁定并一键锁屏验密恢复等） |
| 配套 KSU 模块 | 内置纯 POSIX Shell、无注入的伴随模块 `thermalhunter_hide`（随 APK `assets/thermalhunter_hide.zip` 打包，支持 App 内 1 键安装并在线应用，CI 同时独立发布 `ThermalHunter-Hide-<version>.zip`）。提供安全 `resetprop -n`、开机自动清理历史兼容修复残留（`/data/local/tmp/thermalhunter_compat_enforce`）、非冲突 `ksu_susfs` 路径隐藏、TrickyStore 目标同步及开机卡死熔断保护 |
| 截图限制解除 | 在 `system_server` 层（`WindowState.isSecureLocked`）按名单解除所选应用的 `FLAG_SECURE` 截屏/录屏限制，无需向目标应用注入模块，其他应用安全标志不受影响 |
| 应用限制 | 对非保护名单内的第三方应用按应用限制后台活动（Android 后台策略），root 模式下支持不占用当前 VPN 的 IPv4 / IPv6 防火墙禁网 |
| 热重启 | 在设置与「Root 隐身与体检」底部提供热重启（执行前自动清理旧的 TrickyStore/AlwaysStrong 守护进程防止多次热重启堆叠，再优先调用 KernelSU 原生 `ksud soft-reboot`，回退 `setprop ctl.restart zygote`），数秒内重载 Zygote 与系统框架，使 LSPosed 作用域清理与 `system_server` 模块更新无需冷重启即可生效 |
| 刷新率 | （root/shell）读取屏幕支持的刷新率，一键锁定全局 min/peak，高刷对所有应用统一生效，不再被系统按应用限频 |

## 界面语言

设置 → 语言：跟随系统（默认）/ 简体中文 / 繁體中文 / English / 日本語 / 한국어 / Русский / Deutsch / Français。系统语言不在其中时显示英文。

文字在 `app/src/main/res/values*/strings.xml`（`values` 为英文）。root 端进程读不到 App 资源，它返回的提示用 `root/T.java` 写成文字令牌，由 App 端 `core/L.java` 按当前语言换成文字。

## 工作模式

设置 → 工作模式：**自动**（默认，优先 root，没有则用 Shizuku）/ 仅 root / 仅 Shizuku。

| 功能 | root 模式 | Shizuku 模式（shell 权限） |
|---|---|---|
| 温度、功耗、CPU/GPU 频率、进程排行 | ✅ | ✅ |
| 强行停止 / 停用（冻结）应用 | ✅ | ✅ |
| 杀死 native 进程 / 其他应用进程 | ✅ | ❌ |
| KSU 模块、LSP 模块扫描与禁用 | ✅ | ❌ |
| Root 隐身与体检、配套模块安装、应用禁网 | ✅ | ❌ |
| 应用唤醒锁 / 闹钟统计（LSPosed hook） | ✅ | ❌ |

Shizuku 模式用法：安装 [Shizuku](https://shizuku.rikka.app/)，在开发者选项中开启「无线调试」，在 Shizuku 中通过无线调试配对并启动服务；打开本应用后在弹窗中允许授权。手机重启后需要在 Shizuku 中重新启动服务。

## 架构

```
App 界面 (MainActivity / RootHideUi / AppPicker)  ──stdin/stdout 行协议──▶  常驻进程（su 或 Shizuku + app_process 运行本 APK 内的 RootMain）
   │                                                                          ├─ Scanner：/proc、温度、电池、cpufreq、GED、唤醒源
   │                                                                          ├─ KsuModules / LspModules：模块扫描、作用域读取与泄露清理
   │                                                                          ├─ RootHide：10 项实时体检、金融/RASP 自动发现、Keystore/TrickyStore 免重启恢复与 KSU 模块安装
   │                                                                          └─ Actions / AppLimits：kill / force-stop / disable / 后台与联网限制 / 热重启
   ▼
LSPosed（libxposed API 102 原生模块，作用域仅限：android 系统框架 + com.thermalhunter）── HookCore hook system_server
   ├─ 唤醒锁 / 闹钟统计 ──▶ /data/system/thermalhunter/stats.json
   └─ 无注入隐身（App 列表 / 无障碍服务 / ADB 调试状态 / VPN & LinkProperties / 截图解除）◀── roothide.json / vpnhide.json / screenshot.json（0600 system:system）

伴随 KSU 模块（thermalhunter_hide）── /data/adb/thermalhunter_hide
   └─ post-fs-data.sh（含防卡死熔断） / service.sh：安全 resetprop -n、历史兼容残留自动清理、SUSFS 路径隐藏、TrickyStore 同步
```

- 只有界面可见（或悬浮窗开启且亮屏）时才采样；没有订阅者 60 秒后后台进程自动退出。**本工具自身不会在后台持续耗电。**
- 隐身与框架级拦截**全部在 `system_server` 内完成**，绝不向银行、支付等受保护应用注入任何 LSPosed 或自定义 Zygisk `.so`；性能剖析（simpleperf）产物也从 `/data/local/tmp/` 迁至 `/data/system/thermalhunter/perf.{data,txt}`（`0700`），避免在全局临时目录遗留检测痕迹。
- 长时耗电统计直接读取系统自己记录的 batterystats，不需要本工具常驻；后台监测只是每小时（手机醒着时）读一次。
- 保护名单（`core/Protect.java`）：system_server、zygote、surfaceflinger、lmkd、ksud、lspd、系统界面、vivo 桌面与电源管理组件、root / LSPosed 管理器等。这些对象不允许杀死或停用，防止死机、重启或掉 root。

## 编译

需要 JDK 17 和 Android SDK（platform 35、build-tools 35）。

```bash
echo "sdk.dir=/你的/android-sdk" > local.properties
sh ksu-module/test_module.sh                           # 运行伴随 KSU 模块 POSIX shell 测试
./gradlew :app:testDebugUnitTest :app:assembleRelease  # 运行 JVM 单元测试并构建 Release APK 与 KSU 模块
# APK 产物（内嵌 assets/thermalhunter_hide.zip）：app/build/outputs/apk/release/app-release.apk
# 独立 KSU 模块产物：app/build/outputs/ksu/ThermalHunter-Hide-<version>.zip
```

## 使用

1. 安装 APK，在 KernelSU 管理器中**给「热源猎手」授予超级用户权限**。
2. 在 LSPosed 管理器中启用本模块，作用域**仅勾选「系统框架」和「热源猎手」**（切勿将银行、支付等受保护应用加入 LSPosed 作用域），然后重启（或使用 App 内「热重启」）。
3. 打开 App，在「工具」页进入**「Root 隐身与体检」**可安装配套 KSU 模块 `thermalhunter_hide`、执行 10 项体检与一键修复（含失控 TrickyStore 进程清理与指纹/银行 Keystore 免重启恢复）、一键纳管未受保护的金融/RASP 应用（并自动同步至 VPN 隐身与 TrickyStore）、配置敏感包隐藏；热源/耗电列表中红色项为异常，点击可查看详情并操作。

## 判定规则（`core/Analyzer.java`）

- 任意应用持续 CPU ≥35%；后台（adj≥200）≥10%；缓存进程（adj≥900）≥3%
- KSU 模块进程合计 ≥5%；其他 native 进程 ≥20%；内核线程 ≥30% 只提示（无法杀死）
- 后台应用持有唤醒锁 ≥50% 的时间，或唤醒闹钟 ≥6 次/分钟
- LSP 模块：自身后台进程 ≥8% 判为异常；作用域内有异常应用，或注入系统框架且 system_server CPU 偏高时，标记为**可疑**

## 注意事项

- **禁用 LSPosed 模块需要重启才能完全生效**：lspd 把配置缓存在内存中，本工具是直接修改数据库。
- 禁用 KSU 模块会立即杀死其进程，但它挂载的文件和 `system.prop` 修改要重启后才会撤销。
- 单个应用的功耗是**按 CPU 占比分摊**的估算值；充电时不显示功耗估算。
- iQOO Z10 Turbo+ 的温度传感器名称尚未在真机上确认。App 把名称含 `soc/cpu/mtktscpu/gpu/apu` 的当作 SoC 温度，含 `shell/skin/board/ap_ntc` 的当作机身温度。如果读数不对，把 `cat /sys/class/thermal/thermal_zone*/type` 的输出发给我，用来调整 `Analyzer.isSocZone`。

### 签名

release 包使用固定签名。本地编译时在项目根目录放一个 `keystore.properties`（已被 git 忽略）：

```properties
storeFile=/path/to/release.jks
storePassword=...
keyAlias=thermalhunter
keyPassword=...
```

没有这个文件时回退为 debug 签名。GitHub Actions 从仓库 Secrets 读取：`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`。
