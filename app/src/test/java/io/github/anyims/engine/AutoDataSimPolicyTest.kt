package io.github.anyims.engine

import io.github.anyims.config.AutoDataSimCodec
import io.github.anyims.config.AutoDataSimConfig
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDataSimPolicyTest {

    private val keyHolafly = "iccid:1111111111111111"
    private val keyCmcc = "iccid:2222222222222222"
    private val keyVoxi = "iccid:3333333333333333"
    private val keyCbn = "iccid:4444444444444444"

    @Test
    fun codecRoundTripAndNormalization() {
        val raw = AutoDataSimConfig(
            mode = AutoDataSimMode.ALWAYS_ENFORCE,
            priorityCardKeys = listOf(" $keyHolafly ", "", keyCmcc, keyHolafly, "   "),
            skipCellularBlockedCards = false
        )
        val encoded = AutoDataSimCodec.encodeConfig(raw)
        val decoded = AutoDataSimCodec.decodeConfig(encoded)
        assertEquals(AutoDataSimMode.ALWAYS_ENFORCE, decoded.mode)
        assertEquals(AutoDataSimMode.ALWAYS_ENFORCE, decoded.lastActiveMode)
        assertTrue(decoded.isEnabled)
        assertEquals(listOf(keyHolafly, keyCmcc), decoded.priorityCardKeys)
        assertFalse(decoded.skipCellularBlockedCards)

        // Turning OFF preserves lastActiveMode so re-enabling restores ALWAYS_ENFORCE
        val disabled = decoded.copy(mode = AutoDataSimMode.OFF)
        val roundTrippedDisabled = AutoDataSimCodec.decodeConfig(AutoDataSimCodec.encodeConfig(disabled))
        assertFalse(roundTrippedDisabled.isEnabled)
        assertEquals(AutoDataSimMode.OFF, roundTrippedDisabled.mode)
        assertEquals(AutoDataSimMode.ALWAYS_ENFORCE, roundTrippedDisabled.effectiveActiveMode)

        // Corrupt / blank JSON falls back cleanly to safe defaults
        assertEquals(AutoDataSimConfig.DEFAULT, AutoDataSimCodec.decodeConfig(null))
        assertEquals(AutoDataSimConfig.DEFAULT, AutoDataSimCodec.decodeConfig("{broken"))
        assertEquals(
            AutoDataSimMode.OFF,
            AutoDataSimCodec.decodeConfig("{\"mode\":\"UNKNOWN_MODE\"}").mode
        )

        // Card-key baseline set preserves empty set vs null distinction
        assertNull(AutoDataSimCodec.decodeCardKeySet(null))
        assertEquals(emptySet<String>(), AutoDataSimCodec.decodeCardKeySet(AutoDataSimCodec.encodeCardKeySet(emptySet())))
        val keys = setOf(keyCmcc, keyVoxi)
        assertEquals(keys, AutoDataSimCodec.decodeCardKeySet(AutoDataSimCodec.encodeCardKeySet(keys)))
    }

    @Test
    fun selectBestCandidateHonorsPriorityOrderAndIgnoresUnlistedCards() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc),
            skipCellularBlockedCards = true
        )
        // Slot 0 has VOXI (unlisted), Slot 1 has CMCC (#2) -> selects CMCC, never VOXI
        val (best1, skipped1) = AutoDataSimPolicy.selectBestCandidate(
            cfg,
            listOf(
                ActiveDataCandidate(slotId = 0, subId = 5, cardKey = keyVoxi),
                ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc)
            )
        )
        assertEquals(keyCmcc, best1?.cardKey)
        assertEquals(2, best1?.subId)
        assertTrue(skipped1.isEmpty())

        // Slot 0 switches to Holafly (#1), Slot 1 stays CMCC (#2) -> selects Holafly
        val (best2, skipped2) = AutoDataSimPolicy.selectBestCandidate(
            cfg,
            listOf(
                ActiveDataCandidate(slotId = 0, subId = 6, cardKey = keyHolafly),
                ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc)
            )
        )
        assertEquals(keyHolafly, best2?.cardKey)
        assertEquals(6, best2?.subId)
        assertTrue(skipped2.isEmpty())

        // Only unlisted cards active -> null
        val (best3, _) = AutoDataSimPolicy.selectBestCandidate(
            cfg,
            listOf(ActiveDataCandidate(slotId = 0, subId = 5, cardKey = keyVoxi))
        )
        assertNull(best3)
    }

    @Test
    fun selectBestCandidateSkipsCellularBlockedWhenEnabled() {
        val skipOn = AutoDataSimConfig(
            mode = AutoDataSimMode.ALWAYS_ENFORCE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc),
            skipCellularBlockedCards = true
        )
        val candidates = listOf(
            ActiveDataCandidate(slotId = 0, subId = 6, cardKey = keyHolafly, isCellularBlocked = true),
            ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc, isCellularBlocked = false)
        )

        val (bestSkip, skipped) = AutoDataSimPolicy.selectBestCandidate(skipOn, candidates)
        assertEquals(keyCmcc, bestSkip?.cardKey)
        assertEquals(setOf(keyHolafly), skipped)

        // When skipCellularBlockedCards is OFF, #1 is still picked even if blocked
        val skipOff = skipOn.copy(skipCellularBlockedCards = false)
        val (bestNoSkip, skippedOff) = AutoDataSimPolicy.selectBestCandidate(skipOff, candidates)
        assertEquals(keyHolafly, bestNoSkip?.cardKey)
        assertTrue(skippedOff.isEmpty())

        // When all matching priority cards are blocked -> returns null and records skipped set
        val allBlocked = listOf(
            ActiveDataCandidate(slotId = 0, subId = 6, cardKey = keyHolafly, isCellularBlocked = true),
            ActiveDataCandidate(slotId = 1, subId = 2, cardKey = keyCmcc, isCellularBlocked = true)
        )
        val (bestNone, skippedAll) = AutoDataSimPolicy.selectBestCandidate(skipOn, allBlocked)
        assertNull(bestNone)
        assertEquals(setOf(keyHolafly, keyCmcc), skippedAll)
    }

    @Test
    fun movePriorityItemReordersCleanlyAndHandlesBounds() {
        val list = listOf(keyHolafly, keyCmcc, keyCbn)
        assertEquals(listOf(keyCmcc, keyHolafly, keyCbn), AutoDataSimPolicy.movePriorityItem(list, 1, 0))
        assertEquals(listOf(keyCmcc, keyCbn, keyHolafly), AutoDataSimPolicy.movePriorityItem(list, 0, 2))
        assertEquals(list, AutoDataSimPolicy.movePriorityItem(list, 0, 0))
        assertEquals(list, AutoDataSimPolicy.movePriorityItem(list, -1, 1))
        assertEquals(list, AutoDataSimPolicy.movePriorityItem(list, 1, 5))
    }

    @Test
    fun modeOffNeverSwitchesButUpdatesBaseline() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.OFF,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val decision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 6, keyHolafly),
                    ActiveDataCandidate(1, 2, keyCmcc)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyVoxi, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 10_000L
            )
        )
        assertEquals(AutoDataDecisionAction.NO_OP, decision.action)
        assertEquals(AutoDataSimState.DISABLED, decision.resultingState)
        assertEquals(setOf(keyHolafly, keyCmcc), decision.newBaselineActiveCardKeys)
    }

    @Test
    fun onSimChangeRespectsManualDdsWhenSimSetUnchanged() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val active = listOf(
            ActiveDataCandidate(0, 6, keyHolafly),
            ActiveDataCandidate(1, 2, keyCmcc)
        )
        // User manually changed DDS to CMCC (subId=2) while active SIM set stays {Holafly, CMCC}
        val decision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.DEFAULT_DATA_CHANGED,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 20_000L
            )
        )
        assertEquals(AutoDataDecisionAction.NO_OP, decision.action)
        assertEquals(AutoDataSimState.IDLE_AWAITING_SIM_CHANGE, decision.resultingState)
        assertFalse(decision.simSetChanged)

        // Same active set on reboot also respects manual choice
        val bootDecision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.BOOT_RESTORE,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 30_000L
            )
        )
        assertEquals(AutoDataDecisionAction.NO_OP, bootDecision.action)
        assertEquals(AutoDataSimState.IDLE_AWAITING_SIM_CHANGE, bootDecision.resultingState)
    }

    @Test
    fun onSimChangeSwitchesOnEsimSwitchAndSwitchesBackOnRevert() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )

        // 1. User switches Slot 0 eSIM from VOXI -> Holafly while DDS was CMCC (subId=2)
        val toHolafly = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 6, keyHolafly),
                    ActiveDataCandidate(1, 2, keyCmcc)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyVoxi, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 10_000L
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, toHolafly.action)
        assertEquals(6, toHolafly.target?.subId)
        assertTrue(toHolafly.simSetChanged)
        assertEquals(setOf(keyHolafly, keyCmcc), toHolafly.newBaselineActiveCardKeys)

        // 2. User switches Slot 0 eSIM back from Holafly -> VOXI; DDS was stuck on 5 (VOXI) or invalid
        val backToCmcc = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 5, keyVoxi),
                    ActiveDataCandidate(1, 2, keyCmcc)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 5,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 20_000L
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, backToCmcc.action)
        assertEquals(2, backToCmcc.target?.subId)
        assertTrue(backToCmcc.simSetChanged)
        assertEquals(setOf(keyVoxi, keyCmcc), backToCmcc.newBaselineActiveCardKeys)
    }

    @Test
    fun onSimChangeManualApplyTriggersImmediatelyEvenWithoutSimChange() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val decision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.MANUAL_APPLY,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 6, keyHolafly),
                    ActiveDataCandidate(1, 2, keyCmcc)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 15_000L
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, decision.action)
        assertEquals(6, decision.target?.subId)
    }

    @Test
    fun alwaysEnforceOverridesManualDdsDriftAndReactsToUnblock() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ALWAYS_ENFORCE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc),
            skipCellularBlockedCards = true
        )
        // User manually changed DDS to CMCC -> ALWAYS_ENFORCE overrides back to Holafly
        val enforceDecision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.DEFAULT_DATA_CHANGED,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 6, keyHolafly),
                    ActiveDataCandidate(1, 2, keyCmcc)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 20_000L
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, enforceDecision.action)
        assertEquals(6, enforceDecision.target?.subId)

        // When Holafly becomes unblocked on CELLULAR_BLOCK_CHANGED -> switches back to Holafly
        val unblockDecision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.CELLULAR_BLOCK_CHANGED,
                activeCandidates = listOf(
                    ActiveDataCandidate(0, 6, keyHolafly, isCellularBlocked = false),
                    ActiveDataCandidate(1, 2, keyCmcc, isCellularBlocked = false)
                ),
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 25_000L
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, unblockDecision.action)
        assertEquals(6, unblockDecision.target?.subId)
    }

    @Test
    fun activeCallDefersSwitchAndResumesCleanlyOnCallIdle() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val active = listOf(
            ActiveDataCandidate(0, 6, keyHolafly),
            ActiveDataCandidate(1, 2, keyCmcc)
        )
        // SIM switched during active voice call -> deferred, baseline held!
        val deferred = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyVoxi, keyCmcc),
                anyActiveCall = true,
                nowElapsedMs = 10_000L
            )
        )
        assertEquals(AutoDataDecisionAction.DEFER_ACTIVE_CALL, deferred.action)
        assertEquals(AutoDataSimState.DEFERRED_ACTIVE_CALL, deferred.resultingState)
        assertNull(deferred.newBaselineActiveCardKeys)

        // Call becomes idle -> resumes and switches to Holafly!
        val resumed = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.CALL_IDLE,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyVoxi, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 15_000L,
                hasPendingDeferredSwitch = true
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, resumed.action)
        assertEquals(6, resumed.target?.subId)
        assertEquals(setOf(keyHolafly, keyCmcc), resumed.newBaselineActiveCardKeys)
        assertTrue(resumed.clearPendingDeferred)
    }

    @Test
    fun transientLoadingSlotHoldsBaselineWithoutSwitching() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ALWAYS_ENFORCE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val decision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.SIM_EVENT,
                activeCandidates = listOf(ActiveDataCandidate(1, 2, keyCmcc)),
                hasUnresolvedActiveSlot = true,
                currentDefaultDataSubId = 6,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 10_000L
            )
        )
        assertEquals(AutoDataDecisionAction.HOLD_TRANSIENT, decision.action)
        assertEquals(AutoDataSimState.TRANSIENT_SIM_LOADING, decision.resultingState)
        assertNull(decision.newBaselineActiveCardKeys)
    }

    @Test
    fun retryCooldownBlocksThrashingAndResetsOnManualOrConfigChange() {
        val cfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ALWAYS_ENFORCE,
            priorityCardKeys = listOf(keyHolafly, keyCmcc)
        )
        val active = listOf(
            ActiveDataCandidate(0, 6, keyHolafly),
            ActiveDataCandidate(1, 2, keyCmcc)
        )

        var retry = AutoDataRetryState.CLEAN
        retry = AutoDataSimPolicy.recordSwitchAttemptResult(retry, 6, succeeded = false, nowElapsedMs = 10_000L)
        assertEquals(1, retry.consecutiveFailures)
        assertEquals(0L, retry.cooldownUntilElapsedMs)

        // Too soon within MIN_RETRY_INTERVAL_MS -> COOLDOWN_SKIP
        val tooSoon = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.DEFAULT_DATA_CHANGED,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 11_000L,
                retryState = retry
            )
        )
        assertEquals(AutoDataDecisionAction.COOLDOWN_SKIP, tooSoon.action)
        assertEquals(AutoDataSimState.COOLDOWN_ERROR, tooSoon.resultingState)

        // 3 consecutive failures enter 60s cooldown
        retry = AutoDataSimPolicy.recordSwitchAttemptResult(retry, 6, succeeded = false, nowElapsedMs = 13_000L)
        retry = AutoDataSimPolicy.recordSwitchAttemptResult(retry, 6, succeeded = false, nowElapsedMs = 16_000L)
        assertEquals(3, retry.consecutiveFailures)
        assertEquals(76_000L, retry.cooldownUntilElapsedMs)

        val inCooldown = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.DEFAULT_DATA_CHANGED,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 50_000L,
                retryState = retry
            )
        )
        assertEquals(AutoDataDecisionAction.COOLDOWN_SKIP, inCooldown.action)

        // Explicit MANUAL_APPLY bypasses cooldown and resets retry state
        val manualBypass = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = cfg,
                trigger = AutoDataTrigger.MANUAL_APPLY,
                activeCandidates = active,
                hasUnresolvedActiveSlot = false,
                currentDefaultDataSubId = 2,
                lastObservedActiveCardKeys = setOf(keyHolafly, keyCmcc),
                anyActiveCall = false,
                nowElapsedMs = 50_000L,
                retryState = retry
            )
        )
        assertEquals(AutoDataDecisionAction.SWITCH_DEFAULT_DATA, manualBypass.action)
        assertTrue(manualBypass.resetRetryState)
    }

    @Test
    fun selfEchoDetectionRespectsWindowAndSubId() {
        assertTrue(
            AutoDataSimPolicy.isSelfEchoDefaultDataChange(
                currentDefaultDataSubId = 6,
                lastSelfSwitchedSubId = 6,
                lastSelfSwitchElapsedMs = 10_000L,
                nowElapsedMs = 10_500L
            )
        )
        assertFalse(
            AutoDataSimPolicy.isSelfEchoDefaultDataChange(
                currentDefaultDataSubId = 6,
                lastSelfSwitchedSubId = 6,
                lastSelfSwitchElapsedMs = 10_000L,
                nowElapsedMs = 11_500L
            )
        )
        assertFalse(
            AutoDataSimPolicy.isSelfEchoDefaultDataChange(
                currentDefaultDataSubId = 2,
                lastSelfSwitchedSubId = 6,
                lastSelfSwitchElapsedMs = 10_000L,
                nowElapsedMs = 10_200L
            )
        )
    }
}
