package io.github.anyims.engine

import android.telephony.SubscriptionManager
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.net.NetworkEnvironmentMonitor.NetworkSnapshot
import io.github.anyims.net.NetworkEnvironmentMonitor.TrackedNetwork
import io.github.anyims.net.NetworkEnvironmentMonitor.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class VoWiFiStateAndNetworkTest {

    private fun mkNet(
        handle: Long,
        kind: TransportKind,
        iface: String,
        validated: Boolean = true,
        captive: Boolean = false,
        v4: Boolean = true,
        v6: Boolean = false,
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
        dnsCount = 1,
        addressFingerprint = fp
    )

    @Test
    fun networkRecommendationAcrossAllRealWorldEnvironments() {
        val wifiOk = mkNet(100L, TransportKind.WIFI, "wlan0", validated = true)
        val wifiCaptive = mkNet(101L, TransportKind.WIFI, "wlan0", validated = false, captive = true)
        val wifiUnvalWithIp = mkNet(102L, TransportKind.WIFI, "wlan0", validated = false, captive = false, v4 = true)
        val wifiUnvalNoIp = mkNet(103L, TransportKind.WIFI, "wlan0", validated = false, captive = false, v4 = false, v6 = false)
        val cellSub2 = mkNet(200L, TransportKind.CELLULAR, "rmnet_data0", validated = true, v4 = false, v6 = true, fp = "2409::1")
        val ethOk = mkNet(300L, TransportKind.ETHERNET, "eth0", validated = true)

        // 1. Validated Wi-Fi preferred over Cross-SIM cellular
        val snapWifiAndCell = NetworkSnapshot(1, false, 2, 100L, false, wifiOk, cellSub2, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to wifiOk, snapWifiAndCell.recommendForSlot(targetSubId = 5))

        // 2. Airplane Mode + Wi-Fi ON -> still IWLAN
        val snapAirplaneWifi = NetworkSnapshot(2, true, SubscriptionManager.INVALID_SUBSCRIPTION_ID, 100L, false, wifiOk, null, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to wifiOk, snapAirplaneWifi.recommendForSlot(targetSubId = 5))

        // 3. Captive portal Wi-Fi + Cross-SIM data on Slot 1 (sub=2) -> must choose CROSS_SIM for Slot 0 (sub=5)!
        val snapCaptivePlusCell = NetworkSnapshot(3, false, 2, 200L, false, wifiCaptive, cellSub2, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to cellSub2, snapCaptivePlusCell.recommendForSlot(targetSubId = 5, allowCrossSim = true))

        // 4. Captive portal Wi-Fi alone -> NONE (do NOT loop against captive portal!)
        val snapCaptiveOnly = NetworkSnapshot(4, false, SubscriptionManager.INVALID_SUBSCRIPTION_ID, 101L, false, wifiCaptive, null, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null, snapCaptiveOnly.recommendForSlot(targetSubId = 5))

        // 5. Same-SIM cellular (defaultDataSubId == targetSubId) blocked by default, allowed if opted-in
        val snapCellOnly = NetworkSnapshot(5, false, 5, 200L, false, null, cellSub2, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null, snapCellOnly.recommendForSlot(targetSubId = 5, allowCrossSim = true, allowSameSimCellular = false))
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to cellSub2, snapCellOnly.recommendForSlot(targetSubId = 5, allowCrossSim = true, allowSameSimCellular = true))

        // 6. Unvalidated Wi-Fi waiting for DHCP (no IP yet) -> NONE; unvalidated LAN Wi-Fi with IP -> IWLAN fallback
        val snapNoIp = NetworkSnapshot(6, false, SubscriptionManager.INVALID_SUBSCRIPTION_ID, null, false, wifiUnvalNoIp, null, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null, snapNoIp.recommendForSlot(targetSubId = 5))
        val snapPrivateLan = NetworkSnapshot(7, false, SubscriptionManager.INVALID_SUBSCRIPTION_ID, 102L, false, wifiUnvalWithIp, null, null)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to wifiUnvalWithIp, snapPrivateLan.recommendForSlot(targetSubId = 5))

        // 7. Ethernet maps to IWLAN
        val snapEth = NetworkSnapshot(8, false, SubscriptionManager.INVALID_SUBSCRIPTION_ID, 300L, false, null, null, ethOk)
        assertEquals(ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to ethOk, snapEth.recommendForSlot(targetSubId = 5))
        assertEquals(ethOk, snapEth.findNetworkByHandle(300L))
        assertNull(snapEth.findNetworkByHandle(999L))
    }

    @Test
    fun defaultDataSubscriptionSwitchFlipsCrossSimRecommendationForBothSlots() {
        val slot0SubId = 1
        val slot1SubId = 2
        val cellNet = mkNet(200L, TransportKind.CELLULAR, "rmnet_data0", validated = true, v4 = true, v6 = true, fp = "2409::1")

        // Default mobile data on SIM 1 (subId=1): SIM 1 is same-SIM (NONE), SIM 2 uses Cross-SIM
        val snapDataOnSim1 = NetworkSnapshot(
            generation = 1L,
            airplaneModeOn = false,
            defaultDataSubId = slot0SubId,
            defaultNetworkHandle = 200L,
            vpnActive = false,
            bestWifi = null,
            bestCellular = cellNet,
            bestEthernet = null
        )
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null,
            snapDataOnSim1.recommendForSlot(targetSubId = slot0SubId, allowCrossSim = true, allowSameSimCellular = false)
        )
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to cellNet,
            snapDataOnSim1.recommendForSlot(targetSubId = slot1SubId, allowCrossSim = true, allowSameSimCellular = false)
        )

        // Default mobile data switches to SIM 2 (subId=2): snapshot detects meaningful change and flips both slots
        val snapDataOnSim2 = snapDataOnSim1.copy(generation = 2L, defaultDataSubId = slot1SubId)
        assertTrue(snapDataOnSim2.hasMeaningfulChangeFrom(snapDataOnSim1))
        assertFalse(snapDataOnSim1.copy(generation = 99L).hasMeaningfulChangeFrom(snapDataOnSim1))
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to cellNet,
            snapDataOnSim2.recommendForSlot(targetSubId = slot0SubId, allowCrossSim = true, allowSameSimCellular = false)
        )
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null,
            snapDataOnSim2.recommendForSlot(targetSubId = slot1SubId, allowCrossSim = true, allowSameSimCellular = false)
        )

        // Switching default data back to SIM 1 flips both slots back again
        val snapBackToSim1 = snapDataOnSim2.copy(generation = 3L, defaultDataSubId = slot0SubId)
        assertTrue(snapBackToSim1.hasMeaningfulChangeFrom(snapDataOnSim2))
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null,
            snapBackToSim1.recommendForSlot(targetSubId = slot0SubId, allowCrossSim = true, allowSameSimCellular = false)
        )
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to cellNet,
            snapBackToSim1.recommendForSlot(targetSubId = slot1SubId, allowCrossSim = true, allowSameSimCellular = false)
        )

        // Invalid default data subscription blocks Cross-SIM for both slots
        val snapInvalidData = snapDataOnSim2.copy(generation = 4L, defaultDataSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        assertTrue(snapInvalidData.hasMeaningfulChangeFrom(snapDataOnSim2))
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null,
            snapInvalidData.recommendForSlot(targetSubId = slot0SubId, allowCrossSim = true, allowSameSimCellular = false)
        )
        assertEquals(
            ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null,
            snapInvalidData.recommendForSlot(targetSubId = slot1SubId, allowCrossSim = true, allowSameSimCellular = false)
        )
    }

    @Test
    fun handoffDeciderHandlesVpnToggleBackoffAndCallActiveDeferredHandoff() {
        val wifiBinding = ActiveTransportBinding(
            tech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
            networkHandle = 100L,
            addressFingerprint = "192.168.1.50",
            isValidatedAtConnect = true,
            vpnActiveAtConnect = false,
            vpnBypassEnabled = true
        )

        // 1. Toggling VPN ON while vpnBypass=true MUST be NO_OP (bound underlying socket unaffected!)
        assertEquals(
            NetworkChangeAction.NO_OP,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true,
                engineState = SlotEngineState.REGISTERED,
                activeBinding = wifiBinding,
                hasActiveCall = false,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L,
                recommendedFingerprint = "192.168.1.50",
                recommendedValidated = true,
                vpnActiveNow = true,
                vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = true
            )
        )

        // 2. Toggling VPN ON while vpnBypass=false MUST RECONNECT_NOW (default route changed!)
        assertEquals(
            NetworkChangeAction.RECONNECT_NOW,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true,
                engineState = SlotEngineState.REGISTERED,
                activeBinding = wifiBinding.copy(vpnBypassEnabled = false),
                hasActiveCall = false,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L,
                recommendedFingerprint = "192.168.1.50",
                recommendedValidated = true,
                vpnActiveNow = true,
                vpnBypassNow = false,
                currentNetworkStillAliveWithSameIp = true
            )
        )

        // 3. During an active Cross-SIM call, Wi-Fi returns while cellular is STILL alive -> DEFER handoff!
        val cellBinding = ActiveTransportBinding(
            tech = ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM,
            networkHandle = 200L,
            addressFingerprint = "2409::1",
            isValidatedAtConnect = true,
            vpnActiveAtConnect = false,
            vpnBypassEnabled = true
        )
        assertEquals(
            NetworkChangeAction.DEFER_HANDOFF_DURING_CALL,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true,
                engineState = SlotEngineState.REGISTERED,
                activeBinding = cellBinding,
                hasActiveCall = true,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L,
                recommendedFingerprint = "192.168.1.50",
                recommendedValidated = true,
                vpnActiveNow = false,
                vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = true
            )
        )

        // 4. Same call, but the active cellular network DIED -> RECONNECT_NOW (cannot stay on dead socket!)
        assertEquals(
            NetworkChangeAction.RECONNECT_NOW,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true,
                engineState = SlotEngineState.REGISTERED,
                activeBinding = cellBinding,
                hasActiveCall = true,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L,
                recommendedFingerprint = "192.168.1.50",
                recommendedValidated = true,
                vpnActiveNow = false,
                vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = false
            )
        )

        // 5. In RECONNECTING_BACKOFF: exact same failed network -> NO_OP (honor timer); newly validated or new IP -> START_CONNECT
        val failedUnval = wifiBinding.copy(isValidatedAtConnect = false)
        assertEquals(
            NetworkChangeAction.NO_OP,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true, engineState = SlotEngineState.RECONNECTING_BACKOFF,
                activeBinding = failedUnval, hasActiveCall = false,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L, recommendedFingerprint = "192.168.1.50",
                recommendedValidated = false, vpnActiveNow = false, vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = true
            )
        )
        assertEquals(
            NetworkChangeAction.START_CONNECT,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true, engineState = SlotEngineState.RECONNECTING_BACKOFF,
                activeBinding = failedUnval, hasActiveCall = false,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                recommendedHandle = 100L, recommendedFingerprint = "192.168.1.50",
                recommendedValidated = true, vpnActiveNow = false, vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = true
            )
        )

        // 6. All networks lost -> TEARDOWN_TO_WAITING
        assertEquals(
            NetworkChangeAction.TEARDOWN_TO_WAITING,
            VoWiFiHandoffDecider.decide(
                slotEnabled = true, engineState = SlotEngineState.REGISTERED,
                activeBinding = wifiBinding, hasActiveCall = false,
                recommendedTech = ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
                recommendedHandle = null, recommendedFingerprint = null,
                recommendedValidated = false, vpnActiveNow = false, vpnBypassNow = true,
                currentNetworkStillAliveWithSameIp = false
            )
        )
    }

    @Test
    fun backoffCurveIsBoundedAndMonotonic() {
        assertEquals(2_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(1))
        assertEquals(4_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(2))
        assertEquals(8_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(3))
        assertEquals(15_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(4))
        assertEquals(30_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(5))
        assertEquals(60_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(6))
        assertEquals(60_000L, VoWiFiBackoffPolicy.delayMsForFailureCount(99))
    }

    @Test
    fun sipReasonMapperMapsStandardCodes() {
        assertEquals(ImsReasonInfo.CODE_USER_TERMINATED_BY_REMOTE, SipReasonMapper.toImsReasonCode(200))
        assertEquals(ImsReasonInfo.CODE_SIP_NOT_FOUND, SipReasonMapper.toImsReasonCode(404))
        assertEquals(ImsReasonInfo.CODE_SIP_BUSY, SipReasonMapper.toImsReasonCode(486))
        assertEquals(ImsReasonInfo.CODE_SIP_REQUEST_CANCELLED, SipReasonMapper.toImsReasonCode(487))
        assertEquals(ImsReasonInfo.CODE_SIP_USER_REJECTED, SipReasonMapper.toImsReasonCode(603))
        assertEquals(ImsReasonInfo.CODE_SIP_SERVICE_UNAVAILABLE, SipReasonMapper.toImsReasonCode(503))
    }

    @Test
    fun callSessionStateMachineGuaranteesLegalityAndStrictOnceOnlyTerminationUnderConcurrency() {
        // MO normal flow + hold/resume
        val mo = CallSessionStateMachine(isIncoming = false)
        assertTrue(mo.tryStartOutgoing())
        assertFalse(mo.tryStartOutgoing()) // duplicate start rejected
        assertFalse(mo.tryHold()) // cannot hold before established
        assertTrue(mo.tryProgressing())
        assertTrue(mo.tryEstablishFromOutgoing())
        assertTrue(mo.isInCall())
        assertTrue(mo.tryHold())
        assertFalse(mo.tryHold())
        assertTrue(mo.tryResume())
        assertFalse(mo.tryResume())
        assertTrue(mo.tryTerminate())
        assertFalse(mo.tryTerminate())
        assertFalse(mo.tryHold())

        // Concurrent termination race across 16 threads -> strictly ONE thread wins tryTerminate()!
        val racing = CallSessionStateMachine(isIncoming = true)
        assertTrue(racing.tryAcceptIncoming())
        val threads = 16
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    startLatch.await()
                    if (racing.tryTerminate()) winners.incrementAndGet()
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            doneLatch.await()
        } finally {
            pool.shutdownNow()
        }
        assertEquals("Exactly one caller may win tryTerminate()", 1, winners.get())
        assertTrue(racing.isTerminated())
    }

    @Test
    fun carrierOverridePolicyReleasesStockImsOnStandbyAndPreservesDuringActiveCall() {
        // 1. Disabled -> release only if currently applied
        assertEquals(
            CarrierOverrideAction.NO_OP,
            CarrierOverridePolicy.decide(false, false, false, false, false, false)
        )
        assertEquals(
            CarrierOverrideAction.RELEASE_IMMEDIATELY,
            CarrierOverridePolicy.decide(false, false, true, false, true, true)
        )

        // 2. Enabled with NO usable transport (standby) -> NEVER apply CarrierConfig!
        assertEquals(
            CarrierOverrideAction.NO_OP,
            CarrierOverridePolicy.decide(true, false, false, false, false, false)
        )

        // 3. Enabled & usable transport arrives -> APPLY_OVERRIDE
        assertEquals(
            CarrierOverrideAction.APPLY_OVERRIDE,
            CarrierOverridePolicy.decide(true, false, true, false, false, false)
        )
        // Mock mode also applies override even without usable transport
        assertEquals(
            CarrierOverrideAction.APPLY_OVERRIDE,
            CarrierOverridePolicy.decide(true, true, false, false, false, false)
        )

        // 4. Transport lost while active session & NO call -> SCHEDULE_DEFERRED_RELEASE (3s grace)
        assertEquals(
            CarrierOverrideAction.SCHEDULE_DEFERRED_RELEASE,
            CarrierOverridePolicy.decide(true, false, false, false, true, true)
        )

        // 5. Transport lost while voice call is active -> NO_OP (never drop call!)
        assertEquals(
            CarrierOverrideAction.NO_OP,
            CarrierOverridePolicy.decide(true, false, false, true, true, true)
        )

        // 6. Enabled, override held, no active session, no transport -> RELEASE_IMMEDIATELY
        assertEquals(
            CarrierOverrideAction.RELEASE_IMMEDIATELY,
            CarrierOverridePolicy.decide(true, false, false, false, true, false)
        )
    }

    @Test
    fun bootReceiverDecidesRestoreOrClearStaleFlagsBasedOnUserSetting() {
        assertEquals(
            BootReceiver.BootAction.NO_OP,
            BootReceiver.decideBootAction(autoRestoreOnBoot = true, previouslyEnabledSlots = emptyList())
        )
        assertEquals(
            BootReceiver.BootAction.NO_OP,
            BootReceiver.decideBootAction(autoRestoreOnBoot = false, previouslyEnabledSlots = emptyList())
        )
        assertEquals(
            BootReceiver.BootAction.RESTORE_SLOTS,
            BootReceiver.decideBootAction(autoRestoreOnBoot = true, previouslyEnabledSlots = listOf(0))
        )
        assertEquals(
            BootReceiver.BootAction.CLEAR_STALE_ENABLED_FLAGS,
            BootReceiver.decideBootAction(autoRestoreOnBoot = false, previouslyEnabledSlots = listOf(0, 1))
        )
    }

    @Test
    fun cellularBlockVoWiFiPolicySchedulesPostDetachReconnectOnFreshBlockOnly() {
        // 1. Fresh transition into any blocked state while VoWiFi is REGISTERED/CONNECTING -> schedule reconnect
        for (prev in listOf(
            CellularBlockState.ACTIVE_NORMAL,
            CellularBlockState.APPLYING,
            CellularBlockState.PENDING_CALL_IDLE,
            CellularBlockState.UNSUPPORTED
        )) {
            for (next in listOf(
                CellularBlockState.BLOCKED_MODEM,
                CellularBlockState.BLOCKED_RADIO_OFF,
                CellularBlockState.BLOCKED_PLMN
            )) {
                assertEquals(
                    "Expected post-detach reconnect for $prev -> $next",
                    CellularBlockVoWiFiAction.SCHEDULE_POST_DETACH_RECONNECT,
                    CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                        slotEnabled = true,
                        mockLoopbackMode = false,
                        engineState = SlotEngineState.REGISTERED,
                        hasActiveCall = false,
                        previousState = prev,
                        newState = next
                    )
                )
            }
        }
        assertEquals(
            CellularBlockVoWiFiAction.SCHEDULE_POST_DETACH_RECONNECT,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = false,
                engineState = SlotEngineState.CONNECTING_EPDG,
                hasActiveCall = false,
                previousState = CellularBlockState.APPLYING,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )
        assertEquals(
            CellularBlockVoWiFiAction.SCHEDULE_POST_DETACH_RECONNECT,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = false,
                engineState = SlotEngineState.REGISTERING_IMS,
                hasActiveCall = false,
                previousState = CellularBlockState.APPLYING,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )

        // 2. Active voice call -> defer reconnect until call ends (never drop an active call)
        assertEquals(
            CellularBlockVoWiFiAction.DEFER_RECONNECT_UNTIL_CALL_IDLE,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = false,
                engineState = SlotEngineState.REGISTERED,
                hasActiveCall = true,
                previousState = CellularBlockState.APPLYING,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )

        // 3. Initial observation (previousState == null) or already-blocked backend switch -> NO_OP
        assertEquals(
            CellularBlockVoWiFiAction.NO_OP,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = false,
                engineState = SlotEngineState.REGISTERED,
                hasActiveCall = false,
                previousState = null,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )
        assertEquals(
            CellularBlockVoWiFiAction.NO_OP,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = false,
                engineState = SlotEngineState.REGISTERED,
                hasActiveCall = false,
                previousState = CellularBlockState.BLOCKED_MODEM,
                newState = CellularBlockState.BLOCKED_RADIO_OFF
            )
        )

        // 4. Turning off blocking / entering APPLYING / UNSUPPORTED -> cancel pending timer
        for (nonBlocked in listOf(
            CellularBlockState.ACTIVE_NORMAL,
            CellularBlockState.APPLYING,
            CellularBlockState.PENDING_CALL_IDLE,
            CellularBlockState.UNSUPPORTED
        )) {
            assertEquals(
                CellularBlockVoWiFiAction.CANCEL_PENDING_RECONNECT,
                CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                    slotEnabled = true,
                    mockLoopbackMode = false,
                    engineState = SlotEngineState.REGISTERED,
                    hasActiveCall = false,
                    previousState = CellularBlockState.BLOCKED_MODEM,
                    newState = nonBlocked
                )
            )
        }

        // 5. Slot disabled, mock loopback, or non-active VoWiFi engine states -> NO_OP
        assertEquals(
            CellularBlockVoWiFiAction.NO_OP,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = false,
                mockLoopbackMode = false,
                engineState = SlotEngineState.REGISTERED,
                hasActiveCall = false,
                previousState = CellularBlockState.APPLYING,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )
        assertEquals(
            CellularBlockVoWiFiAction.NO_OP,
            CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                slotEnabled = true,
                mockLoopbackMode = true,
                engineState = SlotEngineState.REGISTERED,
                hasActiveCall = false,
                previousState = CellularBlockState.APPLYING,
                newState = CellularBlockState.BLOCKED_MODEM
            )
        )
        for (idleState in listOf(
            SlotEngineState.DISABLED,
            SlotEngineState.WAITING_NETWORK,
            SlotEngineState.RECONNECTING_BACKOFF
        )) {
            assertEquals(
                CellularBlockVoWiFiAction.NO_OP,
                CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                    slotEnabled = true,
                    mockLoopbackMode = false,
                    engineState = idleState,
                    hasActiveCall = false,
                    previousState = CellularBlockState.APPLYING,
                    newState = CellularBlockState.BLOCKED_MODEM
                )
            )
        }
    }
}
