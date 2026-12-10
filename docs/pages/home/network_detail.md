# 网络环境与路由决策详情（Network Detail）

## 1. 页面元信息

| 属性 | 说明 |
| :--- | :--- |
| **页面层级** | L2（`ModalBottomSheet` 模态底部抽屉） |
| **文档路径** | `docs/pages/home/network_detail.md` |
| **入口来源** | [概览主页 (`HomeFragment`)](../home.md) 点击「当前网络环境」概览卡片 |
| **目标子页面** | 无（叶节点只读诊断抽屉，关闭后返回概览主页） |
| **对应代码类** | 页面：`io.github.anyims.ui.NetworkDetailBottomSheet`（`sheet_network_detail.xml`）<br/>数据源：`io.github.anyims.net.NetworkEnvironmentMonitor` (`NetworkSnapshot` / `TrackedNetwork`)、`io.github.anyims.net.TproxyDetector`<br/>状态映射：`io.github.anyims.ui.model.UiStateMapper` (`mapNetwork` / `explainSlotTransport`) |

---

## 2. 大致布局（Material 3 视觉草图）

```text
+--------------------------------------------------+
|                    ========                      |  <- BottomSheetDragHandleView
|  网络详情                             [刷新] [关闭] |  <- Header Row
+--------------------------------------------------+
| +----------------------------------------------+ |
| | [Wi-Fi]  Wi-Fi                    [ 正常 ]   | |  <- Outlined Card
| | wlan0 · IPv4/IPv6                            | |     (Monospace)
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [以太网] 以太网                   [ 正常 ]   | |  <- Outlined Card (未连接时 GONE)
| | eth0 · IPv4                                  | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | [蜂窝]   蜂窝数据                 [ 正常 ]   | |  <- Outlined Card
| | rmnet_data0 · IPv4/IPv6 · 数据卡 Sub 2       | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 系统 VPN：未开启                             | |  <- Outlined Card
| | TPROXY / 透明代理：未检测到                   | |     (检测到时高亮琥珀色 + 放行提示)
| | 飞行模式：关闭                               | |
| +----------------------------------------------+ |
|                                                  |
| +----------------------------------------------+ |
| | 卡槽选路                                      | |  <- Filled Tonal Card
| | SIM 1 · Vodafone UK        [ Wi-Fi · wlan0 ] | |
| | 走 Wi-Fi（wlan0）                            | |
| | -------------------------------------------- | |
| | SIM 2 · 中国移动           [ Wi-Fi · wlan0 ] | |
| | 走 Wi-Fi（wlan0）                            | |
| +----------------------------------------------+ |
+--------------------------------------------------+
```

---

## 3. 可交互控件清单

| 控件名称 | Material 3 控件类型 | 建议 ID | 可用 / 禁用条件 | 预期操作响应 |
| :--- | :--- | :--- | :--- | :--- |
| 顶部拖拽手柄 | `BottomSheetDragHandleView` | `drag_handle` | 始终可用 | 支持手势下滑关闭抽屉 |
| 「刷新」按钮 | `MaterialButton` (Icon / Text) | `btn_net_refresh` | 始终可用（600ms 防抖） | 在 `UiExecutors.actionExecutor` 后台线程调用 `NetworkEnvironmentMonitor.refreshNow()` 重新拉取系统全部网络接口、`LinkProperties` 与 TPROXY 状态，回主线程刷新抽屉内容 |
| 「关闭」按钮 | `MaterialButton` (Icon) | `btn_net_close` | 始终可用 | 关闭 `BottomSheet` 返回概览主页 |

---

## 4. 全量用户操作与异常 / 边界情况处理矩阵

| 编号 | 场景 / 用户操作 | 触发条件 / 边界状态 | 预期 UI 反馈 | 代码级处理逻辑 |
| :--- | :--- | :--- | :--- | :--- |
| **ND-01** | 抽屉打开期间实时网络/数据卡切换（断 Wi-Fi、开关 VPN/飞行模式、**切换默认数据 SIM** 或 SIM 热插拔） | `NetworkEnvironmentMonitor` 推送新 `NetworkSnapshot`（含 `ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED` 与 `OnSubscriptionsChangedListener`） | 抽屉内所有网卡状态、蜂窝「数据卡 Sub X」、VPN/TPROXY/飞行模式标志与双卡推荐选路决策实时刷新，无需重新打开 | 在 `onStart()` 注册 `NetworkEnvironmentMonitor.addListener` 与 `VoWiFiSessionManager.addStatusListener`，`onStop()` 反注册；回调前校验 `isAdded && _binding != null` |
| **ND-02** | **Wi-Fi 处于 Captive Portal（需网页认证）** | `bestWifi.isCaptivePortal == true` | Wi-Fi 状态徽章呈琥珀色「需登录」；分卡槽决策跳过认证页 Wi-Fi，优先尝试以太网或 Cross-SIM，无替代网络时显示「Wi-Fi 需网页登录，已暂停连接」 | 直接调用 `snapshot.recommendForSlot(targetSubId, cfg.allowCrossSim, cfg.allowSameSimCellular)` 与 `UiStateMapper.explainSlotTransport(...)` 对齐后端真实决策优先级 |
| **ND-03** | **未验证但非 Portal 的 Wi-Fi（如内网/屏蔽 Google 204 探测）** | `bestWifi.isValidated == false && !isCaptivePortal && (hasIpv4 || hasIpv6)` | Wi-Fi 状态徽章显示「未验证」；若无更优验证网络，分卡槽决策显示「尝试走未验证 Wi-Fi（wlanX）」 | 与 `NetworkSnapshot.recommendForSlot` 第 4 条兜底分支 100% 一致，避免用户误以为未验证 Wi-Fi 一定不可用 |
| **ND-04** | **飞行模式开启 + 手动打开 Wi-Fi** | `airplaneModeOn == true && bestWifi != null` | 环境标志显示「飞行模式：开启」；分卡槽决策显示「飞行模式走 Wi-Fi（wlanX）」 | 提醒用户飞行模式不阻碍 Wi-Fi 下的软件 ImsService 注册 |
| **ND-05** | **飞行模式开启且无任何网络（完全断网）** | `bestWifi == null && bestEthernet == null && bestCellular == null` | Wi-Fi / 蜂窝显示「未连接」（以太网卡片隐藏）；分卡槽决策显示「飞行模式中，请打开 Wi-Fi」或「当前无可用网络」 | 无空指针崩溃，所有可空 `TrackedNetwork` 优雅回显「未连接」 |
| **ND-06** | **Cross-SIM 备用通话触发判定与默认数据卡即时切换** | Wi-Fi/以太网不可用，蜂窝已验证，且 `defaultDataSubId != targetSubId` | 对非数据卡显示「借副卡流量（Sub X · rmnet...）」；若该卡关闭了 `allowCrossSim`，则标示「副卡流量可用，未开启「没 Wi-Fi 时借副卡流量」」；切换系统默认数据卡时立即重新评估 | `NetworkEnvironmentMonitor` 监听 `ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED` 即时刷新 `defaultDataSubId`；逐卡加载 `AnyImsConfigStore.load(ctx, slotId)` 后传入 `explainSlotTransport` |
| **ND-07** | **默认数据卡与目标卡为同一张 SIM 且无 Wi-Fi** | `defaultDataSubId == targetSubId` | 若 `allowSameSimCellular == false`：明确解释「当前为本卡流量，未开启「允许用本卡流量连接」」；若已开启：显示「使用本卡流量（rmnet...）」 | 完整体现 `recommendForSlot` 策略差异 |
| **ND-08** | **单卡或无卡状态下的决策展示** | `SubscriptionManager` 返回空或仅单卡（或无 `READ_PHONE_STATE` 权限） | 未插卡的槽位显示「SIM N · 未插卡」、决策「未插卡」，不崩溃 | `UiSimHelper` 安全捕获 `SecurityException`，`effectiveSubId` 回退为 `-1` |
| **ND-09** | **系统 VPN 与 TPROXY / Root TUN 透明代理检测** | `vpnActive == true` 或 `tproxyActive == true` 或 `rootTunActive == true` | 分别清晰显示：`系统 VPN：已开启/未开启` 与 `TPROXY / 透明代理`（自动区分「已放行本应用 / UDP 500/4500 已放行」蓝色提示与「未放行，需放行 AnyIMS 或 UDP 500/4500」琥珀色警告）；卡槽选路附注明确区分系统 VPN 直连与透明代理状态 | `module/service.sh` 通过零空载开销的 `ip monitor rule link` 与 Toybox `sed -nE` 定向过滤（`filter_mangle_rules` / `filter_nft_rules`，剥离大段 CIDR 噪点并放宽至 1200 行，避免 250 行截断）将快照原子写入 DE `tproxy_probe.txt`（同属主与 SELinux MCS 上下文）；App 经 `FileObserver` + `TproxyDetector.parseRootProbeFile()`（512 KB 上限，支持多端口/范围/`nft counter`/否定规则）无 `su` 解析，规避 Android 14+ `priv_app` SELinux `NETLINK_ROUTE` 限制 |
| **ND-10** | **横屏 / 小屏设备内容超高** | 抽屉高度受限于视口 | 抽屉内容包裹 `NestedScrollView`，可流畅上下滚动，且底部留出系统导航栏 `WindowInsets` 间距 | 避免底部决策卡片被手势条裁切或内容无法滚全 |
| **ND-11** | **快速连点「立即刷新」** | 600ms 内连续点击 | 防抖过滤重复调用，避免高频触发 `ConnectivityManager.allNetworks` 枚举 | `ClickDebouncer("net_detail_refresh")` |
