# 概览主页（Home）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L1（一级主 Tab，默认首屏 Tab 1） |
| **文档路径** | `docs/pages/home.md` |
| **入口来源** | 启动桌面图标 -> `MainActivity` 默认展示；或从底部导航栏点击「总览」Tab |
| **目标子页面** | 1. [网络环境与路由决策详情 (`NetworkDetailBottomSheet`)](home/network_detail.md)<br/>2. [卡槽详情与传输策略 (`SlotDetailActivity`)](home/slot_detail.md)<br/>3. [已记忆的 SIM 卡 (`SimProfilesActivity`)](settings/sim_profiles.md)<br/>4. [通话中防误触二次确认 (`ActiveCallGuardDialogFragment`)](home/slot_detail/active_call_guard_dialog.md)<br/>5. 禁止搜网二次确认弹窗（`MaterialAlertDialog`，默认数据卡 / 最后一张蜂窝卡）<br/>6. [权限与特权环境向导 (`PermissionGuideBottomSheet`)](settings/permission_guide.md) |
| **对应代码类** | 宿主：`io.github.anyims.ui.MainActivity`（`activity_main.xml`、`menu_home_toolbar.xml`）<br/>页面：`io.github.anyims.ui.HomeFragment`（`fragment_home.xml` + `item_sim_slot_card.xml`）、`io.github.anyims.ui.CellularBlockUiHelper`<br/>状态映射与切卡同步：`io.github.anyims.ui.model.UiStateMapper`、`io.github.anyims.ui.model.UiActionGuard`、`io.github.anyims.engine.CellularSearchPolicy`、`io.github.anyims.engine.SimProfileManager` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|  AnyIMS                          [卡记录] [刷新] |  <- MaterialToolbar (总览 Tab 显示卡记录 + 刷新)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [!] 环境/权限提醒横幅 (仅异常或待授权时显示)   | |  <- Filled Warning/Error Card
| |     缺少 1 项权限 · 缺少麦克风权限    [授权]  | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [Wi-Fi 图标] Wi-Fi 已就绪                 [>] | |  <- Outlined MaterialCardView
| |              wlan0 · 蜂窝可用                 | |     (整卡可点 -> NetworkDetailSheet)
| | [VPN] [TPROXY 已放行/未放行 / Root TUN] [飞行模式] (条件显示) | |  <- ChipGroup (默认 GONE)
| +----------------------------------------------+ |
|                                                  |
| SIM 卡                                           |  <- Section Title
| +----------------------------------------------+ |
| | [SIM 1] SIM 1 · Vodafone UK  [模拟] [已注册·Wi-Fi] | |  <- Header (点击头部/配置 -> SlotDetailActivity)
| |         234/15 · Sub 5          +447700900123 | |  <- Meta 行：MCC/MNC·SubId + 右侧等宽号码
| | ▓▓▓▓▓ (线性进度条：仅连接/注册中可见)          | |  <- LinearProgressIndicator
| | [!] 通话中挂起切网 / 一句话错误提示 (条件显示) | |  <- Conditional Banner
| | -------------------------------------------- | |  <- MaterialDivider
| | 开启 VoWiFi                          (===O)  | |  <- 同级一级开关 1 (row_slot_vowifi)
| | 禁止搜索信号                         (===O)  | |  <- 同级一级开关 2 (row_slot_cellular_block)
| | 已停用基带搜网          (仅生效/切换/异常可见) | |  <- tv_slot_cellular_block_status
| | [   重连   ]                     [   配置   ] | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [SIM 2] SIM 2 · 中国移动           [ 原厂模式 ] | |  <- Outlined Card (Slot 1)
| |         460/02 · Sub 2          +86150xxxxxxx | |
| | -------------------------------------------- | |
| | 开启 VoWiFi                          (O===)  | |
| | 禁止搜索信号                         (O===)  | |
| | [   重连(禁用)   ]               [   配置   ] | |
| +----------------------------------------------+ |
+--------------------------------------------------+
|    [ 总览* ]          [ 诊断 ]         [ 设置 ]   |  <- BottomNavigationView
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部「已记忆的 SIM 卡」快捷按钮 | `MaterialToolbar` Action Item | `action_sim_profiles` | 仅在总览 Tab 可见，始终可用（600ms 防抖） | 快捷打开 [SimProfilesActivity](settings/sim_profiles.md) 预览、备注与管理全部已记忆的实体卡 / eSIM 配置 |
| 顶部刷新状态按钮 | `MaterialToolbar` Action Item | `action_refresh_status` | 仅在总览 Tab 可见，始终可用（600ms 防抖） | 后台依次执行 `SimProfileManager.syncActiveSlotsNow(appCtx, "home_refresh")` 与 `NetworkEnvironmentMonitor.refreshNow()`（含重新探测 TPROXY/Root TUN），刷新双卡状态、卡备注名与权限健康度，弹出短 `Snackbar`「已刷新」 |
| 环境/权限告警横幅 | `MaterialCardView` | `card_env_alert` | 仅当 `EnvironmentHealth` 非 `OK` 时 `VISIBLE`，否则 `GONE` | 点击卡片或右侧操作按钮：若仅缺 `RECORD_AUDIO` / `READ_PHONE_STATE` 且未永久拒绝，直接发起运行时权限请求；若缺特权或已被永久拒绝，打开 `PermissionGuideBottomSheet` |
| 告警横幅操作按钮 | `MaterialButton` (Text) | `btn_env_alert_action` | 同告警横幅 | 文案按状态显示「授权」或「去处理」 |
| 网络概览卡片 | `MaterialCardView` | `card_network_summary` | 始终可用（600ms 防抖） | 展示 1 行标题（`tv_net_headline`）+ 1 行精简副文案（`tv_net_subline`）+ 仅在激活时显示的环境标签（`chip_net_vpn`、`chip_net_tproxy`、`chip_net_airplane`）；点击打开 [NetworkDetailBottomSheet](home/network_detail.md) |
| 卡槽头部 /「配置」按钮 | `LinearLayout` / `MaterialButton` (Tonal) | `layout_slot_header` / `btn_slot_details` | 始终可用（600ms 防抖） | 跳转 [SlotDetailActivity](home/slot_detail.md)，传入 `EXTRA_SLOT_ID = slotId`（点击两行开关区域直接切换开关，不误触发跳转；IMS IP / P-CSCF 及进阶传输选项收归二级详情页） |
| 卡槽「开启 VoWiFi」同级开关（Slot 0 / 1） | `LinearLayout` + `MaterialSwitch` | `row_slot_vowifi` / `switch_slot_enable`（`android:saveEnabled="false"`） | 当该卡槽存在有效 SIM 卡 **或** `st.enabled == true` 时可用；无 SIM 且未开启时禁用；非特权安装时点击给出拦截提示并回弹 | 点击整行或开关触发：开启调用 `VoWiFiSessionManager.enableSlotDetailed(appCtx, slotId)` 并按 4 类 `EnableSlotStatus` 结果反馈；关闭先检查 `activeCalls > 0`，有通话弹 `ActiveCallGuardDialogFragment`，确认后调用 `disableSlot` |
| 卡槽「禁止搜索信号」同级开关（Slot 0 / 1） | `LinearLayout` + `MaterialSwitch` + `TextView` | `row_slot_cellular_block` / `switch_slot_cellular_block`（`android:saveEnabled="false"`）+ `tv_slot_cellular_block_status` | **与 VoWiFi 开关完全独立**；存在有效 SIM 卡 **或** `disableCellularSearch` / `desiredDisabled == true`（热拔卡仍允许关闭）且非 `APPLYING` 时可用；执行中临时禁用 | 由 `CellularBlockUiHelper` 统一驱动（全应用唯一交互入口，详情页不再重复开关）：600ms 防抖；开启前评估通话中拦截、默认数据卡或最后一张蜂窝卡二次确认弹窗（取消/关闭自动回弹）；后台执行 `VoWiFiSessionManager.setCellularSearchDisabled`（单卡走 `MODEM_DISABLE` <1s，全卡均禁走 `RADIO_POWER_OFF` <1s，异常 HAL 回退 `"00101"`），并在 `tv_slot_cellular_block_status` 显示精简单行状态（`ACTIVE_NORMAL` 隐藏） |
| 卡槽「重连」按钮 | `MaterialButton` (Outlined) | `btn_slot_reconnect` | 仅当 `st.enabled == true` 且存在 SIM 卡（或模拟模式）时可用；原厂停用态禁用 | 若 `activeCalls > 0`，弹出 `ActiveCallGuardDialogFragment`；否则调用 `VoWiFiSessionManager.reconnectSlot(ctx, slotId)` 并弹出 `Snackbar`「正在重连 SIM N…」 |
| 底部导航栏 | `BottomNavigationView` | `bottom_navigation` | 始终可用 | 切换「总览」/「诊断」/「设置」；重复点击当前 Tab 时平滑滚动至顶部 |

### 3.1 「禁止搜索信号」7 种状态与首页单行文案映射（`CellularBlockState`）

首页卡片内 `tv_slot_cellular_block_status`（二级详情页顶部遥测 `tv_detail_meta` 在 `isActivelyBlocked` 时同步只读追加 `已禁搜网`）严格按 `CellularBlockState` 映射如下：

| `CellularBlockState` | 开关勾选 / 可用态 | `tv_slot_cellular_block_status` 显隐与文案 | 后端含义与状态说明 |
| :--- | :--- | :--- | :--- |
| `ACTIVE_NORMAL` | `desiredDisabled` / 正常可用 | **`GONE`（隐藏）** | 该卡槽正常搜网与驻网，保持首屏紧凑清爽 |
| `APPLYING` | `desiredDisabled` / **临时禁用** | `正在切换基带状态…` | 正在串行执行逻辑基带停用、全卡射频关闭、回退或恢复指令，防止重复触发 |
| `BLOCKED_MODEM` | `true` / 正常可用 | `已停用基带搜网` | 单卡主路径 `MODEM_DISABLE`（`enableModemForSlot(slotId, false)`）生效，`<1s` 完成、零搜网且保留 USIM/ISIM AKA、VoWiFi/Cross-SIM 及另一卡槽驻网 |
| `BLOCKED_RADIO_OFF` | `true` / 正常可用 | `已关闭全部蜂窝射频` | 全卡均禁（双卡均禁或单卡机）快速路径 `RADIO_POWER_OFF`（所有有效订阅同步执行 `requestRadioPowerOffForReason(USER)`）生效，`<1s` 完成、零乒乓、零「所选网络不可用」通知、保留 Wi-Fi / 蓝牙 / SIM AKA 与 VoWiFi；解禁任一卡槽时自动先启用目标卡并锁死其余禁搜网槽位再恢复射频 |
| `BLOCKED_PLMN` | `true` / 正常可用 | `已锁死无服务（回退）` | 仅在极少数异常 HAL 主路径与 `RADIO_POWER_OFF` 均不可用时触发 `MANUAL_PLMN_00101`（手动锁死 `"00101"`），恢复时切回自动选网 |
| `PENDING_CALL_IDLE` | `desiredDisabled` / 正常可用 | `通话结束后自动生效` | 后台调和检测到当前存在活跃通话，待挂断后由监听自动执行 |
| `UNSUPPORTED` | `false` / 正常可用 | `当前设备不支持` | 三级路径均失败；用户主动开启失败时自动回滚 `disableCellularSearch = false` 并弹出含错误原因的 `Snackbar` |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **H-01** | 开启某卡槽 VoWiFi | 卡槽有 SIM、环境健康（具备特权）、当前 `DISABLED` | 开关变为开启；有可用 Wi-Fi/副卡流量时徽章依次切换为「连接中…」→「注册中…」→「已注册 · Wi-Fi/副卡流量」（连接期间线性进度条可见，成功后显示关联号码，IMS IP / P-CSCF 在二级详情页展示）；无可用 VoWiFi 网络时进入「待机 · 原厂网络」并提示联网后自动切换 | 走 `ClickDebouncer("toggle_slot_$slotId")`；在 `UiExecutors.actionExecutor` 后台线程调用 `VoWiFiSessionManager.enableSlotDetailed(appCtx, slotId)`（含 ePDG 预检、按需接管及持久化待机唤醒注册），通过 `statusListener` 回主线程刷新卡片 |
| **H-02** | 关闭某卡槽 VoWiFi（无通话） | 当前 `enabled == true` 且 `activeCalls == 0` | 开关变为关闭；进度条隐藏；徽章变为「原厂模式」；`Snackbar` 提示「已关闭 SIM N VoWiFi」 | 后台调用 `VoWiFiSessionManager.disableSlot(appCtx, slotId)`；取消该卡槽所有 `DozeKeepaliveManager` 闹钟、同步待机唤醒回调、清理 `CarrierConfig` 覆盖并释放隧道 |
| **H-03** | **通话中误触关闭开关或点击重连** | `statusSnapshot.activeCalls > 0` | 立即回弹开关为开启态（防止视觉误导），弹出 [ActiveCallGuardDialogFragment](home/slot_detail/active_call_guard_dialog.md)，明确提示「SIM N 当前有 X 路通话，关闭/重连会直接挂断。」 | 校验 `UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, DISABLE / RECONNECT)`；仅当用户在确认弹窗点击「继续」时才调用 `disableSlot` / `reconnectSlot` |
| **H-04** | **编程刷新或视图恢复触发 Switch 死循环** | 后端 `statusListener` 推送状态变更、广播改变配置或 `View.restoreHierarchyState()` | 卡片状态平滑同步，无多余闪烁、无重复日志、无重复触发 `enableSlotDetailed`/`disableSlot` | 刷新前使用 `isBindingSlotUi = true` 护栏并先 `setOnCheckedChangeListener(null)` 再设 `isChecked` 后重绑，且回调入口校验 `UiActionGuard.canProcessUserSwitchChange(isBindingSlotUi, lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))` |
| **H-05** | **快速连续狂点开关 / 重连 / 卡片** | 600ms 内连续点击 2 次以上 | 多余点击被静默忽略，不重复弹出多个 Sheet/Dialog，不产生竞态重连风暴 | `ClickDebouncer(600L)` 按 action key 拦截；开启 Dialog/BottomSheet 前经 `FragmentManager.showUnique(tag)` 防重 |
| **H-06** | **卡槽无 SIM 卡或运行中热拔卡** | `SubscriptionManager` 返回该卡槽无 `SubscriptionInfo` | 若原本 `enabled == false`：显示「SIM N · 未插卡」，徽章「未插卡」，开关与重连按钮均禁用；若原本 `enabled == true`（热拔卡）：**仍允许用户拨动开关关闭 VoWiFi**，但禁止重新开启 | `canToggle = simInfo.isPresent || snapshot.enabled`；`canReconnect = snapshot.enabled && (simInfo.isPresent || snapshot.mockLoopbackMode)`；`NetworkEnvironmentMonitor` 监听 `OnSubscriptionsChangedListener` 实时推送订阅变更 |
| **H-07** | **非特权安装（直接 `adb install` 普通应用，未刷入 Root 模块）** | `EnvironmentHealth.isPrivilegedApp == false` 或缺 `MODIFY_PHONE_STATE` / `READ_PRIVILEGED_PHONE_STATE` | 顶部常驻红色错误横幅「特权未就绪（缺 N 项）」；点击开启开关回弹并弹引导 `Snackbar`（「未获取系统特权，请通过 Root 模块安装」+「去处理」打开 `PermissionGuideBottomSheet`） | `UiEnvironmentChecker.inspect` 调用 `evaluateEnvironmentHealth` 检测 `isPrivilegedApp` 与特权权限；若 `enableSlotDetailed` 返回 `FAILED_PRIVILEGE_OR_SIM`，提示检查 Root 模块 |
| **H-08** | **缺少 `RECORD_AUDIO` / `READ_PHONE_STATE` 权限（含首次拒绝与永久拒绝）** | `overallSeverity == HealthSeverity.WARNING` | 顶部展示琥珀色警告横幅（如「缺少 1 项权限 · 缺少麦克风权限」）；允许开启 VoWiFi（短信仍可工作）；永久拒绝时按钮切换为「去处理」并打开 `PermissionGuideBottomSheet` | `MainActivity` 使用 `ActivityResultContracts.RequestMultiplePermissions` 申请；结合 `PermissionPromptPrefs`（DE 存储）与 `shouldShowRequestPermissionRationale` 识别永久拒绝 |
| **H-09** | **网络异常态：飞行模式、Captive Portal、无网络、VPN / TPROXY 透明代理** | 实时 `NetworkSnapshot` 变化（含 `TproxyDetector` 异步探测） | 网络卡片仅在激活时显示对应徽标：<br/>- 飞行模式+Wi-Fi 开：标题「Wi-Fi 已就绪（飞行模式）」+「飞行模式」标签；<br/>- Captive Portal：标题「Wi-Fi 需网页登录」或「Wi-Fi 需登录 · 可用蜂窝」；<br/>- 无任何可用网络：标题「无网络连接」；<br/>- 系统 VPN 开启：蓝色「VPN」标签；<br/>- 检测到透明代理：蓝色「TPROXY 已放行」、琥珀色「TPROXY 未放行」或「Root TUN」标签，DNS/超时提示按放行态给出针对性建议 | 订阅 `NetworkEnvironmentMonitor` 快照经 `UiStateMapper.mapNetwork` 渲染；Root 模块 `service.sh` 经 `ip monitor rule link` 写入 DE `tproxy_probe.txt`，App 经 `FileObserver` 零 `su` 解析 |
| **H-10** | **通话中发生网络变化或 ePDG SA 密钥重协商（延迟切换）** | `st.pendingHandoff == true`（网络变更或通话中收到 `CREATE_CHILD_SA` 触发 `pendingRekeyReconnect`） | 卡片展示琥珀色提示条「通话中，挂断后自动切网」 | `UiStateMapper` 读取 `SlotStatusSnapshot.pendingHandoff`；`VoWiFiSlotController.onActiveCallCountChanged(0)` 在挂断后自动执行延迟的 SA 无感重连或网络切换，避免用户误点重连掉线 |
| **H-11** | **ePDG / SIP 连接失败进入退避重试** | `engineState == RECONNECTING_BACKOFF` 且 `lastError` 非空 | 徽章呈红色「重试中」，进度条显示，错误条展示 `UiStateMapper.resolveErrorRecoveryTip` 映射的中文排查建议（感知 TPROXY 放行状态） | 首页仅展示精简可读提示，原始错误摘要与完整日志分别在详情页和诊断页查看 |
| **H-12** | **ImsService 尚未被系统绑定** | `st.enabled == true`、`!st.isStandbyOnStockIms` 且 `st.boundToImsService == false` | 徽章显示琥珀色「等待接管」，提示条显示「等待系统接管服务，请确认 Root 模块已生效」，不伪报已注册 | 忠实呈现 `st.boundToImsService`，与按需原厂待机（`待机 · 原厂网络`）清晰区分 |
| **H-13** | **屏幕旋转 / 深浅色切换 / 后台切回前台** | `Configuration` 变化或 `onStop` -> `onStart` | 当前 Tab 保持在「总览」，无重复弹窗、无崩溃；切回前台后立刻拉取最新引擎状态、权限状态与网络快照 | `onStart()` 注册监听器并全量刷新，`onStop()` 反注册；`onDestroyView()` 置空 `_binding`；`MainActivity` 通过 `savedInstanceState` 恢复选中 Tab |
| **H-14** | **Mock 回环测试模式开启提示** | `st.mockLoopbackMode == true` | 卡槽芯片明确叠加「模拟」徽标（注册态显示「已模拟」），提示当前未建立真实 ePDG/SIP 连接 | 避免用户开启模拟模式后忘记关闭，误以为真实网络已通 |
| **H-15** | **开启不支持 VoWiFi 的运营商卡（如国内无公网 ePDG 运营商）** | 未手填 ePDG 且非模拟模式；预检或运行时在已验证网络上确认 `epdg.epc.mncXXX.mccXXX.pub.3gppnetwork.org` 返回 `NXDOMAIN`（同时对照域名 `dns.alidns.com` / `one.one.one.one` 解析正常） | 预检拦截时开关立即回弹、绝不触碰原厂 `CarrierConfig` 并提供「配置」快捷跳转；若离线开启后联网发现不支持，引擎自动关闭卡槽并恢复原厂 IMS，提示「该运营商不支持 VoWiFi（未找到 ePDG），已自动恢复原厂模式；如需手动指定请点「配置」」 | `CarrierEpdgSupportChecker` 结合公网对照域名防误判（2.5s 超时保护）；手填自定义 ePDG 时跳过拦截 |
| **H-16** | **无可用 VoWiFi 网络时按需释放原厂 IMS（待机 · 原厂网络）与自动唤醒** | 卡槽已开启，但当前无 Wi-Fi 且不可借副卡流量（或离开 Wi-Fi 超过 3 秒宽限期且无通话） | 徽章显示平静蓝「待机 · 原厂网络」，明确提示原因（如「无 Wi-Fi 且当前用本卡流量，暂用原厂网络」）；手机原厂 VoLTE/VoNR 恢复可用，连回 Wi-Fi 或切换默认数据卡至副卡后自动重新接管 | `CarrierOverridePolicy` 控制按需接管与 3s 抖动宽限（通话中永不释放；注意释放时 `overrideConfig(subId, null, false)` 会清除该卡槽全部非持久化 `CarrierConfig` 覆写，同卡槽混用 Pixel IMS / Shizuku IMS 工具时需留意）；`DozeKeepaliveManager.computeStandbyWakePlan` 仅在待机态为缺失传输注册 `TRANSPORT_WIFI` (`req=1001`) / `TRANSPORT_CELLULAR` (`req=1002`) + `VALIDATED` 持久化 `PendingIntent`（`StandbyNetworkWakeReceiver`），规避系统匹配后 5s 自动释放，确保进程被回收也能在联网瞬间自动唤醒接管；切换默认数据卡由 `ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED` 即时触发重算 |
| **H-17** | **总览页直接操作「禁止搜索信号」同级开关（含双卡全禁快速切换）** | 用户在首页卡片直接点击 `row_slot_cellular_block` / `switch_slot_cellular_block`，或经外部控制广播 / 后台状态推送发生变更 | 无论 VoWiFi 开启或关闭均可独立切换：<br/>- 正常态（`ACTIVE_NORMAL`）：隐藏 `tv_slot_cellular_block_status` 保持首屏清爽；<br/>- 单卡禁搜网（`BLOCKED_MODEM`）：`<1s` 生效并显示「已停用基带搜网」，弹 `Snackbar`「已禁止此卡搜索信号」；<br/>- 双卡/单卡全禁（`BLOCKED_RADIO_OFF`）：确认弹窗后 `<1s` 完成（告别 60 秒等待）且双卡同步显示「已关闭全部蜂窝射频」，Wi-Fi 与 VoWiFi 保持在线；恢复任一卡时 `<1s` 平滑回退对端为「已停用基带搜网」并弹 `Snackbar`「已恢复此卡搜索信号」；<br/>- 无 SIM 时回弹并提示「未插 SIM 卡」；缺特权时回弹并弹引导 `Snackbar`（「未获取系统特权，请通过 Root 模块安装」+「去处理」打开 `PermissionGuideBottomSheet`）；三路径均失败时自动回滚并提示原因 | `HomeFragment` 通过 `CellularBlockUiHelper` 与共享守护单线程 `UiExecutors.cellularBlockExecutor`（`AnyIMS-CellBlockUi`）调用 `VoWiFiSessionManager.setCellularSearchDisabled`；`onStart()`/`onStop()` 对称注册与反注册 `addCellularBlockListener`；`row_slot_vowifi` 与 `row_slot_cellular_block` 独立拦截点击避免误触整卡跳转详情页 |
| **H-18** | **通话中切换「禁止搜索信号」（拦截 + 挂断自动生效）** | 目标卡槽存在 VoWiFi 活跃通话（`status.activeCalls > 0`）或蜂窝通话（`TelephonyManager.createForSubscriptionId(subId).callStateForSubscription != CALL_STATE_IDLE`） | UI 主动开启时直接拦截：开关立即回弹为关闭态，弹出 `Snackbar`「通话中暂不支持切换搜网状态」；若后台（如外部广播、SSR 或紧急窗口到期重放）在通话中触发调和，则进入 `PENDING_CALL_IDLE` 状态（状态行显示「通话结束后自动生效」），挂断后自动生效并刷新卡片 | `CellularBlockUiHelper.evaluateEnableDecision` 结合 `SlotStatusSnapshot.activeCalls` 与 `callStateForSubscription` 交由 `CellularSearchPolicy.evaluateEnableWarning` 返回 `ACTIVE_CALL`；后端 `CellularSearchController` 监听 `onActiveCallCountChanged(0)` 与 `SlotCallStateCallback` 的 `CALL_STATE_IDLE` 自动补跑挂起卡槽 |
| **H-19** | **开启「禁止搜索信号」命中默认数据卡或最后一张蜂窝卡（二次确认）** | 无活跃通话，且 `CellularSearchPolicy.evaluateEnableWarning` 返回 `DEFAULT_DATA_SIM`（优先级高于最后一张卡）或 `LAST_ACTIVE_CELLULAR_SIM` | 弹出带警告图标与红色确认按钮（「继续禁止」）的 `MaterialAlertDialog`：<br/>- 默认数据卡（`DEFAULT_DATA_SIM`）：标题「当前卡正在提供移动流量」，内容「禁止此卡搜网会立刻断开移动数据，确定继续？」；<br/>- 最后一张可用蜂窝卡（`LAST_ACTIVE_CELLULAR_SIM`）：标题「将关闭所有卡的蜂窝信号」，内容「关闭后仅能通过 Wi-Fi 通话（拨打紧急电话时会自动恢复）。确定继续？」；<br/>点击「取消」、点击外部或按返回键关闭均自动回弹开关为关闭态；点击「继续禁止」才执行切换 | `CellularBlockUiHelper.buildConfirmDialog` 通过 `confirmed` 标志在 `OnCancelListener` / `OnDismissListener` 中可靠回弹开关，`cellularConfirmDialog?.isShowing == true` 防叠窗，且 `onDestroyView()` 主动 `dismiss()` 避免 `WindowLeaked` |
| **H-20** | **基带切换执行中（`APPLYING`）防重入与热拔卡安全清理** | 已提交 `setCellularSearchDisabled` 且后台尚未返回；600ms 内连点；或已开启禁搜网后发生热拔卡 | 执行期间开关临时禁用且状态行显示「正在切换基带状态…」；600ms 内连点被静默拦截并还原视觉态；热拔卡时若该卡原本 `disableCellularSearch` / `desiredDisabled == true`，**仍保持开关可用**以便关闭清理本地状态，未开启时禁用 | `CellularBlockUiHelper.canToggleSwitch` 判定 `(simPresent || config.disableCellularSearch || snapshot.desiredDisabled) && snapshot.state != APPLYING`；配合 `ClickDebouncer("toggle_cell_block_$slotId")` 与后端 `serialExecutor` 串行队列消除并发竞态 |
| **H-21** | **紧急呼叫自动恢复、退出飞行模式重放与 Modem SSR 对账** | 拨打紧急电话（110/120/119/112）、关闭飞行模式、或运行中发生基带子系统重启（Modem SSR） | 紧急呼叫触发瞬间全部已禁搜网卡槽立即恢复蜂窝搜网，首页卡片实时隐藏禁搜网状态行（详情页同步移除 `已禁搜网`），120s 紧急保护窗口结束且非紧急通话后自动按用户原保存偏好恢复；关闭飞行模式或 Modem SSR 重载就绪后自动重新对账生效，不因瞬态卡状态误报不支持 | `CellularSearchController` 具备三层独立紧急呼叫监听（隔离 `try/catch` 注册 `OutgoingEmergencyCallListener` + 动态接收 `ACTION_EMERGENCY_CALL_STATE_CHANGED`/`ECM` + `CallStateListener` 内检 `TelecomManager.isInEmergencyCall()`，不改写持久化配置）、`ACTION_AIRPLANE_MODE_CHANGED`（off）重放及 `ACTION_SIM_STATE_CHANGED` `LOADED`/`READY` 门控（2s 延时 + 15s 每卡槽防抖，瞬态失败不写入防抖时间戳） |
| **H-22** | **先开 VoWiFi 再开「禁止搜索信号」导致运营商 HSS 路由失效防护** | 目标卡槽 VoWiFi 处于已注册或连接中（非模拟模式），随后首次进入 `BLOCKED_MODEM` / `BLOCKED_RADIO_OFF` / `BLOCKED_PLMN`（蜂窝刚发送 `EPS/IMSI DETACH`） | 禁搜网生效 3 秒后卡片自动短暂刷新连接（约 4~5 秒重新完成 `ePDG + IMS SIP REGISTER`）并回到「已注册」，无需用户手动开关 VoWiFi 即可正常接收下行短信/来电；若此时有活跃通话则延迟至挂断后再刷新；若 3 秒内用户又关闭禁搜网，自动取消本次刷新；开机恢复时先执行禁搜网再启用 VoWiFi | `VoWiFiSessionManager` 将 `CellularSearchController` 状态变更转发至 `VoWiFiSlotController.onCellularBlockChanged`，经 `CellularBlockVoWiFiPolicy` 判断仅在非阻塞态首次跃迁至阻塞态时延时 `3000ms` 触发 `triggerSeamlessRekeyReconnectLocked()`（同阻断态切换如 `BLOCKED_MODEM -> BLOCKED_RADIO_OFF` 不误触发）；`BootReceiver.runCombinedWithRetryLoop` 优先执行 `cellularPlan` 再执行 `voWifiPlan` |
| **H-23** | **eSIM / 实体卡切卡自动记忆切换与备注名称实时同步** | 系统切换 eSIM、插拔卡，或在 [SimProfilesActivity](settings/sim_profiles.md) 修改在位卡配置/自定义备注名 | 切卡后首页卡片标题（若设置了 `customAlias` 则优先显示备注名，未插卡槽位不触发主线程查询）、VoWiFi 开关与「禁止搜索信号」开关自动同步至新卡的已记忆配置（新卡默认 VoWiFi 关、禁搜网 关，避免数据 eSIM 被旧卡规则阻塞）；首页任意开关操作也实时回写当前绑定卡的记忆档案 | `HomeFragment` 在 `onStart()`/`onStop()` 对称注册 `SimProfileManager.addProfilesListener`，仅在 `baseSimInfo.isPresent` 时查询 `SimProfileManager.getActiveProfileForSlot` 应用 `customAlias`；`AnyImsConfigStore` 每次落盘自动经 `recordSlotConfigMutation` 镜像回 `SimProfileStore` |
