package io.github.anyims.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.ims.AnyImsService
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restores user-enabled per-slot VoWiFi overrides after reboot when global boot auto-restore
 * is enabled.
 *
 * Handles Direct Boot (`ACTION_LOCKED_BOOT_COMPLETED`) and post-unlock (`ACTION_BOOT_COMPLETED`)
 * cleanly: slots that succeeded during locked boot are recorded as completed so unlocking only
 * retries slots that were still unavailable (e.g., behind a SIM PIN lock).
 *
 * Because CarrierConfig overrides are applied with persistent=false:
 * - When `autoRestoreOnBoot == true`: re-applies CarrierConfig and reconnects previously enabled slots.
 * - When `autoRestoreOnBoot == false`: leaves stock IMS untouched and clears stale pre-reboot
 *   `enabled` flags so UI state stays 100% consistent with the actual stock-IMS system state.
 */
class BootReceiver : BroadcastReceiver() {

    enum class BootAction {
        NO_OP,
        RESTORE_SLOTS,
        CLEAR_STALE_ENABLED_FLAGS
    }

    data class BootPlan(
        val action: BootAction,
        val targetSlots: List<Int>
    )

    data class CombinedBootPlan(
        val voWifiPlan: BootPlan,
        val cellularPlan: BootPlan
    ) {
        val isNoOp: Boolean
            get() = voWifiPlan.action == BootAction.NO_OP &&
                cellularPlan.action == BootAction.NO_OP

        val needsBackgroundWorker: Boolean
            get() = voWifiPlan.action == BootAction.RESTORE_SLOTS ||
                cellularPlan.action != BootAction.NO_OP
    }

    /**
     * Pure-JVM testable coordinator for multi-phase boot restore (`LOCKED_BOOT_COMPLETED` ->
     * `BOOT_COMPLETED` -> `ACTION_BOOT_RESTORE`).
     *
     * Tracks already-completed VoWiFi slots and cellular-block slots independently, serializes
     * concurrent broadcasts via [inProgress], and records a single deferred re-trigger if
     * `ACTION_BOOT_COMPLETED` arrives while an earlier pass is still running.
     */
    class BootRestoreTracker {
        private val lock = Any()
        private val completedSlots: MutableSet<Int> = LinkedHashSet()
        private val completedCellularSlots: MutableSet<Int> = LinkedHashSet()
        private val inProgress = AtomicBoolean(false)
        private var retriggerPending: Boolean = false

        fun completedSlotsSnapshot(): Set<Int> = synchronized(lock) { completedSlots.toSet() }

        fun completedCellularSlotsSnapshot(): Set<Int> =
            synchronized(lock) { completedCellularSlots.toSet() }

        fun isInProgress(): Boolean = inProgress.get()

        fun planFor(autoRestoreOnBoot: Boolean, previouslyEnabledSlots: List<Int>): BootPlan {
            val done = completedSlotsSnapshot()
            return decideBootAction(autoRestoreOnBoot, previouslyEnabledSlots, done)
        }

        fun planCellularFor(
            autoRestoreOnBoot: Boolean,
            slotsWithCellularDisabled: List<Int>
        ): BootPlan {
            val done = completedCellularSlotsSnapshot()
            return CellularSearchPolicy.decideBootCellularSlots(
                autoRestoreOnBoot = autoRestoreOnBoot,
                slotsWithCellularDisabled = slotsWithCellularDisabled,
                alreadyCompletedSlots = done
            )
        }

        fun planCombinedFor(
            autoRestoreOnBoot: Boolean,
            previouslyEnabledSlots: List<Int>,
            slotsWithCellularDisabled: List<Int>
        ): CombinedBootPlan {
            return CombinedBootPlan(
                voWifiPlan = planFor(autoRestoreOnBoot, previouslyEnabledSlots),
                cellularPlan = planCellularFor(autoRestoreOnBoot, slotsWithCellularDisabled)
            )
        }

        fun markSlotCompleted(slotId: Int) {
            synchronized(lock) {
                completedSlots.add(slotId)
            }
        }

        fun markSlotsCompleted(slotIds: Iterable<Int>) {
            synchronized(lock) {
                completedSlots.addAll(slotIds)
            }
        }

        fun markCellularSlotCompleted(slotId: Int) {
            synchronized(lock) {
                completedCellularSlots.add(slotId)
            }
        }

        fun markCellularSlotsCompleted(slotIds: Iterable<Int>) {
            synchronized(lock) {
                completedCellularSlots.addAll(slotIds)
            }
        }

        /**
         * Claims execution for a boot broadcast. Returns `false` if another pass is already
         * running; when [isUnlockedBoot] is `true`, records a deferred re-trigger so unfinished
         * slots will be retried once the active pass finishes.
         */
        fun tryBeginRun(isUnlockedBoot: Boolean): Boolean {
            synchronized(lock) {
                if (inProgress.compareAndSet(false, true)) {
                    return true
                }
                if (isUnlockedBoot) {
                    retriggerPending = true
                }
                return false
            }
        }

        /**
         * Completes the current pass. If `ACTION_BOOT_COMPLETED` arrived while this pass was
         * active AND [hasUnfinishedSlots] is `true`, keeps [inProgress] held (`true`) and returns
         * `true` so the caller executes one follow-up pass exclusively. Otherwise clears
         * [inProgress] to `false` and returns `false`.
         */
        fun finishRunAndCheckRetrigger(hasUnfinishedSlots: Boolean): Boolean {
            synchronized(lock) {
                val shouldRetrigger = retriggerPending && hasUnfinishedSlots
                retriggerPending = false
                if (shouldRetrigger) {
                    return true
                }
                inProgress.set(false)
                return false
            }
        }

        fun abortRun() {
            synchronized(lock) {
                retriggerPending = false
                inProgress.set(false)
            }
        }

        /**
         * Executes a claimed boot pass and, if `ACTION_BOOT_COMPLETED` arrived while running and
         * slots remain unfinished, runs one follow-up pass for the remaining slots. Always
         * guarantees [inProgress] is released on exit or exception.
         */
        internal fun runWithRetryLoop(
            initialAction: String,
            initialPlan: BootPlan,
            computeNextPlan: () -> BootPlan,
            onClearStaleFlags: (targetSlots: List<Int>, action: String) -> Unit,
            onRestoreSlots: (targetSlots: List<Int>, action: String) -> Unit,
            onRetrigger: (unfinishedSlots: List<Int>) -> Unit = {}
        ) {
            var currentAction = initialAction
            var currentPlan = initialPlan
            var releaseInFinally = true
            try {
                while (true) {
                    when (currentPlan.action) {
                        BootAction.NO_OP -> Unit
                        BootAction.CLEAR_STALE_ENABLED_FLAGS -> {
                            onClearStaleFlags(currentPlan.targetSlots, currentAction)
                        }
                        BootAction.RESTORE_SLOTS -> {
                            onRestoreSlots(currentPlan.targetSlots, currentAction)
                        }
                    }

                    val nextPlan = computeNextPlan()
                    val hasUnfinished = nextPlan.action != BootAction.NO_OP
                    if (finishRunAndCheckRetrigger(hasUnfinished)) {
                        onRetrigger(nextPlan.targetSlots)
                        currentAction = ACTION_BOOT_COMPLETED_NAME
                        currentPlan = nextPlan
                        continue
                    } else {
                        releaseInFinally = false
                        break
                    }
                }
            } finally {
                if (releaseInFinally) {
                    abortRun()
                }
            }
        }

        /**
         * Executes both VoWiFi and per-SIM cellular-search-block boot phases independently and
         * re-triggers once if `ACTION_BOOT_COMPLETED` arrived mid-pass with unfinished slots in
         * either phase. Always releases [inProgress] on exit or exception.
         */
        internal fun runCombinedWithRetryLoop(
            initialAction: String,
            initialPlan: CombinedBootPlan,
            computeNextPlan: () -> CombinedBootPlan,
            onClearStaleVoWifiFlags: (targetSlots: List<Int>, action: String) -> Unit,
            onRestoreVoWifiSlots: (targetSlots: List<Int>, action: String) -> Unit,
            onClearStaleCellularFlags: (targetSlots: List<Int>, action: String) -> Unit,
            onRestoreCellularSlots: (targetSlots: List<Int>, action: String) -> Unit,
            onAfterCellularBeforeVoWifi: (action: String) -> Unit = {},
            onRetrigger: (unfinishedVoWifiSlots: List<Int>, unfinishedCellularSlots: List<Int>) -> Unit = { _, _ -> }
        ) {
            var currentAction = initialAction
            var currentPlan = initialPlan
            var releaseInFinally = true
            try {
                while (true) {
                    // Apply per-SIM cellular-search blocking BEFORE enabling VoWiFi so the
                    // initial ePDG + IMS SIP REGISTER lands after any cellular EPS/IMSI DETACH
                    // and carrier HSS/IP-SM-GW routes MT SMS & calls to VoWiFi cleanly.
                    when (currentPlan.cellularPlan.action) {
                        BootAction.NO_OP -> Unit
                        BootAction.CLEAR_STALE_ENABLED_FLAGS -> {
                            onClearStaleCellularFlags(currentPlan.cellularPlan.targetSlots, currentAction)
                        }
                        BootAction.RESTORE_SLOTS -> {
                            onRestoreCellularSlots(currentPlan.cellularPlan.targetSlots, currentAction)
                        }
                    }

                    // Evaluate priority-based Auto Data SIM AFTER cellular-block restore (so
                    // skipCellularBlockedCards sees final blocked state) and BEFORE VoWiFi restore
                    // (so Cross-SIM Backup Calling immediately uses the preferred data SIM).
                    onAfterCellularBeforeVoWifi(currentAction)

                    when (currentPlan.voWifiPlan.action) {
                        BootAction.NO_OP -> Unit
                        BootAction.CLEAR_STALE_ENABLED_FLAGS -> {
                            onClearStaleVoWifiFlags(currentPlan.voWifiPlan.targetSlots, currentAction)
                        }
                        BootAction.RESTORE_SLOTS -> {
                            onRestoreVoWifiSlots(currentPlan.voWifiPlan.targetSlots, currentAction)
                        }
                    }

                    val nextPlan = computeNextPlan()
                    val hasUnfinished = !nextPlan.isNoOp
                    if (finishRunAndCheckRetrigger(hasUnfinished)) {
                        onRetrigger(
                            nextPlan.voWifiPlan.targetSlots,
                            nextPlan.cellularPlan.targetSlots
                        )
                        currentAction = ACTION_BOOT_COMPLETED_NAME
                        currentPlan = nextPlan
                        continue
                    } else {
                        releaseInFinally = false
                        break
                    }
                }
            } finally {
                if (releaseInFinally) {
                    abortRun()
                }
            }
        }
    }

    companion object {
        private const val TAG = "BootRecv"
        private const val ACTION_BOOT_COMPLETED_NAME = "android.intent.action.BOOT_COMPLETED"
        private const val MAX_ENABLE_ATTEMPTS = 6
        private const val RETRY_DELAY_MS = 3_000L

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AnyIMS-Boot").apply { isDaemon = true }
        }
        private val tracker = BootRestoreTracker()

        internal fun isBootRestoreInProgress(): Boolean = tracker.isInProgress()

        /**
         * Pure-JVM boot decision helper filtering out slots already restored or cleared in an
         * earlier boot phase (e.g., `ACTION_LOCKED_BOOT_COMPLETED`).
         */
        fun decideBootAction(
            autoRestoreOnBoot: Boolean,
            previouslyEnabledSlots: List<Int>,
            alreadyCompletedSlots: Set<Int>
        ): BootPlan {
            val pending = previouslyEnabledSlots.distinct().filter { it !in alreadyCompletedSlots }
            if (pending.isEmpty()) {
                return BootPlan(BootAction.NO_OP, emptyList())
            }
            val action = if (autoRestoreOnBoot) {
                BootAction.RESTORE_SLOTS
            } else {
                BootAction.CLEAR_STALE_ENABLED_FLAGS
            }
            return BootPlan(action, pending)
        }

        /**
         * Backward-compatible 2-arg pure-JVM boot decision helper.
         */
        fun decideBootAction(autoRestoreOnBoot: Boolean, previouslyEnabledSlots: List<Int>): BootAction {
            return decideBootAction(autoRestoreOnBoot, previouslyEnabledSlots, emptySet()).action
        }

        private fun computeCombinedPlan(appCtx: Context): CombinedBootPlan {
            val autoRestore = AnyImsConfigStore.isAutoRestoreOnBoot(appCtx)
            val configs = (0..1).map { AnyImsConfigStore.load(appCtx, it) }
            val enabledSlots = configs.filter { it.enabled }.map { it.slotId }
            val cellularDisabledSlots = configs.filter { it.disableCellularSearch }.map { it.slotId }
            return tracker.planCombinedFor(autoRestore, enabledSlots, cellularDisabledSlots)
        }

        private fun clearStaleFlags(appCtx: Context, targetSlots: List<Int>, action: String) {
            SimProfileManager.ensureStarted(appCtx)
            for (slot in targetSlots) {
                if (AnyImsService.slots[slot] == null) {
                    AnyImsConfigStore.update(appCtx, slot) { it.copy(enabled = false) }
                }
                tracker.markSlotCompleted(slot)
            }
            AnyImsLog.i(
                TAG,
                "$action: autoRestoreOnBoot=false; cleared pre-reboot enabled flags for slots=$targetSlots, staying on stock IMS"
            )
        }

        private fun clearStaleCellularFlags(appCtx: Context, targetSlots: List<Int>, action: String) {
            VoWiFiSessionManager.ensureInitialized(appCtx)
            for (slot in targetSlots) {
                CellularSearchController.clearAndRestoreSlotForBoot(appCtx, slot)
                tracker.markCellularSlotCompleted(slot)
            }
            AnyImsLog.i(
                TAG,
                "$action: autoRestoreOnBoot=false; cleared disableCellularSearch and restored modems for slots=$targetSlots"
            )
        }

        private fun restoreSlotsWithRetry(appCtx: Context, targetSlots: List<Int>, action: String) {
            VoWiFiSessionManager.ensureInitialized(appCtx)
            val remaining = targetSlots.toMutableList()
            for (attempt in 1..MAX_ENABLE_ATTEMPTS) {
                val it = remaining.iterator()
                while (it.hasNext()) {
                    val slot = it.next()
                    if (!SimProfileManager.isSlotSyncedInCurrentProcess(slot)) {
                        SimProfileManager.syncActiveSlotsForBoot(appCtx, "$action-vowifi-attempt$attempt")
                    }
                    if (!AnyImsConfigStore.load(appCtx, slot).enabled) {
                        tracker.markSlotCompleted(slot)
                        it.remove()
                        AnyImsLog.i(
                            TAG,
                            "$action: boot restore slot $slot skipped after SIM profile sync (card has VoWiFi OFF)"
                        )
                        continue
                    }
                    val ok = VoWiFiSessionManager.enableSlot(appCtx, slot)
                    if (ok) {
                        tracker.markSlotCompleted(slot)
                        it.remove()
                        AnyImsLog.i(TAG, "$action: boot restore slot $slot -> ok=true (attempt $attempt/$MAX_ENABLE_ATTEMPTS)")
                    }
                }
                if (remaining.isEmpty()) break
                if (attempt < MAX_ENABLE_ATTEMPTS) {
                    AnyImsLog.i(
                        TAG,
                        "$action: slots $remaining subscription not ready yet (attempt $attempt/$MAX_ENABLE_ATTEMPTS), waiting ${RETRY_DELAY_MS / 1000}s..."
                    )
                    Thread.sleep(RETRY_DELAY_MS)
                }
            }
            for (slot in remaining) {
                AnyImsLog.i(TAG, "$action: boot restore slot $slot -> ok=false (left pending for post-unlock retry)")
            }
        }

        private fun restoreCellularSlotsWithRetry(
            appCtx: Context,
            targetSlots: List<Int>,
            action: String
        ) {
            VoWiFiSessionManager.ensureInitialized(appCtx)
            val remaining = targetSlots.toMutableList()
            for (attempt in 1..MAX_ENABLE_ATTEMPTS) {
                val allowFallback = attempt == MAX_ENABLE_ATTEMPTS
                val it = remaining.iterator()
                while (it.hasNext()) {
                    val slot = it.next()
                    if (!SimProfileManager.isSlotSyncedInCurrentProcess(slot)) {
                        SimProfileManager.syncActiveSlotsForBoot(appCtx, "$action-cell-attempt$attempt")
                    }
                    if (!AnyImsConfigStore.load(appCtx, slot).disableCellularSearch) {
                        tracker.markCellularSlotCompleted(slot)
                        it.remove()
                        AnyImsLog.i(
                            TAG,
                            "$action: boot cellular-block slot $slot skipped after SIM profile sync (card has cellular search ON)"
                        )
                        continue
                    }
                    val snap = CellularSearchController.reapplySlotForBoot(
                        context = appCtx,
                        slotId = slot,
                        allowPlmnFallback = allowFallback
                    )
                    if (snap.isActivelyBlocked || snap.state == CellularBlockState.PENDING_CALL_IDLE) {
                        tracker.markCellularSlotCompleted(slot)
                        it.remove()
                        AnyImsLog.i(
                            TAG,
                            "$action: boot cellular-block restore slot $slot -> ${snap.state}/${snap.backend} (attempt $attempt/$MAX_ENABLE_ATTEMPTS)"
                        )
                    }
                }
                if (remaining.isEmpty()) break
                if (attempt < MAX_ENABLE_ATTEMPTS) {
                    AnyImsLog.i(
                        TAG,
                        "$action: cellular-block slots $remaining modem not ready yet (attempt $attempt/$MAX_ENABLE_ATTEMPTS), waiting ${RETRY_DELAY_MS / 1000}s..."
                    )
                    Thread.sleep(RETRY_DELAY_MS)
                }
            }
            for (slot in remaining) {
                AnyImsLog.i(
                    TAG,
                    "$action: boot cellular-block restore slot $slot -> pending post-unlock retry"
                )
            }
        }

        /**
         * Shared entry point invoked by `service.sh`'s root `ACTION_BOOT_RESTORE` fallback
         * (bypassing OEM autostart blockers such as HyperOS `BroadcastQueueInjector` and
         * covering post-APK-sync restarts). Shares [tracker] with Android's native
         * `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED` path so already-restored slots are a NO_OP.
         */
        fun runBootRestoreBlocking(context: Context, action: String, isUnlockedBoot: Boolean) {
            val appCtx = context.applicationContext
            AnyImsLog.init(appCtx)
            SimProfileManager.cancelPendingAutoSyncForBoot()
            AutoDataSimController.cancelPendingAutoEvalForBoot()
            if (!tracker.tryBeginRun(isUnlockedBoot)) {
                AnyImsLog.i(
                    TAG,
                    "$action: boot restore already in progress" +
                        if (isUnlockedBoot) " (recorded deferred retry for unfinished slots)" else ""
                )
                return
            }
            var released = false
            try {
                // Sync active SIM/eSIM card profiles BEFORE planning cellular & VoWiFi boot restore
                // so any SIM swapped while powered off applies the right card's saved configuration.
                SimProfileManager.syncActiveSlotsForBoot(appCtx, action)
                val initialPlan = computeCombinedPlan(appCtx)
                if (initialPlan.isNoOp) {
                    AutoDataSimController.evaluateForBootBlocking(appCtx, action)
                    AnyImsLog.i(
                        TAG,
                        "$action: nothing pending (voWifiDone=${tracker.completedSlotsSnapshot()}, cellDone=${tracker.completedCellularSlotsSnapshot()}), leaving system state untouched"
                    )
                    tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = false)
                    released = true
                    return
                }
                tracker.runCombinedWithRetryLoop(
                    initialAction = action,
                    initialPlan = initialPlan,
                    computeNextPlan = {
                        SimProfileManager.syncActiveSlotsForBoot(appCtx, "$action-recheck")
                        computeCombinedPlan(appCtx)
                    },
                    onClearStaleVoWifiFlags = { slots, act -> clearStaleFlags(appCtx, slots, act) },
                    onRestoreVoWifiSlots = { slots, act -> restoreSlotsWithRetry(appCtx, slots, act) },
                    onClearStaleCellularFlags = { slots, act -> clearStaleCellularFlags(appCtx, slots, act) },
                    onRestoreCellularSlots = { slots, act -> restoreCellularSlotsWithRetry(appCtx, slots, act) },
                    onAfterCellularBeforeVoWifi = { act ->
                        AutoDataSimController.evaluateForBootBlocking(appCtx, act)
                    },
                    onRetrigger = { voWifiSlots, cellSlots ->
                        AnyImsLog.i(
                            TAG,
                            "Deferred ACTION_BOOT_COMPLETED re-triggering for unfinished voWifi=$voWifiSlots cell=$cellSlots"
                        )
                    }
                )
                released = true
            } finally {
                if (!released) {
                    tracker.abortRun()
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val appCtx = context.applicationContext
        AnyImsLog.init(appCtx)
        SimProfileManager.cancelPendingAutoSyncForBoot()
        AutoDataSimController.cancelPendingAutoEvalForBoot()

        val isUnlockedBoot = action == Intent.ACTION_BOOT_COMPLETED
        if (!tracker.tryBeginRun(isUnlockedBoot)) {
            AnyImsLog.i(
                TAG,
                "$action: boot restore already in progress" +
                    if (isUnlockedBoot) " (recorded deferred retry for unfinished slots)" else ""
            )
            return
        }

        val pending = goAsync()
        var handedOffToWorker = false
        try {
            worker.execute {
                var released = false
                try {
                    // Always sync SIM profiles on worker thread BEFORE computing boot plans so
                    // offline SIM/eSIM swaps apply the newly inserted card's config cleanly.
                    SimProfileManager.syncActiveSlotsForBoot(appCtx, action)
                    val initialPlan = computeCombinedPlan(appCtx)
                    when {
                        initialPlan.isNoOp -> {
                            AutoDataSimController.evaluateForBootBlocking(appCtx, action)
                            AnyImsLog.i(
                                TAG,
                                "$action: nothing pending (voWifiDone=${tracker.completedSlotsSnapshot()}, cellDone=${tracker.completedCellularSlotsSnapshot()}), leaving system state untouched"
                            )
                            tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = false)
                            released = true
                        }

                        else -> {
                            tracker.runCombinedWithRetryLoop(
                                initialAction = action,
                                initialPlan = initialPlan,
                                computeNextPlan = {
                                    SimProfileManager.syncActiveSlotsForBoot(appCtx, "$action-recheck")
                                    computeCombinedPlan(appCtx)
                                },
                                onClearStaleVoWifiFlags = { slots, act -> clearStaleFlags(appCtx, slots, act) },
                                onRestoreVoWifiSlots = { slots, act -> restoreSlotsWithRetry(appCtx, slots, act) },
                                onClearStaleCellularFlags = { slots, act -> clearStaleCellularFlags(appCtx, slots, act) },
                                onRestoreCellularSlots = { slots, act -> restoreCellularSlotsWithRetry(appCtx, slots, act) },
                                onAfterCellularBeforeVoWifi = { act ->
                                    AutoDataSimController.evaluateForBootBlocking(appCtx, act)
                                },
                                onRetrigger = { voWifiSlots, cellSlots ->
                                    AnyImsLog.i(
                                        TAG,
                                        "Deferred ACTION_BOOT_COMPLETED re-triggering for unfinished voWifi=$voWifiSlots cell=$cellSlots"
                                    )
                                }
                            )
                            released = true
                        }
                    }
                } catch (t: Throwable) {
                    AnyImsLog.e(TAG, "Boot restore failed", t)
                } finally {
                    if (!released) {
                        tracker.abortRun()
                    }
                    pending.finish()
                }
            }
            handedOffToWorker = true
        } finally {
            if (!handedOffToWorker) {
                tracker.abortRun()
                pending.finish()
            }
        }
    }
}
