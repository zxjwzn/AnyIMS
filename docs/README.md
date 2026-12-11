# AnyIMS GUI/UX 设计与交互规范（v0.2.0）

> 面向 **Android 14+（API 34+，含 Android 16 / HyperOS 3）纯 Root 软件 `ImsService` VoWiFi 与 Cross-SIM 备用通话** 应用的完整原生 **Material 3 (Material You)** 图形界面架构、视觉规范与全量边界处理文档。

---

## 1. 文档目录树（严格层级映射）

本规范严格遵循**同级页面同目录、一页一文档、子页面嵌套同名目录**规则，与实际页面导航层级 1:1 映射：

```text
docs/
├── README.md                                  # 全局信息架构、导航图、Material 3 设计 Token 与全局异常/防呆规则
└── pages/
    ├── home.md                                # [L1 Tab 1] 概览主页（HomeFragment）
    ├── diagnostics.md                         # [L1 Tab 2] 诊断与实时日志（DiagnosticsFragment）
    ├── settings.md                            # [L1 Tab 3] 设置与系统自检（SettingsFragment）
    ├── home/
    │   ├── slot_detail.md                     # [L2 Activity] 卡槽详情与传输策略（SlotDetailActivity）
    │   ├── network_detail.md                  # [L2 BottomSheet] 网络环境与路由决策详情（NetworkDetailBottomSheet）
    │   └── slot_detail/
    │       ├── advanced_epdg_dialog.md        # [L3 Dialog] 高级 ePDG/APN/NAI/SMSC 覆盖配置（AdvancedEpdgDialogFragment）
    │       └── active_call_guard_dialog.md    # [L3 Dialog] 通话中防误触二次确认（ActiveCallGuardDialogFragment）
    ├── diagnostics/
    │   ├── sim_probe_sheet.md                 # [L2 BottomSheet] 特权 SIM 探针诊断（SimProbeBottomSheet）
    │   └── log_detail_sheet.md                # [L2 BottomSheet] 日志筛选与分享导出（LogFilterBottomSheet）
    └── settings/
        ├── sim_profiles.md                    # [L2 Activity] 已记忆的 SIM 卡管理（SimProfilesActivity）
        ├── sim_profiles/
        │   └── sim_profile_edit_sheet.md      # [L3 BottomSheet] 编辑 SIM 卡配置（SimProfileEditBottomSheet）
        ├── auto_data_sim.md                   # [L2 Activity] 自动切换上网卡与优先级（AutoDataSimActivity）
        ├── permission_guide.md                # [L2 BottomSheet] 权限与特权环境向导（PermissionGuideBottomSheet）
        └── about.md                           # [L2 BottomSheet] 关于 AnyIMS 与架构保障（AboutBottomSheet）
```

---

## 2. 产品定位与底层能力对齐

GUI 所有状态展示、开关与操作均严格绑定到后端真实能力，不虚构未实现功能：

| 后端模块 | 代码路径 | 真实能力与 GUI 映射 |
| :--- | :--- | :--- |
| 持久化配置存储 | `io.github.anyims.config.AnyImsConfigStore` | 基于 Device-Encrypted (`createDeviceProtectedStorageContext`) 的全局配置 `autoRestoreOnBoot`（默认 `true`）与按卡槽（Slot 0/1）配置：`enabled`、`disableCellularSearch`（默认 `false`，独立于 VoWiFi 开关）、`allowCrossSim`、`allowSameSimCellular`、`vpnBypassBindUnderlying`、`epdgHostOverride`、`apn`、`naiOverride`、`smscOverride`、`mockLoopbackMode`；内置原子 `updateLock` 与 `onSlotConfigSavedListener` 钩子将所有用户/引擎变更实时镜像至当前绑定卡档案（`saveWithoutProfileSync` / `updateWithoutProfileSync` 供内部切卡落盘防回环） |
| SIM / eSIM 切卡记忆与自动切换 | `io.github.anyims.config.SimProfileModels` / `SimProfileStore`、`io.github.anyims.engine.SimProfileSwitchPolicy` / `SimProfileManager` | 按 SIM 卡而非物理卡槽持久记忆全部 10 项配置及自定义备注名（`SimCardProfile` / `SimCardConfig`）：<br/>① 隐私脱敏稳定标识（`SimCardIdentity`）：规范化 ICCID 单向 SHA-256 前 16 位十六进制 `iccid:<16hex>`（仅存末 4 位 `iccidTail` 供展示），无 ICCID 回退 `imsi:<16hex>`，就绪兜底 `sub:<subId>`，**日志零原始 ICCID/IMSI**；<br/>② Direct Boot DE 存储（`SimProfileStore`，`anyims_sim_profiles`）：纯 JVM 零依赖 R8 安全 JSON 编解码（`SimProfileCodec`）、全局 `autoSwitchBySimProfile`（默认 `true`）、每卡槽 `bound_card_slot_*`、已删历史卡墓碑 `dismissed_card_keys` 与无竞态 `withAtomicTransaction` 原子事务；<br/>③ 纯 JVM 策略引擎（`SimProfileSwitchPolicy`）：首次升级无感迁移旧卡槽配置（`MIGRATE_FROM_LEGACY_SLOT`）；切换至未记忆新 eSIM（如 VOXI → Holafly）保留旧卡配置并对新卡下发安全默认 `SAFE_DEFAULT`（`enabled=false`, `disableCellularSearch=false`）；切回已记忆卡支持同槽/跨槽恢复并按 6 种 `RuntimeApplyOrder`（如 `BLOCK_CELLULAR_THEN_ENABLE_VOWIFI` 保全 HSS 下行路由、`DISABLE_VOWIFI_THEN_RESTORE_CELLULAR` 先关 VoWiFi 再恢复搜网）有序生效；切卡瞬态空槽挂起不破坏旧卡档案（`HOLD_TRANSIENT_EMPTY`）、通话中延迟切卡（`DEFER_ACTIVE_CALL`）、防错写映射守卫（`decideConfigMutationTarget`）；<br/>④ 预发现未激活 eSIM / 历史卡：在独立单线程 `AnyIMS-SimProfile` 监听 `OnSubscriptionsChangedListener` 与 `ACTION_SIM_STATE_CHANGED`，合并 `activeSubscriptionInfoList` + `accessibleSubscriptionInfoList` + 反射 `getAllSubscriptionInfoList()`，经 `sanitizeCarrierName` 剔除 `"无服务"`/`"只能拨打紧急求助电话"` 等瞬态占位符后安全预入库 |
| 单卡禁止搜索信号 | `io.github.anyims.engine.CellularSearchController` / `CellularSearchPolicy` | 独立于 VoWiFi 开关的单卡蜂窝搜网屏蔽，纯 Root `/system_ext/priv-app` 特权电话接口（零运行时 `su`、零 SIM 闪存写入、绝不调用单槽破坏性的 `setRadioForSubscriber` 或 `setForbiddenPlmns`）：<br/>① 单卡主路径 `MODEM_DISABLE`：`TelephonyManager.enableModemForSlot(slotId, false/true)` + `isModemEnabledForSlot` 轮询核验，`<1s` 生效、零搜网且保留 USIM/ISIM AKA 鉴权、VoWiFi/Cross-SIM 及另一卡槽驻网；<br/>② 全卡均禁快速路径 `RADIO_POWER_OFF`：当所有有效 SIM 均启用禁搜网（高通 DSDS 禁止关闭最后 1 个逻辑 Modem 导致 `enableModemForSlot` 返回 `false`，或单卡手机）时，对全部有效订阅同步调用 `@SystemApi TelephonyManager.requestRadioPowerOffForReason(USER)`，`<1s` 关闭蜂窝射频（消除 60 秒手动选网阻塞、零乒乓、零「所选网络不可用」通知、保留 Wi-Fi / 蓝牙 / SIM AKA 与 VoWiFi）；仅恢复其中一卡时按「先启目标卡 Modem → 预锁其余禁搜网槽位 → 全局 `clearRadioPowerOffForReason(USER)`（飞行模式关闭时）→ 二次校验」无缝回退对端为 `MODEM_DISABLE`；<br/>③ 兜底路径 `MANUAL_PLMN_00101`：仅当异常 HAL 前两级均失败时在串行线程回退 `setNetworkSelectionModeManual("00101", false)`；<br/>④ 内置三层紧急呼叫自动恢复（隔离注册 `OutgoingEmergencyCallListener` + `ACTION_EMERGENCY_CALL_STATE_CHANGED`/`ACTION_EMERGENCY_CALLBACK_MODE_CHANGED` + `CallStateListener` 内检 `TelecomManager.isInEmergencyCall()`，120s 保护窗口全局启用 Modem 并清除射频关闭原因且不改写用户配置）、通话中自动延迟（`PENDING_CALL_IDLE`）、`ACTION_AIRPLANE_MODE_CHANGED` 退出飞行模式自动重放及 `LOADED`/`READY` 门控 15s 防抖基带 SSR 自动重放 |
| 状态机与按需接管策略 | `io.github.anyims.engine.VoWiFiPolicy` / `VoWiFiSlotController` | 6 种引擎状态（`DISABLED`、`WAITING_NETWORK`、`CONNECTING_EPDG`、`REGISTERING_IMS`、`REGISTERED`、`RECONNECTING_BACKOFF`）、指数退避（2s→4s→8s→15s→30s→60s）、通话中延迟切网与延迟 SA 密钥重协商（`pendingHandoff` / `pendingRekeyReconnect`，挂断后自动执行无感重连 `isSeamlessHandoff = true`）、关键配置变更自动重连；`CarrierOverridePolicy` 按需控制 `CarrierConfig` 接管（无可用 Wi-Fi/跨卡网络时保持原厂 VoLTE/VoNR 待机 `isStandbyOnStockIms`，瞬断提供 3s 释放宽限 `CARRIER_RELEASE_GRACE_MS`，通话中永不释放；注：关闭或释放卡槽时调用 `CarrierConfigHelper.applyForSlot(..., enableOverride = false)` 传入 `null` 会清空该卡槽全部非持久化 `CarrierConfig` 覆写，同卡槽混用 Pixel IMS / Shizuku IMS 覆写工具时需留意，另一卡槽不受影响）；运行时确认运营商无公网 ePDG（`UNSUPPORTED_CARRIER_PREFIX`）自动关闭卡槽并恢复原厂 IMS |
| 进程级编排器 | `io.github.anyims.engine.VoWiFiSessionManager` | `enableSlot` / `enableSlotDetailed`（返回 `ENABLED_CONNECTING` / `ENABLED_STANDBY_STOCK` / `REJECTED_UNSUPPORTED_CARRIER` / `FAILED_PRIVILEGE_OR_SIM`）、`disableSlot`、`reconnectSlot`、`updateSlotConfig`、`getSlotStatus`、`addStatusListener` 实时推送；单卡禁搜网入口 `setCellularSearchDisabled`、`getCellularBlockSnapshot`、`addCellularBlockListener` / `removeCellularBlockListener`、`restoreAllCellularSearch` 及通话数联动转发 `onActiveCallCountChanged`；以及 `handleKeepaliveAlarm` / `onStandbyNetworkWake` 后台调度入口 |
| 运营商 ePDG 预检 | `io.github.anyims.net.CarrierEpdgSupportChecker` | 按 SIM MCC/MNC 推导标准 3GPP FQDN（`epdg.epc.mncXXX.mccXXX.pub.3gppnetwork.org`），在已验证网络上结合公网对照域名（`dns.alidns.com`、`one.one.one.one`）区分 `SUPPORTED` / `UNSUPPORTED_NO_EPDG` / `UNKNOWN_TRANSIENT`（受 2.5s 超时保护；填写自定义 ePDG 或启用模拟模式时自动跳过） |
| Doze 保活与待机自动唤醒 | `io.github.anyims.net.DozeKeepaliveManager`、`io.github.anyims.engine.VoWiFiAlarmReceiver`、`io.github.anyims.net.StandbyNetworkWakeReceiver` | 使用 `AlarmManager.setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, ...)`（`SecurityException` 时自动降级 `setAndAllowWhileIdle`）替代会随 CPU 休眠冻结的 `Thread.sleep()` 和会触发内核 XFRM 截包的 `UDP_ENCAP_ESPINUDP`，调度 4 类保活：ESP NAT-T（25s）、SIP TCP CRLF（45s）、SIP Re-REGISTER（`regExpiresSec / 2` 钳制至 60–3600s）与客户端主动 IKEv2 DPD（120s，`AlarmKind.IKE_DPD`）；`VoWiFiAlarmReceiver`（`directBootAware="true"`, `exported="false"`）在 `onReceive()` 同步获取 5s 局部 WakeLock 后经 `goAsync()` 移交 `VoWiFiSlotController.onKeepaliveAlarm()`（持有分类型 4s/8s/20s/4s WakeLock 并通过 2s latch 等待下次闹钟排期完成）。待机唤醒由 `StandbySlotState` / `StandbyWakePlan` / `computeStandbyWakePlan` 仅在存在原厂待机卡槽（`enabled && !carrierOverrideActive`）时按当前缺失的传输通道分别注册显式 `FLAG_MUTABLE` 持久化 `PendingIntent`（Wi-Fi `req=1001`：`TRANSPORT_WIFI + INTERNET + VALIDATED`；蜂窝 `req=1002`：`TRANSPORT_CELLULAR + INTERNET + VALIDATED`，指向 `StandbyNetworkWakeReceiver`，8s WakeLock），规避 Android `ConnectivityService` 匹配后 5s 自动释放问题并在唤醒后经 `onStandbyWakeTriggered()` 重置缓存、无待机卡槽时自动注销 |
| 用户态 ESP 隧道、主动 DPD 与可靠 TCP | `io.github.anyims.tunnel.EspTunnel`、`TcpStreamState`、`IkeTunnelLiveness` | 纯用户态 IPv4/IPv6 ESP 隧道（兼容 UDP 4500 NAT-T 与 UDP 500 直连控制面、可选 RFC 3329 内层 SIP IPsec 传输模式）；`IkeTunnelLiveness` 驱动 120s 周期客户端主动 IKEv2 DPD（12s 应答超时、连续 2 次超时 `DECLARE_DEAD` 触发重连，校验 SPI 与 SK 载荷防伪造）；收到 ePDG `CREATE_CHILD_SA`（SK=46 / SKF=53）时回复 RFC 7296 `TEMPORARY_FAILURE(43)` 并回调 `onRekeyRequested` 避免中断通话；`TcpStreamState` 提供 32 位回绕安全可靠 TCP（有界 64 段发送 RTO 队列 400→800→1600→3200→5000ms / 最多 5 次重试由 `AnyIMS-TcpRTO` 200ms 轮询，及 16 段 / 64 KB 有界乱序重组与重叠裁剪 / 重复 ACK / 乱序 FIN 消费） |
| 3GPP IMS SIP 与媒体协商 | `io.github.anyims.sip.ImsSipClient`、`io.github.anyims.media.SdpCodec` / `RtpAudioEngine` | 外部调度模式下响应 `performTcpKeepaliveStep()` / `performReRegisterStep()`；通话期间自动延迟周期 SIP Re-REGISTER（挂断后经 `AnyIMS-DeferredReReg` 补发）；401 重认证前自动轮换内层 SIP IPsec 客户端 SPI；支持 3GPP QoS `precondition`（`SdpCodec.buildOffer(includePreconditions)` / `180..189` 后置 `UPDATE` + 来电/通话中 `UPDATE` SDP 重协商实时更新 RTP）；MO SMS 使用 `phone-context` 规范化 URI 与含 `+g.3gpp.smsip` 的 `Contact` 头；`RtpAudioEngine` 在 `VOICE_COMMUNICATION` 录音会话上显式挂载硬件 `AcousticEchoCanceler` 与 `NoiseSuppressor` 并在 `finally` 中优先释放 |
| 原生 3GPP SMS 与状态报告 | `io.github.anyims.ims.SoftImsSmsImpl`、`io.github.anyims.sms.Sms3gppCodec` | 透传 3GPP TS 24.011 `RP-DATA` 与 TS 23.040 原始 TPDU；通过 `MoSmsSerializationGate` 在 `smsIoExecutor` 串行等待上行长短信分片 `RP-ACK`（30s 超时 / 31s 串行等待 + 早到报告缓冲），独立 `mtReportExecutor` 发送下行 `RP-ACK`/`RP-ERROR` 避免被 MO 等待阻塞；`PendingMtTokenStore` 60s TTL 自动清理未确认令牌；识别 `SMS-STATUS-REPORT`（`TP-MTI=0x02`）经 `onSmsStatusReportReceived` 转发至系统短信并由 `acknowledgeSmsReport` 回传 `RP-ACK`/`RP-ERROR(41)` |
| 多网络与 SIM 订阅监控 | `io.github.anyims.net.NetworkEnvironmentMonitor`、`TproxyDetector` | 追踪 Wi-Fi、Ethernet、Cellular、系统 VPN、飞行模式与 Captive Portal / Validated / IPv4/IPv6 / 地址指纹；通过 `ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED`（`RECEIVER_EXPORTED`）即时感知默认数据卡切换并重算 `recommendForSlot(...)` Cross-SIM 选路，同时监听 `SubscriptionManager.OnSubscriptionsChangedListener` 感知 SIM 卡热插拔/订阅变化；通过 `service.sh` `ip monitor rule link` + Toybox `sed -nE` 定向规则过滤（`filter_mangle_rules` / `filter_nft_rules`，剥离大段 CIDR 噪点并放宽至 1200 行，彻底消除 250 行截断）原子写入 DE `tproxy_probe.txt` + `FileObserver` 零空载无 `su` 探测 TPROXY（512 KB 读取上限，支持多端口/范围/`nft counter`/否定规则与 UID / UDP 500+4500 放行判定）与 Root TUN |
| 特权 SIM 探针 | `io.github.anyims.sim.PrivilegedSimProbe` | 异步检测 `getSubscriberId`（IMSI 脱敏）、`getIccAuthentication(USIM/ISIM, EAP_AKA)`、USIM/ISIM 逻辑通道 APDU（`EF_IMSI`、`EF_AD`、`EF_DOMAIN`、`AUTHENTICATE`） |
| 实时日志引擎 | `io.github.anyims.util.AnyImsLog` | 内存 600 行环形缓冲 + DE 存储异步落盘（`anyims_poc1.log`，256KB 轮转），格式 `HH:mm:ss.SSS [I/W/E/Tag] msg` |
| 分阶段开机自恢复与卸载还原 | `io.github.anyims.engine.BootReceiver`（含 `BootRestoreTracker`）+ `module/service.sh` + `module/uninstall.sh` | 统一通过 `BootRestoreTracker` 承接原生 `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED` 与 `service.sh` 开机 Root 兜底触发的 `ACTION_BOOT_RESTORE`（并自动放行 MIUI/HyperOS `MIUIOP(10008)` 自启动，绕过国产 ROM `BroadcastQueueInjector` 拦截与 `pm install` 同步重启，对已恢复卡槽幂等跳过）：开机入口先调用 `SimProfileManager.cancelPendingAutoSyncForBoot()` 消除冷启动竞态，并在计算 `cellularPlan` / `voWifiPlan` **之前**执行 `SimProfileManager.syncActiveSlotsForBoot`（关机换卡后按新卡档案恢复而非套用旧卡配置）；**独立追踪 VoWiFi 卡槽与单卡「禁止搜索信号」卡槽**（优先执行 `cellularPlan` 再执行 `voWifiPlan`，即使所有卡槽均关闭 VoWiFi，单卡禁搜网也会独立恢复或清理），锁屏前未就绪卡槽（如 SIM PIN 锁或基带未就绪）自动留待解锁后重试（最多 6 次×3s）；若解锁广播在首轮恢复中到达，登记单次延迟重触发（`retriggerPending`）串行补跑；当 `autoRestoreOnBoot == false` 时同时清理重启前残留的 `enabled` 与 `disableCellularSearch` 标记、保持原厂 IMS 并主动恢复逻辑基带与自动选网（防厂商 RIL 缓存导致重启后失联）；卸载模块时 `module/uninstall.sh` 在 `pm uninstall` 前广播 `ACTION_RESTORE_ALL_CELLULAR` 并等待 2 秒，确保所有卡槽搜网恢复、卸载无残留 |
| 控制广播 | `io.github.anyims.poc.PocControlReceiver` | 支持 `ACTION_STATUS`（含 `SimProfiles: autoSwitch=... remembered=...` 全局摘要、每卡槽脱敏 `card=<cardKey>(****XXXX)[<label>]` 与 `cellBlock=<state>/<backend>`）、`ACTION_BOOT_RESTORE`、`ACTION_SET_CELLULAR_BLOCK`（`slot`/`disable`）、`ACTION_RESTORE_ALL_CELLULAR`、`ACTION_ENABLE_VOWIFI`、`ACTION_DISABLE_VOWIFI`、`ACTION_RECONNECT`、`ACTION_SET_CONFIG`、`ACTION_PROBE_SIM` 等（受 `MODIFY_PHONE_STATE` 保护） |
| 兼容基线、R8 与 CI/CD | `app/build.gradle.kts`、`app/proguard-rules.pro`、`module/customize.sh`、`.github/workflows/quality.yml`、`.github/workflows/release.yml`、`scripts/ci/*` | 明确要求 **Android 14+（`minSdk = 34` / API 34+）**，由 `module/customize.sh` 在刷入时拦截 API < 34；Release 启用 R8 混淆与资源压缩（~2.79 MB APK / ~1.24 MB Root 模块 ZIP）并保留全部清单组件（含 `SimProfilesActivity`）、`io.github.anyims.ims.**` 与 `CellularSearchController$*` 的 `TelephonyCallback` 监听器，支持 `ANYIMS_KEYSTORE_*` 签名（未设时回落 debug）；`quality.yml` 自动验证 `sh -n`/`shellcheck`、架构与版本一致护栏、零编译警告（`-Panyims.warningsAsErrors=true`）、158 项纯 JVM 单测、`:app:lintDebug`、Debug/Release 构建与 DEX 零泄漏审计；`release.yml` 在推送 `v*.*.*` 标签时校验版本一致性、全量质检并自动发布带 `SHA256SUMS.txt` 的 GitHub Release（模块 ZIP + Release/Debug APK） |

---

## 3. 信息架构与导航图

应用宿主为单 `MainActivity`（`AppCompatActivity`，`launchMode="singleTop"`，`directBootAware="true"`），采用 **Top App Bar (`MaterialToolbar`) + 3 Tab `BottomNavigationView`** 承载一级页面；二级详情与管理以独立 `Activity`（复杂配置、卡档案管理与完整遥测）或 `ModalBottomSheet`（轻量诊断、实时检视、说明指引）呈现；三级编辑表单与危险操作以 `ModalBottomSheet` 或 `MaterialAlertDialog` 模态承载与拦截。

```mermaid
flowchart TD
    Main["MainActivity (L0 宿主容器)<br/>MaterialToolbar + FragmentContainerView + BottomNavigationView"]

    Main --> Home["[L1 Tab 1] HomeFragment<br/>pages/home.md"]
    Main --> Diag["[L1 Tab 2] DiagnosticsFragment<br/>pages/diagnostics.md"]
    Main --> Settings["[L1 Tab 3] SettingsFragment<br/>pages/settings.md"]

    Home -- "点击网络概览卡" --> NetSheet["[L2 Sheet] NetworkDetailBottomSheet<br/>pages/home/network_detail.md"]
    Home -- "点击卡槽详情/配置" --> SlotAct["[L2 Activity] SlotDetailActivity<br/>pages/home/slot_detail.md"]
    Home -- "点击工具栏已记忆 SIM 卡" --> SimProfilesAct
    Home -- "点击权限/特权横幅" --> PermSheet
    Home -- "通话中关闭/重连" --> CallGuard["[L3 Dialog] ActiveCallGuardDialogFragment<br/>pages/home/slot_detail/active_call_guard_dialog.md"]
    Home -- "禁止搜网（数据卡/最后一张卡）" --> CellBlockDlg["[L3 Dialog] 禁止搜网二次确认<br/>MaterialAlertDialog (DDS / 最后蜂窝卡)"]

    SlotAct -- "点击编辑高级参数" --> AdvDialog["[L3 Dialog] AdvancedEpdgDialogFragment<br/>pages/home/slot_detail/advanced_epdg_dialog.md"]
    SlotAct -- "通话中禁用/重连/改关键开关" --> CallGuard
    AdvDialog -- "通话中保存关键覆盖参数" --> CallGuard

    Diag -- "点击 SIM 探针" --> SimSheet["[L2 Sheet] SimProbeBottomSheet<br/>pages/diagnostics/sim_probe_sheet.md"]
    Diag -- "点击筛选与导出" --> LogSheet["[L2 Sheet] LogFilterBottomSheet<br/>pages/diagnostics/log_detail_sheet.md"]

    Settings -- "点击已记忆的 SIM 卡" --> SimProfilesAct["[L2 Activity] SimProfilesActivity<br/>pages/settings/sim_profiles.md"]
    Settings -- "点击自动切换上网卡" --> AutoDataAct["[L2 Activity] AutoDataSimActivity<br/>pages/settings/auto_data_sim.md"]
    AutoDataAct -- "点击添加历史卡" --> AutoDataPicker["[L3 Sheet] AutoDataSimPickerBottomSheet<br/>pages/settings/auto_data_sim.md"]
    Settings -- "点击权限与特权向导" --> PermSheet["[L2 Sheet] PermissionGuideBottomSheet<br/>pages/settings/permission_guide.md"]
    Settings -- "点击关于 AnyIMS" --> AboutSheet["[L2 Sheet] AboutBottomSheet<br/>pages/settings/about.md"]

    SimProfilesAct -- "点击卡片 / 编辑配置" --> SimEditSheet["[L3 Sheet] SimProfileEditBottomSheet<br/>pages/settings/sim_profiles/sim_profile_edit_sheet.md"]
    SimProfilesAct -- "点击删除历史卡" --> DelProfileDlg["[L3 Dialog] 删除历史卡确认<br/>MaterialAlertDialog"]
    SimEditSheet -- "使用中卡通话中改关键项" --> CallGuard
    SimEditSheet -- "使用中卡禁搜网（数据卡/最后卡）" --> CellBlockDlg
```

---

## 4. Material 3 设计系统与视觉 Token

### 4.1 主题与动态取色
- 基础主题：`Theme.AnyIMS` 继承 `Theme.Material3.DayNight.NoActionBar`。
- 动态色彩：`AnyImsApp` 在 `onCreate()` 调用 `DynamicColors.applyToActivitiesIfAvailable(this)`，在 Android 14+（`minSdk = 34`，含 Android 16 / HyperOS 3）自动适配壁纸取色，并在 `res/values/` 与 `res/values-night/` 提供完整的高对比度静态降级色板。
- 边到边沉浸（Edge-to-Edge）：`MainActivity`、`SlotDetailActivity` 与 `SimProfilesActivity` 均启用 `WindowCompat.setDecorFitsSystemWindows(window, false)`，正确消费 `statusBars`、`navigationBars`、`displayCutout` 与 `ime`（软键盘）`WindowInsets`，禁止内容被系统栏、手势小白条或软键盘遮挡。

### 4.2 语义状态色彩 Token
| 状态分类 | 适用场景 | 浅色模式 (Light) | 深色模式 (Dark) | 状态徽章文案 |
| :--- | :--- | :--- | :--- | :--- |
| **成功 / 已注册** | `REGISTERED`（`Wi-Fi` / `副卡流量` / `模拟`）、权限全绿 | 容器 `#E6F4EA` / 前景 `#137333` | 容器 `#133822` / 前景 `#81C995` | `已注册 · Wi-Fi` / `已注册 · 副卡流量` / `已模拟` |
| **进行中 / 待机 / 信息** | `CONNECTING_EPDG`、`REGISTERING_IMS`、按需原厂待机（`isStandbyOnStockIms`）、系统 VPN、TPROXY 已放行 | 容器 `#E8F0FE` / 前景 `#1967D2` | 容器 `#173257` / 前景 `#8AB4F8` | `连接中…` / `注册中…` / `待机 · 原厂网络` / `TPROXY 已放行` |
| **警告 / 等待 / 挂起** | `WAITING_NETWORK`（`等待接管` / `等待网络`）、Captive Portal、TPROXY 未放行 / Root TUN、通话挂起切换、缺运行时权限 | 容器 `#FEF7E0` / 前景 `#B06000` | 容器 `#4A3300` / 前景 `#FDD663` | `等待接管` / `等待网络` / `TPROXY 未放行` / `待授权` |
| **错误 / 退避重试** | `RECONNECTING_BACKOFF`、非特权安装、缺少核心特权 | 容器 `colorErrorContainer` / 前景 `colorOnErrorContainer` | 容器 `colorErrorContainer` / 前景 `colorOnErrorContainer` | `重试中` / `异常` |
| **中性 / 原厂停用** | `DISABLED`（原厂模式）、无 SIM 卡 | 容器 `colorSurfaceContainerHighest` / 前景 `colorOnSurfaceVariant` | 容器 `colorSurfaceContainerHighest` / 前景 `colorOnSurfaceVariant` | `原厂模式` / `未插卡` |

### 4.3 间距、圆角与排版规范
- **页面水平边距**：`16dp`；卡片之间垂直间距：`12dp`；卡片内边距：`16dp`。
- **卡片容器**：`MaterialCardView` 使用 `Widget.Material3.CardView.Outlined`（默认信息卡）或 `Filled`（高亮警告/环境健康卡），圆角 `16dp`（`cornerRadius="16dp"`），`BottomSheet` 顶部圆角 `28dp` 且附带 `BottomSheetDragHandleView`。
- **排版层级**：
  - 页面标题：`TextAppearance.Material3.TitleLarge`
  - 卡片主标题：`TextAppearance.Material3.TitleMedium`
  - 正文与说明：`TextAppearance.Material3.BodyMedium` / `BodySmall`
  - 技术遥测数据（IP、P-CSCF、号码、接口名、日志流）：强制使用等宽字体 `fontFamily="monospace"`，防止数字/IP 抖动并方便阅读排障。
- **触摸热区**：所有可点击按钮、图标、开关与行项最小点击目标不低于 `48dp × 48dp`。

---

## 5. 纯 JVM UI 业务模型与校验引擎规范（`io.github.anyims.ui.model`）

为保证复杂交互规则 100% 可单测、无 Android 运行时耦合，所有校验、防呆与状态映射统一收口到以下 5 个纯 JVM 模块：

1. **`SlotConfigValidator`（参数校验器）**
   - `epdgHostOverride`：可留空（表示 3GPP 自动推导）；非空时必须为合法 FQDN（标签 `1..63` 字符，不含空格/协议前缀如 `http://`、`https://`/路径/端口号）、合法 IPv4 或无方括号合法 IPv6。
   - `apn`：必填非空，长度 `1..64`，仅允许 `[A-Za-z0-9.-]`，禁止空白字符或首尾点号/连字符及连续点号（默认 `"ims"`）。
   - `naiOverride`：可留空（自动由 SIM IMSI 推导）；非空时总长 `<= 255`、不含任何空白字符，且满足严格单 `@` 的 `user@domain` 结构（`user` 长度 `1..128` 仅含 `[A-Za-z0-9._+-]`，`domain` 为合法 FQDN）。
   - `smscOverride`：可留空（自动读取 SIM `EF_SMSP`）；非空时必须满足国际/国内号码 `^\+?[0-9]{5,18}$`，或 Android/3GPP 十六进制 SMSC PDU（偶数长度 `6..36`，仅 `[0-9A-Fa-f]`，校验首字节长度、TON/NPI 最高位与至少 2 位合法 BCD 拨号位）。
2. **`UiActionGuard` / `ClickDebouncer`（防误触与环境评估守卫）**
   - `ClickDebouncer(windowMs = 600L)`：按操作键（如 `"toggle_slot_0"`、`"reconnect_slot_0"`、`"diag_probe_sim"`）隔离防抖，600ms 窗口内丢弃重复点击，避免并发竞态。
   - `canProcessUserSwitchChange(isBindingUi, isLifecycleAtLeastStarted)`：隔离编程同步及 `View.restoreHierarchyState()`（在 `STARTED` 前回调）引发的 Switch 误触发。
   - `requiresActiveCallConfirmation(activeCalls, action)`：当 `activeCalls > 0` 且操作为 `DISABLE`、`RECONNECT` 或 `CRITICAL_CONFIG_CHANGE` 时返回 `true`，强制拉起 `ActiveCallGuardDialogFragment`。
   - `hasCriticalConfigChanged(old, new)`：比对 `enabled`、`epdgHostOverride`、`apn`、`naiOverride`、`vpnBypassBindUnderlying`、`mockLoopbackMode`，与 `VoWiFiSlotController.onConfigUpdated` 触发重连的判定条件 1:1 一致。
   - `hasUnsavedChanges(old, draft)` / `hasAdvancedFieldsChanged(...)`：配置草稿脏检测，用于高级参数弹窗关闭/返回拦截与跳过无变更保存。
   - `evaluateEnvironmentHealth(...)`：输入特权标记（`isPrivilegedApp`）、Hidden API 放行（`hiddenApiExempt`）及 4 项关键权限状态（`MODIFY_PHONE_STATE`、`READ_PRIVILEGED_PHONE_STATE`、`READ_PHONE_STATE`、`RECORD_AUDIO`），输出结构化健康等级 `HealthSeverity`（`OK` / `WARNING` / `CRITICAL`）与待修复项列表。
3. **`LogFilterEngine`（日志解析与过滤引擎）**
   - 解析 `AnyImsLog` 标准格式 `HH:mm:ss.SSS [I/W/E/Tag] message`（兼容含嵌套方括号的 Tag 如 `[I/SlotCtrl[s0]]` 及非标准/多行堆栈日志）；支持级别过滤（`ALL` / `I` / `W` / `E`）、Tag 子串过滤、关键词不区分大小写全文检索、安全上限截断（`DEFAULT_MAX_LINES = 600`）及纯文本安全导出（`DEFAULT_MAX_EXPORT_CHARS = 90_000`）。
4. **`UiStateMapper`（状态与排障文案映射器）**
   - 映射 `SlotEngineState` 全部 6 态 + 无 SIM 卡态 + 按需原厂待机（`isStandbyOnStockIms` -> `待机 · 原厂网络`）+ `pendingHandoff` 态到精简大白话 UI 徽章、进度条显隐与副文案，并传递 `cellularSearchBlocked` 与 `cellularBlockState` 给首页双开关卡片（由 `CellularBlockUiHelper` 在首页一级卡片统一渲染「禁止搜索信号」开关与单行实时状态，二级详情页仅保留只读「已禁搜网」遥测标记，避免重复占用空间）。
   - 对 `lastError`（含 `UNSUPPORTED_CARRIER_NO_EPDG:`）提供一句话可读排障建议，并感知 `tproxyActive` / `tproxyBypassed` / `rootTunActive`：当 DNS 或 IKEv2 超时且检测到未放行透明代理时，直接提示在代理规则中放行 AnyIMS 或 UDP 500/4500。
   - 将 `NetworkEnvironmentMonitor.NetworkSnapshot`（含 `TproxyDetector` 结果）与各卡槽配置结合，经 `mapNetwork(...)` 与 `explainSlotTransport(...)` 生成 1 行精简网络副标题及分卡槽推荐路径说明。
   - 另由引擎侧纯 JVM 策略类 `CellularSearchPolicy`（`io.github.anyims.engine`）统一负责开启禁搜网前风险分级（`evaluateEnableWarning`：`ACTIVE_CALL` > `DEFAULT_DATA_SIM` > `LAST_ACTIVE_CELLULAR_SIM` > `NONE`）、全卡射频关闭判定（`shouldUseAllRadioPowerOff`）、状态调和决策（`decideReconcileAction`）与开机恢复计划（`decideBootCellularSlots`）；由 `SimProfileSwitchPolicy`（`io.github.anyims.engine`）与 `SimProfileCodec` / `SimCardIdentity`（`io.github.anyims.config`）统一负责切卡迁移/新卡安全默认/跨槽恢复/瞬态与通话守卫决策及 R8 安全 JSON 序列化。
5. **`SimProfileUiMapper`（已记忆 SIM 卡排序、摘要与草稿映射器）**
   - 排序：活跃使用中卡置顶按 `activeSlotId` 升序，历史/未激活卡按 `lastSeenAtMs` 降序 → `lastSubId` 降序 → `effectiveLabel` 升序 → `cardKey` 升序。
   - 展示映射：输出 `SimProfileItemUi`（标题优先级 `customAlias` → `displayName` → `carrierName` → `SIM ****XXXX`、等宽副标题 `[系统原名 · ]MCC/MNC · ICCID 尾号 ****XXXX`、徽章 `卡槽 N 使用中` / `历史卡` 与 `eSIM` / `实体卡`、由 `compactPills(maxVisible = 4)` 压缩的配置徽标及页脚时间文案）、设置页计数摘要 `summarize(snapshot)`，以及编辑抽屉高级参数摘要 `formatAdvancedSummary`、`hasAdvancedOverrides` 与脏草稿判定 `hasProfileDraftChanged`。

---

## 6. 全局通用异常、生命周期与并发防护规则

以下规则适用于**全部 13 个页面/弹窗**：

| 类别 | 强制执行规则 |
| :--- | :--- |
| **监听器与内存泄漏防护** | 所有 `AnyImsLog`、`VoWiFiSessionManager`（含 `addStatusListener` 与 `addCellularBlockListener`）、`SimProfileManager.addProfilesListener`、`NetworkEnvironmentMonitor` 监听器必须在 `onStart()` 注册、`onStop()` 反注册；Fragment 必须在 `onDestroyView()` 置空 `_binding = null`；后台线程回主线程更新 UI 前必须校验 `isAdded && _binding != null`（Activity 校验 `!isFinishing && !isDestroyed`）。 |
| **Switch 编程回环防护** | 更新 `MaterialSwitch.isChecked` 同步后端状态时，**严禁**触发 `OnCheckedChangeListener` 再次调用 `VoWiFiSessionManager`！必须先解绑监听器、结合 `isBindingUi` 保护标志并通过 `UiActionGuard.canProcessUserSwitchChange(isBindingUi, isLifecycleAtLeastStarted)` 屏蔽 `View.restoreHierarchyState()` 误触发。 |
| **防连点与并发竞态** | 所有会触发引擎状态变化、广播、I/O 或弹窗的操作统一走 `ClickDebouncer(600L)`；打开 Dialog/BottomSheet 前先检查 `FragmentManager.showUnique(...)`（`!isStateSaved && findFragmentByTag(tag) == null`）防止重复叠加弹窗。 |
| **通话中安全护栏** | 任何时刻检测到 `statusSnapshot.activeCalls > 0`，执行禁用 VoWiFi、手动重连、切换 `vpnBypassBindUnderlying` / `mockLoopbackMode`、或保存修改后的 `epdgHostOverride` / `apn` / `naiOverride` 时，**必须**先经 `ActiveCallGuardDialogFragment` 二次确认，取消时完整还原 Switch/表单状态；开启单卡「禁止搜索信号」时若检测到 VoWiFi 或蜂窝活跃通话，则直接拦截回弹并提示，后台调和转入 `PENDING_CALL_IDLE` 待挂断后自动生效。 |
| **配置变更与状态恢复** | 屏幕旋转、折叠屏展开、系统深浅色/动态色切换时：`MainActivity` 通过 `savedInstanceState` 恢复当前选中的 Tab；`DiagnosticsFragment` 保留搜索词与日志级别筛选状态；`AdvancedEpdgDialogFragment` 保留未保存表单草稿；`SlotDetailActivity` 正确从 Intent/savedInstanceState 恢复 `slotId`。 |
| **无权限 / 非特权容错** | 未按 Root 模块安装到 `/system_ext/priv-app` 时应用不崩溃，顶部显著提示并在设置/权限向导提供明确指引；缺少 `READ_PHONE_STATE` 或 `SubscriptionManager` 抛出 `SecurityException` 时捕获并优雅降级，不闪退。 |
| **无卡 / 热插拔容错** | 双卡或单卡槽无 SIM（或运行中热拔卡）时：未开启 VoWiFi 的空卡槽禁用开启开关并标示「未插卡」；若卡槽在已开启 VoWiFi 或已开启「禁止搜索信号」状态下拔卡，仍允许用户关闭对应开关以清理本地持久化状态，防止状态死锁。 |
| **Direct Boot 兼容** | `MainActivity`、`SlotDetailActivity`、`SimProfilesActivity`、`AnyImsService`、`PocControlReceiver`、`BootReceiver`、`VoWiFiAlarmReceiver`、`StandbyNetworkWakeReceiver` 均声明 `directBootAware="true"`；配置（`AnyImsConfigStore`）、已记忆 SIM 卡档案（`SimProfileStore` / `anyims_sim_profiles`）、权限提示记录（`PermissionPromptPrefs`）、日志（`AnyImsLog`）与 TPROXY 探针文件（`tproxy_probe.txt`）全部位于 DE 加密存储，锁屏开机未解锁前启动或后台恢复/保活/唤醒不触发 CE 存储异常。 |
