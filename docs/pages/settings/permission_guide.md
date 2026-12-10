# 权限与特权环境向导（Permission Guide）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（`ModalBottomSheet` 模态底部抽屉） |
| **文档路径** | `docs/pages/settings/permission_guide.md` |
| **入口来源** | 1. [设置与系统自检 (`SettingsFragment`)](../settings.md) 点击自检卡片或「权限与特权向导」入口<br/>2. [概览主页 (`HomeFragment`)](../home.md) 点击顶部权限/特权告警横幅 |
| **目标子页面** | 系统运行时权限弹窗 / 系统应用详情设置页（`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`） |
| **对应代码类** | 页面：`io.github.anyims.ui.PermissionGuideBottomSheet`（`sheet_permission_guide.xml`）<br/>健康度评估：`io.github.anyims.ui.model.UiActionGuard` (`EnvironmentHealth` / `evaluateEnvironmentHealth`) |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView
|  权限与环境                                [关闭] |  <- Header Row
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [✓] 系统特权安装                        正常 | |  <- Checklist Card (统一中文大白话)
| | -------------------------------------------- | |
| | [✓] 系统隐藏接口                        正常 | |
| | -------------------------------------------- | |
| | [✓] 电话配置权限                        正常 | |
| | -------------------------------------------- | |
| | [✓] SIM 鉴权权限                        正常 | |
| | -------------------------------------------- | |
| | [✓] 读取手机状态                        正常 | |
| | -------------------------------------------- | |
| | [!] 通话麦克风                          缺失 | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 需要通过 Root 模块安装 (仅缺特权时显示)        | |  <- Conditional Root Guide Card
| | 请在 KernelSU / Magisk / APatch 刷入 AnyIMS   | |
| | 模块并重启。                                  | |
| +----------------------------------------------+ |
+--------------------------------------------------+
| [                   授予权限                   ]  |  <- Filled Button (全部就绪时: 权限已就绪)
| [                   系统设置                   ]  |  <- Outlined Button
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 6 项环境/权限状态清单 | 逐行状态视图（图标 + 中文大白话标题 + 状态文本） | `iv_check_privileged`/`tv_status_privileged`, `iv_check_hidden_api`/`tv_status_hidden_api`, `iv_check_modify_phone`/`tv_status_modify_phone`, `iv_check_read_priv_phone`/`tv_status_read_priv_phone`, `iv_check_read_phone`/`tv_status_read_phone`, `iv_check_record_audio`/`tv_status_record_audio` | 只读实时状态展示，每次 `onResume()` 自动重新检测 | 以绿色「正常」或红色（关键特权）/琥珀色（非关键/运行时权限）「缺失」直观标识每一项的真实运行态 |
| 非特权 Root 模块安装指引卡 | `MaterialCardView` (Error Container) | `card_root_install_guide` | 仅当 `isPrivilegedApp == false` 或任一特权权限（`MODIFY_PHONE_STATE` / `READ_PRIVILEGED_PHONE_STATE`）未授予或 Hidden API 受限时 `VISIBLE`，全部就绪时 `GONE` | 提示「需要通过 Root 模块安装：请在 KernelSU / Magisk / APatch 刷入 AnyIMS 模块并重启。」 |
| 「授予权限」按钮 | `MaterialButton` (Filled) | `btn_grant_runtime_perms` | 当 `RECORD_AUDIO` 或 `READ_PHONE_STATE` 未授予时启用（600ms 防抖）；两项均已授予时显示「权限已就绪」并禁用 | 使用 `ActivityResultContracts.RequestMultiplePermissions` 一次性申请缺失的 `RECORD_AUDIO` / `READ_PHONE_STATE`；若已永久拒绝则展示提示引导点击「系统设置」 |
| 「系统设置」按钮 | `MaterialButton` (Outlined) | `btn_open_app_settings` | 始终可用（600ms 防抖） | 跳转系统 `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`（`package:io.github.anyims`），供用户手动授予被永久拒绝的权限或检查省电白名单 |
| 「关闭」按钮 | `MaterialButton` (Icon) | `btn_perm_guide_close` | 始终可用 | 关闭抽屉并通过 `FragmentResult` 通知父页面（首页或设置页）立刻刷新健康状态 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **PG-01** | 全部 6 项检查通过（标准 Root 模块安装后） | 特权标记、Hidden API 与全部 4 项权限均通过 | 全部显示绿色「正常」，隐藏 Root 安装指引卡，「授予权限」按钮置灰为「权限已就绪」，底部保留「系统设置」供按需检查 | 权限核验清单与 `AndroidManifest.xml` 及 `privapp-permissions-io.github.anyims.xml` 保持 1:1 严格一致 |
| **PG-02** | **仅缺 `RECORD_AUDIO` 或 `READ_PHONE_STATE` 且首次点击授权** | 运行时权限未授予且未永久拒绝 | 拉起系统标准权限授权对话框；用户同意后对应行立刻变绿，按钮状态实时更新，关闭抽屉后首页横幅立即消失 | 通过 `registerForActivityResult(RequestMultiplePermissions())` 回调立刻调用 `refreshAudit()` 并设置 `FragmentResult` |
| **PG-03** | **用户拒绝一次运行时权限** | 系统返回 `DENIED` 且 `shouldShowRequestPermissionRationale == true` | 抽屉不关闭，显示提示「语音通话需要麦克风权限，可重试或去系统设置开启」，仍可再次点击授权 | 不循环强弹系统弹窗，保持温和可控 |
| **PG-04** | **用户勾选「不再询问」/ 两次拒绝（永久拒绝）** | 系统直接回调 `DENIED` 且 `shouldShowRequestPermissionRationale == false` | 明确显示「权限被永久拒绝，请在系统设置中开启。」 | `PermissionPromptPrefs` 在 DE 存储记录已发起请求标记，Direct Boot 下亦可准确识别永久拒绝态，绝不出现点击无响应 |
| **PG-05** | **用户跳转系统应用设置页手动授权后按返回键** | 回到 `PermissionGuideBottomSheet` 触发 `onResume()` | 自动重新执行全部 6 项检测，刚手动打开的权限行立刻更新为绿色「正常」 | `onResume()` 无条件触发 `refreshAudit()` |
| **PG-06** | **非特权安装（普通 `adb install` 未装模块）** | `isPrivilegedApp == false` 且 `MODIFY_PHONE_STATE` / `READ_PRIVILEGED_PHONE_STATE` 未授予 | 对应行标红「缺失」，展开 Root 模块安装指引卡；**切勿**错误尝试用 `requestPermissions` 申请特权权限 | 严格区分「系统特权权限（只能靠 priv-app 白名单）」与「运行时危险权限（可弹窗申请）」 |
| **PG-07** | **Android 14+ 模块刷入校验、挂载同步与 TPROXY 观测** | 安装要求 Android 14+（API 34+，`minSdk = 34`），`module/customize.sh` 在刷入时校验 `API >= 34`；`module/service.sh` 开机自动将 `/system_ext/priv-app/AnyIMS/AnyIMS.apk` 同步为 `/data/app` 更新、自动 `pm grant` 并启动零空载 `ip monitor rule link` + Toybox `sed -nE` 定向过滤的 TPROXY 探针 | 已具备特权且正常时无需任何手动命令；Android 14 以下刷入会直接中止并明确提示需 Android 14+；异常时重刷模块并重启即可恢复 `SYSTEM | UPDATED_SYSTEM_APP | PRIVILEGED` | 与真实 `module/customize.sh` 与 `module/service.sh` 行为一致 |
| **PG-08** | **跳转系统应用设置失败（极端定制系统）** | `openAppDetailsSettings` 捕获 `ActivityNotFoundException` | 不崩溃，展示提示「无法打开系统设置，请手动前往应用权限开启」 | `openAppDetailsSettings` 包裹 `try/catch` 返回 `Boolean` |
| **PG-09** | **横屏 / 小屏设备展示 6 项清单 + 修复卡片** | 内容超出单屏高度 | 包裹在 `NestedScrollView` 内顺畅滑动，底部操作按钮栏固定或可完整滚出，不被系统手势条遮挡 | 消费底部 `navigationBars` `WindowInsets` |
| **PG-10** | **屏幕旋转 / 配置变更** | 抽屉展开期间旋转屏幕 | 实时重建并立即重新执行 6 项检测，无泄漏 | 全部状态从系统实时探测，不依赖不可序列化的临时对象 |
