# 卡槽详情与传输策略（Slot Detail）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（独立二级详情 Activity） |
| **文档路径** | `docs/pages/home/slot_detail.md` |
| **入口来源** | [概览主页 (`HomeFragment`)](../home.md) 点击任意 SIM 卡槽卡片或其「配置」按钮（传入 `EXTRA_SLOT_ID = 0` 或 `1`） |
| **目标子页面** | 1. [高级 ePDG/APN/NAI/SMSC 覆盖配置 (`AdvancedEpdgDialogFragment`)](slot_detail/advanced_epdg_dialog.md)<br/>2. [通话中防误触二次确认 (`ActiveCallGuardDialogFragment`)](slot_detail/active_call_guard_dialog.md) |
| **对应代码类** | 页面：`io.github.anyims.ui.SlotDetailActivity`（`activity_slot_detail.xml`）<br/>校验与守卫：`io.github.anyims.ui.model.UiActionGuard`、`io.github.anyims.ui.model.UiStateMapper`<br/>后端控制：`io.github.anyims.engine.VoWiFiSessionManager`、`io.github.anyims.engine.SimProfileManager`、`io.github.anyims.config.AnyImsConfigStore` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
| [<-] SIM 1 · Vodafone UK                         |  <- MaterialToolbar (Back Nav)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [ 已注册 · Wi-Fi ]  [模拟]                    | |  <- Outlined Card (精简遥测)
| | ▓▓▓▓▓ (线性进度条：仅连接/注册中可见)          | |
| | 234/15 · Sub 5 · 已接管 (· 已禁搜网 · X 路通话) | |  <- tv_detail_meta (待机显示 原厂待机)
| | 号码: +447700900123  (有值时才显示)           | |  <- Monospace (条件 VISIBLE)
| | IMS IP: 10.240.xx.xx (有值时才显示)           | |
| | P-CSCF: 10.241.yy.yy (有值时才显示)           | |
| | [!] 通话挂起切网 / 错误提示+原文 (条件显示)    | |
| +----------------------------------------------+ |
|                                                  |
| 网络选项                                          |  <- Section Title
| +----------------------------------------------+ |
| | 没 Wi-Fi 时借副卡流量                 (===O) | |  <- allowCrossSim
| | 用另一张卡的数据保持在线                      | |
| | -------------------------------------------- | |
| | 不走 VPN（直连网络）                  (===O) | |  <- vpnBypassBindUnderlying
| | 避开系统 VPN，TPROXY 代理需自行放行           | |
| | -------------------------------------------- | |
| | 允许用本卡流量连接                    (O===) | |  <- allowSameSimCellular
| | 无 Wi-Fi 且无副卡时可开启                     | |
| | -------------------------------------------- | |
| | 离线模拟模式                          (O===) | |  <- mockLoopbackMode
| | 仅调试本机通话短信，不连运营商                 | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 运营商参数                            [编辑]  | |  <- Outlined Card (整卡可点 -> Dialog)
| | 全部自动（默认）  (有自定义时仅列出已覆盖项)   | |  <- tv_adv_summary (Monospace)
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [   重连   ]                     [ 关闭 / 开启 ] |  <- Bottom Action Bar
| +----------------------------------------------+ |
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部返回按钮 | `MaterialToolbar` NavigationIcon | `toolbar_slot_detail` | 始终可用 | 结束当前 `Activity` 返回总览页 |
| 没 Wi-Fi 时借副卡流量开关 | `MaterialSwitch` | `switch_allow_cross_sim` | 始终可编辑 | 即时保存 `allowCrossSim` 并刷新状态（非强制断链项，已在 Wi-Fi 时不中断通话） |
| 不走 VPN（直连网络）开关 | `MaterialSwitch` | `switch_vpn_bypass` | 始终可编辑（600ms 防抖） | **关键传输参数**：绕开 Android `VpnService`（TPROXY 透明代理需在代理侧放行）；若 `st.enabled && st.activeCalls > 0`，先弹 [ActiveCallGuardDialogFragment](slot_detail/active_call_guard_dialog.md) 确认 |
| 允许用本卡流量连接开关 | `MaterialSwitch` | `switch_allow_same_sim` | 始终可编辑 | 即时持久化 `allowSameSimCellular`，并由引擎重新评估当前网络 |
| 离线模拟模式开关 | `MaterialSwitch` | `switch_mock_loopback` | 始终可编辑（600ms 防抖） | **关键传输参数**：若 `st.enabled && st.activeCalls > 0`，先弹通话确认框；否则立即保存并切换真实/模拟路径 |
| 运营商参数卡片 /「编辑」按钮 | `MaterialCardView` / `MaterialButton` (Text) | `card_detail_advanced` / `btn_edit_advanced_epdg` | 始终可用（600ms 防抖） | 打开 [AdvancedEpdgDialogFragment](slot_detail/advanced_epdg_dialog.md) 编辑 `epdgHostOverride`、`apn`、`naiOverride`、`smscOverride`；默认全部自动时汇总仅显示 1 行「全部自动（默认）」 |
| 「重连」按钮 | `MaterialButton` (Outlined) | `btn_detail_reconnect` | 仅当 `st.enabled == true` 且存在 SIM 卡（或模拟模式）时可用 | 若 `st.activeCalls > 0`，弹出 `ActiveCallGuardDialogFragment`；否则调用 `VoWiFiSessionManager.reconnectSlot(ctx, slotId)` |
| 「开启 / 关闭」主操作按钮 | `MaterialButton` (Filled / Error Tonal) | `btn_detail_toggle_enable` | 当存在 SIM 卡 **或** `st.enabled == true` 时可用；无 SIM 且未开启时禁用 | 当前关闭态：先检查 SIM 与特权健康度，再调用 `VoWiFiSessionManager.enableSlotDetailed` 处理连接/待机/不支持拦截（提供「编辑」快捷入口）/失败反馈；当前开启态：有通话先经确认框再调用 `disableSlot` |

> 说明：「禁止搜索信号」开关已统一收口至 [概览主页 (`HomeFragment`)](../home.md) 一级卡槽卡片（与「开启 VoWiFi」并列，避免一二级页面重复），本页仅在顶部遥测 `tv_detail_meta` 只读展示 `已禁搜网` 实时标记；本页对网络选项与高级运营商参数的每次修改均会自动同步回当前绑定 SIM 卡在 [已记忆的 SIM 卡 (`SimProfilesActivity`)](../settings/sim_profiles.md) 中的档案。

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **SD-01** | 实时遥测、卡备注名与只读禁搜网标记刷新 | ePDG 建链、SIP 注册、IP 变更、收到新错误、单卡禁搜网状态变更（如紧急呼叫自动恢复 / SSR 重放），或后台切卡 / 在 [已记忆的 SIM 卡](../settings/sim_profiles.md) 中修改该卡备注名与配置 | 页面顶部工具栏标题（有备注名时优先显示 `SIM N · <customAlias>`）、状态徽章、进度条、`tv_detail_meta`（`isActivelyBlocked` 时追加 `已禁搜网`）、IMS IP、P-CSCF、关联号码、活跃通话数、挂起切换提示及最后错误区实时刷新，不打断用户正在阅读或滚动 | 在 `onStart()` 对称注册 `VoWiFiSessionManager.addStatusListener`、`addCellularBlockListener`、`NetworkEnvironmentMonitor.addListener` 与 `SimProfileManager.addProfilesListener`，`onStop()` 全部反注册；仅在 `baseSimInfo.isPresent` 时查询 `SimProfileManager.getActiveProfileForSlot`；回调切回主线程并检查 `!isFinishing && !isDestroyed` |
| **SD-02** | **通话中修改关键传输开关（绕过 VPN / Mock 模式）** | `st.enabled == true && st.activeCalls > 0` | Switch 立即视觉回弹至原状态，弹出 [ActiveCallGuardDialogFragment](slot_detail/active_call_guard_dialog.md) 告知「修改此传输策略将重建隧道并导致当前通话中断」；仅用户确认后才落盘并更新 Switch | 使用 `UiActionGuard.hasCriticalConfigChanged(oldCfg, newCfg)` 与 `requiresActiveCallConfirmation(st.activeCalls, CRITICAL_CONFIG_CHANGE)` 判断，与 `VoWiFiSlotController.onConfigUpdated` 重连逻辑 1:1 对齐 |
| **SD-03** | **通话中点击「关闭 VoWiFi」或「手动重连」** | `st.activeCalls > 0` | 弹出 `ActiveCallGuardDialogFragment`，明确显示当前活跃通话数；取消则不执行任何操作 | 拦截动作并传递 action 类型与 `slotId`，确认结果通过 `FragmentResultListener` 回调执行 |
| **SD-04** | **编程同步 Switch 避免反馈回环** | 后台配置更新（如通过 `PocControlReceiver.ACTION_SET_CONFIG` 或高级弹窗保存）或 `View.restoreHierarchyState()` | 全部 4 个传输策略开关准确反映最新状态，绝不触发多余配置写入或重连 | 所有 `MaterialSwitch` 均声明 `android:saveEnabled="false"`，同步前先解绑监听器并配合 `isBindingUi` + `UiActionGuard.canProcessUserSwitchChange(isBindingUi, isLifecycleAtLeastStarted)` 拦截 |
| **SD-05** | **非法 `EXTRA_SLOT_ID` 或未传参数启动 Activity** | 外部异常 Intent 传入 `slotId = -1` 或 `99` | 自动回退或安全校验：若 `slotId !in 0..1`，弹出错误提示并立即 `finish()`，绝不越界崩溃 | `onCreate` 校验 `slotId in 0..1`；通过 `savedInstanceState` 恢复 `slotId` |
| **SD-06** | **进入页面时无 SIM 卡，或页面停留期间热拔卡** | `SubscriptionManager` 查不到对应 `slotId` | 标题显示「SIM N · 未插卡」，展示 `card_detail_no_sim`（「未检测到 SIM 卡」）；若 VoWiFi `enabled == false` 则禁用「开启」和「重连」，若 `enabled == true` 仍保留「关闭」按钮以便安全复位；仍允许预先编辑 VoWiFi 传输配置 | 每次刷新经 `UiSimHelper.forSlot` 安全读取订阅信息并订阅 `NetworkEnvironmentMonitor` |
| **SD-07** | **非特权安装 / 不支持 VoWiFi 运营商 / 原厂待机开启反馈** | `health.canOperateVoWiFi == false` 或 `enableSlotDetailed` 返回 `REJECTED_UNSUPPORTED_CARRIER` / `ENABLED_STANDBY_STOCK` / `FAILED_PRIVILEGE_OR_SIM` | 缺特权时提示「未获取系统特权，请通过 Root 模块安装」；预检无公网 ePDG 时拦截并弹 `Snackbar` 附带「编辑」按钮直达 `AdvancedEpdgDialogFragment`；无可用网络时进入「待机 · 原厂网络」（meta 显示 `原厂待机`） | `performEnableSlot` 调用 `VoWiFiSessionManager.enableSlotDetailed` 完整分流处理 4 种 `EnableSlotStatus` |
| **SD-08** | **从高级参数弹窗保存后返回** | `AdvancedEpdgDialogFragment` 提交了新配置 | 详情页「运营商参数」汇总卡片立即更新（默认全部自动时仅显示「全部自动（默认）」，否则逐行展示已覆盖项），并弹出 `Snackbar`「已保存」 | 通过 `supportFragmentManager.setFragmentResultListener(AdvancedEpdgDialogFragment.RESULT_KEY_SAVED)` 接收保存完成事件并调用 `refreshAll()` |
| **SD-09** | **通话中出现挂起切换或 SA 密钥重协商（`pendingHandoff == true`）** | 通话期间 Wi-Fi 出现/切网或收到 ePDG `CREATE_CHILD_SA` 重协商请求（`pendingRekeyReconnect`） | 遥测卡片高亮「通话中，挂断后自动切网」，提醒用户切勿误点重连 | `UiStateMapper` 将 `pendingHandoff` 映射为琥珀色状态条，通话结束时由 `VoWiFiSlotController.onActiveCallCountChanged(0)` 自动执行无感重连/切网 |
| **SD-10** | **快速连点开关 / 编辑 / 重连** | 600ms 内多次点击 | 仅执行首次操作，不重复弹出弹窗，不连续触发多次 `reconnectSlot`；被防抖拦截的开关自动恢复原视觉状态 | `ClickDebouncer(600L)` 按 `detail_edit_epdg`、`detail_reconnect_$slotId`、`detail_toggle_$slotId`、`detail_sw_$key` 隔离防抖；DialogFragment 走 `FragmentManager.showUnique` |
| **SD-11** | **屏幕旋转 / 系统深浅色切换** | `Activity` 重建 | 正确保留当前 `slotId` 与滚动位置；`AdvancedEpdgDialogFragment` 与 `ActiveCallGuardDialogFragment` 由 `FragmentManager` 自动安全重建不丢失状态 | `AdvancedEpdgDialogFragment` / `ActiveCallGuardDialogFragment` 使用 `DialogFragment` + `arguments`/`savedInstanceState` |
| **SD-12** | **手势返回 / 物理返回键** | 用户触发系统返回 | 通过 `OnBackPressedDispatcher` 平滑关闭返回 `MainActivity` 并维持首页最新状态 | 注册 `OnBackPressedCallback` 或使用标准返回栈，避免遗留过期状态 |
