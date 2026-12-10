# 关于 AnyIMS 与架构保障（About）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（`ModalBottomSheet` 模态底部抽屉） |
| **文档路径** | `docs/pages/settings/about.md` |
| **入口来源** | [设置与系统自检 (`SettingsFragment`)](../settings.md) 点击「关于 AnyIMS」入口行 |
| **目标子页面** | 无（叶节点信息展示抽屉，关闭后返回设置页） |
| **对应代码类** | 页面：`io.github.anyims.ui.AboutBottomSheet`（`sheet_about.xml`） |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView
|  [应用图标]  AnyIMS                        [关闭] |  <- Brand Header
|             v0.2.0 (2) · io.github.anyims        |  <- Version & Package (Monospace)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | 原生系统集成                                  | |  <- Outlined Card
| | 直接走系统原生电话和短信，无需额外拨号软件。   | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [安全图标] 紧急呼叫独立                        | |  <- Filled Tonal Card
| | 110 / 120 / 119 / 112 仍走手机原厂基带。       | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 卸载无残留                                    | |  <- Outlined Card
| | 关闭开关或卸载模块即可恢复原厂状态。           | |
| +----------------------------------------------+ |
+--------------------------------------------------+
| [     复制信息     ]                [   关闭   ]  |  <- Bottom Action Row
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部拖拽手柄 | `BottomSheetDragHandleView` | `drag_handle` | 始终可用 | 支持下拉关闭抽屉 |
| 「复制信息」按钮 | `MaterialButton` (Outlined) | `btn_about_copy_info` | 始终可用（600ms 防抖） | 将版本号（动态读取 `UiPackageInfo`）、包名、Android 版本、机型、特权/Hidden API 状态与架构摘要复制到剪贴板，弹出 `Toast`「已复制」（失败提示「复制失败」） |
| 「关闭」按钮（顶部图标 / 底部按钮） | `MaterialButton` (Icon / Filled) | `btn_about_close` / `btn_about_done` | 始终可用 | 关闭抽屉返回设置页 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **AB-01** | 正常展示版本与包信息 | 动态从 `UiPackageInfo.read(ctx)` 读取当前已安装版本（支持 Android 14+ / `minSdk = 34`） | 精准展示 `v0.2.0 (2) · io.github.anyims`，而非写死可能过期的静态文案；三张说明卡依次展示原生系统集成、紧急呼叫独立与卸载无残留 | 读取 `packageManager.getPackageInfo`，异常时安全回退 `BuildConfig.VERSION_NAME` / `BuildConfig.VERSION_CODE`；关闭卡槽或卸载模块会经 `CarrierConfigManager.overrideConfig(subId, null, false)` 清空该卡槽非持久化覆写并恢复原厂状态（同卡槽若同时使用 Pixel IMS / Shizuku IMS 覆写工具需留意） |
| **AB-02** | 点击「复制信息」 | 用户需要提交 Bug 反馈或记录环境 | 剪贴板写入脱敏环境摘要（不含 IMSI/号码/私密 IP），提示「已复制」 | 绝不在关于页摘要中泄露用户 IMSI、电话号码或运营商私网 IP；`copyToClipboard` 包裹 `try/catch` |
| **AB-03** | **快速连点「复制版本与环境摘要」** | 600ms 内连续点击 | 防抖过滤多余点击，不连续叠弹多个 `Toast`/`Snackbar` | `ClickDebouncer("about_copy")` |
| **AB-04** | **横屏 / 折叠屏 / 无障碍大字体** | 内容高度超过当前屏幕视口 | 抽屉主体包裹在 `NestedScrollView` 中，紧急呼叫隔离与零残留说明完整可读，底部按钮清晰可见不被手势条遮挡 | 文本行均使用 `wrap_content`，正确消费 `navigationBars` `WindowInsets` |
| **AB-05** | **屏幕旋转 / 系统深浅色切换** | 抽屉打开期间系统主题或方向切换 | 自动适配浅色/深色与 Material You 动态色彩，不崩溃、不泄漏 | 无持有外部 Activity 强引用或异步线程 |
