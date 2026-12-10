# 编辑 SIM 卡配置（SIM Profile Edit Sheet）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L3（三级模态底部抽屉 `BottomSheetDialogFragment`，展开态全高） |
| **文档路径** | `docs/pages/settings/sim_profiles/sim_profile_edit_sheet.md` |
| **入口来源** | [已记忆的 SIM 卡 (`SimProfilesActivity`)](../sim_profiles.md) 点击任意 SIM 卡卡片或其「编辑配置」按钮（传入 `ARG_CARD_KEY`） |
| **目标子页面** | 1. [通话中防误触二次确认 (`ActiveCallGuardDialogFragment`)](../../home/slot_detail/active_call_guard_dialog.md)（修改使用中卡且通话中关闭 VoWiFi 或变更关键参数时）<br/>2. 禁止搜网二次确认弹窗（`MaterialAlertDialog`，使用中卡为默认数据卡或最后一张蜂窝卡时）<br/>3. 未保存放弃确认弹窗（`MaterialAlertDialog`，「放弃修改？」） |
| **对应代码类** | 抽屉：`io.github.anyims.ui.SimProfileEditBottomSheet`（`sheet_sim_profile_edit.xml`）<br/>校验与守卫：`io.github.anyims.ui.model.SlotConfigValidator`、`io.github.anyims.ui.model.UiActionGuard`、`io.github.anyims.ui.model.SimProfileUiMapper`、`io.github.anyims.ui.CellularBlockUiHelper`、`io.github.anyims.ui.UiEnvironmentChecker` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView (drag_handle)
|  VOXI 英国卡     [ 卡槽 1 使用中 ]         [关闭] |  <- Header (tv_edit_title + chip_edit_status + btn_edit_close)
|  eSIM · 234/15 · ICCID 尾号 ****1234             |  <- tv_edit_subtitle (Monospace)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | 此卡正在卡槽 1 使用中，保存后会立即应用。      | |  <- Filled Info Card (card_edit_apply_hint)
| +----------------------------------------------+ |     (历史卡: 此卡当前未启用，保存后将在下次切回时自动生效。)
|                                                  |
| +----------------------------------------------+ |
| | 备注名称（留空使用运营商名）          [X] 5/32 | |  <- Outlined TextInputLayout (til_edit_alias)
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 开启 VoWiFi                            (===O) | |  <- Outlined Card: 核心双开关
| | 开启系统原生 VoWiFi 通话与短信                | |
| | -------------------------------------------- | |
| | 禁止搜索信号                           (===O) | |
| | 停用本卡基带搜网，减少漫游待机耗电            | |
| +----------------------------------------------+ |
|                                                  |
| 网络选项                                          |  <- Section Title
| +----------------------------------------------+ |
| | 没 Wi-Fi 时借副卡流量                  (===O) | |  <- allowCrossSim
| | 不走 VPN（直连网络）                   (===O) | |  <- vpnBypassBindUnderlying
| | 允许用本卡流量连接                     (O===) | |  <- allowSameSimCellular
| | 离线模拟模式                           (O===) | |  <- mockLoopbackMode
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 运营商参数                           [ 展开 ] | |  <- 可折叠卡片 (row_edit_advanced_toggle)
| | 全部自动（默认）                              | |     (tv_edit_advanced_summary, Monospace)
| | (展开后显示 ePDG / APN / NAI / SMSC + 恢复默认) | |  <- layout_edit_advanced_fields
| +----------------------------------------------+ |
| [红色行内提示：仅特权缺失/通话拦截/保存失败时可见] |  <- tv_edit_feedback (默认 GONE)
+--------------------------------------------------+
| [       取消       ]   [          保存         ] |  <- Sticky Bottom Action Bar (适配 IME + 导航栏)
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部关闭按钮 | `MaterialButton` (IconButton) | `btn_edit_close` | 保存中禁用；600ms 防抖 | 走 `attemptCancelOrDismiss()`：无修改直接关闭；有未保存修改弹「放弃修改？」确认框 |
| 备注名称输入框 | `TextInputLayout` + `TextInputEditText` | `til_edit_alias` / `et_edit_alias` | 始终可输入（上限 32 字符，带字数计数与清除图标） | 留空时回退运营商名；非空且保存后优先作为列表标题展示，对使用中卡同步反映到首页与卡槽详情页标题 |
| 「开启 VoWiFi」开关行 | `LinearLayout` + `MaterialSwitch` | `row_edit_vowifi` / `switch_edit_vowifi`（`saveEnabled="false"`） | 保存中不响应点击 | 切换草稿 `config.enabled`（修改后自动隐藏旧的 `tv_edit_feedback` 行内提示） |
| 「禁止搜索信号」开关行 | `LinearLayout` + `MaterialSwitch` | `row_edit_disable_cellular` / `switch_edit_disable_cellular`（`saveEnabled="false"`） | 保存中不响应点击 | 切换草稿 `config.disableCellularSearch`（独立于 VoWiFi 开关） |
| 4 项网络传输开关行 | `LinearLayout` + `MaterialSwitch` | `row_edit_cross_sim`/`switch_edit_cross_sim`、`row_edit_vpn_bypass`/`switch_edit_vpn_bypass`、`row_edit_same_sim`/`switch_edit_same_sim`、`row_edit_mock`/`switch_edit_mock` | 保存中不响应点击（所有 Switch 声明 `saveEnabled="false"` 并受 `isBindingUi` 保护） | 分别编辑 `allowCrossSim`、`vpnBypassBindUnderlying`、`allowSameSimCellular`、`mockLoopbackMode` 草稿值 |
| 「运营商参数」折叠切换行 | `LinearLayout` | `row_edit_advanced_toggle`（汇总 `tv_edit_advanced_summary`、标签 `tv_edit_advanced_toggle_label`） | 始终可用 | 点击展开/收起高级输入区（`layout_edit_advanced_fields`），标签在「展开」与「收起」间切换；若该卡原本存在非默认覆盖参数（`SimProfileUiMapper.hasAdvancedOverrides`），打开抽屉时自动处于展开态 |
| 高级运营商参数 4 项输入框 | `TextInputLayout` + `TextInputEditText` | `til_edit_epdg`/`et_edit_epdg`、`til_edit_apn`/`et_edit_apn`、`til_edit_nai`/`et_edit_nai`、`til_edit_smsc`/`et_edit_smsc` | 展开后可输入，实时触发 `SlotConfigValidator.validate` | 校验规则与 [AdvancedEpdgDialogFragment](../../home/slot_detail/advanced_epdg_dialog.md) 完全一致；实时刷新 `tv_edit_advanced_summary`，任一字段非法时自动禁用「保存」按钮 |
| 「恢复默认」按钮 | `MaterialButton` (TextButton) | `btn_edit_reset_advanced` | 展开区可见；保存中禁用；600ms 防抖 | 一键将高级 4 项重置为 `ePDG=""`、`APN="ims"`、`NAI=""`、`SMSC=""`（草稿态，需点「保存」生效）；若已是默认值则弹 `Toast`「已是默认参数」 |
| 「取消」按钮 | `MaterialButton` (Outlined) | `btn_edit_cancel` | 保存中禁用；600ms 防抖；最小高度 `48dp` | 同 `btn_edit_close`，走 `attemptCancelOrDismiss()` |
| 「保存」按钮 | `MaterialButton` (Filled) | `btn_edit_save` | 仅当 4 项高级字段全部校验通过且 `!isSaving` 时启用；600ms 防抖；最小高度 `48dp` | 无修改直接关闭；历史卡直接保存；使用中卡依次通过特权/无卡/通话/DDS 或最后一张蜂窝卡守卫后在后台调用 `SimProfileManager.saveProfile` 持久化并实时应用 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **SE-01** | 编辑未激活 / 历史卡配置并保存 | 目标卡当前未在任何卡槽启用（`activeSlotId == null`） | 顶部蓝色提示卡显示「此卡当前未启用，保存后将在下次切回时自动生效。」；点击「保存」不弹通话或数据卡确认框，直接落盘关闭抽屉，父页面弹 `Snackbar`「已保存，下次切回此卡时自动生效」 | `handleSaveClick` 调用 `executeSave(applyIfActive = false)`，后台合并最新元数据后调用 `SimProfileManager.saveProfile(..., applyIfActive = false)` 返回 `SAVED_ONLY`，**绝不干扰**当前正在使用的其他 SIM 卡 |
| **SE-02** | 编辑当前使用中卡配置并保存 | 目标卡正在卡槽 `activeSlotId`（`0` 或 `1`）生效 | 顶部蓝色提示卡显示「此卡正在卡槽 N 使用中，保存后会立即应用。」；通过安全校验后立即应用并关闭抽屉，父页面弹「已保存并立即应用到卡槽 N」（若底层返回告警则长时长展示具体原因） | `executeSave(applyIfActive = true)` 后台调用 `SimProfileManager.saveProfile(..., applyIfActive = true)`，按 `RuntimeApplyOrder` 协调 VoWiFi 与禁搜网生效顺序，并通过 `parentFragmentManager.setFragmentResult(RESULT_KEY_SAVED, ...)` 回传 `SaveProfileStatus`、`appliedSlotId` 与拼接告警信息 |
| **SE-03** | **修改备注名称（`customAlias`）** | 输入自定义备注（最多 32 字）或清空备注 | 保存后卡片标题立即切换为自定义备注（副标题保留系统运营商原名供对照）；若该卡正在使用中，[概览主页](../../home.md) 卡槽标题与 [卡槽详情页](../../home/slot_detail.md) 工具栏标题同步更新；清空备注则恢复运营商名称 | `SimCardProfile.effectiveLabel` 优先取 `customAlias.trim()`；`HomeFragment` 与 `SlotDetailActivity` 均监听 `SimProfileManager.addProfilesListener` 实时重绘 |
| **SE-04** | **高级参数非法输入或折叠态下校验失败** | 输入非法 ePDG（含协议头/空格）、空或超长 APN、非法 NAI、非法 SMSC | 对应输入框实时显示行内红字错误且禁用「保存」；若折叠区处于收起状态时触发保存拦截，自动展开折叠区并聚焦至首个报错输入框 | `validateAndUpdateUi()` 调用纯 JVM `SlotConfigValidator.validate(...)` 统一校验；`handleSaveClick()` 发现 `!validation.isValid` 时自动置 `advancedExpanded = true` 并调用首个错误字段 `requestFocus()` |
| **SE-05** | **点击「恢复默认」高级参数** | 已填写自定义 ePDG/APN/NAI/SMSC 或本身已是默认 | 有自定义值时清空 ePDG/NAI/SMSC 并将 APN 置回 `ims`、同步更新汇总文本；若本身已是默认，弹 `Toast`「已是默认参数」；点取消可撤回不落盘 | 仅修改表单输入框草稿，需用户点击「保存」才提交持久化 |
| **SE-06** | **使用中卡缺特权 / 无卡 / 蜂窝通话中开启禁搜网拦截** | 尝试为使用中卡新开启 VoWiFi 但未获取系统特权；或新开启禁搜网时 `CellularBlockUiHelper.evaluateEnableDecision` 返回 `NoSim` / `NotPrivileged` / `ActiveCall` | 阻止保存并在底部 `tv_edit_feedback` 显示红色行内原因（「未获取系统特权，请通过 Root 模块安装」/「未插 SIM 卡」/「通话中暂不支持切换搜网状态」），用户修改任意表单项后自动清除该提示 | `evaluateAndSaveActiveCard` 依次检查 `UiEnvironmentChecker.inspect(appCtx).canOperateVoWiFi` 与 `CellularBlockUiHelper.evaluateEnableDecision(appCtx, activeSlotId)` |
| **SE-07** | **使用中卡存在活跃通话时关闭 VoWiFi 或修改关键参数** | `liveStatus.enabled == true`、`liveStatus.activeCalls > 0`，且关闭 VoWiFi 或 `UiActionGuard.hasCriticalConfigChanged(liveSlotCfg, candidateSlotCfg) == true` | 弹出 [ActiveCallGuardDialogFragment](../../home/slot_detail/active_call_guard_dialog.md) 警示挂断风险；取消则停留编辑抽屉保留草稿，确认后继续后续守卫并保存 | 通过 `childFragmentManager.showUnique` 弹出并监听 `REQUEST_KEY_CALL_GUARD`，确认后以 `skipCallGuard = true` 续跑 `evaluateAndSaveActiveCard` |
| **SE-08** | **使用中卡新开启禁搜网命中默认数据卡或最后一张蜂窝卡** | `enablingCellBlock == true` 且 `CellularBlockUiHelper.evaluateEnableDecision` 返回 `ConfirmDialog` | 弹出二次确认弹窗（「当前卡正在提供移动流量」或「将关闭所有卡的蜂窝信号」）；取消停留编辑抽屉，点击「继续禁止」才执行保存应用 | 复用 `CellularBlockUiHelper.buildConfirmDialog`，通过 `cellularConfirmDialog?.isShowing == true` 防叠窗，确认后以 `skipCallGuard = true, skipCellConfirm = true` 续跑 |
| **SE-09** | **未做任何修改直接点击「保存」或「取消」** | `SimProfileUiMapper.hasProfileDraftChanged(orig, draftAlias, draftConfig) == false` | 立即静默关闭抽屉，**不触发**磁盘写入、不触发 VoWiFi 重连或基带操作 | 对比首尾去空格后的 `customAlias` 与规范化 `SimCardConfig` |
| **SE-10** | **存在未保存修改时点关闭 / 取消 / 物理返回键** | 任意开关、备注或高级参数与原始档案不同 | 拦截关闭，弹出「放弃修改？」确认弹窗（「继续编辑」/「放弃」）；抽屉禁用点外部直接关闭，避免手误丢失复杂参数 | `onCreateDialog` 设置 `isCancelable = false`、`setCanceledOnTouchOutside(false)` 并注册 `sheetDialog.onBackPressedDispatcher` 回调调用 `attemptCancelOrDismiss()` |
| **SE-11** | **保存执行中防重入与后台异常兜底恢复** | `UiExecutors.actionExecutor` 正在执行 `saveProfile` 或意外抛出 `Throwable` / 返回 `FAILED_INVALID_KEY` | 提交瞬间置 `isSaving = true` 并禁用保存/取消/关闭按钮与开关行点击；若发生异常或保存失败，自动恢复 `isSaving = false` 与全部按钮可用态，并在 `tv_edit_feedback` 显示「保存失败：<原因>」 | `executeSave` 后台体全量包裹 `try/catch (t: Throwable)` 返回 `Result`，主线程回调先校验 `isAdded && _binding != null` 后可靠恢复交互态 |
| **SE-12** | **屏幕旋转、软键盘 IME 避让与无效卡记录容错** | 编辑中途旋转屏幕；展开高级参数或聚焦备注输入框弹起软键盘；或传入已被删除的 `cardKey` | 旋转后完整保留 12 项草稿与高级区展开态；软键盘弹起时抽屉窗口自动缩放至键盘上方，表单滚动区保持可滚动且底部「取消/保存」操作栏紧贴键盘不重复留白；找不到对应 `cardKey` 时静默关闭不崩溃 | `onSaveInstanceState` 保存全部草稿字段与 `advancedExpanded`；`onCreateDialog` 显式设置 `SOFT_INPUT_ADJUST_RESIZE`，`applyActionBarInsets()` 仅在键盘隐藏时对 `layoutEditActionBar` 叠加底部系统导航栏边距（键盘可见时回落 `initialBottom` 防止与 `BottomSheetDialog` 窗口缩放双重计入 `ime.bottom` 压扁表单）；`onDestroyView()` 主动关闭 `unsavedConfirmDialog` 与 `cellularConfirmDialog` 并置空 `_binding` |
