# 自动切换上网卡（Auto Data SIM Priority）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（独立二级管理 `Activity`，`directBootAware="true"`，`exported="false"`，`parentActivityName=".ui.MainActivity"`） |
| **文档路径** | `docs/pages/settings/auto_data_sim.md` |
| **入口来源** | [设置与系统自检 (`SettingsFragment`)](../settings.md) 点击「自动切换上网卡」入口行（`row_auto_data_sim`） |
| **目标子页面** | 添加历史卡多选抽屉（`AutoDataSimPickerBottomSheet`，`sheet_auto_data_sim_picker.xml`） |
| **对应代码类** | 页面与排序列表：`io.github.anyims.ui.AutoDataSimActivity`（`activity_auto_data_sim.xml`）、`io.github.anyims.ui.AutoDataSimPriorityAdapter`（`item_auto_data_priority_card.xml`）、`io.github.anyims.ui.AutoDataSimPickerBottomSheet`<br/>纯 JVM 映射：`io.github.anyims.ui.model.AutoDataSimUiMapper`<br/>后端存储与策略：`io.github.anyims.config.AutoDataSimModels` / `AutoDataSimStore`、`io.github.anyims.engine.AutoDataSimPolicy` / `AutoDataSimController` |

---

## 2. 大致布局（极简 Material 3 视觉草图）

```text
+--------------------------------------------------+
| [<-] 自动切换上网卡                          [应用] |  <- MaterialToolbar (开启且有卡时显示「应用」)
+--------------------------------------------------+
| +----------------------------------------------+ |
| | 启用自动切换                           (===O) | |  <- 统一主控卡（独立启用/关闭总开关）
| | 当前：中国移动 · 卡槽 2                       | |     单行精简实时状态（异常/延后时着色提示）
| | -------------------------------------------- | |  <- 以下子选项仅在总开关开启时展开，关闭时收起
| | [    仅换卡/切卡时    |      始终覆盖      ]  | |     二选一模式按钮（记忆上次选择）
| | -------------------------------------------- | |
| | 跳过禁搜网卡                           (===O) | |     单行紧凑开关（默认开启）
| +----------------------------------------------+ |
|                                                  |
| 优先级（3）                              [+ 添加] |  <- 单行分组栏（无冗长提示副文）
| +----------------------------------------------+ |
| | ≡  1  Holafly eSIM                 [ 历史卡 ] | |  <- 紧凑两行卡片 + 单枚状态徽章
| |       ****0204 · eSIM               ↑  ↓  ×  | |
| +----------------------------------------------+ |
| | ≡  2  VOXI英国卡           [ 卡槽 1 · 已跳过 ] | |
| |       ****7135 · eSIM               ↑  ↓  ×  | |
| +----------------------------------------------+ |
| | ≡  3  中国移动             [ 卡槽 2 · 上网卡 ] | |
| |       ****2582 · 实体卡             ↑  ↓  ×  | |
| +----------------------------------------------+ |
+--------------------------------------------------+
```

---

## 3. 控件与交互清单

| 控件 | ID | 行为说明 |
| :--- | :--- | :--- |
| **顶部「应用」按钮** | `MENU_ID_APPLY_NOW` | 仅当总开关开启且优先级列表非空时可见；点击立即按当前优先级触发一次切换 |
| **「启用自动切换」总开关** | `row_auto_data_enable` / `switch_auto_data_enable` | 独立控制功能启用或关闭（不与触发策略混用）；关闭时收起下方模式/选项区但保留已排序列表与 `lastActiveMode`，重新开启自动恢复上次选择的触发模式 |
| **触发模式二选一** | `toggle_auto_data_mode` (`btn_mode_on_sim_change` / `btn_mode_always`) | 仅在总开关开启时显示：<br/>- **仅换卡/切卡时 (`ON_SIM_CHANGE`)**：仅在插拔实体卡、启用/切换 eSIM 或关机离线换卡导致在位卡集合变化时自动切换，平时系统内手动改卡不覆盖；<br/>- **始终覆盖 (`ALWAYS_ENFORCE`)**：监听系统默认数据卡变更与 `multi_sim_data_call`，偏离最高可用优先级卡即自动切回 |
| **「跳过禁搜网卡」开关** | `row_skip_blocked` / `switch_skip_blocked` | 仅在总开关开启时显示，默认开启：若高优先级在位卡已开启「禁止搜索信号」，自动顺延到下一张未禁搜网的在位优先级卡，并在卡片右侧以琥珀色 `卡槽 N · 已跳过` 标注 |
| **优先级卡片列表** | `rv_priority_cards` / `btn_add_priority_card` | 紧凑两行卡片：行 1 为拖拽手柄 + 序号 + 卡名 + 单枚状态徽章（`卡槽 N · 上网卡` / `卡槽 N · 已跳过` / `卡槽 N` / `历史卡`），行 2 为精简元信息（`****尾号 · eSIM/实体卡`）+ `↑` / `↓` / `×` 按钮；支持长按手柄拖拽排序 |
| **添加历史卡抽屉** | `AutoDataSimPickerBottomSheet` | 仅展示尚未加入优先级列表的已记忆在位卡与历史/已下载 eSIM，支持多选批量添加与右上角刷新扫描 |

---

## 4. 底层安全护栏

- **静态广播冷唤醒**：`SimEventWakeReceiver`（`directBootAware="true"`）在 `AndroidManifest.xml` 静态监听 `SIM_STATE_CHANGED`、`ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED` 与 `CARRIER_CONFIG_CHANGED`，即便 `AnyImsService` 解绑后进程被系统回收，EasyEUICC / 系统切卡时也能直接冷拉起进程并串行完成卡配置同步与上网卡切换。
- **仅管理加入列表的卡**：未加入优先级列表的卡（如高价漫游卡）不会被自动选中。
- **通话中安全延后**：任意卡槽存在活跃通话（VoWiFi 或蜂窝）时自动延后（`DEFERRED_ACTIVE_CALL`），挂断后补执行，避免打断 Cross-SIM 通话。
- **切 eSIM 瞬态保护、防基线污染与防抖熔断**：检测到 `SIM_STATE_NOT_READY`、未就绪 ICCID、`SimProfileManager` 切卡/首次同步尚未完成或 `CellularSearchController` 处于 `APPLYING` 时，通过 `hasPendingProfileOrBlockTransition` 暂缓决策（`TRANSIENT_SIM_LOADING`）并保留旧基线、触发有界重试，避免旧卡禁搜网状态污染新卡基线；切换完成后由 `NetworkEnvironmentMonitor.refreshNow()` 主动广播给跨卡 VoWiFi；连续 3 次切换失败进入 60s 冷却防死循环。
- **开机顺序**：`BootReceiver` 按 `SIM 档案同步 → 单卡禁搜网 → 自动切换上网卡 → VoWiFi 恢复` 顺序执行。
- **纯特权接口**：经 `/system_ext/priv-app` `MODIFY_PHONE_STATE` 调用 `SubscriptionManager.setDefaultDataSubId(int)`（回落 `ISub.setDefaultDataSubId(int)`），零运行时 `su`、Direct Boot 兼容。
