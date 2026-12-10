# 日志筛选与分享导出（Log Filter & Export Sheet）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（`ModalBottomSheet` 模态底部抽屉） |
| **文档路径** | `docs/pages/diagnostics/log_detail_sheet.md` |
| **入口来源** | [诊断与实时日志 (`DiagnosticsFragment`)](../diagnostics.md) 点击「导出」快捷按钮 |
| **目标子页面** | 系统分享面板（`Intent.createChooser(ACTION_SEND)`） |
| **对应代码类** | 页面：`io.github.anyims.ui.LogFilterBottomSheet`（`sheet_log_filter.xml`）<br/>过滤与导出引擎：`io.github.anyims.ui.model.LogFilterEngine`<br/>日志源：`io.github.anyims.util.AnyImsLog` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView
|  筛选与导出                                [关闭] |  <- Header Row
|  匹配 42 / 186 条                                |  <- Live Count Subtitle
+--------------------------------------------------+
|  级别                                            |  <- LabelLarge
|  [ 全部* ]  [ INFO ]  [ WARN ]  [ ERROR ]        |  <- SingleSelection ChipGroup
|                                                  |
|  +--------------------------------------------+  |
|  | 按标签筛选（如 Engine）                [X]  |  |  <- Outlined TextInputLayout
|  +--------------------------------------------+  |
|  [NetEnv] [SlotCtrl] [Status] [SimProbe]         |  <- Quick Filter Chips
+--------------------------------------------------+
|  [                    应用                    ]   |  <- Filled MaterialButton
|  [      复制      ]        [      分享      ]     |  <- Outlined / Tonal Buttons
|  [                  清空全部                  ]   |  <- TextButton (Error Color)
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 日志级别选择芯片组 | `ChipGroup` (`singleSelection=true`, `selectionRequired=true`) | `chip_group_sheet_level` (`chip_sheet_all`, `chip_sheet_i`, `chip_sheet_w`, `chip_sheet_e`) | 始终可用，初始化与诊断页当前级别同步 | 切换级别后实时重新计算匹配条数并刷新顶部副标题与按钮可用状态 |
| 组件 Tag 过滤输入框 | `TextInputLayout` + `TextInputEditText` | `til_sheet_tag_filter` / `et_sheet_tag_filter` | 始终可用（含 `clear_text` 按钮） | 输入组件 Tag 子串（不区分大小写）实时更新匹配条数预览 |
| 快捷 Tag 芯片组 | `ChipGroup`（动态生成） | `chip_group_quick_tags` | 始终可用 | 优先展示当前日志中存在的常用组件标签（`NetEnv`、`SlotCtrl`、`Status`、`SimProbe`、`AnyImsService`、`VoWiFiMgr`）并补充最多 8 个动态标签；点击直接填入 Tag 输入框 |
| 「应用」按钮 | `MaterialButton` (Filled) | `btn_sheet_apply_filter` | 始终可用（600ms 防抖） | 通过 `FragmentResult` 将选中的级别与 Tag 过滤条件回传给 `DiagnosticsFragment` 并关闭抽屉 |
| 「复制」按钮 | `MaterialButton` (Outlined) | `btn_sheet_copy_logs` | 始终可点（600ms 防抖）；0 条匹配时弹 `Toast`「没有可导出的日志」 | 调用 `LogFilterEngine.formatForExport(...)` 生成带版本头的纯文本写入剪贴板，弹出 `Toast`「已复制 N 条」 |
| 「分享」按钮 | `MaterialButton` (Filled Tonal) | `btn_sheet_share_logs` | 始终可点（600ms 防抖）；0 条匹配时弹 `Toast`「没有可导出的日志」 | 生成纯文本并唤起 `Intent.ACTION_SEND` (`text/plain`) 分享选择器；超过 `90_000` 字符自动保留尾部最新日志并在异常时自动降级复制到剪贴板 |
| 「清空全部」按钮 | `MaterialButton` (Text, `colorError`) | `btn_sheet_clear_all` | 总日志条数 > 0 时启用（600ms 防抖）；无日志时禁用 | 弹出二次确认「清空日志？」确认后调用 `AnyImsLog.clear()`，通知诊断页刷新并提示「已清空」 |
| 「关闭」按钮 | `MaterialButton` (Icon) | `btn_sheet_close` | 始终可用 | 关闭抽屉不修改诊断页原有筛选状态 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **LF-01** | 打开抽屉时同步当前筛选条件 | 诊断页已选中「警告 W」并输入关键词或 Tag | 抽屉自动回显对应的级别芯片、当前 Tag 条件与精确的匹配条数预览（结合诊断页搜索词一并计算） | 通过 `arguments` 传入 `ARG_LEVEL`、`ARG_TAG`、`ARG_QUERY` |
| **LF-02** | **空日志或筛选结果为空时点击复制/分享** | `result.entries.isEmpty() == true` | 不写入空字符串到剪贴板，不拉起空分享；弹出 `Toast`「没有可导出的日志」 | 在操作前显式检查 `result.entries.isEmpty()` 并给出反馈 |
| **LF-03** | **超大日志复制到剪贴板或通过 Intent 分享** | 600 行高密度日志拼接后接近或超过 Binder 传输阈值 | 绝不触发 `TransactionTooLargeException` 闪退；自动应用导出安全长度保护并保留最新尾部日志；若 `startActivity` 抛 `RuntimeException` 自动改存剪贴板提示「日志较大，已复制到剪贴板」 | `LogFilterEngine.formatForExport(entries, header, maxChars = DEFAULT_MAX_EXPORT_CHARS)` (`90_000`) + `try/catch (RuntimeException)` 兜底 |
| **LF-04** | **系统无任何支持 `text/plain` 分享的目标应用（精简 ROM / 锁屏环境）** | `startActivity(chooser)` 抛出 `ActivityNotFoundException` | 不闪退，自动降级复制到剪贴板并提示「无法分享，已复制到剪贴板」 | `try/catch (ActivityNotFoundException)` 降级调用 `copyToClipboard` |
| **LF-05** | **清空日志确认防误触** | 用户点击「清空全部」 | 弹出确认框「清空日志？」/「将清除当前所有日志。」，确认后执行 `AnyImsLog.clear()` 并通过 `FragmentResult` 同步诊断页刷新 | 避免正在排查 ePDG/SIP 问题时手滑误删关键现场日志 |
| **LF-06** | **Tag 输入前后带空格或大小写混合** | 用户输入 `" slotctrl "` | 自动 `.trim()` 且不区分大小写匹配 `SlotCtrl[s0]` / `SlotCtrl[s1]` | 复用 `LogFilterEngine.filterLines(...)` 纯 JVM 规则，保证与诊断页列表 100% 一致 |
| **LF-07** | **快速连点应用 / 复制 / 分享 / 清空按钮** | 600ms 内多次点击 | 仅响应首次点击，不叠开多个选择器或确认弹窗 | `ClickDebouncer(600L)` 分别按 `log_sheet_apply`、`log_sheet_copy`、`log_sheet_share`、`log_sheet_clear` 防抖 |
| **LF-08** | **屏幕旋转 / 深浅色切换** | 抽屉打开时配置变更 | 保留已修改但尚未点击「应用」的级别与 Tag 输入值，计数准确更新 | 由 `View` 状态与 `savedInstanceState` 恢复，关闭或旋转无内存泄漏 |
