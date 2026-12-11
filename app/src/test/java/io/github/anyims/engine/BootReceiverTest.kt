package io.github.anyims.engine

import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimCardProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class BootReceiverTest {

    companion object {
        private const val LOCKED_BOOT = "android.intent.action.LOCKED_BOOT_COMPLETED"
        private const val UNLOCKED_BOOT = "android.intent.action.BOOT_COMPLETED"
    }

    @Test
    fun lockedBootRestoresSlot0FailsSlot1ThenUnlockedBootRetriesOnlySlot1() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0, 1)

        // Phase 1: LOCKED_BOOT_COMPLETED — slot 0 succeeds, slot 1 fails (e.g. SIM PIN locked)
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0, 1)), lockedPlan)

        val phase1Attempts = mutableListOf<Int>()
        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected CLEAR_STALE_ENABLED_FLAGS") },
            onRestoreSlots = { slots, _ ->
                phase1Attempts.addAll(slots)
                if (0 in slots) tracker.markSlotCompleted(0)
                // Slot 1 intentionally left uncompleted (PIN locked)
            }
        )
        assertEquals(listOf(0, 1), phase1Attempts)
        assertEquals(setOf(0), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // Phase 2: BOOT_COMPLETED after user unlocks phone — must retry ONLY slot 1
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = true))
        val unlockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(1)), unlockedPlan)

        val phase2Attempts = mutableListOf<Int>()
        tracker.runWithRetryLoop(
            initialAction = UNLOCKED_BOOT,
            initialPlan = unlockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected CLEAR_STALE_ENABLED_FLAGS") },
            onRestoreSlots = { slots, _ ->
                phase2Attempts.addAll(slots)
                for (slot in slots) tracker.markSlotCompleted(slot)
            }
        )
        assertEquals(listOf(1), phase2Attempts)
        assertEquals(setOf(0, 1), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // Subsequent check sees nothing left to do
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        )
    }

    @Test
    fun allSlotsRestoredDuringLockedBootMakesUnlockedBootNoOp() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0, 1)

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0, 1)), lockedPlan)

        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected CLEAR_STALE_ENABLED_FLAGS") },
            onRestoreSlots = { slots, _ ->
                tracker.markSlotsCompleted(slots)
            }
        )
        assertEquals(setOf(0, 1), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // BOOT_COMPLETED now resolves to NO_OP
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = true))
        val unlockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()), unlockedPlan)
        assertFalse(tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = false))
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun autoRestoreDisabledClearsStaleFlagsAndMarksCompletedSoSecondBroadcastIsNoOp() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0, 1)
        val clearedSlots = mutableListOf<Int>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planFor(autoRestoreOnBoot = false, previouslyEnabledSlots = enabledSlots)
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.CLEAR_STALE_ENABLED_FLAGS, listOf(0, 1)),
            lockedPlan
        )

        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = false, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { slots, _ ->
                clearedSlots.addAll(slots)
                tracker.markSlotsCompleted(slots)
            },
            onRestoreSlots = { _, _ -> fail("Unexpected RESTORE_SLOTS when autoRestoreOnBoot=false") }
        )
        assertEquals(listOf(0, 1), clearedSlots)
        assertEquals(setOf(0, 1), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // Second broadcast (BOOT_COMPLETED) must be NO_OP even if pre-reboot list still contains those slots
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            tracker.planFor(autoRestoreOnBoot = false, previouslyEnabledSlots = enabledSlots)
        )
    }

    @Test
    fun emptyEnabledSlotsIsAlwaysNoOp() {
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            BootReceiver.decideBootAction(
                autoRestoreOnBoot = true,
                previouslyEnabledSlots = emptyList(),
                alreadyCompletedSlots = emptySet()
            )
        )
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            BootReceiver.decideBootAction(
                autoRestoreOnBoot = false,
                previouslyEnabledSlots = emptyList(),
                alreadyCompletedSlots = emptySet()
            )
        )
        // Backward-compatible 2-arg overload
        assertEquals(
            BootReceiver.BootAction.NO_OP,
            BootReceiver.decideBootAction(autoRestoreOnBoot = true, previouslyEnabledSlots = emptyList())
        )
        assertEquals(
            BootReceiver.BootAction.NO_OP,
            BootReceiver.decideBootAction(autoRestoreOnBoot = false, previouslyEnabledSlots = emptyList())
        )
    }

    @Test
    fun unlockedBootArrivingDuringLockedBootRetriggersOnceForUnfinishedSlotsOnly() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0, 1)
        val passTargets = mutableListOf<Pair<String, List<Int>>>()
        val retriggered = mutableListOf<List<Int>>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)

        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected CLEAR_STALE_ENABLED_FLAGS") },
            onRestoreSlots = { slots, action ->
                passTargets.add(action to slots)
                if (action == LOCKED_BOOT) {
                    // Slot 0 succeeds, slot 1 fails while ACTION_BOOT_COMPLETED arrives mid-run
                    tracker.markSlotCompleted(0)
                    assertTrue(tracker.isInProgress())
                    assertFalse(tracker.tryBeginRun(isUnlockedBoot = true))
                } else {
                    // Deferred follow-up pass: slot 1 now succeeds
                    for (slot in slots) tracker.markSlotCompleted(slot)
                }
            },
            onRetrigger = { unfinished -> retriggered.add(unfinished) }
        )

        assertEquals(
            listOf(
                LOCKED_BOOT to listOf(0, 1),
                UNLOCKED_BOOT to listOf(1)
            ),
            passTargets
        )
        assertEquals(listOf(listOf(1)), retriggered)
        assertEquals(setOf(0, 1), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun unlockedBootArrivingDuringLockedBootSkipsRetriggerWhenAllSlotsAlreadySucceeded() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0, 1)
        var restorePasses = 0
        var retriggerCount = 0

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)

        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = { tracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected CLEAR_STALE_ENABLED_FLAGS") },
            onRestoreSlots = { slots, _ ->
                restorePasses++
                assertFalse(tracker.tryBeginRun(isUnlockedBoot = true))
                tracker.markSlotsCompleted(slots)
            },
            onRetrigger = { retriggerCount++ }
        )

        assertEquals(1, restorePasses)
        assertEquals(0, retriggerCount)
        assertEquals(setOf(0, 1), tracker.completedSlotsSnapshot())
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun duplicateLockedBootDoesNotRetriggerAndExceptionReleasesInProgressGuard() {
        val tracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0)

        // Duplicate LOCKED_BOOT_COMPLETED while running does NOT trigger a deferred retry
        var passes = 0
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        tracker.runWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = tracker.planFor(true, enabledSlots),
            computeNextPlan = { tracker.planFor(true, enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected clear") },
            onRestoreSlots = { _, _ ->
                passes++
                assertFalse(tracker.tryBeginRun(isUnlockedBoot = false))
            }
        )
        assertEquals(1, passes)
        assertFalse(tracker.isInProgress())

        // If a pass throws, inProgress is still reset so a subsequent broadcast can run
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        try {
            tracker.runWithRetryLoop(
                initialAction = LOCKED_BOOT,
                initialPlan = tracker.planFor(true, enabledSlots),
                computeNextPlan = { tracker.planFor(true, enabledSlots) },
                onClearStaleFlags = { _, _ -> fail("Unexpected clear") },
                onRestoreSlots = { _, _ -> throw IllegalStateException("simulated failure") }
            )
            fail("Expected simulated exception to propagate")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertFalse(tracker.isInProgress())
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = true))
        assertFalse(tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = false))
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun concurrentTryBeginRunAllowsStrictlyOneWinner() {
        val tracker = BootReceiver.BootRestoreTracker()
        val threads = 12
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { idx ->
                pool.execute {
                    startLatch.await()
                    if (tracker.tryBeginRun(isUnlockedBoot = idx % 2 == 1)) {
                        winners.incrementAndGet()
                    }
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            doneLatch.await()
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, winners.get())
        assertTrue(tracker.isInProgress())
        // Since unlocked-boot threads lost the race while inProgress=true, a deferred retrigger is pending
        assertTrue(tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = true))
        assertTrue(tracker.isInProgress())
        assertFalse(tracker.finishRunAndCheckRetrigger(hasUnfinishedSlots = true))
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun decideBootActionDeduplicatesAndPreservesTwoArgCompatibility() {
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(1)),
            BootReceiver.decideBootAction(
                autoRestoreOnBoot = true,
                previouslyEnabledSlots = listOf(0, 1, 0, 1),
                alreadyCompletedSlots = setOf(0)
            )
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
    fun rootBootRestoreFallbackIsIdempotentAfterNativeBootAndRecoversWhenNativeBootWasBlocked() {
        // Case A: Native BOOT_COMPLETED was blocked by OEM autostart (e.g. HyperOS MIUIOP 10008);
        // service.sh triggers ACTION_BOOT_RESTORE directly as root and restores enabled slots.
        val blockedTracker = BootReceiver.BootRestoreTracker()
        val enabledSlots = listOf(0)
        val restored = mutableListOf<Int>()
        assertTrue(blockedTracker.tryBeginRun(isUnlockedBoot = true))
        blockedTracker.runWithRetryLoop(
            initialAction = "io.github.anyims.ACTION_BOOT_RESTORE",
            initialPlan = blockedTracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots),
            computeNextPlan = { blockedTracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots) },
            onClearStaleFlags = { _, _ -> fail("Unexpected clear") },
            onRestoreSlots = { slots, _ ->
                restored.addAll(slots)
                blockedTracker.markSlotsCompleted(slots)
            }
        )
        assertEquals(listOf(0), restored)
        assertEquals(setOf(0), blockedTracker.completedSlotsSnapshot())

        // Case B: Subsequent ACTION_BOOT_RESTORE (or late native BOOT_COMPLETED) is an idempotent NO_OP.
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()),
            blockedTracker.planFor(autoRestoreOnBoot = true, previouslyEnabledSlots = enabledSlots)
        )
    }

    @Test
    fun cellularSearchDisabledRestoresOnBootEvenWhenVoWifiIsOff() {
        val tracker = BootReceiver.BootRestoreTracker()
        val voWifiEnabledSlots = emptyList<Int>() // VoWiFi OFF on all slots
        val cellularDisabledSlots = listOf(0, 1)

        // Phase 1: LOCKED_BOOT_COMPLETED — slot 0 modem disables cleanly, slot 1 modem not ready yet
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planCombinedFor(
            autoRestoreOnBoot = true,
            previouslyEnabledSlots = voWifiEnabledSlots,
            slotsWithCellularDisabled = cellularDisabledSlots
        )
        assertFalse(lockedPlan.isNoOp)
        assertTrue(lockedPlan.needsBackgroundWorker)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()), lockedPlan.voWifiPlan)
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0, 1)),
            lockedPlan.cellularPlan
        )

        val restoredCellPhase1 = mutableListOf<Int>()
        tracker.runCombinedWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = {
                tracker.planCombinedFor(true, voWifiEnabledSlots, cellularDisabledSlots)
            },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { _, _ -> fail("Unexpected VoWiFi restore when VoWiFi is OFF") },
            onClearStaleCellularFlags = { _, _ -> fail("Unexpected cellular clear when autoRestoreOnBoot=true") },
            onRestoreCellularSlots = { slots, _ ->
                restoredCellPhase1.addAll(slots)
                if (0 in slots) tracker.markCellularSlotCompleted(0)
            }
        )
        assertEquals(listOf(0, 1), restoredCellPhase1)
        assertEquals(emptySet<Int>(), tracker.completedSlotsSnapshot())
        assertEquals(setOf(0), tracker.completedCellularSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // Phase 2: BOOT_COMPLETED retries ONLY slot 1 cellular block
        assertTrue(tracker.tryBeginRun(isUnlockedBoot = true))
        val unlockedPlan = tracker.planCombinedFor(true, voWifiEnabledSlots, cellularDisabledSlots)
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(1)),
            unlockedPlan.cellularPlan
        )
        val restoredCellPhase2 = mutableListOf<Int>()
        tracker.runCombinedWithRetryLoop(
            initialAction = UNLOCKED_BOOT,
            initialPlan = unlockedPlan,
            computeNextPlan = {
                tracker.planCombinedFor(true, voWifiEnabledSlots, cellularDisabledSlots)
            },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { _, _ -> fail("Unexpected VoWiFi restore") },
            onClearStaleCellularFlags = { _, _ -> fail("Unexpected cellular clear") },
            onRestoreCellularSlots = { slots, _ ->
                restoredCellPhase2.addAll(slots)
                tracker.markCellularSlotsCompleted(slots)
            }
        )
        assertEquals(listOf(1), restoredCellPhase2)
        assertEquals(setOf(0, 1), tracker.completedCellularSlotsSnapshot())

        // Phase 3: service.sh ACTION_BOOT_RESTORE is an idempotent NO_OP
        assertTrue(tracker.planCombinedFor(true, voWifiEnabledSlots, cellularDisabledSlots).isNoOp)
    }

    @Test
    fun cellularSearchDisabledClearsAndRestoresModemWhenAutoRestoreOffAndVoWifiOff() {
        val tracker = BootReceiver.BootRestoreTracker()
        val voWifiEnabledSlots = emptyList<Int>()
        val cellularDisabledSlots = listOf(0)
        val clearedCellularSlots = mutableListOf<Int>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val lockedPlan = tracker.planCombinedFor(
            autoRestoreOnBoot = false,
            previouslyEnabledSlots = voWifiEnabledSlots,
            slotsWithCellularDisabled = cellularDisabledSlots
        )
        assertFalse(lockedPlan.isNoOp)
        assertTrue(lockedPlan.needsBackgroundWorker)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.NO_OP, emptyList()), lockedPlan.voWifiPlan)
        assertEquals(
            BootReceiver.BootPlan(BootReceiver.BootAction.CLEAR_STALE_ENABLED_FLAGS, listOf(0)),
            lockedPlan.cellularPlan
        )

        tracker.runCombinedWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = lockedPlan,
            computeNextPlan = {
                tracker.planCombinedFor(false, voWifiEnabledSlots, cellularDisabledSlots)
            },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { _, _ -> fail("Unexpected VoWiFi restore") },
            onClearStaleCellularFlags = { slots, _ ->
                clearedCellularSlots.addAll(slots)
                tracker.markCellularSlotsCompleted(slots)
            },
            onRestoreCellularSlots = { _, _ -> fail("Unexpected cellular restore when autoRestoreOnBoot=false") }
        )
        assertEquals(listOf(0), clearedCellularSlots)
        assertEquals(setOf(0), tracker.completedCellularSlotsSnapshot())
        assertFalse(tracker.isInProgress())

        // Subsequent BOOT_COMPLETED is an idempotent NO_OP
        assertTrue(tracker.planCombinedFor(false, voWifiEnabledSlots, cellularDisabledSlots).isNoOp)
    }

    @Test
    fun voWifiAndCellularBootCompletionSetsAreIndependentAcrossDeferredRetrigger() {
        val tracker = BootReceiver.BootRestoreTracker()
        val voWifiSlots = listOf(0)
        val cellularSlots = listOf(0)
        val voWifiPasses = mutableListOf<Pair<String, List<Int>>>()
        val cellularPasses = mutableListOf<Pair<String, List<Int>>>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val initialPlan = tracker.planCombinedFor(true, voWifiSlots, cellularSlots)

        tracker.runCombinedWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = initialPlan,
            computeNextPlan = { tracker.planCombinedFor(true, voWifiSlots, cellularSlots) },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { slots, action ->
                voWifiPasses.add(action to slots)
                // VoWiFi slot 0 succeeds immediately during locked boot
                tracker.markSlotsCompleted(slots)
            },
            onClearStaleCellularFlags = { _, _ -> fail("Unexpected cellular clear") },
            onRestoreCellularSlots = { slots, action ->
                cellularPasses.add(action to slots)
                if (action == LOCKED_BOOT) {
                    // Cellular block on slot 0 fails during locked boot while BOOT_COMPLETED arrives
                    assertFalse(tracker.tryBeginRun(isUnlockedBoot = true))
                } else {
                    // Deferred follow-up retries ONLY cellular phase on slot 0
                    tracker.markCellularSlotsCompleted(slots)
                }
            }
        )

        assertEquals(listOf(LOCKED_BOOT to listOf(0)), voWifiPasses)
        assertEquals(
            listOf(
                LOCKED_BOOT to listOf(0),
                UNLOCKED_BOOT to listOf(0)
            ),
            cellularPasses
        )
        assertEquals(setOf(0), tracker.completedSlotsSnapshot())
        assertEquals(setOf(0), tracker.completedCellularSlotsSnapshot())
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun combinedBootRestoreAppliesCellularBlockBeforeEnablingVoWifi() {
        val tracker = BootReceiver.BootRestoreTracker()
        val executionOrder = mutableListOf<String>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val initialPlan = tracker.planCombinedFor(
            autoRestoreOnBoot = true,
            previouslyEnabledSlots = listOf(0),
            slotsWithCellularDisabled = listOf(0)
        )

        tracker.runCombinedWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = initialPlan,
            computeNextPlan = { tracker.planCombinedFor(true, listOf(0), listOf(0)) },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { slots, _ ->
                executionOrder.add("vowifi:$slots")
                tracker.markSlotsCompleted(slots)
            },
            onClearStaleCellularFlags = { _, _ -> fail("Unexpected cellular clear") },
            onRestoreCellularSlots = { slots, _ ->
                executionOrder.add("cellular:$slots")
                tracker.markCellularSlotsCompleted(slots)
            }
        )

        assertEquals(listOf("cellular:[0]", "vowifi:[0]"), executionOrder)
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun combinedBootRestoreEvaluatesAutoDataSimAfterCellularAndBeforeVoWifi() {
        val tracker = BootReceiver.BootRestoreTracker()
        val executionOrder = mutableListOf<String>()

        assertTrue(tracker.tryBeginRun(isUnlockedBoot = false))
        val initialPlan = tracker.planCombinedFor(
            autoRestoreOnBoot = true,
            previouslyEnabledSlots = listOf(0),
            slotsWithCellularDisabled = listOf(0)
        )

        tracker.runCombinedWithRetryLoop(
            initialAction = LOCKED_BOOT,
            initialPlan = initialPlan,
            computeNextPlan = { tracker.planCombinedFor(true, listOf(0), listOf(0)) },
            onClearStaleVoWifiFlags = { _, _ -> fail("Unexpected VoWiFi clear") },
            onRestoreVoWifiSlots = { slots, _ ->
                executionOrder.add("vowifi:$slots")
                tracker.markSlotsCompleted(slots)
            },
            onClearStaleCellularFlags = { _, _ -> fail("Unexpected cellular clear") },
            onRestoreCellularSlots = { slots, _ ->
                executionOrder.add("cellular:$slots")
                tracker.markCellularSlotsCompleted(slots)
            },
            onAfterCellularBeforeVoWifi = { action ->
                executionOrder.add("autoDataSim:$action")
            }
        )

        assertEquals(
            listOf("cellular:[0]", "autoDataSim:$LOCKED_BOOT", "vowifi:[0]"),
            executionOrder
        )
        assertFalse(tracker.isInProgress())
    }

    @Test
    fun bootPreSyncUpdatesSlotConfigBeforePlanningAfterOfflineSimSwap() {
        val voxiKey = SimCardIdentity.buildCardKey("8944100040000001234", null, 5)!!
        val holaflyKey = SimCardIdentity.buildCardKey("8935333110000005678", null, 6)!!
        val voxiCfg = SimCardConfig(enabled = true, disableCellularSearch = true)
        val voxiProfile = SimCardProfile(cardKey = voxiKey, displayName = "VOXI", config = voxiCfg)

        // Scenario A: Powered off with VOXI in slot 0, booted with unseen Holafly ->
        // boot pre-sync switches slot 0 to SAFE_DEFAULT so BootReceiver plans NO_OP (Holafly stays normal).
        val swapToHolafly = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = ObservedSubscription(slotId = 0, subId = 6, iccId = "8935333110000005678", displayName = "Holafly"),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to voxiProfile),
            currentSlotConfig = voxiCfg,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 1_000L
        )
        val syncedCfgA = swapToHolafly.targetSlotConfig!!
        val trackerA = BootReceiver.BootRestoreTracker()
        val planA = trackerA.planCombinedFor(
            autoRestoreOnBoot = true,
            previouslyEnabledSlots = if (syncedCfgA.enabled) listOf(0) else emptyList(),
            slotsWithCellularDisabled = if (syncedCfgA.disableCellularSearch) listOf(0) else emptyList()
        )
        assertTrue(planA.isNoOp)

        // Scenario B: Powered off with Holafly in slot 0, booted back with remembered VOXI ->
        // boot pre-sync restores VOXI config so BootReceiver plans cellular-block BEFORE VoWiFi.
        val holaflyProfile = swapToHolafly.updatedTargetProfile!!
        val swapBackToVoxi = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = ObservedSubscription(slotId = 0, subId = 5, iccId = "8944100040000001234", displayName = "VOXI"),
            boundCardKey = holaflyKey,
            existingProfiles = mapOf(voxiKey to voxiProfile, holaflyKey to holaflyProfile),
            currentSlotConfig = SimCardConfig.SAFE_DEFAULT,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 2_000L
        )
        val syncedCfgB = swapBackToVoxi.targetSlotConfig!!
        val trackerB = BootReceiver.BootRestoreTracker()
        val planB = trackerB.planCombinedFor(
            autoRestoreOnBoot = true,
            previouslyEnabledSlots = if (syncedCfgB.enabled) listOf(0) else emptyList(),
            slotsWithCellularDisabled = if (syncedCfgB.disableCellularSearch) listOf(0) else emptyList()
        )
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0)), planB.cellularPlan)
        assertEquals(BootReceiver.BootPlan(BootReceiver.BootAction.RESTORE_SLOTS, listOf(0)), planB.voWifiPlan)
    }
}
