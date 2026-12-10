# 通话中防误触二次确认（Active Call Guard Dialog）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L3（三级安全守卫模态弹窗 `DialogFragment`） |
| **文档路径** | `docs/pages/home/slot_detail/active_call_guard_dialog.md` |
| **入口来源** | 1. [概览主页 (`HomeFragment`)](../../home.md) 在 `activeCalls > 0` 时关闭 VoWiFi 或点击「重连」<br/>2. [卡槽详情 (`SlotDetailActivity`)](../slot_detail.md) 在 `activeCalls > 0` 时关闭 VoWiFi、点击「重连」或切换关键传输开关（绕过 VPN / Mock 模式）<br/>3. [高级协议配置弹窗 (`AdvancedEpdgDialogFragment`)](advanced_epdg_dialog.md) 在 `activeCalls > 0` 时保存了 `epdgHostOverride` / `apn` / `naiOverride` 变更 |
| **目标子页面** | 无（确认或取消后通过 `FragmentResult` 回传结果并关闭） |
| **对应代码类** | 弹窗：`io.github.anyims.ui.ActiveCallGuardDialogFragment`（基于 `MaterialAlertDialogBuilder`）<br/>守卫逻辑：`io.github.anyims.ui.model.UiActionGuard` (`SensitiveSlotAction` / `requiresActiveCallConfirmation`) |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------+
|  [警告图标]  正在通话                        |  <- MaterialAlertDialog Icon + Title
+--------------------------------------------+
|  SIM 1 当前有 1 路通话，关闭/重连/修改此项  |  <- BodyMedium (精简 1 句话)
|  会直接挂断。                               |
+--------------------------------------------+
|                        [ 取消 ]   [ 继续 ] |  <- Negative / Positive (colorError)
+--------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 「取消」按钮 | Dialog Negative Button | `DialogInterface.BUTTON_NEGATIVE` | 始终可用（作为安全默认项） | 回传 `confirmed = false`，关闭弹窗，保持当前通话与配置不变（调用方确保 Switch 状态已复位） |
| 「继续」（确认）按钮 | Dialog Positive Button（危险强调色 `R.color.status_error`） | `DialogInterface.BUTTON_POSITIVE` | 始终可用（通过 `AtomicBoolean` 防止重复派发） | 回传 `confirmed = true` 及原始 `requestKey` / `slotId` / `actionType`（及可选 `RESULT_PAYLOAD`），由调用方执行实际的禁用、重连或保存操作 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **CG-01** | 三类敏感动作文案精确区分 | `SensitiveSlotAction` 分别为 `DISABLE`、`RECONNECT`、`CRITICAL_CONFIG_CHANGE` | 弹窗正文清晰点名用户刚刚发起的具体动作（「关闭会直接挂断」/「重连会直接挂断」/「修改此项会重连并挂断」）以及精确的卡槽号和 `activeCalls` 数量 | 参数全部通过 `Bundle` (`arguments`) 传入：`ARG_SLOT_ID`、`ARG_ACTIVE_CALLS`、`ARG_ACTION`、`ARG_REQUEST_KEY` 及可选 `ARG_PAYLOAD`（用于旋转后无损回传待应用开关） |
| **CG-02** | **弹窗展示期间通话已自然挂断** | 弹出确认框后，对方挂断电话，`activeCalls` 变为 `0` | 用户无论点「继续」还是「取消」均安全无异常；若点「继续」正常执行目标动作 | 不因后台状态变化导致空指针或结果回调丢失 |
| **CG-03** | **用户点击弹窗外部遮罩或按返回键** | 用户通过手势返回取消 | 视同「取消」，绝不执行破坏性动作；调用方 Switch 保持原状态 | 在 `onCancel()` 统一发送 `confirmed = false` 结果 |
| **CG-04** | **快速连点「继续」** | 极端手速下短时间双击确认按钮 | 目标破坏性操作仅执行一次，不会重复调用 `disableSlot` / `reconnectSlot` | 弹窗内维护 `dispatched = AtomicBoolean(false)`，仅首次点击发送 `FragmentResult` |
| **CG-05** | **屏幕旋转 / 配置变更时弹窗处于打开状态** | 旋转屏幕导致宿主 Activity/Fragment 重建 | 弹窗完好保留并正常展示；用户确认后，`FragmentResultListener` 仍能准确接收结果并执行对应动作 | 使用 `setFragmentResult` / `setFragmentResultListener`（严禁把 Kotlin lambda 回调直接存为 Fragment 字段导致旋转后回调丢失！） |
| **CG-06** | **防止重复叠加多个通话确认弹窗** | 短时间内连续触发敏感动作 | 仅存在一个 `ActiveCallGuardDialogFragment` 实例 | 展示前固定 Tag（如 `"active_call_guard"`）并检查 `findFragmentByTag(tag) == null` |
| **CG-07** | **活跃通话为 0 时不误弹** | `activeCalls == 0` | 直接平滑执行关闭/重连/保存，绝不额外打扰用户 | 统一由 `UiActionGuard.requiresActiveCallConfirmation(activeCalls, action)` 判定，`activeCalls <= 0` 恒返回 `false` |
