# 已记忆的 SIM 卡（Remembered SIM Profiles）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（独立二级管理 `Activity`，`directBootAware="true"`，`exported="false"`，`parentActivityName=".ui.MainActivity"`） |
| **文档路径** | `docs/pages/settings/sim_profiles.md` |
| **入口来源** | 1. [设置与系统自检 (`SettingsFragment`)](../settings.md) 点击「已记忆的 SIM 卡」入口行（`row_sim_profiles`）<br/>2. [概览主页 (`HomeFragment`)](../home.md) 顶部工具栏「已记忆的 SIM 卡」快捷按钮（`action_sim_profiles`） |
| **目标子页面** | 1. [编辑 SIM 卡配置 (`SimProfileEditBottomSheet`)](sim_profiles/sim_profile_edit_sheet.md)<br/>2. 删除历史卡二次确认弹窗（`MaterialAlertDialog`） |
| **对应代码类** | 页面与列表：`io.github.anyims.ui.SimProfilesActivity`（`activity_sim_profiles.xml`）、`io.github.anyims.ui.SimProfileAdapter`（`item_sim_profile_card.xml`）<br/>纯 JVM 映射：`io.github.anyims.ui.model.SimProfileUiMapper`（`SimProfileItemUi` / `ConfigPillUi` / `SimProfilesSummaryUi`）<br/>后端存储与编排：`io.github.anyims.engine.SimProfileManager`、`io.github.anyims.engine.SimProfileSwitchPolicy`、`io.github.anyims.config.SimProfileStore`、`io.github.anyims.config.SimProfileModels` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
| [<-] 已记忆的 SIM 卡                       [刷新] |  <- MaterialToolbar (Back + MENU_ID_SYNC)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | 切卡自动切换配置                       (===O) | |  <- Outlined Card (card_auto_switch)
| | 切换 eSIM 或实体卡时自动恢复该卡配置          | |     (整行可点切换，关闭时显示停用说明)
| +----------------------------------------------+ |
|                                                  |
| 已记忆 3 张卡                      点击卡片可编辑 |  <- layout_profiles_header (有记录时可见)
| +----------------------------------------------+ |
| | [SIM] VOXI 英国卡            [ 卡槽 1 使用中 ] | |  <- item_sim_profile_card.xml (使用中置顶)
| |       234/15 · ICCID 尾号 ****1234            | |     (Monospace)
| |       [ eSIM ] [ VoWiFi 开 ] [ 禁搜网 开 ]    | |  <- ChipGroup (类型 + 最多 4 枚配置徽标)
| | -------------------------------------------- | |
| | 当前正在卡槽 1 生效              [ 编辑配置 ] | |  <- 使用中卡隐藏「删除」按钮
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [SIM] Holafly eSIM                 [ 历史卡 ] | |  <- 非活跃/已下载 eSIM 卡片
| |       234/20 · ICCID 尾号 ****5678            | |
| |       [ eSIM ] [ VoWiFi 关 ] [ 禁搜网 关 ]    | |
| | -------------------------------------------- | |
| | 已下载 eSIM · 尚未启用   [ 删除 ] [ 编辑配置 ] | |  <- 历史卡提供红色「删除」+「编辑配置」
| +----------------------------------------------+ |
|                                                  |
| (无记录时替代列表展示空态视图 layout_empty_profiles：|
|  图标 +「暂无已记忆的 SIM 卡」+「立即扫描」按钮)    |
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部返回按钮 | `MaterialToolbar` NavigationIcon | `toolbar_sim_profiles` | 始终可用 | 经 `OnBackPressedDispatcher` 结束当前 `Activity` 返回来源页面 |
| 顶部刷新扫描按钮 | `MaterialToolbar` Menu Item | `MENU_ID_SYNC`（图标 `ic_refresh`） | 始终可用（600ms 防抖） | 在 `UiExecutors.actionExecutor` 后台执行 `SimProfileManager.syncActiveSlotsNow(appCtx, "manual_ui")`，重新扫描活跃卡槽与未激活/已下载 eSIM 并刷新列表，完成后弹 `Snackbar`「已刷新 SIM 卡记录」 |
| 「切卡自动切换配置」开关卡片 | `MaterialCardView` + `LinearLayout` + `MaterialSwitch` | `card_auto_switch` / `row_auto_switch` / `switch_auto_switch`（`android:saveEnabled="false"`） | 始终可切换（默认开启，持久化至 DE `SimProfileStore` `auto_switch_by_sim_profile`；600ms 防抖） | 点击整行或开关切换 `SimProfileManager.setAutoSwitchEnabled(appCtx, enabled)`：<br/>- 开启时：副文案显示「切换 eSIM 或实体卡时自动恢复该卡配置」，并异步执行一次 `syncActiveSlotsLocked(..., applyRuntime = true)` 对账当前在位卡槽；<br/>- 关闭时：副文案显示「已关闭，切卡后保持当前卡槽配置不变」，切卡时仅同步卡元数据，不自动改写卡槽配置 |
| 已记忆 SIM 卡卡片 /「编辑配置」按钮 | `MaterialCardView` / `MaterialButton` (Tonal) | `card_sim_profile` / `btn_profile_edit` | 始终可用（按 `edit_profile_<cardKey>` 600ms 防抖，最小高度 `48dp`） | 经 `FragmentManager.showUnique` 打开 [SimProfileEditBottomSheet](sim_profiles/sim_profile_edit_sheet.md)，传入 `cardKey` 预览并编辑该卡的备注名与完整配置 |
| 历史卡「删除」按钮 | `MaterialButton` (TextButton, 红色) | `btn_profile_delete` | 仅当 `item.canDelete == true`（即 `!item.isActive`）时 `VISIBLE`，使用中卡 `GONE`（按 `delete_profile_<cardKey>` 600ms 防抖，最小高度 `48dp`） | 弹出带警告图标与红色「删除」按钮的 `MaterialAlertDialog`（「删除此卡记录？」/「将移除「XXX」已保存的配置，不会影响手机里的 SIM/eSIM 本身。」）；确认后在后台执行 `SimProfileManager.deleteProfile` 并写入墓碑防止后台扫描复活 |
| 空态「立即扫描」按钮 | `MaterialButton` (Tonal) | `btn_empty_rescan` | 仅当列表为空时随 `layout_empty_profiles` 显示（600ms 防抖，最小高度 `48dp`） | 触发 `syncActiveSlotsNow(appCtx, "empty_rescan")` 重新扫描活跃与历史/已下载 SIM 订阅 |

### 3.1 列表排序、身份标识与配置徽标映射（`SimProfileUiMapper`）

| 维度 | 映射规则 |
| :--- | :--- |
| **稳定卡标识（隐私脱敏）** | `SimCardIdentity.buildCardKey` 优先取规范化 ICCID 的单向 SHA-256 前 16 位十六进制 `iccid:<16hex>`（同时仅保存末 4 位 `iccidTail` 用于界面识别）；无 ICCID 时回退 `imsi:<16hex>`；仅当 SIM 处于 `SIM_STATE_READY` 且已加载 PLMN 或名称时允许最后回退 `sub:<subId>`。所有 `AnyImsLog` 日志与持久化键名均零原始 ICCID/IMSI |
| **列表排序优先级** | 使用中卡严格置顶，按 `activeSlotId` 升序（卡槽 1 → 卡槽 2）；历史卡随后依次按 `lastSeenAtMs` 降序 → `lastSubId` 降序 → `effectiveLabel`（忽略大小写）升序 → `cardKey` 升序 |
| **标题与副标题** | 标题取 `effectiveLabel`（优先级：`customAlias` → `displayName` → `carrierName` → `SIM ****XXXX` → `未知 SIM 卡`）；副标题等宽显示 `[系统原名(仅当设置了不同备注名) · ]MCC/MNC · ICCID 尾号 ****XXXX`（全空时回退 `Sub N` 或 `已记忆配置`） |
| **状态与类型徽章** | 状态徽章（`chip_profile_status`）：使用中显示绿色 `卡槽 N 使用中`，非活跃显示中性灰 `历史卡`；类型徽章（`chip_profile_type`）：`isEmbedded == true` 显示蓝色 `eSIM`，否则中性灰 `实体卡` |
| **配置摘要徽标（`compactPills`）** | 固定首位输出 `VoWiFi 开`（绿）/ `VoWiFi 关`（灰）与 `禁搜网 开`（琥珀）/ `禁搜网 关`（灰），随后按实际自定义情况追加 `自定义 ePDG`、`APN <apn>`、`自定义 NAI`、`自定义 SMSC`、`模拟模式`、`本卡流量`、`仅 Wi-Fi`、`走系统 VPN`；卡片内至多展示 4 枚（`chip_pill_0..3`），超限时压缩为前 3 枚 + `+N 项` |
| **页脚说明（`tv_profile_footer`）** | 使用中：`当前正在卡槽 N 生效`；曾激活历史卡：`上次使用 yyyy-MM-dd HH:mm`；预发现未激活 eSIM：`已下载 eSIM · 尚未启用`；其他历史订阅：`历史 SIM 记录` |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **SP-01** | 进入页面并实时同步卡状态 | 每次 `onStart()` 进入前台，或在页面停留期间系统发生插拔卡、切换 eSIM、或后台修改配置 | 先立刻展示当前 DE 快照无白屏，随即后台静默扫描刷新；任何配置或插卡状态变更通过 `ListAdapter` + `DiffUtil` 平滑更新，无闪烁 | `onStart()` 注册 `SimProfileManager.addProfilesListener` 并调用 `triggerSync(showFeedback = false, reason = "profiles_page_open")`；`onStop()` 反注册并清空 `mainHandler`；`rvSimProfiles.itemAnimator = null` 防局部刷新闪动 |
| **SP-02** | **首次升级平滑迁移既有卡槽配置** | 旧版升级后首次同步：某物理卡槽无 `boundCardKey` 且当前在位卡尚未建档 | 当前卡自动出现在列表顶部并完整保留升级前的 VoWiFi、禁搜网、传输策略与高级参数，不触发中断性重连 | `SimProfileSwitchPolicy.evaluateSlot` 返回 `MIGRATE_FROM_LEGACY_SLOT`，用现有 `AnyImsConfigStore.load(ctx, slotId)` 初始化该卡档案并写入 `boundCardKey` |
| **SP-03** | **切换至从未记忆过的新卡（如 VOXI → Holafly 数据 eSIM）** | `autoSwitchEnabled == true`，卡槽原已绑定卡 A，切换为未建档卡 B | 列表立刻将卡 B 置顶为「卡槽 1 使用中」（显示 `VoWiFi 关`、`禁搜网 关`），卡 A 转为「历史卡」并完整保留其 VoWiFi 开/禁搜网开配置；新卡不会被旧卡规则阻塞基带搜网 | 策略返回 `APPLY_NEW_CARD_DEFAULTS`：保留卡 A 权威档案，为卡 B 生成 `SimCardConfig.SAFE_DEFAULT`（`enabled=false`, `disableCellularSearch=false`, `allowCrossSim=true`, `vpnBypassBindUnderlying=true`, `apn="ims"`），并按 `DISABLE_VOWIFI_THEN_RESTORE_CELLULAR` 顺序先停 VoWiFi 再恢复蜂窝搜网 |
| **SP-04** | **切回已记忆卡或跨卡槽换卡** | 目标卡在 `SimProfileStore` 已有记录（无论上次在卡槽 1 还是卡槽 2） | 自动恢复该卡完整配置并更新「卡槽 N 使用中」标签；若该卡同时开启 VoWiFi 与禁搜网，按先禁搜网再开 VoWiFi 顺序生效，保障运营商 HSS 下行短信/来电路由 | 策略返回 `APPLY_REMEMBERED_CARD`，按 `SimProfileSwitchPolicy.decideApplyOrder(..., isCardSwitch = true)` 严格执行 `BLOCK_CELLULAR_THEN_ENABLE_VOWIFI` 等 6 种 `RuntimeApplyOrder`；经 `decidePostApplyReconcile` 区分永久性拒绝（无 ePDG / 不支持禁搜网 → 回写 `SimProfileStore`）与切 eSIM 瞬态失败（`FAILED_PRIVILEGE_OR_SIM` → 保留已保存配置并有界重试，绝不误关闭 `enabled`）；后台被杀时由静态 `SimEventWakeReceiver` 冷拉起 |
| **SP-05** | **预发现未激活已下载 eSIM 与历史 SIM** | 手机存在未激活的原生 eSIM 或可拆卸 eUICC（如外置 eSIM 实体卡适配器）中的历史订阅 | 无需先切到该卡，打开本页即可见其卡片（带 `eSIM`/`实体卡` 标签与安全默认配置），支持提前备注名称或预配置参数 | `SimProfileManager.readDeviceSubscriptions` 合并 `activeSubscriptionInfoList`、`accessibleSubscriptionInfoList` 与反射 `getAllSubscriptionInfoList()`；经 `sanitizeCarrierName` 剔除 `"无服务"`/`"只能拨打紧急求助电话"`/`"No service"` 等瞬态占位串；经 `reconcileInactiveSubscriptions`（严格禁止 `subId` 兜底、尊重 `dismissedCardKeys` 墓碑）在单一 `SimProfileStore.withAtomicTransaction` 原子入库 |
| **SP-06** | **开关「切卡自动切换配置」** | 用户点击 `row_auto_switch` / `switch_auto_switch`，或 600ms 内快速连点 | 关闭时说明切为「已关闭，切卡后保持当前卡槽配置不变」，此后切卡仅刷新卡元数据不改写卡槽；重新开启时说明恢复并自动对账当前在位卡；连点回弹防抖 | 走 `isBindingAutoSwitch` + `UiActionGuard.canProcessUserSwitchChange` + `ClickDebouncer("profiles_toggle_auto_switch")`；关闭期间 `recordSlotConfigMutation` 经 `SimProfileSwitchPolicy.decideConfigMutationTarget` 严禁将卡槽配置错写进不匹配的在位新卡或劫持 `boundCardKey` |
| **SP-07** | **删除历史卡与阻止删除使用中卡** | 用户点击历史卡「删除」，或在弹窗确认前该卡恰好被重新启用 | 使用中卡不显示「删除」按钮；历史卡弹确认框「删除此卡记录？」，点击红色「删除」后卡片移除并弹「已删除卡记录」；若并发期间该卡已变为使用中，后台拒绝并返回「正在使用的卡无法删除」 | `deleteProfile` 串行提交至 `AnyIMS-SimProfile` 并在锁内执行实时 `readDeviceSubscriptions(ctx, includeInactive = false)` 复核；删除成功时记录 `dismissedCardKeys` 墓碑（防止后台扫描自动复活），当该卡未来再次插入/激活到卡槽时自动清除墓碑 |
| **SP-08** | **切 eSIM 瞬态空槽与通话中延迟切换** | eSIM 切换瞬间 `subId < 0` 或 ICCID/IMSI 尚未加载；或卡槽存在活跃通话时发生切卡 | 瞬态空槽不会清空旧卡记录、不会误建垃圾 `sub:` 记录；通话中切卡不会强行挂断当前通话，挂断后自动完成切卡并刷新列表 | 策略分别返回 `HOLD_TRANSIENT_EMPTY`（无通话时调用 `VoWiFiSessionManager.suspendStaleSessionOnSimAbsent` 停止过期会话而不改配置）与 `DEFER_ACTIVE_CALL`（记入 `deferredCallSwitchSlots`，待 `onActiveCallCountChanged(slotId, 0)` 后 100ms 自动补跑） |
| **SP-09** | **空列表态与手动刷新扫描** | 首次无 SIM 卡、缺少读取订阅权限、或全部历史卡已被删除且未插卡 | 隐藏 `layout_profiles_header` 与 `rv_sim_profiles`，居中展示 `layout_empty_profiles`（「暂无已记忆的 SIM 卡」+「立即扫描」按钮）；点击扫描或工具栏刷新后提示「已刷新 SIM 卡记录」 | `renderSnapshot` 按 `items.isEmpty()` 互斥切换显隐；手动扫描在 `UiExecutors.actionExecutor` 执行 `syncActiveSlotsNow` 避免阻塞主线程 |
| **SP-10** | **从编辑抽屉保存后回传反馈** | [SimProfileEditBottomSheet](sim_profiles/sim_profile_edit_sheet.md) 提交保存 | 按结果展示对应 `Snackbar`：<br/>- `SAVED_AND_APPLIED`：「已保存并立即应用到卡槽 N」；<br/>- `SAVED_ONLY`：「已保存，下次切回此卡时自动生效」；<br/>- `SAVED_PARTIAL_WARNING`：长时长展示具体告警文案（如运营商不支持 VoWiFi 或通话中延迟生效） | `setupFragmentResultListeners` 监听 `SimProfileEditBottomSheet.RESULT_KEY_SAVED`，立即刷新快照并按 `SaveProfileStatus` 分流提示 |
| **SP-11** | **开机离线换卡、冷启动同卡自愈与 Direct Boot 兼容** | 关机更换实体 SIM、后台被杀后重新打开应用、或 `CarrierConfigLoader` 重载导致 `ImsService` 意外解绑 | 重启后 `BootReceiver` 先执行 `SimProfileManager.syncActiveSlotsForBoot` 再规划禁搜网与 VoWiFi 恢复；进程冷启动或回到首页时若同卡已启用 VoWiFi / 禁搜网但未运行，自动按先禁搜网后连 VoWiFi 顺序自愈；意外解绑自动清过期标记并重绑 | `SimProfileStore` 全量使用 `createDeviceProtectedStorageContext()`；`KEEP_CURRENT_CARD` 经 `SlotRuntimeReconcilePolicy.decideForSameCard` 校正漂移基带与待机未连槽位；`VoWiFiSlotController.onImsSlotUnbound` 经 `CarrierOverridePolicy.shouldRecoverUnexpectedUnbind` 自愈重施 `CarrierConfig` |
| **SP-12** | **屏幕旋转、深浅色切换与弹窗防泄漏** | 旋转屏幕、切换深浅色主题、或在删除确认框展开时页面销毁 | 顶部工具栏与列表底部完整适配 `systemBars | displayCutout` 边到边安全区；状态栏/导航栏图标随昼夜模式自适应；销毁时无 `WindowLeaked` | `applyEdgeToEdgeInsets()` 消费系统栏与挖孔边距；`onDestroy()` 主动 `dismiss()` `deleteConfirmDialog` 并清空 `mainHandler` |
