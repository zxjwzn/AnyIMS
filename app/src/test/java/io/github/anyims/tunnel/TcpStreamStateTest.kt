package io.github.anyims.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpStreamStateTest {

    @Test
    fun inOrderDeliveryAdvancesSeqWithoutDupAck() {
        val state = TcpStreamState(initialRemoteSeq = 1000L)

        // Pure empty non-FIN packet (e.g., pure ACK) should not trigger an ACK reply
        val empty = state.onDataReceived(1000L, ByteArray(0), fin = false)
        assertEquals(0, empty.data.size)
        assertEquals(1000L, empty.expectedRemoteSeq)
        assertFalse(empty.sendAck)
        assertFalse(empty.sendDupAck)
        assertFalse(empty.finConsumed)

        val r1 = state.onDataReceived(1000L, "SIP/2.0 ".toByteArray())
        assertArrayEquals("SIP/2.0 ".toByteArray(), r1.data)
        assertEquals(1008L, r1.expectedRemoteSeq)
        assertTrue(r1.sendAck)
        assertFalse(r1.sendDupAck)

        val r2 = state.onDataReceived(1008L, "200 OK\r\n".toByteArray())
        assertArrayEquals("200 OK\r\n".toByteArray(), r2.data)
        assertEquals(1016L, r2.expectedRemoteSeq)
        assertTrue(r2.sendAck)
        assertFalse(r2.sendDupAck)

        assertEquals(1016L, state.expectedRemoteSeq)
        assertEquals(0, state.oooSegmentCount)
        assertEquals(0, state.oooByteCount)
    }

    @Test
    fun outOfOrderThreeSegmentReassembly() {
        val state = TcpStreamState(initialRemoteSeq = 2000L)

        // Segment 3 arrives first
        val r3 = state.onDataReceived(2010L, "CCCCC".toByteArray())
        assertEquals(0, r3.data.size)
        assertEquals(2000L, r3.expectedRemoteSeq)
        assertTrue(r3.sendAck)
        assertTrue(r3.sendDupAck)
        assertEquals(1, state.oooSegmentCount)
        assertEquals(5, state.oooByteCount)

        // Segment 2 arrives second
        val r2 = state.onDataReceived(2005L, "BBBBB".toByteArray())
        assertEquals(0, r2.data.size)
        assertEquals(2000L, r2.expectedRemoteSeq)
        assertTrue(r2.sendAck)
        assertTrue(r2.sendDupAck)
        assertEquals(2, state.oooSegmentCount)
        assertEquals(10, state.oooByteCount)

        // Segment 1 fills the gap -> drains 1 + 2 + 3 contiguously
        val r1 = state.onDataReceived(2000L, "AAAAA".toByteArray())
        assertArrayEquals("AAAAABBBBBCCCCC".toByteArray(), r1.data)
        assertEquals(2015L, r1.expectedRemoteSeq)
        assertTrue(r1.sendAck)
        assertFalse(r1.sendDupAck)
        assertEquals(2015L, state.expectedRemoteSeq)
        assertEquals(0, state.oooSegmentCount)
        assertEquals(0, state.oooByteCount)
    }

    @Test
    fun overlappingAndDuplicateSegmentsTrimCleanly() {
        val state = TcpStreamState(initialRemoteSeq = 5000L)

        // Deliver initial [5000, 5005)
        val first = state.onDataReceived(5000L, "01234".toByteArray())
        assertArrayEquals("01234".toByteArray(), first.data)
        assertEquals(5005L, first.expectedRemoteSeq)

        // Exact duplicate [5000, 5005) -> ignore and request dup-ACK
        val dup = state.onDataReceived(5000L, "01234".toByteArray())
        assertEquals(0, dup.data.size)
        assertEquals(5005L, dup.expectedRemoteSeq)
        assertTrue(dup.sendAck)
        assertTrue(dup.sendDupAck)

        // Old segment partially overlapping past expectedRemoteSeq: [5002, 5008) -> delivers only "567"
        val partialOld = state.onDataReceived(5002L, "234567".toByteArray())
        assertArrayEquals("567".toByteArray(), partialOld.data)
        assertEquals(5008L, partialOld.expectedRemoteSeq)
        assertTrue(partialOld.sendAck)
        assertFalse(partialOld.sendDupAck)

        // Buffer future segments that overlap each other:
        // [5012, 5015) = "CDE", then larger replacement at same seq [5012, 5017) = "CDEFG",
        // plus subset [5014, 5016) = "EF"
        assertTrue(state.onDataReceived(5012L, "CDE".toByteArray()).sendDupAck)
        assertTrue(state.onDataReceived(5012L, "CDEFG".toByteArray()).sendDupAck)
        assertTrue(state.onDataReceived(5014L, "EF".toByteArray()).sendDupAck)
        assertEquals(2, state.oooSegmentCount)
        assertEquals(7, state.oooByteCount)

        // Incoming segment [5008, 5014) = "89ABCD" overlaps into [5012, 5017) and [5014, 5016)
        val merged = state.onDataReceived(5008L, "89ABCD".toByteArray())
        assertArrayEquals("89ABCDEFG".toByteArray(), merged.data)
        assertEquals(5017L, merged.expectedRemoteSeq)
        assertTrue(merged.sendAck)
        assertFalse(merged.sendDupAck)
        assertEquals(0, state.oooSegmentCount)
        assertEquals(0, state.oooByteCount)
    }

    @Test
    fun sequenceWrapAroundNearUint32MaxForRxAndTx() {
        // RX OOO reassembly crossing 0xFFFFFFFF -> 0x00000000
        val rxState = TcpStreamState(initialRemoteSeq = 0xFFFFFFFAL)

        // Segment 3 after wrap: [0x00000004, 0x00000008)
        val seg3 = rxState.onDataReceived(0x00000004L, "GHIJ".toByteArray())
        assertEquals(0, seg3.data.size)
        assertTrue(seg3.sendDupAck)

        // Segment 2 crossing wrap: [0xFFFFFFFE, 0x00000004)
        val seg2 = rxState.onDataReceived(0xFFFFFFFEL, "ABCDEF".toByteArray())
        assertEquals(0, seg2.data.size)
        assertTrue(seg2.sendDupAck)

        // Segment 1 filling gap: [0xFFFFFFFA, 0xFFFFFFFE)
        val seg1 = rxState.onDataReceived(0xFFFFFFFAL, "WXYZ".toByteArray())
        assertArrayEquals("WXYZABCDEFGHIJ".toByteArray(), seg1.data)
        assertEquals(0x00000008L, seg1.expectedRemoteSeq)
        assertFalse(seg1.sendDupAck)
        assertEquals(0, rxState.oooSegmentCount)

        // Duplicate old segment from before wrap should be ignored with dup-ACK
        val oldDup = rxState.onDataReceived(0xFFFFFFFEL, "ABCDEF".toByteArray())
        assertEquals(0, oldDup.data.size)
        assertEquals(0x00000008L, oldDup.expectedRemoteSeq)
        assertTrue(oldDup.sendDupAck)

        // Partial overlap starting before 0xFFFFFFFF and crossing 0x00000000 past expectedRemoteSeq
        val wrapOverlapState = TcpStreamState(initialRemoteSeq = 0x00000002L)
        val overlapAcrossWrap = wrapOverlapState.onDataReceived(0xFFFFFFFEL, "01234567".toByteArray())
        assertArrayEquals("4567".toByteArray(), overlapAcrossWrap.data)
        assertEquals(0x00000006L, overlapAcrossWrap.expectedRemoteSeq)
        assertFalse(overlapAcrossWrap.sendDupAck)

        // TX ACK trimming crossing 0xFFFFFFFF -> 0x00000000
        val txState = TcpStreamState()
        assertTrue(txState.onSegmentSent(0xFFFFFFFCL, "0123456789".toByteArray(), nowMs = 100L))

        // Old ACK before segment start -> ignored
        assertEquals(0, txState.onAckReceived(0xFFFFFFFAL))
        assertEquals(1, txState.txQueueSize)

        // Partial ACK at 0x00000002 -> acknowledges first 6 bytes ("012345"), leaves "6789" at 0x00000002
        assertEquals(6, txState.onAckReceived(0x00000002L))
        val remaining = txState.txQueueSnapshot()
        assertEquals(1, remaining.size)
        assertEquals(0x00000002L, remaining[0].seq)
        assertArrayEquals("6789".toByteArray(), remaining[0].payload)

        // Full ACK at 0x00000006 -> drains queue
        assertEquals(4, txState.onAckReceived(0x00000006L))
        assertEquals(0, txState.txQueueSize)
        assertFalse(txState.hasPendingTx())
    }

    @Test
    fun txAckTrimmingFullPartialAndQueueCap() {
        val state = TcpStreamState()

        assertFalse(state.onSegmentSent(100L, ByteArray(0), nowMs = 0L))
        assertTrue(state.onSegmentSent(100L, "0123456789".toByteArray(), nowMs = 0L))
        assertTrue(state.onSegmentSent(110L, "ABCDEFGHIJ".toByteArray(), nowMs = 10L))
        assertTrue(state.onSegmentSent(120L, "abcdefghij".toByteArray(), nowMs = 20L))
        assertEquals(3, state.txQueueSize)
        assertTrue(state.hasPendingTx())

        // Stale / exact start ACK does nothing
        assertEquals(0, state.onAckReceived(95L))
        assertEquals(0, state.onAckReceived(100L))
        assertEquals(3, state.txQueueSize)

        // Partial ACK removes first segment completely and trims second segment
        assertEquals(14, state.onAckReceived(114L, nowMs = 50L))
        val snap = state.txQueueSnapshot()
        assertEquals(2, snap.size)
        assertEquals(114L, snap[0].seq)
        assertArrayEquals("EFGHIJ".toByteArray(), snap[0].payload)
        assertEquals(50L, snap[0].sentAtMs)
        assertEquals(0, snap[0].retryCount)
        assertEquals(120L, snap[1].seq)
        assertArrayEquals("abcdefghij".toByteArray(), snap[1].payload)

        // Duplicate ACK does nothing
        assertEquals(0, state.onAckReceived(114L))
        assertEquals(2, state.txQueueSize)

        // Cumulative ACK clears all remaining segments
        assertEquals(16, state.onAckReceived(130L))
        assertEquals(0, state.txQueueSize)
        assertFalse(state.hasPendingTx())

        // Verify TX queue cap (64 segments)
        for (i in 0 until TcpStreamState.DEFAULT_MAX_TX_QUEUE_SEGMENTS) {
            assertTrue(state.onSegmentSent(1000L + i * 10L, "0123456789".toByteArray(), nowMs = i.toLong()))
        }
        assertFalse(state.onSegmentSent(2000L, "overflow".toByteArray(), nowMs = 100L))
        assertEquals(TcpStreamState.DEFAULT_MAX_TX_QUEUE_SEGMENTS, state.txQueueSize)
    }

    @Test
    fun rtoExponentialBackoffAndMaxRetryFailureDetection() {
        val state = TcpStreamState()
        val payload = "REGISTER sip:ims.example SIP/2.0\r\n\r\n".toByteArray()
        assertTrue(state.onSegmentSent(500L, payload, nowMs = 1000L))

        val expectedDelays = longArrayOf(400L, 800L, 1600L, 3200L, 5000L)
        var currentNow = 1000L

        for (retry in 1..5) {
            val delay = expectedDelays[retry - 1]
            // 1ms before RTO: not due yet
            val before = state.collectDueRetransmissions(currentNow + delay - 1L)
            assertTrue(before.segments.isEmpty())
            assertFalse(before.exceededMaxRetries)

            // Exact RTO boundary: due for retransmission
            currentNow += delay
            val due = state.collectDueRetransmissions(currentNow)
            assertFalse(due.exceededMaxRetries)
            assertEquals(1, due.segments.size)
            assertEquals(500L, due.segments[0].seq)
            assertArrayEquals(payload, due.segments[0].payload)
            assertEquals(retry, due.segments[0].retryCount)
            assertEquals(currentNow, due.segments[0].sentAtMs)
        }

        // Still within the 5th retransmission's 5000ms window -> not exceeded yet
        val beforeFail = state.collectDueRetransmissions(currentNow + 4999L)
        assertTrue(beforeFail.segments.isEmpty())
        assertFalse(beforeFail.exceededMaxRetries)

        // After 5th retransmission also times out -> exceeds maxRetries (5)
        val failed = state.collectDueRetransmissions(currentNow + 5000L)
        assertTrue(failed.exceededMaxRetries)
        assertTrue(failed.segments.isEmpty())
    }

    @Test
    fun partialAckResetsRetryBackoff() {
        val state = TcpStreamState()
        assertTrue(state.onSegmentSent(1000L, "0123456789".toByteArray(), nowMs = 0L))

        // Trigger two retries (retryCount -> 2)
        assertEquals(1, state.collectDueRetransmissions(400L).segments.size)
        assertEquals(1, state.collectDueRetransmissions(1200L).segments.size)
        assertEquals(2, state.txQueueSnapshot()[0].retryCount)

        // Partial ACK proves progress -> retryCount resets to 0 and RTO returns to 400ms
        assertEquals(4, state.onAckReceived(1004L, nowMs = 1500L))
        assertEquals(0, state.txQueueSnapshot()[0].retryCount)

        assertTrue(state.collectDueRetransmissions(1899L).segments.isEmpty())
        val due = state.collectDueRetransmissions(1900L)
        assertFalse(due.exceededMaxRetries)
        assertEquals(1, due.segments.size)
        assertEquals(1004L, due.segments[0].seq)
        assertArrayEquals("456789".toByteArray(), due.segments[0].payload)
        assertEquals(1, due.segments[0].retryCount)
    }

    @Test
    fun oooBufferEnforcesSegmentAndByteBounds() {
        // Test max 16 buffered segments cap
        val segState = TcpStreamState(initialRemoteSeq = 1000L)
        val chunk100 = ByteArray(100) { 0x41 }
        for (i in 1..20) {
            val res = segState.onDataReceived(1000L + i * 200L, chunk100)
            assertEquals(0, res.data.size)
            assertTrue(res.sendAck)
            assertTrue(res.sendDupAck)
        }
        assertEquals(TcpStreamState.DEFAULT_MAX_OOO_SEGMENTS, segState.oooSegmentCount)
        assertEquals(16 * 100, segState.oooByteCount)

        // Test max 64KB total bytes cap
        val byteState = TcpStreamState(initialRemoteSeq = 1000L)
        val chunk10k = ByteArray(10 * 1024) { 0x42 }
        for (i in 1..8) {
            val res = byteState.onDataReceived(1000L + i * 12_000L, chunk10k)
            assertEquals(0, res.data.size)
            assertTrue(res.sendDupAck)
        }
        // Only 6 * 10KB = 60KB fit under 64KB
        assertEquals(6, byteState.oooSegmentCount)
        assertEquals(60 * 1024, byteState.oooByteCount)

        // A 4KB future segment still fits exactly up to 64KB
        val chunk4k = ByteArray(4 * 1024) { 0x43 }
        assertTrue(byteState.onDataReceived(200_000L, chunk4k).sendDupAck)
        assertEquals(7, byteState.oooSegmentCount)
        assertEquals(64 * 1024, byteState.oooByteCount)

        // Even 1 extra byte beyond 64KB is rejected while still signaling dup-ACK
        assertTrue(byteState.onDataReceived(250_000L, byteArrayOf(0x44)).sendDupAck)
        assertEquals(7, byteState.oooSegmentCount)
        assertEquals(64 * 1024, byteState.oooByteCount)
    }

    @Test
    fun reorderedFinWaitsForMissingGapBeforeClosing() {
        val state = TcpStreamState(initialRemoteSeq = 3000L)

        // Segment 2 with FIN arrives before Segment 1
        val seg2 = state.onDataReceived(3005L, "BYE".toByteArray(), fin = true)
        assertEquals(0, seg2.data.size)
        assertEquals(3000L, seg2.expectedRemoteSeq)
        assertTrue(seg2.sendDupAck)
        assertFalse(seg2.finConsumed)

        // Segment 1 arrives -> delivers "HELLOBYE" and consumes FIN (+1 seq)
        val seg1 = state.onDataReceived(3000L, "HELLO".toByteArray(), fin = false)
        assertArrayEquals("HELLOBYE".toByteArray(), seg1.data)
        assertEquals(3009L, seg1.expectedRemoteSeq)
        assertTrue(seg1.sendAck)
        assertFalse(seg1.sendDupAck)
        assertTrue(seg1.finConsumed)
    }
}
