# 诊断与实时日志（Diagnostics）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L1（一级主 Tab，Tab 2） |
| **文档路径** | `docs/pages/diagnostics.md` |
| **入口来源** | 底部导航栏点击「诊断」Tab |
| **目标子页面** | 1. [特权 SIM 探针诊断 (`SimProbeBottomSheet`)](diagnostics/sim_probe_sheet.md)<br/>2. [日志筛选与分享导出 (`LogFilterBottomSheet`)](diagnostics/log_detail_sheet.md) |
| **对应代码类** | 页面：`io.github.anyims.ui.DiagnosticsFragment`（`fragment_diagnostics.xml`）<br/>列表适配器：`io.github.anyims.ui.LogAdapter`（`item_log_entry.xml`）<br/>过滤引擎：`io.github.anyims.ui.model.LogFilterEngine`<br/>日志来源：`io.github.anyims.util.AnyImsLog` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|  诊断                                             |  <- MaterialToolbar
+--------------------------------------------------+
| [ SIM 探测 ] [ 刷新状态 ] [ 导出 ] [ 清空 ]        |  <- 快捷工具栏 (Horizontal Scroll)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [搜索图标] 搜索日志                      [X]  | |  <- Outlined TextInputLayout
| +----------------------------------------------+ |
| [ 全部* ] [ INFO ] [ WARN ] [ ERROR ]            |  <- SingleSelection ChipGroup
| [Tag: xxx (X)]                     128 / 128 条  |  <- 紧凑元数据行
+--------------------------------------------------+
| +----------------------------------------------+ |
| | 18:24:10.123 [I] NetEnv                      | |  <- RecyclerView (DiffUtil + Monospace)
| | Network changed: wifi(wlan0,val=true)...     | |     item_log_entry.xml
| |                                              | |
| |   (空态占位: 暂无日志 / 无匹配日志 + [重置])    | |  <- Empty State View (条件显示)
| |                                       [ ↓ ]  | |  <- FloatingActionButton (回到底部)
| +----------------------------------------------+ |
+--------------------------------------------------+
|    [ 总览 ]          [ 诊断* ]         [ 设置 ]   |  <- BottomNavigationView
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 「SIM 探测」快捷按钮 | `MaterialButton` (Filled Tonal) | `btn_diag_probe_sim` | 始终可用（600ms 防抖） | 打开 [SimProbeBottomSheet](diagnostics/sim_probe_sheet.md) 并自动发起异步特权 SIM 探测 |
| 「刷新状态」快捷按钮 | `MaterialButton` (Outlined) | `btn_diag_dump_status` | 始终可用（600ms 防抖） | 采集 `AnyImsService`、网络快照（含 TPROXY 检测结果）与双卡状态写入 `AnyImsLog`，弹出 `Snackbar`「已记录当前状态」 |
| 「导出」快捷按钮 | `MaterialButton` (Outlined) | `btn_diag_filter_export` | 始终可用（600ms 防抖） | 打开 [LogFilterBottomSheet](diagnostics/log_detail_sheet.md)，支持按 Tag 筛选、复制、系统分享导出与清空 |
| 「清空」快捷按钮 | `MaterialButton` (Text / Error) | `btn_diag_clear_log` | 当总日志条数 > 0 时可用；空日志时禁用 | 弹出二次确认后清空 `AnyImsLog`，刷新列表为空态并提示「已清空」 |
| 日志关键词搜索框 | `TextInputLayout` + `TextInputEditText` | `til_log_search` / `et_log_search` | 始终可用（带一键清除按钮 `endIconMode="clear_text"`） | 实时（带 150ms 输入节流）调用 `LogFilterEngine` 过滤日志列表（不区分大小写，同时匹配 Tag 与消息体） |
| 级别筛选芯片组 | `ChipGroup` (`singleSelection=true`, `selectionRequired=true`) | `chip_group_log_level` (`chip_level_all`, `chip_level_i`, `chip_level_w`, `chip_level_e`) | 始终可用，默认选中 `ALL` | 立即按所选级别重新过滤并更新条数统计（例如「42 / 180 条」，截断时显示「最近 X / 共 Y 条」） |
| 实时日志列表 | `RecyclerView` | `rv_logs` | 始终可用 | 使用 `ListAdapter + DiffUtil` 渲染结构化日志条目；支持长按单条日志复制该行内容；用户向上手动滑动时自动暂停「自动滚到底部」，滑回底部时恢复自动滚动 |
| 回到底部悬浮按钮 | `FloatingActionButton` (Small) | `fab_scroll_bottom` | 仅当列表非空且用户不在底部时平滑淡入显示 | 点击平滑滚动到最新日志底部，并重新开启自动跟随滚动 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **D-01** | 实时日志高频涌入（如 ePDG/SIP 握手刷屏） | 短时间内触发数十至上百条 `AnyImsLog` 回调 | 列表流畅不掉帧、无主线程 ANR；若处于底部则平滑跟随，若用户正在上翻查阅历史则保持阅读位置不被强行拉回 | 日志监听回调通过主线程节流合并（如 120ms coalescing），仅在后台或轻量过滤后调用 `LogAdapter.submitList(...)`；监控 `OnScrollListener` 维护 `autoScrollEnabled` 状态 |
| **D-02** | **空日志状态** | 刚清空日志或尚未产生任何日志 | 隐藏 `RecyclerView` 与 `fab_scroll_bottom`，展示居中的空态提示「暂无日志」；「清空」按钮置灰 | `result.totalCount == 0` 时显示 `R.string.diag_empty_title`（「暂无日志」）并隐藏 `btn_reset_log_filter` |
| **D-03** | **搜索/筛选无匹配结果** | 存在原始日志，但当前级别或关键词过滤后为空 | 展示空态提示「无匹配日志」，并提供「重置」动作按钮（`btn_reset_log_filter`） | 区分「无日志」与「无匹配」两种空态，点击重置将级别恢复 `ALL`、清空搜索词与 Tag 过滤 |
| **D-04** | **超大日志 / 异常超长单行保护** | 单行包含超长 HEX dump 或异常堆栈，或日志达到上限 600 行 | 列表正常渲染不卡顿、不触发 `TransactionTooLargeException` 或 OOM | `LogFilterEngine` 严格限制 `DEFAULT_MAX_LINES = 600`（与 `AnyImsLog.MAX_LINES` 匹配）；导出复制限制 `DEFAULT_MAX_EXPORT_CHARS = 90_000` 并捕获 `RuntimeException` |
| **D-05** | **非标准日志行 / 多行堆栈日志** | 日志包含换行或不符合 `HH:mm:ss.SSS [L/Tag] msg` 正则的行 | 不崩溃、不丢行，优雅降级归类为 `INFO` 级并保留原始文本显示 | `LogFilterEngine.parseLine` / `parseLines` 对不匹配正则的行回落为 `timestamp=""`、`level=INFO`、`tag=""`；单条含换行的续行继承首行 `level` 与 `tag` |
| **D-06** | **长按单条日志复制** | 用户长按 `RecyclerView` 中的某条日志 | 整行原始文本写入系统剪贴板，弹出 `Snackbar`「已复制」（失败提示「复制失败」） | 通过 `copyToClipboard` 写入 `ClipboardManager`，避免整页 `textIsSelectable` 导致 `RecyclerView` 滑动冲突与卡顿 |
| **D-07** | **点击「刷新状态」但无特权权限发送受保护广播** | 非特权安装环境下采集状态快照 | 不崩溃，仍在应用进程内直接汇总并打印当前状态快照至 `AnyImsLog` | 在 `UiExecutors.actionExecutor` 直接调用 `UiDiagnosticsHelper.dumpStatusToLog(appCtx)` 采集 `AnyImsService.instance`、`NetworkEnvironmentMonitor.refreshNow()` 与双卡 `VoWiFiSessionManager.getSlotStatus()`，不依赖受保护广播 |
| **D-08** | **快速连点「SIM 探测」或「导出」** | 600ms 内多次点击 | 仅打开一个 `BottomSheet`，不叠窗 | `ClickDebouncer(600L)` + `childFragmentManager.showUnique(tag)` 双重防护 |
| **D-09** | **清空日志与并发写入竞争** | 点击清空同时引擎仍在后台写日志 | 清空后立即清空视图，随后新产生的日志正常追加显示，无索引越界 | `AnyImsLog.clear()` 内置锁保护，`DiagnosticsFragment` 仅按全量 `snapshot()` 重建当前展示集合 |
| **D-10** | **屏幕旋转 / 深浅色切换 / 切换 Tab 后返回** | `Configuration` 变化或 Fragment 视图重建 | 保留已输入的搜索关键词、当前日志级别芯片与 Tag 过滤条件；返回本页时重新同步期间错过的日志 | 通过 `savedInstanceState` 保存 `selectedLevel`、`searchQuery`、`tagFilter`；在 `onStart()` 注册 `AnyImsLog` 监听并立即做一次全量 `snapshot()` 刷新，`onStop()` 反注册 |
| **D-11** | **软键盘弹出遮挡日志列表** | 焦点进入搜索框，IME 弹出 | 底部日志列表正确让出键盘高度，不遮挡输入框且可正常上下滚动查看结果 | 正确处理 `WindowInsetsCompat.Type.ime()`，并在点击列表滚动或清除搜索后允许收起软键盘 |
