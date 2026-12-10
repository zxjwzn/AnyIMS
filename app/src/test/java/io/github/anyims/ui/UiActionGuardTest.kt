package io.github.anyims.ui

import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.HealthSeverity
import io.github.anyims.ui.model.SensitiveSlotAction
import io.github.anyims.ui.model.UiActionGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class UiActionGuardTest {

    @Test
    fun clickDebouncerBlocksRapidDoubleTapInsideWindowAndAllowsAfterWindow() {
        var now = 1_000L
        val debouncer = ClickDebouncer(windowMs = 600L, clock = { now })

        assertTrue(debouncer.tryAcquire("toggle_slot_0"))
        assertFalse(debouncer.tryAcquire("toggle_slot_0"))

        now = 1_599L
        assertFalse("Must still block 1ms before window expires", debouncer.tryAcquire("toggle_slot_0"))

        now = 1_600L
        assertTrue("Must allow exactly at window boundary", debouncer.tryAcquire("toggle_slot_0"))

        now = 2_199L
        assertFalse(debouncer.tryAcquire("toggle_slot_0"))

        now = 2_200L
        assertTrue(debouncer.tryAcquire("toggle_slot_0"))
    }

    @Test
    fun clickDebouncerIsolatesKeysSupportsResetHandlesClockRollbackAndConcurrency() {
        var now = 5_000L
        val debouncer = ClickDebouncer(windowMs = 600L, clock = { now })

        assertTrue(debouncer.tryAcquire("toggle_slot_0"))
        assertTrue("Independent key must not be blocked", debouncer.tryAcquire("toggle_slot_1"))
        assertTrue("Independent action on same slot must not be blocked", debouncer.tryAcquire("reconnect_slot_0"))
        assertFalse(debouncer.tryAcquire("toggle_slot_0"))

        // Reset a single key only
        debouncer.reset("toggle_slot_0")
        assertTrue(debouncer.tryAcquire("toggle_slot_0"))
        assertFalse("Other keys must remain blocked", debouncer.tryAcquire("toggle_slot_1"))

        // Reset all keys
        debouncer.reset()
        assertTrue(debouncer.tryAcquire("toggle_slot_1"))

        // Backwards clock jump must not permanently lock out the key
        now = 1_000L
        assertTrue(debouncer.tryAcquire("toggle_slot_1"))

        // Concurrent tap race at same timestamp -> strictly ONE caller wins
        val concurrentDebouncer = ClickDebouncer(windowMs = 600L, clock = { 10_000L })
        val threads = 12
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    start.await()
                    if (concurrentDebouncer.tryAcquire("probe_sim")) {
                        winners.incrementAndGet()
                    }
                    done.countDown()
                }
            }
            start.countDown()
            done.await()
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, winners.get())
    }

    @Test
    fun switchChangeGuardBlocksProgrammaticSyncAndPreStartedViewRestoration() {
        assertFalse(
            "Programmatic sync must never trigger user switch handler",
            UiActionGuard.canProcessUserSwitchChange(isBindingUi = true, isLifecycleAtLeastStarted = true)
        )
        assertFalse(
            "restoreViewState (CREATED, before STARTED) must never trigger user switch handler",
            UiActionGuard.canProcessUserSwitchChange(isBindingUi = false, isLifecycleAtLeastStarted = false)
        )
        assertFalse(
            UiActionGuard.canProcessUserSwitchChange(isBindingUi = true, isLifecycleAtLeastStarted = false)
        )
        assertTrue(
            "Live user toggle while STARTED/RESUMED must be accepted",
            UiActionGuard.canProcessUserSwitchChange(isBindingUi = false, isLifecycleAtLeastStarted = true)
        )
    }

    @Test
    fun activeCallConfirmationGuardTriggersOnlyWhenActiveCallsGreaterThanZero() {
        for (action in SensitiveSlotAction.values()) {
            assertFalse("activeCalls=0 must not prompt for $action", UiActionGuard.requiresActiveCallConfirmation(0, action))
            assertFalse("Negative activeCalls must not prompt for $action", UiActionGuard.requiresActiveCallConfirmation(-1, action))
            assertTrue("activeCalls=1 must prompt for $action", UiActionGuard.requiresActiveCallConfirmation(1, action))
            assertTrue("activeCalls=2 must prompt for $action", UiActionGuard.requiresActiveCallConfirmation(2, action))
        }
    }

    @Test
    fun criticalConfigChangeAndUnsavedDirtyDetectionFollowsSlotControllerRules() {
        val base = AnyImsConfigStore.SlotConfig(
            slotId = 0,
            enabled = true,
            allowCrossSim = true,
            allowSameSimCellular = false,
            vpnBypassBindUnderlying = true,
            epdgHostOverride = "",
            apn = "ims",
            naiOverride = "",
            smscOverride = "",
            mockLoopbackMode = false
        )

        // Identical or whitespace-only differences are neither critical nor dirty
        assertFalse(UiActionGuard.hasCriticalConfigChanged(base, base))
        assertFalse(UiActionGuard.hasUnsavedChanges(base, base))
        assertFalse(
            UiActionGuard.hasUnsavedChanges(
                base,
                base.copy(epdgHostOverride = "  ", apn = " ims ", naiOverride = " ", smscOverride = " ")
            )
        )
        assertFalse(UiActionGuard.hasCriticalConfigChanged(base, base.copy(apn = "")))
        assertFalse(UiActionGuard.hasUnsavedChanges(base, base.copy(apn = "")))

        // Every critical field triggers BOTH critical change and unsaved dirty flags
        val criticalMutations = listOf(
            base.copy(enabled = false),
            base.copy(epdgHostOverride = "epdg.example.com"),
            base.copy(apn = "ims.carrier"),
            base.copy(naiOverride = "023415000000001@nai.epc.mnc015.mcc234.3gppnetwork.org"),
            base.copy(vpnBypassBindUnderlying = false),
            base.copy(mockLoopbackMode = true)
        )
        for (mutated in criticalMutations) {
            assertTrue("Expected critical change for $mutated", UiActionGuard.hasCriticalConfigChanged(base, mutated))
            assertTrue("Expected unsaved change for $mutated", UiActionGuard.hasUnsavedChanges(base, mutated))
        }

        // Non-critical fields (SMSC, Cross-SIM, Same-SIM cellular) are dirty but MUST NOT trigger call-drop guard
        val nonCriticalMutations = listOf(
            base.copy(smscOverride = "+447785016005"),
            base.copy(allowCrossSim = false),
            base.copy(allowSameSimCellular = true)
        )
        for (mutated in nonCriticalMutations) {
            assertFalse("Expected non-critical change for $mutated", UiActionGuard.hasCriticalConfigChanged(base, mutated))
            assertTrue("Expected unsaved change for $mutated", UiActionGuard.hasUnsavedChanges(base, mutated))
        }

        // Advanced dialog text field dirty checks
        assertFalse(UiActionGuard.hasAdvancedFieldsChanged(base, "  ", " ims ", "", ""))
        assertTrue(UiActionGuard.hasAdvancedFieldsChanged(base, "epdg.example.com", "ims", "", ""))
        assertTrue(UiActionGuard.hasAdvancedFieldsChanged(base, "", "", "", "")) // user cleared APN -> dirty!
        assertTrue(UiActionGuard.hasAdvancedFieldsChanged(base, "", "ims", "u@ims.example.com", ""))
        assertTrue(UiActionGuard.hasAdvancedFieldsChanged(base, "", "ims", "", "+447785016005"))
    }

    @Test
    fun environmentHealthEvaluatesPrivilegedAndRuntimePermissionsAccurately() {
        // 1. Fully privileged and all permissions granted -> OK
        val healthy = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = true,
            hasModifyPhoneState = true,
            hasReadPrivilegedPhoneState = true,
            hasReadPhoneState = true,
            hasRecordAudio = true
        )
        assertEquals(HealthSeverity.OK, healthy.overallSeverity)
        assertTrue(healthy.canOperateVoWiFi)
        assertTrue(healthy.canPlaceVoiceCalls)
        assertTrue(healthy.issues.isEmpty())

        // 2. Privileged, missing RECORD_AUDIO only -> WARNING (VoWiFi/SMS works, voice calls impaired)
        val noMic = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = true,
            hasModifyPhoneState = true,
            hasReadPrivilegedPhoneState = true,
            hasReadPhoneState = true,
            hasRecordAudio = false
        )
        assertEquals(HealthSeverity.WARNING, noMic.overallSeverity)
        assertTrue(noMic.canOperateVoWiFi)
        assertFalse(noMic.canPlaceVoiceCalls)
        assertEquals(listOf(UiActionGuard.ISSUE_MISSING_RECORD_AUDIO), noMic.issues.map { it.code })

        // 3. Privileged, missing READ_PHONE_STATE only -> WARNING
        val noPhoneState = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = true,
            hasModifyPhoneState = true,
            hasReadPrivilegedPhoneState = true,
            hasReadPhoneState = false,
            hasRecordAudio = true
        )
        assertEquals(HealthSeverity.WARNING, noPhoneState.overallSeverity)
        assertTrue(noPhoneState.canOperateVoWiFi)
        assertTrue(noPhoneState.canPlaceVoiceCalls)
        assertEquals(listOf(UiActionGuard.ISSUE_MISSING_READ_PHONE_STATE), noPhoneState.issues.map { it.code })

        // 4. Hidden API restricted only -> WARNING
        val hiddenApiRestricted = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = false,
            hasModifyPhoneState = true,
            hasReadPrivilegedPhoneState = true,
            hasReadPhoneState = true,
            hasRecordAudio = true
        )
        assertEquals(HealthSeverity.WARNING, hiddenApiRestricted.overallSeverity)
        assertEquals(listOf(UiActionGuard.ISSUE_HIDDEN_API_RESTRICTED), hiddenApiRestricted.issues.map { it.code })

        // 5. Non-privileged installation -> CRITICAL, cannot operate VoWiFi or voice
        val nonPriv = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = false,
            hiddenApiExempt = false,
            hasModifyPhoneState = false,
            hasReadPrivilegedPhoneState = false,
            hasReadPhoneState = true,
            hasRecordAudio = true
        )
        assertEquals(HealthSeverity.CRITICAL, nonPriv.overallSeverity)
        assertFalse(nonPriv.canOperateVoWiFi)
        assertFalse(nonPriv.canPlaceVoiceCalls)
        val nonPrivCodes = nonPriv.issues.map { it.code }.toSet()
        assertTrue(UiActionGuard.ISSUE_NOT_PRIVILEGED in nonPrivCodes)
        assertTrue(UiActionGuard.ISSUE_MISSING_MODIFY_PHONE_STATE in nonPrivCodes)
        assertTrue(UiActionGuard.ISSUE_MISSING_READ_PRIVILEGED_PHONE_STATE in nonPrivCodes)
        assertTrue(UiActionGuard.ISSUE_HIDDEN_API_RESTRICTED in nonPrivCodes)

        // 6. Privileged app missing MODIFY_PHONE_STATE -> CRITICAL
        val noModify = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = true,
            hasModifyPhoneState = false,
            hasReadPrivilegedPhoneState = true,
            hasReadPhoneState = true,
            hasRecordAudio = true
        )
        assertEquals(HealthSeverity.CRITICAL, noModify.overallSeverity)
        assertFalse(noModify.canOperateVoWiFi)
        assertFalse(noModify.canPlaceVoiceCalls)
        assertEquals(listOf(UiActionGuard.ISSUE_MISSING_MODIFY_PHONE_STATE), noModify.issues.map { it.code })

        // 7. Privileged app missing READ_PRIVILEGED_PHONE_STATE + RECORD_AUDIO -> CRITICAL dominates WARNING
        val mixed = UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = true,
            hiddenApiExempt = true,
            hasModifyPhoneState = true,
            hasReadPrivilegedPhoneState = false,
            hasReadPhoneState = true,
            hasRecordAudio = false
        )
        assertEquals(HealthSeverity.CRITICAL, mixed.overallSeverity)
        assertFalse(mixed.canOperateVoWiFi)
        assertFalse(mixed.canPlaceVoiceCalls)
        assertEquals(
            setOf(UiActionGuard.ISSUE_MISSING_READ_PRIVILEGED_PHONE_STATE, UiActionGuard.ISSUE_MISSING_RECORD_AUDIO),
            mixed.issues.map { it.code }.toSet()
        )
    }
}
