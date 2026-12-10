package io.github.anyims.engine

/**
 * Mechanism actively enforcing cellular search blocking on a SIM slot.
 */
enum class CellularBlockBackend {
    NONE,
    MODEM_DISABLE,
    RADIO_POWER_OFF,
    MANUAL_PLMN_00101
}

/**
 * Current per-SIM cellular search blocking lifecycle state.
 */
enum class CellularBlockState {
    ACTIVE_NORMAL,
    APPLYING,
    BLOCKED_MODEM,
    BLOCKED_RADIO_OFF,
    BLOCKED_PLMN,
    PENDING_CALL_IDLE,
    UNSUPPORTED;

    val isActivelyBlocked: Boolean
        get() = this == BLOCKED_MODEM ||
            this == BLOCKED_RADIO_OFF ||
            this == BLOCKED_PLMN
}

/**
 * Safety warning evaluated before enabling cellular search blocking on a SIM slot.
 */
enum class CellularToggleWarning {
    NONE,
    ACTIVE_CALL,
    DEFAULT_DATA_SIM,
    LAST_ACTIVE_CELLULAR_SIM
}

/**
 * Immutable UI/diagnostic snapshot of per-SIM cellular search blocking state.
 */
data class CellularBlockSnapshot(
    val slotId: Int,
    val desiredDisabled: Boolean = false,
    val state: CellularBlockState = CellularBlockState.ACTIVE_NORMAL,
    val backend: CellularBlockBackend = CellularBlockBackend.NONE,
    val lastError: String = ""
) {
    val isActivelyBlocked: Boolean
        get() = state.isActivelyBlocked
}

/**
 * Pure-JVM policy engine for per-SIM cellular search blocking warnings, state reconciliation,
 * emergency auto-restore overrides, call-idle deferral, and boot restore planning.
 */
object CellularSearchPolicy {
    const val FALLBACK_BLOCK_PLMN = "00101"

    /**
     * Short retry backoff schedule (ms) when single-slot `enableModemForSlot(false)` returns
     * `false` without throwing — e.g., Qualcomm `RIL_E_DEVICE_IN_USE (64)` during a transient
     * RRC/NAS signaling procedure — so we avoid falling straight into the 60s manual PLMN `"00101"`
     * fallback. Never used when all active SIMs are being blocked (`shouldUseAllRadioPowerOff`).
     */
    val MODEM_DISABLE_RETRY_BACKOFF_MS: LongArray = longArrayOf(350L, 700L)

    enum class ReconcileAction {
        NO_OP,
        APPLY_BLOCK,
        RESTORE_NORMAL,
        DEFER_UNTIL_CALL_IDLE
    }

    /**
     * Evaluates whether turning ON cellular search blocking for [targetSlotId] requires blocking
     * or showing a safety confirmation dialog.
     *
     * Priority order:
     * 1. [CellularToggleWarning.ACTIVE_CALL] when any call is active on the target slot.
     * 2. [CellularToggleWarning.DEFAULT_DATA_SIM] when the slot currently provides default mobile data.
     * 3. [CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM] when no other active SIM will retain cellular service.
     * 4. [CellularToggleWarning.NONE] otherwise.
     */
    fun evaluateEnableWarning(
        targetSlotId: Int,
        targetSubId: Int,
        defaultDataSubId: Int,
        activeCallsOnSlot: Int,
        otherActiveSlotIds: List<Int>,
        otherBlockedSlotIds: Set<Int>
    ): CellularToggleWarning {
        if (activeCallsOnSlot > 0) {
            return CellularToggleWarning.ACTIVE_CALL
        }
        if (targetSubId >= 0 && defaultDataSubId >= 0 && targetSubId == defaultDataSubId) {
            return CellularToggleWarning.DEFAULT_DATA_SIM
        }
        val hasRemainingCellularSim = otherActiveSlotIds
            .asSequence()
            .filter { it != targetSlotId }
            .any { it !in otherBlockedSlotIds }
        if (!hasRemainingCellularSim) {
            return CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM
        }
        return CellularToggleWarning.NONE
    }

    /**
     * Returns true when every active SIM slot on the device is marked `disableCellularSearch = true`
     * (either single-SIM blocking its only SIM, or DSDS blocking all active SIMs).
     *
     * On Qualcomm DSDS HALs, `IRadioModem.enableModem(false)` rejects disabling the last remaining
     * active logical modem (`GENERIC_FAILURE`), which otherwise falls back to a 60s blocking manual
     * PLMN `"00101"` search. Applying `requestRadioPowerOffForReason(USER)` across all active
     * subscriptions powers down the cellular RF transceiver cleanly in < 1s with zero ping-pong,
     * zero RF scans, and zero "No service" notifications while keeping Wi-Fi and VoWiFi intact.
     */
    fun shouldUseAllRadioPowerOff(
        activeSlotIds: Collection<Int>,
        desiredDisabledSlots: Set<Int>
    ): Boolean {
        if (activeSlotIds.isEmpty()) return false
        return activeSlotIds.all { it in desiredDisabledSlots }
    }

    /**
     * Returns true when a failed `enableModemForSlot(false)` call should be retried briefly before
     * falling back to manual PLMN `"00101"`.
     *
     * Retries are skipped when:
     * - The reflection call threw an exception (`SecurityException` / `UnsupportedOperationException`
     *   / missing API), which indicates a permanent capability error rather than a transient RIL busy state.
     * - All active SIMs are marked `disableCellularSearch = true`, where Qualcomm DSDS intentionally
     *   rejects disabling the last remaining logical modem (`GENERIC_FAILURE`) and should immediately
     *   proceed to the `< 1s` all-SIMs `RADIO_POWER_OFF` fast path.
     */
    fun shouldRetrySingleSlotModemDisable(
        activeSlotIds: Collection<Int>,
        desiredDisabledSlots: Set<Int>,
        invokedWithoutException: Boolean
    ): Boolean {
        if (!invokedWithoutException) return false
        return !shouldUseAllRadioPowerOff(activeSlotIds, desiredDisabledSlots)
    }

    /**
     * Decides the next reconciliation action given desired config, observed hardware state,
     * active call status, and emergency call auto-restore window.
     */
    fun decideReconcileAction(
        desiredDisabled: Boolean,
        modemCurrentlyEnabled: Boolean?,
        manualSelectionActive: Boolean,
        isCallActive: Boolean,
        emergencyRestoreActive: Boolean,
        radioPowerOffActive: Boolean = false
    ): ReconcileAction {
        val currentlyBlocked = (modemCurrentlyEnabled == false) || radioPowerOffActive || manualSelectionActive

        // Safety highest priority: emergency calls immediately restore cellular even during an active call.
        if (emergencyRestoreActive) {
            return if (currentlyBlocked) ReconcileAction.RESTORE_NORMAL else ReconcileAction.NO_OP
        }

        if (desiredDisabled) {
            if (currentlyBlocked) {
                return ReconcileAction.NO_OP
            }
            return if (isCallActive) {
                ReconcileAction.DEFER_UNTIL_CALL_IDLE
            } else {
                ReconcileAction.APPLY_BLOCK
            }
        }

        if (!currentlyBlocked) {
            return ReconcileAction.NO_OP
        }
        return if (isCallActive) {
            ReconcileAction.DEFER_UNTIL_CALL_IDLE
        } else {
            ReconcileAction.RESTORE_NORMAL
        }
    }

    /**
     * Pure-JVM boot restore plan for slots with `disableCellularSearch == true`, completely
     * independent of whether VoWiFi (`enabled`) is ON or OFF.
     */
    fun decideBootCellularSlots(
        autoRestoreOnBoot: Boolean,
        slotsWithCellularDisabled: List<Int>,
        alreadyCompletedSlots: Set<Int>
    ): BootReceiver.BootPlan {
        return BootReceiver.decideBootAction(
            autoRestoreOnBoot = autoRestoreOnBoot,
            previouslyEnabledSlots = slotsWithCellularDisabled,
            alreadyCompletedSlots = alreadyCompletedSlots
        )
    }
}
