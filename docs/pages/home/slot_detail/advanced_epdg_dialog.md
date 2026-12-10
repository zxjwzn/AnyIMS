# 高级 ePDG / APN / NAI / SMSC 覆盖配置（Advanced ePDG Dialog）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L3（三级模态表单弹窗 `DialogFragment`） |
| **文档路径** | `docs/pages/home/slot_detail/advanced_epdg_dialog.md` |
| **入口来源** | [卡槽详情与传输策略 (`SlotDetailActivity`)](../slot_detail.md) 点击「运营商参数」卡片或其「编辑」按钮 |
| **目标子页面** | [通话中防误触二次确认 (`ActiveCallGuardDialogFragment`)](active_call_guard_dialog.md)（当存在活跃通话且修改了关键参数时拦截） |
| **对应代码类** | 弹窗：`io.github.anyims.ui.AdvancedEpdgDialogFragment`（`dialog_advanced_epdg.xml`）<br/>校验器：`io.github.anyims.ui.model.SlotConfigValidator`、`io.github.anyims.ui.model.UiActionGuard` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------+
|  运营商参数（SIM 1）                         |  <- MaterialAlertDialog Title
+--------------------------------------------+
|  +--------------------------------------+  |
|  | ePDG 地址（留空自动）                 |  |  <- Outlined TextInputLayout
|  | epdg.epc.mnc015.mcc234.pub.3gpp...   |  |     (singleLine, errorEnabled)
|  +--------------------------------------+  |
|  [红色行内校验错误提示：仅非法时显示]        |
|                                            |
|  +--------------------------------------+  |
|  | APN（默认 ims）                       |  |  <- Outlined TextInputLayout
|  | ims                                  |  |
|  +--------------------------------------+  |
|                                            |
|  +--------------------------------------+  |
|  | NAI 账号（留空自动）                  |  |  <- Outlined TextInputLayout
|  | 023415...@nai.epc.mnc015...          |  |
|  +--------------------------------------+  |
|                                            |
|  +--------------------------------------+  |
|  | 短信中心 SMSC（留空自动）             |  |  <- Outlined TextInputLayout
|  | +447785016005 或 Hex PDU             |  |
|  +--------------------------------------+  |
+--------------------------------------------+
|  [ 恢复默认 ]            [ 取消 ]  [ 保存 ] |  <- Neutral / Negative / Positive
+--------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| ePDG 主机覆盖输入框 | `TextInputLayout` + `TextInputEditText` | `til_epdg_host` / `et_epdg_host` | 始终可输入 | 实时调用 `SlotConfigValidator` 校验：允许留空；非空需为合法 FQDN、IPv4 或无方括号 IPv6，非法时展示行内错误 |
| IMS APN 输入框 | `TextInputLayout` + `TextInputEditText` | `til_ims_apn` / `et_ims_apn` | 始终可输入 | 实时校验：必填（1..64 字符，仅允许 `[A-Za-z0-9.-]`，不含空格），非法时展示行内错误 |
| NAI 身份覆盖输入框 | `TextInputLayout` + `TextInputEditText` | `til_nai_override` / `et_nai_override` | 始终可输入 | 实时校验：允许留空；非空需满足无空白字符且为严格 `user@domain` 格式 |
| SMSC 短信中心输入框 | `TextInputLayout` + `TextInputEditText` | `til_smsc_override` / `et_smsc_override` | 始终可输入 | 实时校验：允许留空；非空需满足 `^\+?[0-9]{5,18}$` 或偶数长度（`6..36`）合法十六进制 SMSC PDU |
| 「恢复默认」按钮 | Dialog Neutral Button | `DialogInterface.BUTTON_NEUTRAL` | 始终可用（已为默认值时提示「已是默认配置」） | 一键将表单 4 项重置为：`ePDG = ""`、`APN = "ims"`、`NAI = ""`、`SMSC = ""`（草稿态，需点「保存」生效） |
| 「取消」按钮 | Dialog Negative Button | `DialogInterface.BUTTON_NEGATIVE` | 始终可用 | 若 `UiActionGuard.hasAdvancedFieldsChanged(...) == false`，直接关闭；若存在未保存修改，弹出「放弃修改？」二次确认框（「继续编辑」/「放弃」） |
| 「保存」按钮 | Dialog Positive Button | `DialogInterface.BUTTON_POSITIVE` | 当全部 4 个字段校验通过（`validation.isValid == true`）时启用；任一字段非法时禁用或点击拦截并聚焦首个错误字段 | 校验通过后：若 `st.enabled && st.activeCalls > 0 && hasCriticalConfigChanged(old, new)`，弹出 [ActiveCallGuardDialogFragment](active_call_guard_dialog.md)；否则持久化配置，通过 `FragmentResult` 通知 `SlotDetailActivity` 刷新并关闭弹窗 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **AE-01** | **ePDG 主机输入非法格式** | 输入包含协议前缀（如 `https://epdg.example.com`）、空格、路径、方括号或非法符号 | `til_epdg_host.error` 实时显示具体原因（如「不要填协议头或路径」「不能包含空格」「请输入合法域名或 IP」）；禁用保存 | 由 `SlotConfigValidator.validate(...)` 统一校验，并在 `onStart()` 重写按钮监听，禁止非法时关闭弹窗 |
| **AE-02** | **ePDG 主机合法输入** | 留空、标准 FQDN（如 `epdg.epc.mnc015.mcc234.pub.3gppnetwork.org`）、IPv4（`1.2.3.4`）或无方括号 IPv6（`2001:db8::1`） | 清除 `til_epdg_host.error`，允许保存 | 保存前自动执行 `.trim()` 去除首尾不可见空白 |
| **AE-03** | **IMS APN 留空、含空格或超长（>64 字符）** | 用户删空 APN 或输入 `ims net` / 65 字符 | `til_ims_apn.error` 实时显示具体原因（如「APN 不能为空」「最多 64 个字符」「只能包含字母、数字、. 和 -」） | 强制重写 `PositiveButton` 点击监听，非法状态下绝不关闭弹窗 |
| **AE-04** | **NAI 输入缺失 `@` 或包含空格** | 输入 `234150001234`、`@domain`、`user@` 或 `user @domain.com` | `til_nai_override.error` 实时显示「格式应为 user@domain」/「不能包含空格」/「@ 后需为合法域名」 | 严格校验单个 `@` 分隔、合法用户名字符与合法 FQDN realm |
| **AE-05** | **SMSC 输入非法字母或过短号码** | 输入 `abc`、`+123`、奇数位或长度字节不符的十六进制 | `til_smsc_override.error` 实时显示「请输入号码（如 +447785016005）或十六进制 SMSC」 | 支持 E.164/数字号码（`^\+?[0-9]{5,18}$`）及 6..36 位偶数长度 3GPP Hex PDU（校验长度字节、TON/NPI 与 BCD 拨号位） |
| **AE-06** | **存在未保存修改时点击「取消」或物理返回键** | `UiActionGuard.hasAdvancedFieldsChanged(...) == true` | 拦截关闭，弹出轻量确认框「放弃修改？」/「修改尚未保存。」提供「继续编辑」与「放弃」 | 弹窗设置 `isCancelable = false` 与 `setCanceledOnTouchOutside(false)` 并注册 `dialog.onBackPressedDispatcher` 回调拦截返回键 |
| **AE-07** | **无任何修改直接点击「保存」或「取消」** | 草稿与原始配置完全一致（忽略首尾空格后一致） | 直接关闭弹窗，**不触发** `VoWiFiSessionManager.updateSlotConfig`，避免无意义重连 | `UiActionGuard.hasAdvancedFieldsChanged(...)` 为 `false` 时直接 `dismissAllowingStateLoss()` |
| **AE-08** | **通话中保存了关键字段变更（ePDG / APN / NAI）** | `st.enabled == true && st.activeCalls > 0 && hasCriticalConfigChanged(old, new)` | 弹出 [ActiveCallGuardDialogFragment](active_call_guard_dialog.md) 警示「SIM N 当前有 X 路通话，修改此项会重连并挂断。」；若用户取消，则停留在编辑弹窗保留草稿 | 严格区分关键字段（`epdgHostOverride` / `apn` / `naiOverride` 会触发 `VoWiFiSlotController` 重连）与非关键字段（仅改 `smscOverride` 不重建隧道，无需中断通话告警） |
| **AE-09** | **通话中仅修改 SMSC 覆盖（非关键字段）** | 仅 `smscOverride` 改变，`epdg`/`apn`/`nai` 未变 | 直接保存生效，**不弹出**通话中断警告，不中断当前通话 | `hasCriticalConfigChanged` 不包含 `smscOverride`（与 `VoWiFiSlotController.onConfigUpdated` 判定逻辑严格一致） |
| **AE-10** | **屏幕旋转 / 深浅色切换时弹窗正在编辑** | 用户输入了一半内容后旋转屏幕 | 保留全部 4 个输入框当前的未保存草稿内容与实时错误提示，不重置回旧配置 | `onSaveInstanceState` 保存 4 个草稿字符串，`onCreateDialog` 优先恢复草稿并重新触发一次校验 |
| **AE-11** | **点击「恢复自动默认」后又反悔** | 点击「恢复自动默认」清空覆盖值，但尚未点「保存」 | 仅更新界面输入框，未落盘；若此时点「取消」且原本有自定义值，触发未保存放弃确认，选择放弃后原配置保持不变 | 保证「恢复默认」可撤销，符合直觉 |
| **AE-12** | **软键盘遮挡底部输入框** | 聚焦到最下方 SMSC 输入框，小屏设备软键盘弹起 | 弹窗内部采用 `NestedScrollView` / `ScrollView`，输入焦点自动滚动可见，底部操作栏不被遮挡 | 布局外层包裹可滚动容器 |
