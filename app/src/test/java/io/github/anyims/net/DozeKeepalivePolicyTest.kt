package io.github.anyims.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DozeKeepalivePolicyTest {

    @Test
    fun alarmRequestCodesAreDeterministicAndUniqueAcrossSlotsAndKinds() {
        val kinds = DozeKeepaliveManager.AlarmKind.entries
        assertEquals(4, kinds.size)

        // Exact deterministic mapping: slotId * 10 + kind.ordinal
        assertEquals(0, DozeKeepaliveManager.computeAlarmRequestCode(0, DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE))
        assertEquals(1, DozeKeepaliveManager.computeAlarmRequestCode(0, DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE))
        assertEquals(2, DozeKeepaliveManager.computeAlarmRequestCode(0, DozeKeepaliveManager.AlarmKind.SIP_REREGISTER))
        assertEquals(3, DozeKeepaliveManager.computeAlarmRequestCode(0, DozeKeepaliveManager.AlarmKind.IKE_DPD))
        assertEquals(10, DozeKeepaliveManager.computeAlarmRequestCode(1, DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE))
        assertEquals(11, DozeKeepaliveManager.computeAlarmRequestCode(1, DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE))
        assertEquals(12, DozeKeepaliveManager.computeAlarmRequestCode(1, DozeKeepaliveManager.AlarmKind.SIP_REREGISTER))
        assertEquals(13, DozeKeepaliveManager.computeAlarmRequestCode(1, DozeKeepaliveManager.AlarmKind.IKE_DPD))
        assertEquals(20, DozeKeepaliveManager.computeAlarmRequestCode(2, DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE))
        assertEquals(23, DozeKeepaliveManager.computeAlarmRequestCode(2, DozeKeepaliveManager.AlarmKind.IKE_DPD))

        // Uniqueness across multiple slots & all kinds
        val seen = HashSet<Int>()
        for (slotId in 0..5) {
            for (kind in kinds) {
                val code = DozeKeepaliveManager.computeAlarmRequestCode(slotId, kind)
                assertTrue("Request code must be non-negative: $code", code >= 0)
                assertTrue("Duplicate request code $code for slot=$slotId kind=$kind", seen.add(code))
                // Determinism check
                assertEquals(code, DozeKeepaliveManager.computeAlarmRequestCode(slotId, kind))
            }
        }
        assertEquals(6 * kinds.size, seen.size)

        // Negative slotId safely clamps to 0
        assertEquals(
            DozeKeepaliveManager.computeAlarmRequestCode(0, DozeKeepaliveManager.AlarmKind.SIP_REREGISTER),
            DozeKeepaliveManager.computeAlarmRequestCode(-3, DozeKeepaliveManager.AlarmKind.SIP_REREGISTER)
        )
    }

    @Test
    fun reRegisterIntervalClampsAndHalvesRegExpiresSafely() {
        // Normal carrier SIP Expires values (half of expires)
        assertEquals(1_800_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(3_600))
        assertEquals(900_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(1_800))
        assertEquals(300_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(600))
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(120))
        assertEquals(3_600_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(7_200))

        // Odd values truncate cleanly in integer division
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(121))
        assertEquals(150_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(301))

        // Lower bound clamping to 60s
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(119))
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(60))
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(1))
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(0))
        assertEquals(60_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(-300))

        // Upper bound clamping to 3600s (1h)
        assertEquals(3_600_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(14_400))
        assertEquals(3_600_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(86_400))
        assertEquals(3_600_000L, DozeKeepaliveManager.computeReRegisterIntervalMs(Int.MAX_VALUE))
    }

    @Test
    fun nextTriggerElapsedMathClampsDelayAndGuardsOverflow() {
        assertEquals(25_000L, DozeKeepaliveManager.NAT_KEEPALIVE_INTERVAL_MS)
        assertEquals(45_000L, DozeKeepaliveManager.SIP_TCP_KEEPALIVE_INTERVAL_MS)
        assertEquals(120_000L, DozeKeepaliveManager.IKE_DPD_INTERVAL_MS)

        assertEquals(125_000L, DozeKeepaliveManager.computeNextTriggerElapsedMs(100_000L, 25_000L))
        assertEquals(145_000L, DozeKeepaliveManager.computeNextTriggerElapsedMs(100_000L, 45_000L))
        assertEquals(220_000L, DozeKeepaliveManager.computeNextTriggerElapsedMs(100_000L, DozeKeepaliveManager.IKE_DPD_INTERVAL_MS))

        // Zero or negative delays clamp to MIN_ALARM_DELAY_MS (1s) to prevent alarm storms
        assertEquals(
            10_000L + DozeKeepaliveManager.MIN_ALARM_DELAY_MS,
            DozeKeepaliveManager.computeNextTriggerElapsedMs(10_000L, 0L)
        )
        assertEquals(
            10_000L + DozeKeepaliveManager.MIN_ALARM_DELAY_MS,
            DozeKeepaliveManager.computeNextTriggerElapsedMs(10_000L, -5_000L)
        )

        // Overflow guard near Long.MAX_VALUE
        assertEquals(
            Long.MAX_VALUE,
            DozeKeepaliveManager.computeNextTriggerElapsedMs(Long.MAX_VALUE - 500L, 25_000L)
        )
    }

    @Test
    fun standbyNetworkWakeDecisionEnablesWhenAnySlotEnabledAndDisablesWhenAllOff() {
        assertFalse(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(emptyList()))
        assertFalse(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(false)))
        assertFalse(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(false, false)))
        assertTrue(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(true)))
        assertTrue(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(true, false)))
        assertTrue(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(false, true)))
        assertTrue(DozeKeepaliveManager.shouldRegisterStandbyNetworkWake(listOf(true, true)))
    }

    @Test
    fun standbyWakePlanArmsOnlyMissingTransportsForStandbySlots() {
        val disabled = DozeKeepaliveManager.StandbySlotState(
            enabled = false,
            carrierOverrideActive = false,
            allowCellularFallback = true
        )
        val activeTakeover = DozeKeepaliveManager.StandbySlotState(
            enabled = true,
            carrierOverrideActive = true,
            allowCellularFallback = true
        )
        val standbyWifiOnly = DozeKeepaliveManager.StandbySlotState(
            enabled = true,
            carrierOverrideActive = false,
            allowCellularFallback = false
        )
        val standbyWithCellFallback = DozeKeepaliveManager.StandbySlotState(
            enabled = true,
            carrierOverrideActive = false,
            allowCellularFallback = true
        )

        // 1. No enabled standby slots (all disabled or already actively taken over) -> unregister both
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = false, registerCellularWake = false),
            DozeKeepaliveManager.computeStandbyWakePlan(listOf(disabled, disabled), false, false)
        )
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = false, registerCellularWake = false),
            DozeKeepaliveManager.computeStandbyWakePlan(listOf(activeTakeover, disabled), false, true)
        )

        // 2. Standby on stock IMS while same-SIM cellular IS up and Wi-Fi is OFF -> arm ONLY Wi-Fi wake!
        //    Prevents ConnectivityService from immediately firing & auto-releasing on unusable cellular.
        val cellUpWifiOff = DozeKeepaliveManager.computeStandbyWakePlan(
            slots = listOf(standbyWithCellFallback, disabled),
            hasValidatedWifiNow = false,
            hasValidatedCellularNow = true
        )
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = true, registerCellularWake = false),
            cellUpWifiOff
        )
        assertTrue(cellUpWifiOff.anyRegistered)

        // 3. Standby with cellular fallback when BOTH Wi-Fi and Cellular are missing (e.g. Airplane Mode) -> arm both
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = true, registerCellularWake = true),
            DozeKeepaliveManager.computeStandbyWakePlan(
                slots = listOf(standbyWithCellFallback, disabled),
                hasValidatedWifiNow = false,
                hasValidatedCellularNow = false
            )
        )

        // 4. Standby with Wi-Fi-only policy (allowCellularFallback=false) in Airplane Mode -> arm ONLY Wi-Fi
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = true, registerCellularWake = false),
            DozeKeepaliveManager.computeStandbyWakePlan(
                slots = listOf(standbyWifiOnly, disabled),
                hasValidatedWifiNow = false,
                hasValidatedCellularNow = false
            )
        )

        // 5. Standby slot when validated Wi-Fi IS already up (e.g. cold-start wake transition) -> don't re-arm Wi-Fi
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = false, registerCellularWake = false),
            DozeKeepaliveManager.computeStandbyWakePlan(
                slots = listOf(standbyWifiOnly),
                hasValidatedWifiNow = true,
                hasValidatedCellularNow = false
            )
        )

        // 6. Dual-SIM: slot 0 active, slot 1 standby with cellular fallback while cellular is missing & Wi-Fi is up
        assertEquals(
            DozeKeepaliveManager.StandbyWakePlan(registerWifiWake = false, registerCellularWake = true),
            DozeKeepaliveManager.computeStandbyWakePlan(
                slots = listOf(activeTakeover, standbyWithCellFallback),
                hasValidatedWifiNow = true,
                hasValidatedCellularNow = false
            )
        )
    }
}
