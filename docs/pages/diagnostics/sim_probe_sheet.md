# 特权 SIM 探针诊断（SIM Probe Sheet）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（`ModalBottomSheet` 模态底部抽屉） |
| **文档路径** | `docs/pages/diagnostics/sim_probe_sheet.md` |
| **入口来源** | [诊断与实时日志 (`DiagnosticsFragment`)](../diagnostics.md) 点击「SIM 探测」快捷按钮 |
| **目标子页面** | 无（叶节点诊断抽屉，关闭后返回诊断页，探针输出已自动同步写入 `AnyImsLog`） |
| **对应代码类** | 页面：`io.github.anyims.ui.SimProbeBottomSheet`（`sheet_sim_probe.xml`）<br/>后端探测：`io.github.anyims.sim.PrivilegedSimProbe` |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView
|  SIM 探测                                  [关闭] |  <- Header Row
+--------------------------------------------------+
|  ▓▓▓▓▓ 探测中… / USIM 鉴权正常                   |  <- LinearProgressIndicator + Status
+--------------------------------------------------+
| +----------------------------------------------+ |
| | AnyIMS PoC 1: Privileged SIM Access Probe    | |  <- Scrollable Monospace Output Card
| | Active subscriptions: 2                      | |
| | --- Slot 0 (subId=1, Vodafone UK, 23415) --- | |
| |   [1] getSubscriberId(): PASS -> 234150***   | |
| |   [2] getIccAuthentication(USIM): PASS       | |
| +----------------------------------------------+ |
+--------------------------------------------------+
| [   复制   ]                        [   重测   ]  |  <- Bottom Action Row
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部拖拽手柄 | `BottomSheetDragHandleView` | `drag_handle` | 始终可用 | 支持下拉关闭抽屉（探测中途关闭安全取消回调，不崩溃、不泄漏） |
| 「关闭」按钮 | `MaterialButton` (Icon) | `btn_probe_close` | 始终可用 | 关闭抽屉返回诊断页 |
| 探测进度指示器 | `LinearProgressIndicator` (`indeterminate=true`) | `progress_sim_probe` | 探测执行期间 `VISIBLE`，完成或出错后 `GONE` | 明确反馈异步 APDU 交互正在进行，防止界面假死感 |
| 探针结果文本区 | `TextView` (`fontFamily="monospace"`, 位于 `NestedScrollView` 内) | `tv_probe_output` | 只读滚动展示 | 显示 `PrivilegedSimProbe.runProbe()` 返回的脱敏结构化报告（IMSI 自动脱敏为前 6 后 3 位），支持滚动阅读 |
| 「复制」按钮 | `MaterialButton` (Outlined) | `btn_probe_copy` | 仅当探测完成且输出文本非空时启用；探测中禁用 | 将完整探针报告复制到系统剪贴板并弹出 `Toast`「已复制」 |
| 「重测」按钮 | `MaterialButton` (Filled Tonal) | `btn_probe_rerun` | 探测空闲时启用（600ms 防抖）；正在探测中禁用，防止并发占满 SIM 逻辑通道 | 再次在 `UiExecutors.probeExecutor` 独立后台单线程执行 `PrivilegedSimProbe(appContext).runProbe()` 并刷新结果 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **SP-01** | 正常打开抽屉并完成探测 | 已获特权权限且插入 1~2 张 SIM 卡 | 自动显示加载条；1~3 秒后进度条消失，展示每张卡的 `getSubscriberId`（脱敏）、`getIccAuthentication(USIM/ISIM)`、USIM/ISIM 逻辑通道与 AKA 响应（`SW=9862` 明确代表成功触达卡内 AKA 引擎） | 打开后自动触发后台单线程 `ExecutorService` 运行 `PrivilegedSimProbe(appContext).runProbe()`，严禁在主线程执行同步 Binder/APDU 通信 |
| **SP-02** | **探测中途用户滑动关闭抽屉或按返回键** | 后台 APDU 尚未返回时 `BottomSheet` 被销毁 | 页面立即平滑关闭，后续后台任务返回时不崩溃、不触发 `IllegalStateException`、不泄漏 View/Context | 后台使用 `applicationContext` 与代际令牌 `probeSeq`；回调切主线程前严格检查 `isAdded && _binding != null && seq == activeSeq`；`PrivilegedSimProbe` 内部 `finally` 块始终保证释放 SIM 逻辑通道（`iccCloseLogicalChannel`） |
| **SP-03** | **设备未插入任何 SIM 卡（双卡均空）** | `activeSubscriptionInfoList` 为空 | 进度条结束，报告明确显示 `Active subscriptions: 0`，状态栏呈琥珀色提示「未检测到 SIM 卡」 | 正常返回报告不崩溃；允许用户插卡后点击「重测」 |
| **SP-04** | **非特权安装 / 缺少 `READ_PRIVILEGED_PHONE_STATE` 或 `MODIFY_PHONE_STATE`** | `getSubscriberId` / `getIccAuthentication` / `iccOpenLogicalChannel` 抛出 `SecurityException` | 报告逐项列出 `FAIL -> SecurityException`，状态栏呈红色提示「探测异常，请检查特权权限」 | `PrivilegedSimProbe` 已对每一步单独 `try/catch Throwable`，UI 进一步识别报告中是否包含 `FAIL ->` / `ERROR` / `SecurityException` 渲染直观状态色 |
| **SP-05** | **普通实体卡无 ISIM 应用（仅含 USIM）** | `iccOpenLogicalChannel(ISIM)` 返回非 `STATUS_NO_ERROR` | 报告如实显示 `ISIM` 状态且 USIM 通道显示 `PASS`，状态栏呈绿色提示「USIM 鉴权正常」 | 避免用户看到卡内无独立 ISIM 误以为故障 |
| **SP-06** | **快速连点「重新探测」** | 探测尚未完成或刚完成 600ms 内连续点击 | 探测期间按钮保持禁用状态，完成后走 600ms 防抖，杜绝多并发占满 UICC 逻辑通道（部分 SIM 卡最多仅支持 3~4 个并发逻辑通道） | `isRunning` 状态锁 + `ClickDebouncer("sim_probe_rerun")` |
| **SP-07** | **屏幕旋转 / 深浅色切换** | 探测完成或探测中旋转屏幕 | 若已有探针结果，保留已显示文本不丢失；若处于探测中，旋转后继续展示或安全重跑，不引发窗口泄漏 | 通过 `savedInstanceState` 缓存 `lastProbeReport` 字符串 |
| **SP-08** | **复制失败或空报告保护** | 报告为空或剪贴板异常 | 报告为空时「复制报告」按钮禁用；剪贴板异常时安全捕获并提示「复制失败」 | `try/catch` 包裹 `ClipboardManager.setPrimaryClip` |
