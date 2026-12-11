package io.github.anyims.engine

import io.github.anyims.config.AutoDataSimConfig
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimState
import io.github.anyims.net.NetworkEnvironmentMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive regression suite covering all 5 EasyEUICC eSIM-switch failure seams:
 * - H1: Killed-process static Direct-Boot wake receiver & broadcast classifier.
 * - H2: AutoDataSim stale-slot-block race, baseline poisoning guard, & bounded transient retry.
 * - H3: Cold-start / app-open same-card VoWiFi & cellular-block reconciliation policy.
 * - H4: NetworkEnvironmentMonitor.refreshNow() notifying listeners on meaningful diff.
 * - H5: Preserving saved card profiles on transient eSIM switch failure & unexpected unbind recovery.
 */
class EasyEuiccSwitchRegressionTest {

    private val keyHolafly = "iccid:7ff70d3743336d23"
    private val keyCmcc = "iccid:09bae1e50f89d8b4"
    private val keyVoxi = "iccid:2be9e9c36619f45c"

    // ---- H1: Static wake receiver & broadcast classification ----

    @Test
    fun manifestDeclaresDirectBootStaticReceiverForSimAndDefaultDataChanges() {
        val manifestCandidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        )
        val manifest = manifestCandidates.firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found from ${File(".").absolutePath}")
        val xml = manifest.readText()
        assertTrue(
            "AndroidManifest.xml must declare SimEventWakeReceiver",
            xml.contains(".engine.SimEventWakeReceiver")
        )
        assertTrue(
            "AndroidManifest.xml must declare a static receiver for SIM_STATE_CHANGED to wake killed process on EasyEUICC switch",
            xml.contains("android.intent.action.SIM_STATE_CHANGED")
        )
        assertTrue(
            "AndroidManifest.xml must declare a static receiver for ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED",
            xml.contains("android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED")
        )
        assertTrue(
            "AndroidManifest.xml must declare a static receiver for CARRIER_CONFIG_CHANGED",
            xml.contains("android.telephony.action.CARRIER_CONFIG_CHANGED")
        )
    }

    @Test
    fun simEventWakePolicyClassifiesRelevantAndNoisyBroadcasts() {
        val loaded = SimEventWakePolicy.classifyBroadcast(
            action = SimEventWakePolicy.ACTION_SIM_STATE_CHANGED,
            simStateExtra = "LOADED"
        )
        assertEquals(SimWakeDispatchKind.SYNC_PROFILES_AND_DATA, loaded.kind)
        assertTrue(loaded.settleDelayMs > 0L)

        val ready = SimEventWakePolicy.classifyBroadcast(
            action = SimEventWakePolicy.ACTION_SIM_STATE_CHANGED,
            simStateExtra = "READY"
        )
        assertEquals(SimWakeDispatchKind.SYNC_PROFILES_AND_DATA, ready.kind)

        val absent = SimEventWakePolicy.classifyBroadcast(
            action = SimEventWakePolicy.ACTION_SIM_STATE_CHANGED,
            simStateExtra = "ABSENT"
        )
        assertEquals(SimWakeDispatchKind.SYNC_PROFILES_AND_DATA, absent.kind)
        assertTrue(absent.settleDelayMs >= loaded.settleDelayMs)

        val notReady = SimEventWakePolicy.classifyBroadcast(
            action = SimEventWakePolicy.ACTION_SIM_STATE_CHANGED,
            simStateExtra = "NOT_READY"
        )
        assertEquals(SimWakeDispatchKind.SYNC_PROFILES_AND_DATA, notReady.kind)

        // Noisy / irrelevant SIM states ignored
        assertEquals(
            SimWakeDispatchKind.IGNORE,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_SIM_STATE_CHANGED, "IMSI").kind
        )
        assertEquals(
            SimWakeDispatchKind.IGNORE,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_SIM_STATE_CHANGED, "UNKNOWN").kind
        )
        assertEquals(
            SimWakeDispatchKind.IGNORE,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_SIM_STATE_CHANGED, null).kind
        )

        // Carrier config changed requires valid slotId or subId
        assertEquals(
            SimWakeDispatchKind.SYNC_PROFILES_AND_DATA,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_CARRIER_CONFIG_CHANGED, slotId = 0, subId = 5).kind
        )
        assertEquals(
            SimWakeDispatchKind.IGNORE,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_CARRIER_CONFIG_CHANGED, slotId = -1, subId = -1).kind
        )

        // Default data subscription changed
        assertEquals(
            SimWakeDispatchKind.EVALUATE_DATA_AFTER_PROFILE_CHECK,
            SimEventWakePolicy.classifyBroadcast(SimEventWakePolicy.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED).kind
        )

        // Unrelated action
        assertEquals(
            SimWakeDispatchKind.IGNORE,
            SimEventWakePolicy.classifyBroadcast("android.intent.action.TIME_TICK").kind
        )
    }

    // ---- H2: AutoDataSim stale-slot-block baseline poisoning guard & transient retry ----

    @Test
    fun voxiToHolaflyPendingProfileTransitionHoldsBaselineThenSwitchesToHolaflyOnceSettled() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc, keyVoxi),
            skipCellularBlockedCards = true
        )
        var baseline: Set<String>? = setOf(keyVoxi, keyCmcc)

        // Step 1 (replays real 00:26:34 & 00:43:48 trace):
        // EasyEUICC just switched Slot 0 VOXI(blocked) -> Holafly(unblocked), but SimProfileManager
        // has not finished restoring Slot 0's modem yet, so Slot 0 still looks cellular-blocked.
        val midSwitch = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(
                    ActiveDataCandidate(slotId = 0, subId = 6, cardKey = keyHolafly, isCellularBlocked = true),
                    ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc, isCellularBlocked = false)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = baseline,
                anyActiveCall = false,
                nowElapsedMs = 10_000L,
                hasPendingProfileOrBlockTransition = true
            )
        )
        assertEquals(AutoDataDecisionAction.HOLD_TRANSIENT, midSwitch.action)
        assertEquals(AutoDataSimState.TRANSIENT_SIM_LOADING, midSwitch.resultingState)
        assertNull("Baseline MUST NOT be overwritten during pending profile/block transition", midSwitch.newBaselineActiveCardKeys)
        assertTrue(AutoDataSimPolicy.shouldScheduleTransientRetry(midSwitch, consecutiveTransientRetries = 0))
        assertFalse(
            AutoDataSimPolicy.shouldScheduleTransientRetry(
                midSwitch,
                consecutiveTransientRetries = AutoDataSimPolicy.MAX_TRANSIENT_RETRIES
            )
        )

        // Step 2: SimProfileManager finishes applying Holafly (disableCellularSearch=false) and
        // CellularSearchController finishes restoring modem -> AutoDataSim re-evaluates!
        val settled = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(
                    ActiveDataCandidate(slotId = 0, subId = 6, cardKey = keyHolafly, isCellularBlocked = false),
                    ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc, isCellularBlocked = false)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = baseline,
                anyActiveCall = false,
                nowElapsedMs = 11_000L,
                hasPendingProfileOrBlockTransition = false
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, settled.action)
        assertEquals(6, settled.target?.subId)
        assertTrue(settled.simSetChanged)
        assertEquals(setOf(keyHolafly, keyCmcc), settled.newBaselineActiveCardKeys)
        baseline = settled.newBaselineActiveCardKeys
        assertEquals(setOf(keyHolafly, keyCmcc), baseline)
    }

    // ---- H3: Cold-start / app-open same-card VoWiFi & cellular-block reconciliation ----

    @Test
    fun sameCardReconcilePolicyRestoresVoWifiAndDriftedCellularBlockInDetachOrder() {
        // 1. Cold start after process kill while VOXI (enabled=true, cellBlock=true) stayed bound,
        //    modem drifted enabled (e.g. EasyEUICC refresh), and transport is usable:
        assertEquals(
            SlotRuntimeReconcileAction.RECONCILE_CELLULAR_THEN_VOWIFI,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = true,
                persistedCellularBlocked = true,
                voWifiControllerCreated = false,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = false,
                modemCurrentlyEnabled = true,
                cellularBlockCurrentlyActive = false,
                inEmergencyRestoreWindow = false,
                hasActiveCall = false
            )
        )

        // 2. Cold start while modem is already blocked, VoWiFi enabled, controller not created yet:
        assertEquals(
            SlotRuntimeReconcileAction.RECONCILE_VOWIFI_ONLY,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = true,
                persistedCellularBlocked = true,
                voWifiControllerCreated = false,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = false,
                modemCurrentlyEnabled = false,
                cellularBlockCurrentlyActive = true,
                inEmergencyRestoreWindow = false,
                hasActiveCall = false
            )
        )

        // 3. App opened while controller exists in standby, transport became available, ImsService not bound:
        assertEquals(
            SlotRuntimeReconcileAction.RECONCILE_VOWIFI_ONLY,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = true,
                persistedCellularBlocked = false,
                voWifiControllerCreated = true,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = false,
                modemCurrentlyEnabled = true,
                cellularBlockCurrentlyActive = false,
                inEmergencyRestoreWindow = false,
                hasActiveCall = false
            )
        )

        // 4. Emergency restore window active -> NEVER re-block cellular search!
        assertEquals(
            SlotRuntimeReconcileAction.RECONCILE_VOWIFI_ONLY,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = true,
                persistedCellularBlocked = true,
                voWifiControllerCreated = false,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = false,
                modemCurrentlyEnabled = true,
                cellularBlockCurrentlyActive = false,
                inEmergencyRestoreWindow = true,
                hasActiveCall = false
            )
        )

        // 5. Already bound & blocked cleanly -> NO_OP
        assertEquals(
            SlotRuntimeReconcileAction.NO_OP,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = true,
                persistedCellularBlocked = true,
                voWifiControllerCreated = true,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = true,
                modemCurrentlyEnabled = false,
                cellularBlockCurrentlyActive = true,
                inEmergencyRestoreWindow = false,
                hasActiveCall = false
            )
        )

        // 6. Card has both VoWiFi OFF and cellular block OFF (e.g. Holafly) -> NO_OP
        assertEquals(
            SlotRuntimeReconcileAction.NO_OP,
            SlotRuntimeReconcilePolicy.decideForSameCard(
                persistedVoWifiEnabled = false,
                persistedCellularBlocked = false,
                voWifiControllerCreated = false,
                voWifiHasUsableTransport = true,
                voWifiImsServiceBound = false,
                modemCurrentlyEnabled = true,
                cellularBlockCurrentlyActive = false,
                inEmergencyRestoreWindow = false,
                hasActiveCall = false
            )
        )
    }

    // ---- H4: NetworkEnvironmentMonitor.refreshNow() listener notification ----

    @Test
    fun networkEnvironmentMonitorRefreshNowNotifiesListenersOnMeaningfulDiff() {
        val callCount = AtomicInteger(0)
        val listener: (NetworkEnvironmentMonitor.NetworkSnapshot) -> Unit = {
            callCount.incrementAndGet()
        }
        NetworkEnvironmentMonitor.addListener(listener)
        try {
            // Initial currentSnapshot.defaultDataSubId is INVALID_SUBSCRIPTION_ID (-1) while JVM
            // stub SubscriptionManager.getDefaultDataSubscriptionId() returns 0 -> genuine change!
            NetworkEnvironmentMonitor.refreshNow()
            assertEquals(
                "refreshNow() must notify listeners when defaultDataSubId or network state changes",
                1,
                callCount.get()
            )
            // Calling again with no further change should NOT spam listeners
            NetworkEnvironmentMonitor.refreshNow()
            assertEquals(1, callCount.get())
        } finally {
            NetworkEnvironmentMonitor.removeListener(listener)
        }
    }

    // ---- H5: Transient switch profile protection & unexpected unbind recovery ----

    @Test
    fun transientCardSwitchFailurePreservesSavedProfileAndSchedulesRetry() {
        val transientSwitch = SimProfileSwitchPolicy.decidePostApplyReconcile(
            isCardSwitch = true,
            voWifiOutcomeStatus = EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM,
            cellularState = CellularBlockState.BLOCKED_MODEM
        )
        assertFalse(
            "Transient FAILED_PRIVILEGE_OR_SIM during EasyEUICC card switch must NEVER overwrite saved profile",
            transientSwitch.shouldPersistRevertToProfile
        )
        assertTrue(transientSwitch.shouldScheduleTransientRetry)

        val unsupportedCarrierSwitch = SimProfileSwitchPolicy.decidePostApplyReconcile(
            isCardSwitch = true,
            voWifiOutcomeStatus = EnableSlotStatus.REJECTED_UNSUPPORTED_CARRIER,
            cellularState = CellularBlockState.ACTIVE_NORMAL
        )
        assertTrue(unsupportedCarrierSwitch.shouldPersistRevertToProfile)
        assertFalse(unsupportedCarrierSwitch.shouldScheduleTransientRetry)

        val unsupportedCellSwitch = SimProfileSwitchPolicy.decidePostApplyReconcile(
            isCardSwitch = true,
            voWifiOutcomeStatus = EnableSlotStatus.ENABLED_CONNECTING,
            cellularState = CellularBlockState.UNSUPPORTED
        )
        assertTrue(unsupportedCellSwitch.shouldPersistRevertToProfile)
        assertFalse(unsupportedCellSwitch.shouldScheduleTransientRetry)

        // Explicit manual profile edit still reverts immediately so UI warns user cleanly
        val manualEditFail = SimProfileSwitchPolicy.decidePostApplyReconcile(
            isCardSwitch = false,
            voWifiOutcomeStatus = EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM,
            cellularState = null
        )
        assertTrue(manualEditFail.shouldPersistRevertToProfile)
        assertFalse(manualEditFail.shouldScheduleTransientRetry)
    }

    @Test
    fun carrierOverridePolicyRecoversOnlyUnexpectedUnbind() {
        assertTrue(
            CarrierOverridePolicy.shouldRecoverUnexpectedUnbind(
                slotEnabled = true,
                carrierOverrideCurrentlyApplied = true
            )
        )
        // Intentional standby release already set carrierOverrideCurrentlyApplied = false
        assertFalse(
            CarrierOverridePolicy.shouldRecoverUnexpectedUnbind(
                slotEnabled = true,
                carrierOverrideCurrentlyApplied = false
            )
        )
        // User disabled slot
        assertFalse(
            CarrierOverridePolicy.shouldRecoverUnexpectedUnbind(
                slotEnabled = false,
                carrierOverrideCurrentlyApplied = true
            )
        )
    }
}
