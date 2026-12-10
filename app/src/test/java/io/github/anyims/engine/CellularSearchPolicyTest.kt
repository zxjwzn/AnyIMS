package io.github.anyims.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CellularSearchPolicyTest {

    @Test
    fun fallbackBlockPlmnMatches3gppTestNetwork() {
        assertEquals("00101", CellularSearchPolicy.FALLBACK_BLOCK_PLMN)
    }

    @Test
    fun snapshotIsActivelyBlockedMatchesBlockedStatesOnly() {
        assertTrue(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = true, state = CellularBlockState.BLOCKED_MODEM)
                .isActivelyBlocked
        )
        assertTrue(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = true, state = CellularBlockState.BLOCKED_RADIO_OFF)
                .isActivelyBlocked
        )
        assertTrue(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = true, state = CellularBlockState.BLOCKED_PLMN)
                .isActivelyBlocked
        )
        assertFalse(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = false, state = CellularBlockState.ACTIVE_NORMAL)
                .isActivelyBlocked
        )
        assertFalse(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = true, state = CellularBlockState.APPLYING)
                .isActivelyBlocked
        )
        assertFalse(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = true, state = CellularBlockState.PENDING_CALL_IDLE)
                .isActivelyBlocked
        )
        assertFalse(
            CellularBlockSnapshot(slotId = 0, desiredDisabled = false, state = CellularBlockState.UNSUPPORTED)
                .isActivelyBlocked
        )
    }

    @Test
    fun evaluateEnableWarningPrioritizesActiveCallOverEverything() {
        val warning = CellularSearchPolicy.evaluateEnableWarning(
            targetSlotId = 0,
            targetSubId = 5,
            defaultDataSubId = 5,
            activeCallsOnSlot = 1,
            otherActiveSlotIds = emptyList(),
            otherBlockedSlotIds = emptySet()
        )
        assertEquals(CellularToggleWarning.ACTIVE_CALL, warning)
    }

    @Test
    fun evaluateEnableWarningDetectsDefaultDataSim() {
        val warning = CellularSearchPolicy.evaluateEnableWarning(
            targetSlotId = 1,
            targetSubId = 2,
            defaultDataSubId = 2,
            activeCallsOnSlot = 0,
            otherActiveSlotIds = listOf(0),
            otherBlockedSlotIds = emptySet()
        )
        assertEquals(CellularToggleWarning.DEFAULT_DATA_SIM, warning)
    }

    @Test
    fun evaluateEnableWarningIgnoresNegativeDefaultOrTargetSubId() {
        val warning = CellularSearchPolicy.evaluateEnableWarning(
            targetSlotId = 0,
            targetSubId = -1,
            defaultDataSubId = -1,
            activeCallsOnSlot = 0,
            otherActiveSlotIds = listOf(1),
            otherBlockedSlotIds = emptySet()
        )
        assertEquals(CellularToggleWarning.NONE, warning)
    }

    @Test
    fun evaluateEnableWarningDetectsLastActiveCellularSimOnSingleSimOrAllOthersBlocked() {
        // Single-SIM device (no other active slots)
        assertEquals(
            CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM,
            CellularSearchPolicy.evaluateEnableWarning(
                targetSlotId = 0,
                targetSubId = 5,
                defaultDataSubId = 2,
                activeCallsOnSlot = 0,
                otherActiveSlotIds = emptyList(),
                otherBlockedSlotIds = emptySet()
            )
        )
        // Dual-SIM where the other active slot is already blocked
        assertEquals(
            CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM,
            CellularSearchPolicy.evaluateEnableWarning(
                targetSlotId = 0,
                targetSubId = 5,
                defaultDataSubId = 2,
                activeCallsOnSlot = 0,
                otherActiveSlotIds = listOf(1),
                otherBlockedSlotIds = setOf(1)
            )
        )
        // Defensive: even if caller passed targetSlotId in otherActiveSlotIds, it does not count as "other"
        assertEquals(
            CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM,
            CellularSearchPolicy.evaluateEnableWarning(
                targetSlotId = 0,
                targetSubId = 5,
                defaultDataSubId = 2,
                activeCallsOnSlot = 0,
                otherActiveSlotIds = listOf(0, 1),
                otherBlockedSlotIds = setOf(1)
            )
        )
    }

    @Test
    fun evaluateEnableWarningReturnsNoneWhenSafeDualSim() {
        val warning = CellularSearchPolicy.evaluateEnableWarning(
            targetSlotId = 0,
            targetSubId = 5,
            defaultDataSubId = 2,
            activeCallsOnSlot = 0,
            otherActiveSlotIds = listOf(1),
            otherBlockedSlotIds = emptySet()
        )
        assertEquals(CellularToggleWarning.NONE, warning)
    }

    @Test
    fun decideReconcileActionCoversNormalBlockedSsrEmergencyAndCallDeferral() {
        // 1. Normal active state when user does not want blocking
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 2. Restore normal when desired=false and modem is disabled
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = false,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 3. Restore normal when desired=false and PLMN fallback is active
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = true,
                manualSelectionActive = true,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 4. Already blocked via primary modem disable -> NO_OP
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = false,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 5. Already blocked via fallback manual PLMN (even when modem reports enabled/null) -> NO_OP
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = true,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = null,
                manualSelectionActive = true,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 6. SSR revert: modem flipped back to enabled while desiredDisabled=true -> APPLY_BLOCK
        assertEquals(
            CellularSearchPolicy.ReconcileAction.APPLY_BLOCK,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 7. Unknown modem state without manual PLMN while desiredDisabled=true -> APPLY_BLOCK
        assertEquals(
            CellularSearchPolicy.ReconcileAction.APPLY_BLOCK,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = null,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false
            )
        )

        // 8. Emergency override restores immediately even while desiredDisabled=true and call is active
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = false,
                manualSelectionActive = false,
                isCallActive = true,
                emergencyRestoreActive = true
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = true,
                isCallActive = true,
                emergencyRestoreActive = true
            )
        )

        // 9. Emergency override suppresses re-blocking after slot is restored
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = true
            )
        )

        // 10. Active-call deferral for both applying block and non-emergency restore
        assertEquals(
            CellularSearchPolicy.ReconcileAction.DEFER_UNTIL_CALL_IDLE,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = true,
                emergencyRestoreActive = false
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.DEFER_UNTIL_CALL_IDLE,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = false,
                manualSelectionActive = false,
                isCallActive = true,
                emergencyRestoreActive = false
            )
        )

        // 11. All-SIMs RADIO_POWER_OFF backend coverage (already blocked, restore, emergency, call defer)
        assertEquals(
            CellularSearchPolicy.ReconcileAction.NO_OP,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false,
                radioPowerOffActive = true
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = false,
                emergencyRestoreActive = false,
                radioPowerOffActive = true
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = true,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = true,
                emergencyRestoreActive = true,
                radioPowerOffActive = true
            )
        )
        assertEquals(
            CellularSearchPolicy.ReconcileAction.DEFER_UNTIL_CALL_IDLE,
            CellularSearchPolicy.decideReconcileAction(
                desiredDisabled = false,
                modemCurrentlyEnabled = true,
                manualSelectionActive = false,
                isCallActive = true,
                emergencyRestoreActive = false,
                radioPowerOffActive = true
            )
        )
    }

    @Test
    fun shouldUseAllRadioPowerOffRequiresNonEmptyActiveSlotsAllDesiredDisabled() {
        assertFalse(CellularSearchPolicy.shouldUseAllRadioPowerOff(emptyList(), setOf(0, 1)))
        assertFalse(CellularSearchPolicy.shouldUseAllRadioPowerOff(listOf(0, 1), setOf(0)))
        assertFalse(CellularSearchPolicy.shouldUseAllRadioPowerOff(listOf(0, 1), setOf(1)))
        assertTrue(CellularSearchPolicy.shouldUseAllRadioPowerOff(listOf(0, 1), setOf(0, 1)))
        assertTrue(CellularSearchPolicy.shouldUseAllRadioPowerOff(listOf(0), setOf(0)))
        assertTrue(CellularSearchPolicy.shouldUseAllRadioPowerOff(listOf(0), setOf(0, 1)))
    }

    @Test
    fun shouldRetrySingleSlotModemDisableOnlyOnTransientSingleSlotFailure() {
        assertEquals(2, CellularSearchPolicy.MODEM_DISABLE_RETRY_BACKOFF_MS.size)
        assertTrue(CellularSearchPolicy.MODEM_DISABLE_RETRY_BACKOFF_MS.all { it in 100L..1000L })

        // Dual-SIM with only one slot desired disabled + clean false return (e.g. RIL_E_DEVICE_IN_USE) -> retry
        assertTrue(
            CellularSearchPolicy.shouldRetrySingleSlotModemDisable(
                activeSlotIds = listOf(0, 1),
                desiredDisabledSlots = setOf(0),
                invokedWithoutException = true
            )
        )
        // Exception thrown (SecurityException / API missing) -> never retry
        assertFalse(
            CellularSearchPolicy.shouldRetrySingleSlotModemDisable(
                activeSlotIds = listOf(0, 1),
                desiredDisabledSlots = setOf(0),
                invokedWithoutException = false
            )
        )
        // All active SIMs desired disabled (DSDS last SIM or single-SIM) -> skip retry, go straight to RADIO_POWER_OFF
        assertFalse(
            CellularSearchPolicy.shouldRetrySingleSlotModemDisable(
                activeSlotIds = listOf(0, 1),
                desiredDisabledSlots = setOf(0, 1),
                invokedWithoutException = true
            )
        )
        assertFalse(
            CellularSearchPolicy.shouldRetrySingleSlotModemDisable(
                activeSlotIds = listOf(0),
                desiredDisabledSlots = setOf(0),
                invokedWithoutException = true
            )
        )
    }

    @Test
    fun decideBootCellularSlotsHandlesAutoRestoreToggleDeduplicationAndCompletion() {
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0, 1)),
            CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = true,
                slotsWithCellularDisabled = listOf(0, 1, 0),
                alreadyCompletedSlots = emptySet()
            )
        )
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(1)),
            CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = true,
                slotsWithCellularDisabled = listOf(0, 1),
                alreadyCompletedSlots = setOf(0)
            )
        )
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.CLEAR_STALE_ENABLED_FLAGS, listOf(0)),
            CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = false,
                slotsWithCellularDisabled = listOf(0),
                alreadyCompletedSlots = emptySet()
            )
        )
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = true,
                slotsWithCellularDisabled = listOf(0),
                alreadyCompletedSlots = setOf(0)
            )
        )
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = false,
                slotsWithCellularDisabled = emptyList(),
                alreadyCompletedSlots = emptySet()
            )
        )
    }
}
