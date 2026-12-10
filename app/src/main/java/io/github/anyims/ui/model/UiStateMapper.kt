package io.github.anyims.ui.model

import android.telephony.SubscriptionManager
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.engine.CellularBlockState
import io.github.anyims.engine.SlotEngineState
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSlotController
import io.github.anyims.net.NetworkEnvironmentMonitor

/**
 * Semantic Material 3 tone categories mapped by UI widgets to theme color tokens.
 */
enum class BadgeTone {
    NEUTRAL,
    INFO,
    SUCCESS,
    WARNING,
    ERROR
}

/**
 * Pure-JVM representation of a SIM card slot's subscription display details.
 */
data class SimCardDisplayInfo(
    val slotId: Int,
    val isPresent: Boolean,
    val subId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
    val carrierName: String = "",
    val mcc: String = "",
    val mnc: String = "",
    val number: String = ""
)

data class SlotUiModel(
    val slotId: Int,
    val title: String,
    val subtitle: String,
    val badgeLabel: String,
    val badgeTone: BadgeTone,
    val isSimPresent: Boolean,
    val isEnabled: Boolean,
    val canToggle: Boolean,
    val canReconnect: Boolean,
    val isBusyConnecting: Boolean,
    val techLabel: String,
    val policySummary: String,
    val imsLocalIp: String,
    val pcscfIp: String,
    val associatedNumber: String,
    val boundToImsService: Boolean,
    val activeCalls: Int,
    val pendingHandoffBanner: String?,
    val lastErrorRaw: String,
    val errorRecoveryTip: String?,
    val cellularSearchBlocked: Boolean = false,
    val cellularBlockState: CellularBlockState = CellularBlockState.ACTIVE_NORMAL
)

data class TransportChannelUi(
    val available: Boolean,
    val statusLabel: String,
    val detailText: String,
    val tone: BadgeTone
)

data class SlotTransportDecisionUi(
    val slotId: Int,
    val recommendedTech: Int,
    val recommendedLabel: String,
    val interfaceName: String,
    val explanation: String,
    val tone: BadgeTone
)

data class NetworkUiModel(
    val headline: String,
    val shortSubline: String,
    val summaryText: String,
    val tone: BadgeTone,
    val wifi: TransportChannelUi,
    val ethernet: TransportChannelUi,
    val cellular: TransportChannelUi,
    val vpnActive: Boolean,
    val vpnLabel: String,
    val tproxyActive: Boolean,
    val tproxyBypassed: Boolean,
    val rootTunActive: Boolean,
    val proxyDetail: String,
    val tproxyLabel: String,
    val airplaneModeOn: Boolean,
    val airplaneLabel: String,
    val defaultDataSubId: Int
)

/**
 * Pure-JVM mapper transforming engine status, config, SIM info, and network snapshots
 * into concise UI presentation models and actionable troubleshooting hints.
 */
object UiStateMapper {

    fun techDisplayName(tech: Int): String = when (tech) {
        ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN -> "Wi-Fi"
        ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM -> "副卡流量"
        ImsRegistrationImplBase.REGISTRATION_TECH_LTE -> "4G"
        ImsRegistrationImplBase.REGISTRATION_TECH_NR -> "5G"
        ImsRegistrationImplBase.REGISTRATION_TECH_NONE -> "无"
        else -> "TECH($tech)"
    }

    fun mapSlot(
        snapshot: SlotStatusSnapshot,
        config: AnyImsConfigStore.SlotConfig,
        simInfo: SimCardDisplayInfo,
        networkSnapshot: NetworkEnvironmentMonitor.NetworkSnapshot? = null,
        cellularSearchBlocked: Boolean = false,
        cellularBlockState: CellularBlockState = CellularBlockState.ACTIVE_NORMAL
    ): SlotUiModel {
        val slotNum = snapshot.slotId + 1
        val title = when {
            simInfo.isPresent && simInfo.carrierName.isNotBlank() -> "SIM $slotNum · ${simInfo.carrierName}"
            simInfo.isPresent -> "SIM $slotNum"
            else -> "SIM $slotNum · 未插卡"
        }

        val effectiveSubId = when {
            simInfo.subId >= 0 -> simInfo.subId
            snapshot.subId >= 0 -> snapshot.subId
            else -> SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        val subtitle = if (simInfo.isPresent) {
            val parts = mutableListOf<String>()
            if (simInfo.mcc.isNotBlank() || simInfo.mnc.isNotBlank()) {
                parts += "${simInfo.mcc}/${simInfo.mnc}"
            }
            if (effectiveSubId >= 0) {
                parts += "Sub $effectiveSubId"
            }
            if (parts.isEmpty()) "SIM 已就绪" else parts.joinToString(" · ")
        } else {
            "未插卡"
        }

        val techLabel = techDisplayName(snapshot.activeTech)
        val (badgeLabel, badgeTone, isBusy) = when (snapshot.engineState) {
            SlotEngineState.DISABLED -> {
                if (!simInfo.isPresent) {
                    Triple("未插卡", BadgeTone.NEUTRAL, false)
                } else {
                    Triple("原厂模式", BadgeTone.NEUTRAL, false)
                }
            }
            SlotEngineState.WAITING_NETWORK -> {
                when {
                    snapshot.isStandbyOnStockIms -> Triple("待机 · 原厂网络", BadgeTone.INFO, false)
                    !snapshot.boundToImsService -> Triple("等待接管", BadgeTone.WARNING, false)
                    else -> Triple("等待网络", BadgeTone.WARNING, false)
                }
            }
            SlotEngineState.CONNECTING_EPDG -> Triple("连接中…", BadgeTone.INFO, true)
            SlotEngineState.REGISTERING_IMS -> Triple("注册中…", BadgeTone.INFO, true)
            SlotEngineState.REGISTERED -> {
                val label = if (snapshot.mockLoopbackMode) "已模拟" else "已注册 · $techLabel"
                Triple(label, BadgeTone.SUCCESS, false)
            }
            SlotEngineState.RECONNECTING_BACKOFF -> Triple("重试中", BadgeTone.ERROR, true)
        }

        val policyTags = buildList {
            if (config.allowCrossSim) add("借副卡")
            if (config.vpnBypassBindUnderlying) add("直连")
            if (config.allowSameSimCellular) add("本卡流量")
            if (config.mockLoopbackMode) add("模拟")
        }
        val policySummary = if (policyTags.isEmpty()) "仅 Wi-Fi" else policyTags.joinToString(" · ")

        val pendingHandoffBanner = if (snapshot.pendingHandoff) {
            "通话中，挂断后自动切网"
        } else {
            null
        }

        val errorTip = if (snapshot.enabled ||
            snapshot.lastError.startsWith(VoWiFiSlotController.UNSUPPORTED_CARRIER_PREFIX)
        ) {
            resolveErrorRecoveryTip(
                lastError = snapshot.lastError,
                engineState = snapshot.engineState,
                boundToImsService = snapshot.boundToImsService,
                networkSnapshot = networkSnapshot,
                targetSubId = effectiveSubId,
                config = config,
                standbyOnStockIms = snapshot.isStandbyOnStockIms
            )
        } else {
            null
        }

        val resolvedNumber = snapshot.associatedNumber.ifBlank { simInfo.number }

        return SlotUiModel(
            slotId = snapshot.slotId,
            title = title,
            subtitle = subtitle,
            badgeLabel = badgeLabel,
            badgeTone = badgeTone,
            isSimPresent = simInfo.isPresent,
            isEnabled = snapshot.enabled,
            canToggle = simInfo.isPresent || snapshot.enabled,
            canReconnect = snapshot.enabled && (simInfo.isPresent || snapshot.mockLoopbackMode),
            isBusyConnecting = isBusy,
            techLabel = techLabel,
            policySummary = policySummary,
            imsLocalIp = snapshot.imsLocalIp,
            pcscfIp = snapshot.pcscfIp,
            associatedNumber = resolvedNumber,
            boundToImsService = snapshot.boundToImsService,
            activeCalls = snapshot.activeCalls,
            pendingHandoffBanner = pendingHandoffBanner,
            lastErrorRaw = snapshot.lastError,
            errorRecoveryTip = errorTip,
            cellularSearchBlocked = cellularSearchBlocked,
            cellularBlockState = cellularBlockState
        )
    }

    /**
     * Produces a short plain-Chinese troubleshooting hint for VoWiFi failures and waiting states.
     */
    fun resolveErrorRecoveryTip(
        lastError: String,
        engineState: SlotEngineState,
        boundToImsService: Boolean = true,
        networkSnapshot: NetworkEnvironmentMonitor.NetworkSnapshot? = null,
        targetSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
        config: AnyImsConfigStore.SlotConfig? = null,
        standbyOnStockIms: Boolean = false
    ): String? {
        if (lastError.startsWith(VoWiFiSlotController.UNSUPPORTED_CARRIER_PREFIX)) {
            return "该运营商不支持 VoWiFi（未找到 ePDG），已自动恢复原厂模式；如需手动指定请点「配置」"
        }
        if (engineState == SlotEngineState.DISABLED || engineState == SlotEngineState.REGISTERED) {
            return null
        }

        val hasBlockingProxy = networkSnapshot?.let {
            (it.tproxyActive && !it.tproxyBypassed) || it.rootTunActive
        } == true
        val hasAnyTransparentProxy = networkSnapshot?.let { it.tproxyActive || it.rootTunActive } == true
        val errLower = lastError.lowercase()

        if (lastError.isNotBlank()) {
            return when {
                errLower.contains("captive") ->
                    "当前 Wi-Fi 需要网页登录，登录后自动重连"

                errLower.contains("unknownhost") || errLower.contains("dns") ||
                    errLower.contains("resolve") || errLower.contains("nodename") ||
                    errLower.contains("eai_") ->
                    if (hasAnyTransparentProxy) {
                        "域名解析失败，检测到透明代理，请在代理中放行 AnyIMS"
                    } else {
                        "无法解析运营商地址，请检查 DNS 或开启「不走 VPN」"
                    }

                errLower.contains("usim") || errLower.contains("isim") ||
                    errLower.contains("imsi") || errLower.contains("aka") ||
                    errLower.contains("securityexception") || errLower.contains("eap") ->
                    "SIM 鉴权失败，请到「诊断 → SIM 探测」检查"

                errLower.contains("ike_sa_init") ->
                    if (hasBlockingProxy) {
                        "连接超时，检测到透明代理，请放行 AnyIMS 或 UDP 500/4500"
                    } else {
                        "连接 ePDG 超时，当前网络可能拦截了 UDP 500/4500"
                    }

                errLower.contains("sip") || errLower.contains("register") ||
                    errLower.contains("403") || errLower.contains("401") ||
                    errLower.contains("408") || errLower.contains("503") ->
                    "SIP 注册被拒或超时，请确认套餐已开通 VoWiFi"

                errLower.contains("timeout") || errLower.contains("timed out") ||
                    errLower.contains("no response") ->
                    if (hasBlockingProxy) {
                        "连接超时，检测到透明代理，请放行 AnyIMS 或 UDP 500/4500"
                    } else {
                        "连接超时，当前网络可能拦截了 UDP 500/4500"
                    }

                errLower.contains("esp") || errLower.contains("tunnel") ->
                    "ESP 隧道断开，正在自动重连"

                errLower.contains("imsservice") || errLower.contains("unbound") ->
                    "等待系统接管服务，可开关飞行模式重试"

                errLower.contains("network lost") || errLower.contains("no usable network") ->
                    "无可用网络，联网后自动重连"

                else ->
                    "连接失败，正在重试，可在「诊断」看日志"
            }
        }

        if (engineState == SlotEngineState.WAITING_NETWORK) {
            if (!standbyOnStockIms && !boundToImsService) {
                return "等待系统接管服务，请确认 Root 模块已生效"
            }
            if (networkSnapshot?.bestWifi?.isCaptivePortal == true) {
                return "Wi-Fi 需要网页登录，登录后自动连接"
            }
            if (networkSnapshot?.airplaneModeOn == true && networkSnapshot.bestWifi == null) {
                return "飞行模式中，打开 Wi-Fi 即可使用"
            }
            if (networkSnapshot?.bestCellular?.isValidated == true && targetSubId >= 0 && config != null) {
                if (networkSnapshot.defaultDataSubId == targetSubId && !config.allowSameSimCellular) {
                    return "无 Wi-Fi 且当前用本卡流量，暂用原厂网络"
                }
                if (networkSnapshot.defaultDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
                    networkSnapshot.defaultDataSubId != targetSubId &&
                    !config.allowCrossSim
                ) {
                    return "无 Wi-Fi 且未开启借副卡流量，暂用原厂网络"
                }
            }
            return if (standbyOnStockIms) {
                "暂无可用 Wi-Fi，暂用原厂网络，联网后自动切换"
            } else {
                "等待可用 Wi-Fi 或副卡流量"
            }
        }

        return null
    }

    fun mapNetwork(snapshot: NetworkEnvironmentMonitor.NetworkSnapshot): NetworkUiModel {
        val wifiUi = mapChannel(snapshot.bestWifi)
        val ethUi = mapChannel(snapshot.bestEthernet)
        val cellUi = mapChannel(snapshot.bestCellular, snapshot.defaultDataSubId)

        val vpnLabel = if (snapshot.vpnActive) "已开启" else "未开启"
        val airplaneLabel = if (snapshot.airplaneModeOn) "开启" else "关闭"
        val tproxyLabel = when {
            snapshot.tproxyActive && snapshot.tproxyBypassed ->
                "已检测到 ${snapshot.proxyDetail.ifBlank { "TPROXY（已放行）" }}"
            snapshot.tproxyActive ->
                "已检测到 ${snapshot.proxyDetail.ifBlank { "TPROXY" }}（需放行 AnyIMS 或 UDP 500/4500）"
            snapshot.rootTunActive ->
                "已检测到 ${snapshot.proxyDetail.ifBlank { "Root TUN" }}（需放行 AnyIMS 或 UDP 500/4500）"
            else -> "未检测到"
        }

        val (headline, tone) = when {
            snapshot.bestWifi?.let { it.hasInternet && !it.isCaptivePortal && it.isValidated } == true -> {
                val extra = if (snapshot.airplaneModeOn) "（飞行模式）" else ""
                "Wi-Fi 已就绪$extra" to BadgeTone.SUCCESS
            }
            snapshot.bestEthernet?.let { it.hasInternet && it.isValidated } == true ->
                "以太网已就绪" to BadgeTone.SUCCESS
            snapshot.bestWifi?.isCaptivePortal == true && snapshot.bestCellular?.isValidated == true ->
                "Wi-Fi 需登录 · 可用蜂窝" to BadgeTone.WARNING
            snapshot.bestWifi?.isCaptivePortal == true ->
                "Wi-Fi 需网页登录" to BadgeTone.WARNING
            snapshot.bestCellular?.let { it.hasInternet && it.isValidated } == true ->
                "蜂窝数据已连接" to BadgeTone.INFO
            snapshot.bestWifi?.let { it.hasInternet && (it.hasIpv4 || it.hasIpv6) } == true ->
                "Wi-Fi 未验证" to BadgeTone.WARNING
            snapshot.airplaneModeOn ->
                "飞行模式（无 Wi-Fi）" to BadgeTone.ERROR
            else ->
                "无网络连接" to BadgeTone.ERROR
        }

        val shortSubline = when {
            snapshot.bestWifi?.let { it.hasInternet && !it.isCaptivePortal && it.isValidated } == true -> {
                val ifName = snapshot.bestWifi.interfaceName ?: "wlan"
                if (snapshot.bestCellular?.isValidated == true) "$ifName · 蜂窝可用" else ifName
            }
            snapshot.bestEthernet?.let { it.hasInternet && it.isValidated } == true ->
                snapshot.bestEthernet.interfaceName ?: "eth"
            snapshot.bestWifi?.isCaptivePortal == true && snapshot.bestCellular?.isValidated == true ->
                "需登录 Wi-Fi，当前可借蜂窝"
            snapshot.bestWifi?.isCaptivePortal == true ->
                "请先完成 Wi-Fi 网页认证"
            snapshot.bestCellular?.let { it.hasInternet && it.isValidated } == true -> {
                val ifName = snapshot.bestCellular.interfaceName ?: "蜂窝"
                "$ifName · 无 Wi-Fi"
            }
            snapshot.bestWifi?.let { it.hasInternet && (it.hasIpv4 || it.hasIpv6) } == true ->
                "${snapshot.bestWifi.interfaceName ?: "Wi-Fi"} 已获 IP，尝试连接中"
            snapshot.airplaneModeOn ->
                "打开 Wi-Fi 即可通话"
            else ->
                "请连接 Wi-Fi 或开启数据"
        }

        val summaryParts = buildList {
            add("Wi-Fi: ${wifiUi.statusLabel}")
            add("蜂窝: ${cellUi.statusLabel}")
            if (snapshot.bestEthernet != null) add("以太网: ${ethUi.statusLabel}")
            if (snapshot.vpnActive) add("VPN")
            if (snapshot.tproxyActive) add("TPROXY")
            else if (snapshot.rootTunActive) add("Root TUN")
            if (snapshot.airplaneModeOn) add("飞行模式")
        }

        return NetworkUiModel(
            headline = headline,
            shortSubline = shortSubline,
            summaryText = summaryParts.joinToString(" · "),
            tone = tone,
            wifi = wifiUi,
            ethernet = ethUi,
            cellular = cellUi,
            vpnActive = snapshot.vpnActive,
            vpnLabel = vpnLabel,
            tproxyActive = snapshot.tproxyActive,
            tproxyBypassed = snapshot.tproxyBypassed,
            rootTunActive = snapshot.rootTunActive,
            proxyDetail = snapshot.proxyDetail,
            tproxyLabel = tproxyLabel,
            airplaneModeOn = snapshot.airplaneModeOn,
            airplaneLabel = airplaneLabel,
            defaultDataSubId = snapshot.defaultDataSubId
        )
    }

    fun explainSlotTransport(
        slotId: Int,
        targetSubId: Int,
        config: AnyImsConfigStore.SlotConfig,
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot
    ): SlotTransportDecisionUi {
        if (targetSubId < 0) {
            return SlotTransportDecisionUi(
                slotId = slotId,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
                recommendedLabel = "无",
                interfaceName = "-",
                explanation = "未插卡",
                tone = BadgeTone.NEUTRAL
            )
        }

        val (recTech, recNet) = snapshot.recommendForSlot(
            targetSubId = targetSubId,
            allowCrossSim = config.allowCrossSim,
            allowSameSimCellular = config.allowSameSimCellular
        )

        val proxyNote = when {
            snapshot.tproxyActive && snapshot.tproxyBypassed ->
                "（TPROXY 已放行 VoWiFi）"
            snapshot.tproxyActive || snapshot.rootTunActive ->
                "（检测到透明代理，需放行本应用）"
            snapshot.vpnActive && config.vpnBypassBindUnderlying ->
                "（直连，不走 VPN）"
            snapshot.vpnActive ->
                "（经由系统 VPN）"
            else -> ""
        }

        if (recTech == ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN && recNet != null) {
            val ifName = recNet.interfaceName ?: if (recNet.kind == NetworkEnvironmentMonitor.TransportKind.ETHERNET) "eth" else "wlan"
            val explanation = when {
                recNet.kind == NetworkEnvironmentMonitor.TransportKind.ETHERNET ->
                    "走以太网（$ifName）$proxyNote"
                recNet.isValidated && snapshot.airplaneModeOn ->
                    "飞行模式走 Wi-Fi（$ifName）$proxyNote"
                recNet.isValidated ->
                    "走 Wi-Fi（$ifName）$proxyNote"
                else ->
                    "尝试走未验证 Wi-Fi（$ifName）$proxyNote"
            }
            val tone = if (recNet.isValidated) BadgeTone.SUCCESS else BadgeTone.WARNING
            return SlotTransportDecisionUi(
                slotId = slotId,
                recommendedTech = recTech,
                recommendedLabel = techDisplayName(recTech),
                interfaceName = ifName,
                explanation = explanation,
                tone = tone
            )
        }

        if (recTech == ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM && recNet != null) {
            val ifName = recNet.interfaceName ?: "cell"
            val isOtherSimData = snapshot.defaultDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
                snapshot.defaultDataSubId != targetSubId
            val explanation = if (isOtherSimData) {
                "借副卡流量（Sub ${snapshot.defaultDataSubId} · $ifName）$proxyNote"
            } else {
                "使用本卡流量（$ifName）$proxyNote"
            }
            return SlotTransportDecisionUi(
                slotId = slotId,
                recommendedTech = recTech,
                recommendedLabel = techDisplayName(recTech),
                interfaceName = ifName,
                explanation = explanation,
                tone = BadgeTone.INFO
            )
        }

        val reason = when {
            snapshot.bestWifi?.isCaptivePortal == true ->
                "Wi-Fi 需网页登录，已暂停连接"
            snapshot.bestWifi != null && !snapshot.bestWifi.hasIpv4 && !snapshot.bestWifi.hasIpv6 ->
                "Wi-Fi 正在获取 IP"
            snapshot.bestCellular?.isValidated == true &&
                snapshot.defaultDataSubId == targetSubId &&
                !config.allowSameSimCellular ->
                "当前为本卡流量，未开启「允许用本卡流量连接」"
            snapshot.bestCellular?.isValidated == true &&
                snapshot.defaultDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
                snapshot.defaultDataSubId != targetSubId &&
                !config.allowCrossSim ->
                "副卡流量可用，未开启「没 Wi-Fi 时借副卡流量」"
            snapshot.airplaneModeOn ->
                "飞行模式中，请打开 Wi-Fi"
            else ->
                "当前无可用网络"
        }

        return SlotTransportDecisionUi(
            slotId = slotId,
            recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
            recommendedLabel = "不可用",
            interfaceName = "-",
            explanation = reason,
            tone = if (snapshot.bestWifi?.isCaptivePortal == true) BadgeTone.WARNING else BadgeTone.ERROR
        )
    }

    private fun mapChannel(
        net: NetworkEnvironmentMonitor.TrackedNetwork?,
        defaultDataSubId: Int? = null
    ): TransportChannelUi {
        if (net == null) {
            return TransportChannelUi(
                available = false,
                statusLabel = "未连接",
                detailText = "未连接",
                tone = BadgeTone.NEUTRAL
            )
        }
        val ipStack = buildString {
            if (net.hasIpv4) append("IPv4")
            if (net.hasIpv4 && net.hasIpv6) append("/")
            if (net.hasIpv6) append("IPv6")
            if (isEmpty()) append("无 IP")
        }
        val (statusLabel, tone) = when {
            net.isCaptivePortal -> "需登录" to BadgeTone.WARNING
            net.isValidated -> "正常" to BadgeTone.SUCCESS
            net.hasIpv4 || net.hasIpv6 -> "未验证" to BadgeTone.WARNING
            else -> "等待 IP" to BadgeTone.WARNING
        }
        val detailParts = buildList {
            add(net.interfaceName ?: "未知接口")
            add(ipStack)
            if (defaultDataSubId != null && defaultDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                add("数据卡 Sub $defaultDataSubId")
            }
        }
        return TransportChannelUi(
            available = true,
            statusLabel = statusLabel,
            detailText = detailParts.joinToString(" · "),
            tone = tone
        )
    }
}
