package io.github.anyims.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IkeTunnelLivenessTest {

    @Test
    fun normalProbeReplyAndResetFlow() {
        val liveness = IkeTunnelLiveness()

        assertNull(liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(1_000L))

        liveness.onProbeSent(msgId = 42, nowMs = 1_000L)
        assertEquals(42, liveness.pendingMsgId)
        assertEquals(1_000L, liveness.sentAtMs)

        // Matching reply clears pendingMsgId and keeps consecutiveMisses at 0
        assertTrue(liveness.onReplyReceived(42))
        assertNull(liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)

        // Duplicate reply for already-cleared probe returns false
        assertFalse(liveness.onReplyReceived(42))

        // Next evaluation sends a fresh probe
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(5_000L))
        liveness.onProbeSent(msgId = 43, nowMs = 5_000L)
        liveness.reset()
        assertNull(liveness.pendingMsgId)
        assertEquals(0L, liveness.sentAtMs)
        assertEquals(0, liveness.consecutiveMisses)
    }

    @Test
    fun pendingWithinTimeoutWaitsAndIgnoresWrongMsgId() {
        val liveness = IkeTunnelLiveness(dpdTimeoutMs = 12_000L, maxConsecutiveMisses = 2)

        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(10_000L))
        liveness.onProbeSent(msgId = 7, nowMs = 10_000L)

        // Wrong msgId is ignored and does not clear pending state
        assertFalse(liveness.onReplyReceived(6))
        assertFalse(liveness.onReplyReceived(8))
        assertEquals(7, liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)

        // Still within 12s timeout window (1ms before boundary) -> WAIT_PENDING
        assertEquals(IkeTunnelLiveness.DpdAction.WAIT_PENDING, liveness.evaluateBeforeSend(21_999L))
        assertEquals(7, liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)

        // Reply arrives right in time
        assertTrue(liveness.onReplyReceived(7))
        assertNull(liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)
    }

    @Test
    fun singleTimeoutRetriesAndRecoversOnSubsequentReply() {
        val liveness = IkeTunnelLiveness(dpdTimeoutMs = 12_000L, maxConsecutiveMisses = 2)

        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(0L))
        liveness.onProbeSent(msgId = 10, nowMs = 0L)

        // Exact timeout boundary -> 1 miss, still below maxConsecutiveMisses (2), retry with SEND_PROBE
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(12_000L))
        assertNull(liveness.pendingMsgId)
        assertEquals(1, liveness.consecutiveMisses)

        liveness.onProbeSent(msgId = 11, nowMs = 12_000L)
        // Stale reply for previous probe msgId=10 must not match
        assertFalse(liveness.onReplyReceived(10))
        assertEquals(1, liveness.consecutiveMisses)

        // Reply for retry probe msgId=11 recovers liveness and resets consecutiveMisses to 0
        assertTrue(liveness.onReplyReceived(11))
        assertNull(liveness.pendingMsgId)
        assertEquals(0, liveness.consecutiveMisses)
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(13_000L))
    }

    @Test
    fun twoConsecutiveTimeoutsDeclareTunnelDeadUntilReset() {
        val liveness = IkeTunnelLiveness(dpdTimeoutMs = 12_000L, maxConsecutiveMisses = 2)

        // Probe 1 sent at t=1000, times out at t=13000 (miss #1)
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(1_000L))
        liveness.onProbeSent(msgId = 100, nowMs = 1_000L)
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(13_000L))
        assertEquals(1, liveness.consecutiveMisses)

        // Probe 2 sent at t=13000, waits at t=24999, times out at t=25000 (miss #2 -> DECLARE_DEAD)
        liveness.onProbeSent(msgId = 101, nowMs = 13_000L)
        assertEquals(IkeTunnelLiveness.DpdAction.WAIT_PENDING, liveness.evaluateBeforeSend(24_999L))
        assertEquals(IkeTunnelLiveness.DpdAction.DECLARE_DEAD, liveness.evaluateBeforeSend(25_000L))
        assertNull(liveness.pendingMsgId)
        assertEquals(2, liveness.consecutiveMisses)

        // Repeated calls remain DECLARE_DEAD until reset()
        assertEquals(IkeTunnelLiveness.DpdAction.DECLARE_DEAD, liveness.evaluateBeforeSend(30_000L))

        liveness.reset()
        assertEquals(0, liveness.consecutiveMisses)
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(31_000L))
    }

    @Test
    fun backwardWallClockJumpDoesNotCauseFalseTimeoutOrStall() {
        val liveness = IkeTunnelLiveness(dpdTimeoutMs = 12_000L, maxConsecutiveMisses = 2)

        liveness.onProbeSent(msgId = 5, nowMs = 50_000L)
        // Wall clock jumps backward by 10s -> re-anchors sentAtMs and waits cleanly
        assertEquals(IkeTunnelLiveness.DpdAction.WAIT_PENDING, liveness.evaluateBeforeSend(40_000L))
        assertEquals(40_000L, liveness.sentAtMs)
        assertEquals(0, liveness.consecutiveMisses)

        // Timeout happens 12s after re-anchored timestamp
        assertEquals(IkeTunnelLiveness.DpdAction.WAIT_PENDING, liveness.evaluateBeforeSend(51_999L))
        assertEquals(IkeTunnelLiveness.DpdAction.SEND_PROBE, liveness.evaluateBeforeSend(52_000L))
        assertEquals(1, liveness.consecutiveMisses)
    }

    @Test
    fun buildCreateChildSaTempFailNotifyMatchesRfc7296() {
        val notify = IkeTunnelLiveness.buildCreateChildSaTempFailNotify()
        // RFC 7296 Section 3.10: Protocol ID = 0, SPI Size = 0, Notify Message Type = 43 (TEMPORARY_FAILURE)
        assertEquals(4, notify.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 43), notify)
    }
}
