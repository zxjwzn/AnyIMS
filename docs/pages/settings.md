# 设置与系统自检（Settings）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L1（一级主 Tab，Tab 3） |
| **文档路径** | `docs/pages/settings.md` |
| **入口来源** | 底部导航栏点击「设置」Tab |
| **目标子页面** | 1. [已记忆的 SIM 卡 (`SimProfilesActivity`)](settings/sim_profiles.md)<br/>2. [自动切换上网卡 (`AutoDataSimActivity`)](settings/auto_data_sim.md)<br/>3. [权限与特权环境向导 (`PermissionGuideBottomSheet`)](settings/permission_guide.md)<br/>4. [关于 AnyIMS 与架构保障 (`AboutBottomSheet`)](settings/about.md) |
| **对应代码类** | 页面：`io.github.anyims.ui.SettingsFragment`（`fragment_settings.xml`）<br/>健康度与摘要：`io.github.anyims.ui.model.UiActionGuard` (`evaluateEnvironmentHealth`)、`io.github.anyims.ui.model.SimProfileUiMapper` (`summarize`)、`io.github.anyims.ui.model.AutoDataSimUiMapper` (`summarizeForSettings`)、`io.github.anyims.engine.SimProfileManager`、`io.github.anyims.engine.AutoDataSimController` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|  设置                                             |  <- MaterialToolbar
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [绿勾/感叹] 环境正常                  [正常]  | |  <- Filled Health Card (整卡可点 -> 权限向导)
| |             特权与权限均已就绪                | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [SIM] 已记忆的 SIM 卡                     [>] | |  <- Clickable Row (row_sim_profiles) -> SimProfilesActivity
| |       已记忆 3 张（2 张使用中）               | |     (或: 已记忆 N 张 · 自动切卡已关闭 / 暂无已记忆 SIM 卡)
| | -------------------------------------------- | |
| | [↕]   自动切换上网卡                      [>] | |  <- Clickable Row (row_auto_data_sim) -> AutoDataSimActivity
| |       仅换卡时 · 中国移动                   | |     (或: 已关闭 / 始终覆盖 · 中国移动)
| | -------------------------------------------- | |
| | [图标] 开机自动开启                   (===O) | |  <- Outlined Card (整行可点切换)
| |        重启后自动恢复已开启的卡槽             | |
| | -------------------------------------------- | |
| | [图标] 关于 AnyIMS                        [>] | |  <- Clickable Row -> AboutBottomSheet
| |        v0.2.0                                | |
| +----------------------------------------------+ |
+--------------------------------------------------+
|    [ 总览 ]          [ 诊断 ]         [ 设置* ]   |  <- BottomNavigationView
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 环境健康卡片 | `MaterialCardView` | `card_system_health` | 始终可用（600ms 防抖） | 一行标题（`tv_health_title`）+ 一行副文案（`tv_health_subtitle`）+ 状态徽标（`chip_health_badge`）；点击打开 [PermissionGuideBottomSheet](settings/permission_guide.md) 查看全部 6 项明细与一键授权 |
| 「已记忆的 SIM 卡」入口行 | `LinearLayout` (`selectableItemBackground`) | `row_sim_profiles` / `tv_sim_profiles_subtitle` | 始终可用（600ms 防抖，最小高度 `60dp`） | 副文案实时展示已记忆卡数与状态（`已记忆 N 张（M 张使用中）` / `已记忆 N 张 · 自动切卡已关闭` / `暂无已记忆 SIM 卡`）；点击跳转 [SimProfilesActivity](settings/sim_profiles.md) 预览、备注、编辑或删除各张实体卡 / eSIM 的独立配置并控制全局「切卡自动切换配置」开关 |
| 「自动切换上网卡」入口行 | `LinearLayout` (`selectableItemBackground`) | `row_auto_data_sim` / `tv_auto_data_sim_subtitle` | 始终可用（600ms 防抖，最小高度 `60dp`） | 副文案精简单行展示（`已关闭` / `仅换卡时 · <当前上网卡>` / `始终覆盖 · <当前上网卡>`）；点击跳转 [AutoDataSimActivity](settings/auto_data_sim.md) 通过独立总开关控制启停、选择「仅换卡/切卡时」或「始终覆盖」并管理历史卡优先级 |
| 开机自动开启开关行 | `LinearLayout` + `MaterialSwitch` | `card_boot_restore_info` / `switch_boot_restore` | 始终可切换（默认开启，持久化至 DE 存储 `AnyImsConfigStore.isAutoRestoreOnBoot`） | 同时管控 `BootReceiver`（原生 `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED` + `service.sh` 开机 Root 触发 `ACTION_BOOT_RESTORE` 与 MIUI/HyperOS `MIUIOP(10008)` 自动放行）对 **VoWiFi 卡槽（`enabled`）** 与 **单卡「禁止搜索信号」（`disableCellularSearch`）** 两项状态的开机行为（`BootRestoreTracker` 相互独立追踪）：<br/>- 开启时：重启后优先重放已启用「禁止搜索信号」的卡槽（即使所有卡槽 VoWiFi 均关闭也会生效），再幂等恢复已开启的 VoWiFi 卡槽（避免蜂窝后断连触发 `EPS/IMSI DETACH` 影响运营商 HSS 下行路由），首轮未就绪卡槽（如 SIM PIN 锁或基带未就绪）留待解锁后重试（最多 6 次 × 3s）；<br/>- 关闭时：重启后保持原厂 IMS、清理旧的 `enabled` 与 `disableCellularSearch` 标记，并主动恢复逻辑基带与自动选网（`CellularSearchController.clearAndRestoreSlotForBoot`），防止厂商 RIL 缓存导致重启后卡槽仍无服务。<br/>另：卸载模块时由 `module/uninstall.sh` 在 `pm uninstall` 前广播 `ACTION_RESTORE_ALL_CELLULAR`（并等待 2 秒）确保恢复所有卡槽搜网 |
| 「关于 AnyIMS」入口行 | `LinearLayout` (`selectableItemBackground`) | `row_about_anyims` | 始终可用（600ms 防抖） | 显示当前版本号（`v0.2.0`），点击打开 [AboutBottomSheet](settings/about.md) |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **S-01** | 进入设置页实时自检 | 每次进入页面或从系统设置返回前台（`onResume`） | 自动重测全部 6 项环境健康指标，绿色/琥珀色/红色卡片即时同步，无需重启 App | 在 `onResume()` 重新查询 `ApplicationInfo` 特权标记、反射探测 Hidden API 状态、调用 `checkSelfPermission` 检测各项权限，经 `UiActionGuard.evaluateEnvironmentHealth(...)` 渲染 |
| **S-02** | **非特权安装状态** | 未通过 KernelSU / Magisk / APatch 模块安装，仅手动安装普通 APK | 自检卡片呈错误红底，标明「系统特权：未安装到 priv-app」，摘要提示「需刷入 AnyIMS Root 模块并重启」 | 检测 `applicationInfo.sourceDir` 与 `PRIVATE_FLAG_PRIVILEGED`（通过反射安全读取，若异常则结合 `MODIFY_PHONE_STATE` 授权情况判定，不崩溃） |
| **S-03** | **Hidden API 白名单探测异常** | 设备安全策略限制反射或 `anyims-sysconfig.xml` 未生效 | 自检卡片标明「Hidden API：受限」，提示检查 `/system_ext/etc/sysconfig/anyims-sysconfig.xml` | 通过尝试访问 `CarrierConfigManager.overrideConfig` 方法句柄安全探测（包裹 `Throwable`），绝不因 `NoSuchMethodError` / `SecurityException` 导致页面崩溃 |
| **S-04** | **用户在权限向导或系统设置授予权限后返回** | `PermissionGuideBottomSheet` 关闭或从系统 Settings 返回 | 自检卡片立刻从「警告/异常」刷新为「已就绪（全部通过）」 | 监听 `FragmentResultListener`（或 `onResume()`）触发 `refreshHealthSummary()` |
| **S-05** | **开机自动开启开关与恢复范围同步** | 读取 `AnyImsConfigStore.isAutoRestoreOnBoot(ctx)` 与 `load(ctx, 0/1).enabled` | `tv_boot_restore_status` 摘要按开关与已开启 VoWiFi 的卡槽显示：<br/>- 开关关闭：「重启后保持原厂状态，不自动接管」（重启时同时清理 VoWiFi `enabled` 与 `disableCellularSearch` 并恢复蜂窝搜网）<br/>- 开启且无 VoWiFi 卡槽启用：「重启后自动恢复已开启的卡槽」<br/>- 开启且有 VoWiFi 卡槽启用：「重启后自动开启：SIM 1」 / 「重启后自动开启：SIM 1、SIM 2」<br/>（注：`autoRestoreOnBoot` 同样控制各卡槽「禁止搜索信号」的开机自动恢复或关闭后清理恢复） | 在 `onStart()` 及 `VoWiFiSessionManager` 状态监听回调中同步刷新，Switch 更新走 `UiActionGuard.canProcessUserSwitchChange` 防回环；开机时 `BootReceiver` 通过 `BootRestoreTracker.planCombinedFor` 独立规划 VoWiFi 与单卡禁搜网两路恢复/清理 |
| **S-06** | **快速连点页面 / 弹窗入口** | 600ms 内连续点击「已记忆的 SIM 卡」、「权限向导」或「关于 AnyIMS」 | 仅打开单个目标页面或单个 `BottomSheet`，不重复启动或重叠弹窗 | `ClickDebouncer`（`settings_open_sim_profiles` / `settings_open_perm_guide` / `settings_open_about`）+ `findFragmentByTag(...) == null` |
| **S-07** | **屏幕旋转 / 深浅色切换 / 字体放大（无障碍大字）** | 系统字号调至最大或横屏显示 | 外层采用 `NestedScrollView`，内容可顺畅垂直滚动，不截断、不重叠；所有卡片文案自适应换行 | 避免固定像素高度写死文本行，长说明文本采用 `wrap_content` 并允许换行 |
| **S-08** | **Direct Boot 锁屏前打开（极端场景）** | 设备重启尚未首次解锁 | 页面读取 DE 加密存储配置与已记忆 SIM 卡档案不抛出 `IllegalStateException`，所有健康检查正常展示 | 严格通过 `AnyImsConfigStore` 与 `SimProfileStore` 访问 DE 存储，不触碰 CE 存储 |
| **S-09** | **卸载 Root 模块自动恢复所有卡槽蜂窝搜网** | 在 KernelSU / Magisk / APatch 卸载 AnyIMS 模块并重启 | 所有曾开启「禁止搜索信号」的卡槽自动恢复正常蜂窝搜网与自动选网，系统无残留配置或孤立模块数据 | `module/uninstall.sh` 在 `pm uninstall` 及清理 `/data/user_de/0/io.github.anyims` 前发送 `am broadcast --include-stopped-packages -n io.github.anyims/.poc.PocControlReceiver -a io.github.anyims.ACTION_RESTORE_ALL_CELLULAR` 并 `sleep 2`，由 `VoWiFiSessionManager.restoreAllCellularSearch` 清除所有卡槽 `disableCellularSearch` 并恢复基带 |
| **S-10** | **「已记忆的 SIM 卡」计数与自动切卡摘要实时同步** | 后台发生插拔卡、切换 eSIM，或从 `SimProfilesActivity` 修改/删除记录、关闭「切卡自动切换配置」后返回 | `tv_sim_profiles_subtitle` 实时更新为：<br/>- `totalCount == 0`：「暂无已记忆 SIM 卡」；<br/>- `!autoSwitchEnabled`：「已记忆 N 张 · 自动切卡已关闭」；<br/>- 其余：「已记忆 N 张（M 张使用中）」 | 在 `onStart()`/`onStop()` 对称注册与反注册 `SimProfileManager.addProfilesListener`，并在 `onResume()` 重新调用 `refreshSimProfilesSummary()` 经 `SimProfileUiMapper.summarize` 渲染 |
