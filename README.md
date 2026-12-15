<div align="center">

# 📡 AnyIMS

**让被基带 / 系统限制的安卓手机，无痛用上原生 Wi-Fi 通话（VoWiFi）与双卡跨卡通话（Backup Calling）**

[![Latest Release](https://img.shields.io/github/v/release/zxjwzn/AnyIMS?style=for-the-badge&logo=github&color=2563eb&label=最新版本)](https://github.com/zxjwzn/AnyIMS/releases/latest)
[![CI Quality](https://img.shields.io/github/actions/workflow/status/zxjwzn/AnyIMS/quality.yml?style=for-the-badge&logo=githubactions&label=构建与测试)](https://github.com/zxjwzn/AnyIMS/actions/workflows/quality.yml)
[![Android 14+](https://img.shields.io/badge/Android-14%2B%20(API%2034%2B)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#-系统要求)
[![Root Module](https://img.shields.io/badge/Root-KernelSU%20%7C%20Magisk%20%7C%20APatch-6366f1?style=for-the-badge)](#-安装更新与卸载)
[![No LSPosed](https://img.shields.io/badge/LSPosed-不需要-10b981?style=for-the-badge)](#-核心亮点)
[![LINUX DO](https://img.shields.io/badge/Community-LINUX%20DO-0ea5e9?style=for-the-badge)](https://linux.do)

[📖 这是什么](#-这是什么项目) ·
[✨ 核心亮点](#-核心亮点) ·
[📋 系统要求](#-系统要求) ·
[🚀 安装与更新](#-安装更新与卸载) ·
[🧭 使用指南](#-上手使用小贴士) ·
[❓ 常见问题](#-常见问题) ·
[🛠️ 技术与构建](#️-技术架构与开发者构建) ·
[🙏 致谢与社区](#-致谢与社区)

</div>

---

## 📖 这是什么项目？

很多国产安卓手机（如小米 / HyperOS、vivo、OPPO 等）的基带或系统默认屏蔽了海外 SIM / eSIM 卡的 **Wi-Fi 通话（VoWiFi）** 与 **跨卡借流量通话（Backup Calling）** 功能——就算强行改配置文件，也经常遇到基带不支持、切网掉线、重启失效或者没法随时单独开关的问题。

**AnyIMS** 换了一条彻底绕开基带限制的路线：

> 它用纯开源软件在用户空间完整实现了 VoWiFi 通信协议，再通过 Android 官方标准的 `ImsService` 接口直接接进你的**系统原生电话和短信 App**。

用起来几乎和手机自带的官方 VoWiFi 一模一样：
- 📞 直接用**系统自带拨号盘**接打电话，听筒 / 扬声器 / 蓝牙耳机全部原生工作；
- 💬 直接用**系统自带短信 App** 收发验证码、普通短信和送达回执；
- 📶 状态栏亮起原生 **VoWiFi / Wi-Fi 通话** 图标，另一张国内主卡的 5G / VoNR 完全不受影响；
- 🚫 **不需要 LSPosed / Xposed**，**不需要改基带 / 刷 MBN**，应用运行期间**零 `su` 调用**，卸载后不留任何残留。

---

## ✨ 核心亮点

| 功能 | 一句话说明 |
| :--- | :--- |
| **📶 原生 VoWiFi & 跨卡通话** | 连着 Wi-Fi 时走 Wi-Fi 通话；出门没 Wi-Fi 时可自动借**另一张流量卡的移动数据**给目标卡挂 VoWiFi（Backup Calling），国内卡上网 + 海外卡接打电话收短信两不误。 |
| **🔇 单卡「禁止搜索信号」** | 一键让指定卡槽停止搜索蜂窝基站，彻底避免海外卡在国内频繁搜网掉电或误触高额漫游费，同时完全不影响该卡通过 VoWiFi 收发短信与通话（支持单卡或双卡全禁，拨打紧急电话时自动恢复）。 |
| **💳 按卡自动记忆与切换配置** | 每张实体卡 / eSIM 拥有独立档案（VoWiFi、禁搜网、高级参数与自定义备注）。在系统或 **EasyEUICC** 切卡时自动按该卡记忆恢复；切到新数据 eSIM 时默认安全关闭，绝不串台；内置后台静态冷唤醒，进程被系统清理也能自动拉起执行。 |
| **🔄 自动切换默认上网卡** | 将常用卡和历史 eSIM 加入优先级列表并自由拖拽排序，支持「**仅换卡/切卡时**」或「**始终覆盖**」两种模式；自动跳过已禁搜网的卡，通话中自动延后防断线。 |
| **🌐 VPN / 透明代理友好 & 熄屏保活** | 支持绕过 Android VPN 直连底层网络，并自动检测 Clash / Sing-box 等 Root TPROXY 放行状态；熄屏休眠（Doze）期间通过精确闹钟保活隧道与 SIP 注册，不错过来电与验证码。 |
| **🛡️ 零侵入与安全护栏** | 刻意不接管紧急呼叫（110 / 120 / 112 始终走原厂基带）；无可用网络时自动退回原厂 VoLTE/VoNR 待机；支持 Direct Boot 锁屏前开机自恢复。 |

---

## 📋 系统要求

安装前请确认你的设备满足以下条件：

| 检查项 | 要求 | 说明 |
| :--- | :--- | :--- |
| **Android 版本** | **Android 14 及以上（API 34+）** | **硬性要求**。AnyIMS 依赖 Android 14 新增的官方原生 VoIP 通话音频通道，无需改音频 HAL 或用 LSPosed。Android 11–13 刷入模块时会被自动拦截，不会变砖。 |
| **Root 环境** | **KernelSU / SukiSU / Magisk / APatch** | 通用 Root 模块，仅用于将应用安装至系统特权目录 `/system_ext/priv-app` 并声明官方特权权限；App 运行期**不调用任何 `su` 命令**。 |
| **运营商支持** | **目标卡所属运营商支持公网 VoWiFi** | 常见海外卡 / 港澳卡（如英国 Vodafone UK / VOXI、香港运营商等）普遍支持；中国内地三大运营商未开放公网 ePDG，开启时 App 会自动探测并友好提示，不会破坏原厂通话。 |
| **额外框架** | **无需安装任何框架** | ❌ 不需要 LSPosed / Xposed · ❌ 不需要 Shizuku · ❌ 不需要修改基带 MBN。 |

> [!NOTE]
> 已在 **Android 16 / HyperOS 3** 双卡真机（实体卡 + 可拆卸 eUICC / EasyEUICC）完整实测通过：原生 VoWiFi & 跨卡通话、原生收发短信、蓝牙通话路由、单卡/双卡禁搜网、开机自动恢复及杀进程后切 eSIM 冷唤醒。

---

## 🚀 安装、更新与卸载

### 1. 首次安装（刷入 Root 模块）

1. 前往 [**GitHub Releases**](https://github.com/zxjwzn/AnyIMS/releases/latest) 下载最新的 **`AnyIMS-vX.Y.Z-module.zip`**。
2. 打开你的 Root 管理器（**KernelSU / SukiSU / Magisk / APatch**）→ 进入 **模块** 页面 → 选择 **从本地安装** → 选中刚下载的 ZIP 包。
3. **重启手机**。
   - 开机后模块脚本会自动完成应用同步（原生兼容 KernelSU / APatch 的 `umount_modules` 挂载隔离）、授予基础运行时权限，并自动放行小米 / HyperOS 后台自启动。
4. 在桌面找到 **AnyIMS** 并打开，在首页点开对应 SIM 卡的 **「开启 VoWiFi」** 开关，等待几秒看到「**VoWiFi 已注册**」即可直接使用系统电话与短信。

### 2. 日常更新

- **方式一（推荐，全量更新）**：直接在 Root 管理器中刷入新版 `AnyIMS-vX.Y.Z-module.zip` 并重启。
- **方式二（免重启热更新）**：如果之前已刷入过模块且特权权限列表无新增变化，可直接下载 Release 中的 `AnyIMS-vX.Y.Z-release.apk` 覆盖安装（或执行 `adb install -r`），立即生效。

### 3. 干净卸载

直接在 Root 管理器中**卸载 AnyIMS 模块并重启**即可。卸载脚本会自动先恢复所有卡槽的蜂窝搜网、清理非持久化 `CarrierConfig` 覆写并移除应用数据，不留任何系统或基带残留。

> [!TIP]
> 每次 Release 都会附带 `SHA256SUMS.txt` 校验文件，以及未混淆的 `AnyIMS-vX.Y.Z-debug.apk`（仅用于排障抓取详细日志，日常使用直接刷 `-module.zip` 或装 `-release.apk` 即可）。

---

## 🧭 上手使用小贴士

- **海外保号卡推荐组合**：在首页同时开启该卡的 **「开启 VoWiFi」** + **「禁止搜索信号」**，并在 **「设置 → 自动切换上网卡」** 中把国内流量卡 / 数据 eSIM 排在前面、保持「跳过禁搜网卡」开启——这样既不走漫游不耗电，出门在外也能自动借国内卡流量接电话、收验证码。
- **多 eSIM / EasyEUICC 用户**：在 **「设置 → SIM 卡配置管理」**（或首页右上角卡片图标）可以提前给未启用的已下载 eSIM 改备注、预配置开关；切卡时会自动生效。
- **配合代理软件（Clash / Sing-box 等）**：默认开启的 **「不走 VPN（直连网络）」** 会绕过普通 Android VPN；如果你使用的是 Root 透明代理（TPROXY），请确认代理规则已放行 **UDP 500 / 4500** 或放行 `io.github.anyims`（首页「网络状态」卡片可一键点击查看当前代理检测结果）。
- **自定义 ePDG**：如果某运营商使用了非标准 ePDG 域名，可点进卡片的 **「配置 → 高级 ePDG / IMS 参数」** 手动填写。

---

## ❓ 常见问题

<details>
<summary><strong>1. 开启时提示「该运营商不支持 VoWiFi（未找到 ePDG）」怎么办？</strong></summary>

AnyIMS 在接管卡槽前会自动查询该运营商标准的 3GPP ePDG 域名（`epdg.epc.mncXXX.mccXXX.pub.3gppnetwork.org`）并用公共对照域名排除本地断网误判。如果该运营商确实没有公网 ePDG（例如国内移动/联通/电信），App 会直接拒绝接管以保护原厂 VoLTE/VoNR；如果该运营商只是使用了非标准域名，可点卡片 **「配置」** 手动指定 ePDG 地址。

</details>

<details>
<summary><strong>2. 会不会和 Pixel IMS / Shizuku 覆写工具冲突？</strong></summary>

仅在同一张 SIM 卡槽上同时使用时需要注意：关闭或待机释放某个卡槽的 AnyIMS 时，系统会调用 `CarrierConfigManager.overrideConfig(subId, null, false)` 清空**该卡槽**的非持久化 `CarrierConfig` 覆写（另一张卡槽不受影响）。如果你在该卡槽上还依赖其他覆写工具，关闭 AnyIMS 后重新点一次即可。

</details>

<details>
<summary><strong>3. 开启「禁止搜索信号」会写坏 SIM 卡吗？还能拨打 110 / 120 吗？</strong></summary>

**绝对不会写坏 SIM 卡。** AnyIMS 严格禁止调用会写入 SIM 卡闪存的 `setForbiddenPlmns`，仅通过 Android 官方特权接口动态关闭对应卡槽的逻辑调制解调器（或双卡全禁时关闭射频），关闭开关、卸载模块或重启后即可无损恢复。同时内置三层紧急呼叫监听，一旦发起紧急呼救会立即自动恢复所有卡槽蜂窝搜网并保持 120 秒。

</details>

<details>
<summary><strong>4. 为什么在 EasyEUICC 切卡时有时没反应？需要开后台自启动吗？</strong></summary>

v0.3.0 起已内置静态 Direct-Boot 唤醒接收器（`SimEventWakeReceiver`），并且模块的 `service.sh` 会在开机时为 HyperOS / MIUI 自动放行自启动权限（`MIUIOP 10008`）。如果你使用的是其他对后台广播管控较严的国产 ROM（ColorOS / OriginOS / Flyme / MagicOS），建议在系统「应用管理 → AnyIMS」中允许自启动并关闭电池严格限制，以保证后台被回收后切卡仍能秒级拉起。

</details>

<details>
<summary><strong>5. 开启了代理（VPN / Clash / Sing-box）连不上 VoWiFi？</strong></summary>

请先点开首页顶部的「网络状态」卡片查看诊断：
- **普通 Android VPN**：保持卡片配置里的「不走 VPN（直连网络）」开启即可绕过 VPN 直连运营商 ePDG（若运营商限制非本土 IP，则关闭该项改走对应地区节点）。
- **Root TPROXY 透明代理**：透明代理在内核层劫持流量，请在你的代理配置中放行 **UDP 500 / 4500** 或将 `io.github.anyims` 加入绕过名单。

</details>

---

## 🛠️ 技术架构与开发者构建

<details>
<summary><strong>📐 展开查看架构总览、协议栈细节与 UI 文档索引</strong></summary>

```mermaid
flowchart LR
    Dialer["系统原生电话 / 短信<br/>Telecom · InCallUI · SmsManager"]
    Framework["Android Telephony / IMS<br/>CarrierConfigManager · ImsResolver"]
    Service["AnyImsService<br/>MMTEL_FEATURE · AUDIO_HANDLER_ANDROID"]
    Stack["纯 Kotlin 用户态协议栈<br/>IKEv2 + EAP-AKA · ESP Tunnel · TCP · IMS SIP · RTP · 3GPP SMS"]
    SIM["特权 SIM 鉴权<br/>USIM/ISIM AKA · Logical Channel APDU"]
    EPDG["运营商 ePDG / P-CSCF<br/>UDP 500/4500 · 内层 IPsec"]

    Dialer <--> Framework <--> Service <--> Stack
    Stack <--> SIM
    Stack <--> EPDG
```

- **`:hidden-api-stubs`**：纯 Java 编译期 `@SystemApi` 存根模块，严格 `compileOnly`，由 CI DEX 审计确保 **0 字节**打包进 APK。
- **`:app`（`io.github.anyims`，`minSdk 34` / `targetSdk 36`，`directBootAware="true"`）**：
  - **Software `ImsService`**：仅声明 `MMTEL_FEATURE`（绝不声明 `EMERGENCY_MMTEL_FEATURE`），通话时调用 `MmTelFeature.setCallAudioHandler(AUDIO_HANDLER_ANDROID)` 走原生 `VOIP_CALL` 音频通路；配套 `AnyImsNetworkService` 与 `AnyImsQualifiedNetworksService` 桥接 IWLAN 状态。
  - **用户态协议栈**：纯 Kotlin 实现 IKEv2 + EAP-AKA/AKA'（`IkeV2EpdgClient`）、用户态 ESP 隧道与主动 DPD / `CREATE_CHILD_SA` 优雅重协商（`EspTunnel` / `IkeTunnelLiveness`）、可靠用户态 TCP（`TcpStreamState`）、3GPP IMS SIP + 硬件回声消除/降噪 RTP 引擎（`ImsSipClient` / `RtpAudioEngine`）与 3GPP `RP-DATA` 原始短信透传（`SoftImsSmsImpl` / `Sms3gppCodec`）。
  - **控制面与可靠性**：按槽位 Actor 串行状态机（`VoWiFiSlotController`）、按需 `CarrierConfig` 接管（`CarrierOverridePolicy`）、Doze 精确闹钟保活与待机网络唤醒（`DozeKeepaliveManager` / `VoWiFiAlarmReceiver` / `StandbyNetworkWakeReceiver`）、静态切卡冷唤醒（`SimEventWakeReceiver`）、单卡禁搜网三层后端（`CellularSearchController`）、按卡记忆自动切换（`SimProfileManager`）以及优先级自动切上网卡（`AutoDataSimController`）。
- **`module/`**：通用 KernelSU / Magisk / APatch 模块，包含 `customize.sh`（API 34+ 校验）、特权权限白名单、`sysconfig`（电源白名单 + Hidden API 白名单）、`service.sh`（开机 APK 同步、自启动放行、防拦截开机恢复广播、零空闲 CPU 的 `ip monitor` TPROXY 探针）与 `uninstall.sh`（无残留卸载恢复）。
- **完整页面交互与设计文档**：详见 [docs/README.md](docs/README.md)。

</details>

<details>
<summary><strong>💻 展开查看本地构建、CI 质检与发版流程</strong></summary>

### 本地构建与全量验证

环境要求：**JDK 21**、**Android SDK 36**、**Gradle 9.1.0**、**Python 3.10+**。

```bash
# 1. 静态代码规范、Unix LF、XML 与架构护栏检查
python3 scripts/ci/verify_code_quality.py

# 2. 严格零警告编译、213 项纯 JVM 单元测试、Android Lint 及 Debug/Release(R8) 打包
gradle -Panyims.warningsAsErrors=true \
  :app:testDebugUnitTest --rerun-tasks \
  :app:lintDebug \
  :app:assembleDebug \
  :app:assembleRelease

# 3. 审计 DEX 零 android/telephony 存根泄漏与 13 项 R8 核心组件保留
python3 scripts/ci/verify_apk_dex.py

# 4. 打包 Root 模块 ZIP
python3 scripts/ci/package_module.py \
  --apk app/build/outputs/apk/release/app-release.apk \
  --out-zip build/AnyIMS-module-preview.zip
```

> Release 签名可选配置环境变量 `ANYIMS_KEYSTORE_PATH`、`ANYIMS_KEYSTORE_PASSWORD`、`ANYIMS_KEY_ALIAS`、`ANYIMS_KEY_PASSWORD`；未配置时自动回退调试签名，方便本地与 PR 构建。

### GitHub Actions 自动化流程

- **代码质检**（[`.github/workflows/quality.yml`](.github/workflows/quality.yml)）：在 `push` / `pull_request` 时自动执行 `shellcheck`、`verify_code_quality.py`、零警告单测 + Lint + R8 构建、DEX 审计与预览模块打包。
- **自动发版**（[`.github/workflows/release.yml`](.github/workflows/release.yml)）：推送版本 Tag（如 `v0.3.0`）即自动校验 Tag ↔ `app/build.gradle.kts` ↔ `module/module.prop` 版本一致，完成全量构建并发布 GitHub Release（含 `-module.zip`、`-release.apk`、`-debug.apk` 与 `SHA256SUMS.txt`；带 `-` 后缀的 Tag 自动标记为 Pre-release）。

</details>

---

## 🙏 致谢与社区

- 本项目的用户态软件 VoWiFi 协议实现参考了开源项目 [**OpenVoWiFi**](https://github.com/GoodBoyboy666/OpenVoWiFi)（来自 LINUX DO 社区 [`@Alex_Fox`](https://linux.do/u/alexfox)），并在此基础上进行了补充与重构，特此致谢。
- 本项目认可并支持 [**LINUX DO 社区**](https://linux.do) 的开源分享精神，感谢社区为开发者提供真诚的技术交流与分享平台，欢迎前往社区讨论使用体验与提出改进建议。
