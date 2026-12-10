package io.github.anyims.ui

import android.telephony.SubscriptionManager
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.engine.CellularBlockState
import io.github.anyims.engine.SlotEngineState
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.net.NetworkEnvironmentMonitor.NetworkSnapshot
import io.github.anyims.net.NetworkEnvironmentMonitor.TrackedNetwork
import io.github.anyims.net.NetworkEnvironmentMonitor.TransportKind
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.SimCardDisplayInfo
import io.github.anyims.ui.model.UiStateMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStateMapperTest {

    private fun mkNet(
        handle: Long,
        kind: TransportKind,
        iface: String?,
        validated: Boolean = true,
        captive: Boolean = false,
        v4: Boolean = true,
        v6: Boolean = false,
        dnsCount: Int = 2,
        fp: String = "192.168.1.10"
    ) = TrackedNetwork(
        network = null,
        handle = handle,
        kind = kind,
        hasInternet = true,
        isValidated = validated,
        isCaptivePortal = captive,
        isMetered = kind == TransportKind.CELLULAR,
        isVpn = false,
        interfaceName = iface,
        hasIpv4 = v4,
        hasIpv6 = v6,
        dnsCount = dnsCount,
        addressFingerprint = fp
    )

    private fun mkSnapshot(
        slotId: Int = 0,
        subId: Int = 5,
        enabled: Boolean = true,
        bound: Boolean = true,
        state: SlotEngineState = SlotEngineState.REGISTERED,
        tech: Int = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
        imsIp: String = "10.240.1.2",
        pcscf: String = "10.241.9.9",
        number: String = "+447700900123",
        lastError: String = "",
        activeCalls: Int = 0,
        pendingHandoff: Boolean = false,
        mock: Boolean = false
    ) = SlotStatusSnapshot(
        slotId = slotId,
        subId = subId,
        enabled = enabled,
        boundToImsService = bound,
        engineState = state,
        activeTech = tech,
        imsLocalIp = imsIp,
        pcscfIp = pcscf,
        associatedNumber = number,
        lastError = lastError,
        activeCalls = activeCalls,
        pendingHandoff = pendingHandoff,
        mockLoopbackMode = mock
    )

    private val vfSim = SimCardDisplayInfo(
        slotId = 0,
        isPresent = true,
        subId = 5,
        carrierName = "Vodafone UK",
        mcc = "234",
        mnc = "15",
        number = "+447700900123"
    )

    @Test
    fun mapSlotCoversAllSixEngineStatesTechNamesAndMockMode() {
        val cfg = AnyImsConfigStore.SlotConfig(slotId = 0, enabled = true)

        // techDisplayName mapping (plain human Chinese)
        assertEquals("Wi-Fi", UiStateMapper.techDisplayName(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN))
        assertEquals("副卡流量", UiStateMapper.techDisplayName(ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM))
        assertEquals("4G", UiStateMapper.techDisplayName(ImsRegistrationImplBase.REGISTRATION_TECH_LTE))
        assertEquals("5G", UiStateMapper.techDisplayName(ImsRegistrationImplBase.REGISTRATION_TECH_NR))
        assertEquals("无", UiStateMapper.techDisplayName(ImsRegistrationImplBase.REGISTRATION_TECH_NONE))
        assertEquals("TECH(99)", UiStateMapper.techDisplayName(99))

        // 1. DISABLED (SIM present)
        val disabled = UiStateMapper.mapSlot(
            mkSnapshot(enabled = false, state = SlotEngineState.DISABLED, tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE, imsIp = "", pcscf = "", number = ""),
            cfg.copy(enabled = false),
            vfSim
        )
        assertEquals("SIM 1 · Vodafone UK", disabled.title)
        assertEquals("234/15 · Sub 5", disabled.subtitle)
        assertEquals("原厂模式", disabled.badgeLabel)
        assertEquals(BadgeTone.NEUTRAL, disabled.badgeTone)
        assertTrue(disabled.canToggle)
        assertFalse(disabled.canReconnect)
        assertFalse(disabled.isBusyConnecting)
        assertNull(disabled.errorRecoveryTip)
        assertEquals("+447700900123", disabled.associatedNumber)

        // 2. WAITING_NETWORK (bound vs unbound)
        val waitingBound = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.WAITING_NETWORK, bound = true, tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE),
            cfg,
            vfSim
        )
        assertEquals("等待网络", waitingBound.badgeLabel)
        assertEquals(BadgeTone.WARNING, waitingBound.badgeTone)
        assertFalse(waitingBound.isBusyConnecting)
        assertTrue(waitingBound.canReconnect)
        assertNotNull(waitingBound.errorRecoveryTip)

        val waitingUnbound = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.WAITING_NETWORK, bound = false, tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE)
                .copy(carrierOverrideActive = true),
            cfg,
            vfSim
        )
        assertEquals("等待接管", waitingUnbound.badgeLabel)
        assertEquals(BadgeTone.WARNING, waitingUnbound.badgeTone)
        assertTrue(waitingUnbound.errorRecoveryTip!!.contains("接管"))

        // 2b. WAITING_NETWORK standing by on stock IMS (carrierOverrideActive = false)
        val cellOwnSim = mkNet(200L, TransportKind.CELLULAR, "rmnet_data4", validated = true)
        val ownSimSnap = NetworkSnapshot(5, false, defaultDataSubId = 5, defaultNetworkHandle = 200L, vpnActive = false, bestWifi = null, bestCellular = cellOwnSim, bestEthernet = null)
        val standbyStock = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.WAITING_NETWORK, bound = false, tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE)
                .copy(carrierOverrideActive = false),
            cfg.copy(allowSameSimCellular = false),
            vfSim,
            ownSimSnap
        )
        assertEquals("待机 · 原厂网络", standbyStock.badgeLabel)
        assertEquals(BadgeTone.INFO, standbyStock.badgeTone)
        assertTrue(standbyStock.errorRecoveryTip!!.contains("本卡流量") && standbyStock.errorRecoveryTip!!.contains("原厂网络"))

        // 2c. Auto-disabled unsupported carrier notice surfaces even in DISABLED state
        val unsupportedDisabled = UiStateMapper.mapSlot(
            mkSnapshot(
                enabled = false,
                state = SlotEngineState.DISABLED,
                bound = false,
                tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
                lastError = "UNSUPPORTED_CARRIER_NO_EPDG:epdg.epc.mnc002.mcc460.pub.3gppnetwork.org"
            ),
            cfg.copy(enabled = false),
            vfSim
        )
        assertEquals("原厂模式", unsupportedDisabled.badgeLabel)
        assertNotNull(unsupportedDisabled.errorRecoveryTip)
        assertTrue(unsupportedDisabled.errorRecoveryTip!!.contains("不支持 VoWiFi"))

        // 3. CONNECTING_EPDG
        val connecting = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.CONNECTING_EPDG, tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN),
            cfg,
            vfSim
        )
        assertEquals("连接中…", connecting.badgeLabel)
        assertEquals(BadgeTone.INFO, connecting.badgeTone)
        assertTrue(connecting.isBusyConnecting)

        // 4. REGISTERING_IMS
        val registering = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERING_IMS, tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN),
            cfg,
            vfSim
        )
        assertEquals("注册中…", registering.badgeLabel)
        assertEquals(BadgeTone.INFO, registering.badgeTone)
        assertTrue(registering.isBusyConnecting)

        // 5a. REGISTERED [Wi-Fi]
        val regIwlan = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERED, tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN),
            cfg,
            vfSim
        )
        assertEquals("已注册 · Wi-Fi", regIwlan.badgeLabel)
        assertEquals(BadgeTone.SUCCESS, regIwlan.badgeTone)
        assertFalse(regIwlan.isBusyConnecting)
        assertEquals("Wi-Fi", regIwlan.techLabel)
        assertEquals("10.240.1.2", regIwlan.imsLocalIp)
        assertEquals("10.241.9.9", regIwlan.pcscfIp)
        assertNull(regIwlan.errorRecoveryTip)

        // 5b. REGISTERED [Cross-SIM]
        val regCrossSim = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERED, tech = ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM),
            cfg,
            vfSim
        )
        assertEquals("已注册 · 副卡流量", regCrossSim.badgeLabel)
        assertEquals(BadgeTone.SUCCESS, regCrossSim.badgeTone)
        assertEquals("副卡流量", regCrossSim.techLabel)

        // 5c. REGISTERED in Mock Loopback mode
        val regMock = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERED, tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, mock = true),
            cfg.copy(mockLoopbackMode = true),
            vfSim
        )
        assertEquals("已模拟", regMock.badgeLabel)
        assertTrue(regMock.policySummary.contains("模拟"))

        // 6. RECONNECTING_BACKOFF
        val backoff = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.RECONNECTING_BACKOFF, lastError = "UnknownHostException: epdg.example.com"),
            cfg,
            vfSim
        )
        assertEquals("重试中", backoff.badgeLabel)
        assertEquals(BadgeTone.ERROR, backoff.badgeTone)
        assertTrue(backoff.isBusyConnecting)
        assertNotNull(backoff.errorRecoveryTip)
        assertTrue(backoff.errorRecoveryTip!!.contains("DNS"))
    }

    @Test
    fun mapSlotHandlesNoSimHotRemovalPendingHandoffAndPolicySummary() {
        val noSim = SimCardDisplayInfo(slotId = 1, isPresent = false)
        val defaultCfg = AnyImsConfigStore.SlotConfig(slotId = 1, enabled = false)

        // No SIM & disabled -> toggle and reconnect both disabled
        val noSimDisabled = UiStateMapper.mapSlot(
            mkSnapshot(slotId = 1, subId = SubscriptionManager.INVALID_SUBSCRIPTION_ID, enabled = false, state = SlotEngineState.DISABLED),
            defaultCfg,
            noSim
        )
        assertEquals("SIM 2 · 未插卡", noSimDisabled.title)
        assertEquals("未插卡", noSimDisabled.badgeLabel)
        assertEquals(BadgeTone.NEUTRAL, noSimDisabled.badgeTone)
        assertFalse(noSimDisabled.isSimPresent)
        assertFalse(noSimDisabled.canToggle)
        assertFalse(noSimDisabled.canReconnect)

        // Hot-removed SIM while enabled (non-mock) -> MUST keep canToggle=true to disable/recover, canReconnect=false!
        val hotRemoved = UiStateMapper.mapSlot(
            mkSnapshot(slotId = 1, subId = SubscriptionManager.INVALID_SUBSCRIPTION_ID, enabled = true, state = SlotEngineState.WAITING_NETWORK, mock = false),
            defaultCfg.copy(enabled = true),
            noSim
        )
        assertTrue("Enabled slot without SIM must remain toggleable so user can turn it off", hotRemoved.canToggle)
        assertFalse("Enabled non-mock slot without SIM must disable reconnect", hotRemoved.canReconnect)

        // Mock mode without SIM -> canReconnect allowed for offline loopback testing
        val noSimMock = UiStateMapper.mapSlot(
            mkSnapshot(slotId = 1, subId = SubscriptionManager.INVALID_SUBSCRIPTION_ID, enabled = true, state = SlotEngineState.REGISTERED, mock = true),
            defaultCfg.copy(enabled = true, mockLoopbackMode = true),
            noSim
        )
        assertTrue(noSimMock.canToggle)
        assertTrue(noSimMock.canReconnect)

        // Pending handoff during active call
        val handoffUi = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERED, activeCalls = 1, pendingHandoff = true),
            AnyImsConfigStore.SlotConfig(slotId = 0, enabled = true, allowCrossSim = false, vpnBypassBindUnderlying = false),
            vfSim
        )
        assertNotNull(handoffUi.pendingHandoffBanner)
        assertTrue(handoffUi.pendingHandoffBanner!!.contains("通话"))
        assertEquals("仅 Wi-Fi", handoffUi.policySummary)
        assertEquals(1, handoffUi.activeCalls)

        val noHandoffUi = UiStateMapper.mapSlot(
            mkSnapshot(state = SlotEngineState.REGISTERED, activeCalls = 0, pendingHandoff = false),
            AnyImsConfigStore.SlotConfig(
                slotId = 0,
                enabled = true,
                allowCrossSim = true,
                vpnBypassBindUnderlying = true,
                allowSameSimCellular = true,
                mockLoopbackMode = true
            ),
            vfSim
        )
        assertNull(noHandoffUi.pendingHandoffBanner)
        assertEquals("借副卡 · 直连 · 本卡流量 · 模拟", noHandoffUi.policySummary)
    }

    @Test
    fun resolveErrorRecoveryTipCoversDnsTimeoutSimCaptiveSipEspUnboundTproxyAndOffline() {
        // DISABLED & REGISTERED suppress error tips even if stale error text exists
        assertNull(UiStateMapper.resolveErrorRecoveryTip("DNS error", SlotEngineState.DISABLED))
        assertNull(UiStateMapper.resolveErrorRecoveryTip("DNS error", SlotEngineState.REGISTERED))

        // DNS failures (normal vs TPROXY active)
        val dnsTip = UiStateMapper.resolveErrorRecoveryTip("UnknownHostException: EAI_NODATA", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(dnsTip.contains("DNS") || dnsTip.contains("解析"))

        val tproxySnap = NetworkSnapshot(
            generation = 99,
            airplaneModeOn = false,
            defaultDataSubId = 2,
            defaultNetworkHandle = 100L,
            vpnActive = false,
            bestWifi = mkNet(100L, TransportKind.WIFI, "wlan0"),
            bestCellular = null,
            bestEthernet = null,
            tproxyActive = true,
            rootTunActive = false,
            proxyDetail = "TPROXY (表 100)"
        )
        val dnsTproxyTip = UiStateMapper.resolveErrorRecoveryTip(
            "UnknownHostException: epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            SlotEngineState.RECONNECTING_BACKOFF,
            networkSnapshot = tproxySnap
        )!!
        assertTrue("Expected transparent proxy guidance, got: $dnsTproxyTip", dnsTproxyTip.contains("透明代理") && dnsTproxyTip.contains("放行"))

        // ePDG / IKEv2 timeout (normal vs TPROXY active)
        val ikeTip = UiStateMapper.resolveErrorRecoveryTip("IKE_SA_INIT timeout after 5s", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(ikeTip.contains("ePDG") && ikeTip.contains("500/4500"))

        val ikeTproxyTip = UiStateMapper.resolveErrorRecoveryTip(
            "IKE_SA_INIT timeout after 5s",
            SlotEngineState.RECONNECTING_BACKOFF,
            networkSnapshot = tproxySnap
        )!!
        assertTrue(ikeTproxyTip.contains("透明代理") && ikeTproxyTip.contains("500/4500"))

        // Generic timeout
        val genericTimeoutTip = UiStateMapper.resolveErrorRecoveryTip("Socket timed out waiting for server", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(genericTimeoutTip.contains("超时"))

        // SIM / USIM / AKA / SecurityException
        val simTip = UiStateMapper.resolveErrorRecoveryTip("USIM EAP-AKA authentication failed", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(simTip.contains("SIM") && simTip.contains("探测"))

        // Captive portal from error text AND from NetworkSnapshot in WAITING_NETWORK
        val captiveErrTip = UiStateMapper.resolveErrorRecoveryTip("Captive portal blocked", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(captiveErrTip.contains("网页登录"))
        val captiveWifi = mkNet(101L, TransportKind.WIFI, "wlan0", validated = false, captive = true)
        val captiveSnap = NetworkSnapshot(1, false, -1, 101L, false, captiveWifi, null, null)
        val captiveWaitTip = UiStateMapper.resolveErrorRecoveryTip("", SlotEngineState.WAITING_NETWORK, boundToImsService = true, networkSnapshot = captiveSnap)!!
        assertTrue(captiveWaitTip.contains("网页登录"))

        // SIP registration errors including SIP 403 and SIP 408 Request Timeout
        val sip403Tip = UiStateMapper.resolveErrorRecoveryTip("SIP REGISTER rejected: 403 Forbidden", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(sip403Tip.contains("SIP"))
        val sip408Tip = UiStateMapper.resolveErrorRecoveryTip("SIP REGISTER 408 Request Timeout", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue("SIP 408 timeout should map to SIP recovery hint, got: $sip408Tip", sip408Tip.contains("SIP"))

        // ESP tunnel disconnect
        val espTip = UiStateMapper.resolveErrorRecoveryTip("ESP tunnel EOF", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(espTip.contains("ESP"))

        // Unbound ImsService (error text and WAITING_NETWORK flag)
        val unboundErrTip = UiStateMapper.resolveErrorRecoveryTip("ImsService unbound", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(unboundErrTip.contains("接管"))
        val unboundWaitTip = UiStateMapper.resolveErrorRecoveryTip("", SlotEngineState.WAITING_NETWORK, boundToImsService = false)!!
        assertTrue(unboundWaitTip.contains("接管"))

        // Airplane mode without Wi-Fi in WAITING_NETWORK
        val airplaneSnap = NetworkSnapshot(2, true, -1, null, false, null, null, null)
        val airplaneTip = UiStateMapper.resolveErrorRecoveryTip("", SlotEngineState.WAITING_NETWORK, boundToImsService = true, networkSnapshot = airplaneSnap)!!
        assertTrue(airplaneTip.contains("飞行模式"))

        // Network lost & unknown fallback
        val netLostTip = UiStateMapper.resolveErrorRecoveryTip("No usable network available", SlotEngineState.WAITING_NETWORK)!!
        assertTrue(netLostTip.contains("无可用"))
        val fallbackTip = UiStateMapper.resolveErrorRecoveryTip("Unexpected weird fault", SlotEngineState.RECONNECTING_BACKOFF)!!
        assertTrue(fallbackTip.contains("诊断"))
    }

    @Test
    fun mapNetworkAndExplainSlotTransportCoverWifiCaptiveAirplaneVpnTproxyCrossSimAndOffline() {
        val wifiOk = mkNet(100L, TransportKind.WIFI, "wlan0", validated = true, v4 = true, v6 = true)
        val wifiCaptive = mkNet(101L, TransportKind.WIFI, "wlan0", validated = false, captive = true)
        val wifiUnvalIp = mkNet(102L, TransportKind.WIFI, "wlan0", validated = false, captive = false, v4 = true, v6 = false)
        val wifiNoIp = mkNet(103L, TransportKind.WIFI, "wlan0", validated = false, captive = false, v4 = false, v6 = false)
        val cellSub2 = mkNet(200L, TransportKind.CELLULAR, "rmnet_data0", validated = true, v4 = false, v6 = true, fp = "2409::1")
        val ethOk = mkNet(300L, TransportKind.ETHERNET, "eth0", validated = true)

        val defaultCfg = AnyImsConfigStore.SlotConfig(slotId = 0, allowCrossSim = true, vpnBypassBindUnderlying = true)

        // 1. Validated Wi-Fi + VPN active (bypass ON vs OFF)
        val wifiVpnSnap = NetworkSnapshot(1, false, 2, 100L, vpnActive = true, bestWifi = wifiOk, bestCellular = cellSub2, bestEthernet = null)
        val wifiVpnUi = UiStateMapper.mapNetwork(wifiVpnSnap)
        assertEquals(BadgeTone.SUCCESS, wifiVpnUi.tone)
        assertTrue(wifiVpnUi.vpnActive)
        assertFalse(wifiVpnUi.tproxyActive)
        assertEquals("已开启", wifiVpnUi.vpnLabel)
        assertEquals("未检测到", wifiVpnUi.tproxyLabel)
        assertEquals("正常", wifiVpnUi.wifi.statusLabel)
        assertEquals("wlan0 · 蜂窝可用", wifiVpnUi.shortSubline)
        assertTrue(wifiVpnUi.wifi.detailText.contains("IPv4/IPv6"))
        assertTrue(wifiVpnUi.summaryText.contains("VPN"))

        val decBypassOn = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg, snapshot = wifiVpnSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, decBypassOn.recommendedTech)
        assertEquals("wlan0", decBypassOn.interfaceName)
        assertTrue(decBypassOn.explanation.contains("不走 VPN"))

        val decBypassOff = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg.copy(vpnBypassBindUnderlying = false), snapshot = wifiVpnSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, decBypassOff.recommendedTech)
        assertTrue(decBypassOff.explanation.contains("系统 VPN"))

        // 1b. Validated Wi-Fi + TPROXY active (unbypassed vs bypassed)
        val tproxySnap = wifiVpnSnap.copy(vpnActive = false, tproxyActive = true, tproxyBypassed = false, proxyDetail = "TPROXY (表 100)")
        val tproxyUi = UiStateMapper.mapNetwork(tproxySnap)
        assertTrue(tproxyUi.tproxyActive)
        assertFalse(tproxyUi.tproxyBypassed)
        assertTrue(tproxyUi.tproxyLabel.contains("TPROXY (表 100)") && tproxyUi.tproxyLabel.contains("需放行"))
        assertTrue(tproxyUi.summaryText.contains("TPROXY"))
        val decTproxy = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg, snapshot = tproxySnap)
        assertTrue(decTproxy.explanation.contains("透明代理"))

        val tproxyBypassedSnap = wifiVpnSnap.copy(
            vpnActive = false,
            tproxyActive = true,
            tproxyBypassed = true,
            proxyDetail = "TPROXY (表 2024 · UDP 500/4500 已放行)"
        )
        val tproxyBypassedUi = UiStateMapper.mapNetwork(tproxyBypassedSnap)
        assertTrue(tproxyBypassedUi.tproxyActive)
        assertTrue(tproxyBypassedUi.tproxyBypassed)
        assertTrue(tproxyBypassedUi.tproxyLabel.contains("已放行"))
        val decTproxyBypassed = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg, snapshot = tproxyBypassedSnap)
        assertTrue(decTproxyBypassed.explanation.contains("已放行"))

        // 2. Airplane Mode + Wi-Fi ON
        val airplaneWifiSnap = NetworkSnapshot(2, airplaneModeOn = true, defaultDataSubId = -1, defaultNetworkHandle = 100L, vpnActive = false, bestWifi = wifiOk, bestCellular = null, bestEthernet = null)
        val airplaneWifiUi = UiStateMapper.mapNetwork(airplaneWifiSnap)
        assertEquals(BadgeTone.SUCCESS, airplaneWifiUi.tone)
        assertTrue(airplaneWifiUi.headline.contains("飞行模式"))
        assertTrue(airplaneWifiUi.airplaneModeOn)
        val decAirplaneWifi = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, airplaneWifiSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, decAirplaneWifi.recommendedTech)
        assertTrue(decAirplaneWifi.explanation.contains("飞行模式"))

        // 3. Ethernet only -> IWLAN
        val ethSnap = NetworkSnapshot(3, false, -1, 300L, false, null, null, ethOk)
        val ethUi = UiStateMapper.mapNetwork(ethSnap)
        assertEquals(BadgeTone.SUCCESS, ethUi.tone)
        assertTrue(ethUi.ethernet.available)
        val decEth = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, ethSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, decEth.recommendedTech)
        assertEquals("eth0", decEth.interfaceName)

        // 4. Captive portal Wi-Fi + Cross-SIM cellular
        val captiveCellSnap = NetworkSnapshot(4, false, 2, 200L, false, wifiCaptive, cellSub2, null)
        val captiveCellUi = UiStateMapper.mapNetwork(captiveCellSnap)
        assertEquals(BadgeTone.WARNING, captiveCellUi.tone)
        assertEquals("需登录", captiveCellUi.wifi.statusLabel)
        val decCrossSim = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg, snapshot = captiveCellSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM, decCrossSim.recommendedTech)
        assertEquals("副卡流量", decCrossSim.recommendedLabel)
        assertEquals(BadgeTone.INFO, decCrossSim.tone)
        assertTrue(decCrossSim.explanation.contains("Sub 2"))

        // 5. Captive portal Wi-Fi alone -> NONE
        val captiveOnlySnap = NetworkSnapshot(5, false, -1, 101L, false, wifiCaptive, null, null)
        assertEquals(BadgeTone.WARNING, UiStateMapper.mapNetwork(captiveOnlySnap).tone)
        val decCaptiveOnly = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, captiveOnlySnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decCaptiveOnly.recommendedTech)
        assertEquals(BadgeTone.WARNING, decCaptiveOnly.tone)
        assertTrue(decCaptiveOnly.explanation.contains("网页登录"))

        // 6. Cross-SIM cellular only (enabled vs disabled) & Same-SIM cellular (blocked vs allowed)
        val cellOnlyOtherSim = NetworkSnapshot(6, false, defaultDataSubId = 2, defaultNetworkHandle = 200L, vpnActive = false, bestWifi = null, bestCellular = cellSub2, bestEthernet = null)
        assertEquals(BadgeTone.INFO, UiStateMapper.mapNetwork(cellOnlyOtherSim).tone)
        val decCrossDisabled = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg.copy(allowCrossSim = false), snapshot = cellOnlyOtherSim)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decCrossDisabled.recommendedTech)
        assertTrue(decCrossDisabled.explanation.contains("副卡流量"))

        val cellOnlySameSim = NetworkSnapshot(7, false, defaultDataSubId = 5, defaultNetworkHandle = 200L, vpnActive = false, bestWifi = null, bestCellular = cellSub2, bestEthernet = null)
        val decSameSimBlocked = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg.copy(allowSameSimCellular = false), snapshot = cellOnlySameSim)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decSameSimBlocked.recommendedTech)
        assertTrue(decSameSimBlocked.explanation.contains("本卡流量"))

        val decSameSimAllowed = UiStateMapper.explainSlotTransport(0, targetSubId = 5, config = defaultCfg.copy(allowSameSimCellular = true), snapshot = cellOnlySameSim)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM, decSameSimAllowed.recommendedTech)
        assertTrue(decSameSimAllowed.explanation.contains("本卡流量"))

        // 7. Unvalidated Wi-Fi with IP (fallback IWLAN) vs without IP (waiting DHCP)
        val unvalIpSnap = NetworkSnapshot(8, false, -1, 102L, false, wifiUnvalIp, null, null)
        assertEquals(BadgeTone.WARNING, UiStateMapper.mapNetwork(unvalIpSnap).tone)
        val decUnvalIp = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, unvalIpSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, decUnvalIp.recommendedTech)
        assertEquals(BadgeTone.WARNING, decUnvalIp.tone)

        val noIpSnap = NetworkSnapshot(9, false, -1, null, false, wifiNoIp, null, null)
        assertEquals("等待 IP", UiStateMapper.mapNetwork(noIpSnap).wifi.statusLabel)
        val decNoIp = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, noIpSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decNoIp.recommendedTech)
        assertTrue(decNoIp.explanation.contains("IP"))

        // 8. Airplane mode without Wi-Fi & completely offline
        val airplaneOffSnap = NetworkSnapshot(10, airplaneModeOn = true, defaultDataSubId = -1, defaultNetworkHandle = null, vpnActive = false, bestWifi = null, bestCellular = null, bestEthernet = null)
        assertEquals(BadgeTone.ERROR, UiStateMapper.mapNetwork(airplaneOffSnap).tone)
        val decAirplaneOff = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, airplaneOffSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decAirplaneOff.recommendedTech)
        assertTrue(decAirplaneOff.explanation.contains("飞行模式"))

        val offlineSnap = NetworkSnapshot(11, airplaneModeOn = false, defaultDataSubId = -1, defaultNetworkHandle = null, vpnActive = false, bestWifi = null, bestCellular = null, bestEthernet = null)
        val offlineUi = UiStateMapper.mapNetwork(offlineSnap)
        assertEquals(BadgeTone.ERROR, offlineUi.tone)
        assertFalse(offlineUi.wifi.available)
        assertFalse(offlineUi.cellular.available)
        val decOffline = UiStateMapper.explainSlotTransport(0, 5, defaultCfg, offlineSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decOffline.recommendedTech)
        assertEquals(BadgeTone.ERROR, decOffline.tone)

        // 9. Missing SIM (targetSubId < 0)
        val decNoSim = UiStateMapper.explainSlotTransport(1, SubscriptionManager.INVALID_SUBSCRIPTION_ID, defaultCfg, wifiVpnSnap)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE, decNoSim.recommendedTech)
        assertEquals(BadgeTone.NEUTRAL, decNoSim.tone)
        assertTrue(decNoSim.explanation.contains("未插卡"))
    }

    @Test
    fun mapSlotPropagatesCellularSearchBlockStateWhileKeepingHeaderSubtitleClean() {
        val disabledCfg = AnyImsConfigStore.SlotConfig(
            slotId = 0,
            enabled = false,
            disableCellularSearch = true
        )
        val disabledSnap = mkSnapshot(
            enabled = false,
            bound = false,
            state = SlotEngineState.DISABLED,
            tech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
            imsIp = "",
            pcscf = "",
            number = ""
        )

        // Default (cellularSearchBlocked = false) keeps subtitle clean and state ACTIVE_NORMAL
        val notYetBlocked = UiStateMapper.mapSlot(disabledSnap, disabledCfg, vfSim)
        assertEquals("原厂模式", notYetBlocked.badgeLabel)
        assertEquals("234/15 · Sub 5", notYetBlocked.subtitle)
        assertFalse(notYetBlocked.cellularSearchBlocked)
        assertEquals(CellularBlockState.ACTIVE_NORMAL, notYetBlocked.cellularBlockState)

        // VoWiFi DISABLED (原厂模式) + BLOCKED_MODEM -> header subtitle stays clean (peer Home switch shows live state)
        val blockedWithVoWiFiOff = UiStateMapper.mapSlot(
            snapshot = disabledSnap,
            config = disabledCfg,
            simInfo = vfSim,
            cellularSearchBlocked = true,
            cellularBlockState = CellularBlockState.BLOCKED_MODEM
        )
        assertEquals("原厂模式", blockedWithVoWiFiOff.badgeLabel)
        assertEquals(BadgeTone.NEUTRAL, blockedWithVoWiFiOff.badgeTone)
        assertEquals("234/15 · Sub 5", blockedWithVoWiFiOff.subtitle)
        assertTrue(blockedWithVoWiFiOff.cellularSearchBlocked)
        assertEquals(CellularBlockState.BLOCKED_MODEM, blockedWithVoWiFiOff.cellularBlockState)
        assertFalse(blockedWithVoWiFiOff.isEnabled)

        // VoWiFi REGISTERED (Wi-Fi) + BLOCKED_RADIO_OFF -> propagates state accurately
        val regCfg = AnyImsConfigStore.SlotConfig(
            slotId = 0,
            enabled = true,
            disableCellularSearch = true
        )
        val blockedWithVoWiFiOn = UiStateMapper.mapSlot(
            snapshot = mkSnapshot(state = SlotEngineState.REGISTERED, tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN),
            config = regCfg,
            simInfo = vfSim,
            cellularSearchBlocked = true,
            cellularBlockState = CellularBlockState.BLOCKED_RADIO_OFF
        )
        assertEquals("已注册 · Wi-Fi", blockedWithVoWiFiOn.badgeLabel)
        assertEquals(BadgeTone.SUCCESS, blockedWithVoWiFiOn.badgeTone)
        assertEquals("234/15 · Sub 5", blockedWithVoWiFiOn.subtitle)
        assertTrue(blockedWithVoWiFiOn.cellularSearchBlocked)
        assertEquals(CellularBlockState.BLOCKED_RADIO_OFF, blockedWithVoWiFiOn.cellularBlockState)
        assertTrue(blockedWithVoWiFiOn.isEnabled)

        // Present SIM without MCC/MNC/subId formats cleanly
        val minimalSim = SimCardDisplayInfo(slotId = 0, isPresent = true)
        val minimalBlocked = UiStateMapper.mapSlot(
            snapshot = disabledSnap.copy(subId = SubscriptionManager.INVALID_SUBSCRIPTION_ID),
            config = disabledCfg,
            simInfo = minimalSim,
            cellularSearchBlocked = true,
            cellularBlockState = CellularBlockState.BLOCKED_MODEM
        )
        assertEquals("SIM 已就绪", minimalBlocked.subtitle)
        assertTrue(minimalBlocked.cellularSearchBlocked)
        assertEquals(CellularBlockState.BLOCKED_MODEM, minimalBlocked.cellularBlockState)
    }
}
