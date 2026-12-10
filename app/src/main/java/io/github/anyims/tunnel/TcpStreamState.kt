package io.github.anyims.tunnel

import java.io.ByteArrayOutputStream

/**
 * Pure-JVM reliable TCP byte-stream state machine for a single [EspTunnel.TcpConn].
 *
 * Manages:
 * - Bounded TX retransmission queue with wrap-around safe 32-bit ACK trimming
 * - Exponential-backoff RTO retransmission scheduling and max-retry failure detection
 * - Bounded RX out-of-order reassembly buffer with overlap trimming and wrap-around safety
 */
class TcpStreamState(
    initialRemoteSeq: Long = 0L,
    private val maxTxQueueSegments: Int = DEFAULT_MAX_TX_QUEUE_SEGMENTS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val maxOooSegments: Int = DEFAULT_MAX_OOO_SEGMENTS,
    private val maxOooBytes: Int = DEFAULT_MAX_OOO_BYTES
) {

    init {
        require(maxTxQueueSegments > 0) { "maxTxQueueSegments must be > 0" }
        require(maxRetries >= 0) { "maxRetries must be >= 0" }
        require(maxOooSegments > 0) { "maxOooSegments must be > 0" }
        require(maxOooBytes > 0) { "maxOooBytes must be > 0" }
    }

    data class TxSegment(
        val seq: Long,
        val payload: ByteArray,
        val sentAtMs: Long,
        val retryCount: Int = 0
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TxSegment) return false
            return seq == other.seq &&
                payload.contentEquals(other.payload) &&
                sentAtMs == other.sentAtMs &&
                retryCount == other.retryCount
        }

        override fun hashCode(): Int {
            var result = seq.hashCode()
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + sentAtMs.hashCode()
            result = 31 * result + retryCount
            return result
        }
    }

    data class RetransmissionResult(
        val segments: List<TxSegment>,
        val exceededMaxRetries: Boolean
    )

    data class RxResult(
        val data: ByteArray,
        val expectedRemoteSeq: Long,
        val sendAck: Boolean,
        val sendDupAck: Boolean,
        val finConsumed: Boolean = false
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RxResult) return false
            return data.contentEquals(other.data) &&
                expectedRemoteSeq == other.expectedRemoteSeq &&
                sendAck == other.sendAck &&
                sendDupAck == other.sendDupAck &&
                finConsumed == other.finConsumed
        }

        override fun hashCode(): Int {
            var result = data.contentHashCode()
            result = 31 * result + expectedRemoteSeq.hashCode()
            result = 31 * result + sendAck.hashCode()
            result = 31 * result + sendDupAck.hashCode()
            result = 31 * result + finConsumed.hashCode()
            return result
        }
    }

    companion object {
        const val SEQ_MASK: Long = 0xFFFFFFFFL
        const val DEFAULT_MAX_TX_QUEUE_SEGMENTS: Int = 64
        const val DEFAULT_MAX_RETRIES: Int = 5
        const val DEFAULT_MAX_OOO_SEGMENTS: Int = 16
        const val DEFAULT_MAX_OOO_BYTES: Int = 64 * 1024

        private val RTO_BACKOFF_MS: LongArray = longArrayOf(400L, 800L, 1600L, 3200L, 5000L)

        /**
         * Wrap-around safe modular 32-bit sequence comparison.
         * Returns > 0 if [a] is ahead of [b], < 0 if [a] is behind [b], and 0 if equal.
         */
        fun seqDiff(a: Long, b: Long): Int = (a - b).toInt()

        fun seqAdd(seq: Long, delta: Int): Long = (seq + delta.toLong()) and SEQ_MASK

        fun rtoMs(retryCount: Int): Long {
            val index = retryCount.coerceIn(0, RTO_BACKOFF_MS.lastIndex)
            return RTO_BACKOFF_MS[index]
        }
    }

    private val lock = Any()
    private val txQueue = ArrayList<TxSegment>()
    @Volatile private var hasPendingTxFlag: Boolean = false

    @Volatile private var expectedRemoteSeqValue: Long = initialRemoteSeq and SEQ_MASK
    private val oooSegments = LinkedHashMap<Long, ByteArray>()
    private var oooBufferedBytes: Int = 0
    private var pendingFinSeq: Long? = null

    val expectedRemoteSeq: Long
        get() = expectedRemoteSeqValue

    val txQueueSize: Int
        get() = synchronized(lock) { txQueue.size }

    val oooSegmentCount: Int
        get() = synchronized(lock) { oooSegments.size }

    val oooByteCount: Int
        get() = synchronized(lock) { oooBufferedBytes }

    fun hasPendingTx(): Boolean = hasPendingTxFlag

    fun txQueueSnapshot(): List<TxSegment> = synchronized(lock) {
        txQueue.map { it.copy(payload = it.payload.copyOf()) }
    }

    fun reset(initialRemoteSeq: Long) {
        synchronized(lock) {
            txQueue.clear()
            hasPendingTxFlag = false
            expectedRemoteSeqValue = initialRemoteSeq and SEQ_MASK
            oooSegments.clear()
            oooBufferedBytes = 0
            pendingFinSeq = null
        }
    }

    fun clear() {
        synchronized(lock) {
            txQueue.clear()
            hasPendingTxFlag = false
            oooSegments.clear()
            oooBufferedBytes = 0
            pendingFinSeq = null
        }
    }

    /**
     * Records a transmitted TCP data segment for potential RTO retransmission.
     * Returns true if tracked, or false if [payload] is empty or the TX queue cap is reached.
     */
    fun onSegmentSent(seq: Long, payload: ByteArray, nowMs: Long): Boolean {
        if (payload.isEmpty()) return false
        synchronized(lock) {
            if (txQueue.size >= maxTxQueueSegments) return false
            txQueue.add(
                TxSegment(
                    seq = seq and SEQ_MASK,
                    payload = payload.copyOf(),
                    sentAtMs = nowMs,
                    retryCount = 0
                )
            )
            hasPendingTxFlag = true
            return true
        }
    }

    /**
     * Processes a cumulative ACK number [peerAck] from the peer.
     * Removes fully acknowledged segments and trims partially acknowledged segments.
     * Returns the total number of newly acknowledged bytes removed from the TX queue.
     */
    fun onAckReceived(peerAck: Long, nowMs: Long? = null): Int {
        val ack = peerAck and SEQ_MASK
        synchronized(lock) {
            if (txQueue.isEmpty()) return 0
            var totalAckedBytes = 0
            val it = txQueue.listIterator()
            while (it.hasNext()) {
                val seg = it.next()
                val ackedBytes = seqDiff(ack, seg.seq)
                if (ackedBytes <= 0) {
                    continue
                }
                if (ackedBytes >= seg.payload.size) {
                    totalAckedBytes += seg.payload.size
                    it.remove()
                } else {
                    totalAckedBytes += ackedBytes
                    val remaining = seg.payload.copyOfRange(ackedBytes, seg.payload.size)
                    it.set(
                        TxSegment(
                            seq = seqAdd(seg.seq, ackedBytes),
                            payload = remaining,
                            sentAtMs = nowMs ?: seg.sentAtMs,
                            retryCount = 0
                        )
                    )
                }
            }
            hasPendingTxFlag = txQueue.isNotEmpty()
            return totalAckedBytes
        }
    }

    /**
     * Collects all unacknowledged TX segments whose RTO has expired at [nowMs].
     * Increments [TxSegment.retryCount] and updates [TxSegment.sentAtMs] for each due segment.
     * Reports [RetransmissionResult.exceededMaxRetries] = true if any due segment has already
     * exhausted [maxRetries].
     */
    fun collectDueRetransmissions(nowMs: Long): RetransmissionResult {
        synchronized(lock) {
            if (txQueue.isEmpty()) {
                return RetransmissionResult(emptyList(), exceededMaxRetries = false)
            }
            for (seg in txQueue) {
                val elapsed = nowMs - seg.sentAtMs
                if (elapsed >= rtoMs(seg.retryCount) && seg.retryCount >= maxRetries) {
                    return RetransmissionResult(emptyList(), exceededMaxRetries = true)
                }
            }
            val due = ArrayList<TxSegment>()
            for (i in txQueue.indices) {
                val seg = txQueue[i]
                val elapsed = nowMs - seg.sentAtMs
                if (elapsed >= rtoMs(seg.retryCount)) {
                    val updated = seg.copy(
                        sentAtMs = nowMs,
                        retryCount = seg.retryCount + 1
                    )
                    txQueue[i] = updated
                    due.add(updated.copy(payload = updated.payload.copyOf()))
                }
            }
            return RetransmissionResult(due, exceededMaxRetries = false)
        }
    }

    /**
     * Processes an incoming TCP segment starting at [peerSeq] with optional [fin] flag.
     *
     * - If in-order or partially overlapping past [expectedRemoteSeq], returns all newly contiguous
     *   bytes (including drained out-of-order segments) and advances [expectedRemoteSeq].
     * - If ahead of [expectedRemoteSeq], stores in the bounded OOO buffer and sets [RxResult.sendDupAck] = true.
     * - If completely duplicate/old, ignores the payload and sets [RxResult.sendDupAck] = true.
     */
    fun onDataReceived(peerSeq: Long, payload: ByteArray, fin: Boolean = false): RxResult {
        val seq = peerSeq and SEQ_MASK
        synchronized(lock) {
            if (payload.isEmpty() && !fin) {
                return RxResult(
                    data = ByteArray(0),
                    expectedRemoteSeq = expectedRemoteSeqValue,
                    sendAck = false,
                    sendDupAck = false,
                    finConsumed = false
                )
            }

            var expected = expectedRemoteSeqValue
            val diff = seqDiff(seq, expected)

            if (payload.isEmpty()) {
                return when {
                    diff == 0 -> {
                        expected = seqAdd(expected, 1)
                        expectedRemoteSeqValue = expected
                        pendingFinSeq = null
                        RxResult(
                            data = ByteArray(0),
                            expectedRemoteSeq = expected,
                            sendAck = true,
                            sendDupAck = false,
                            finConsumed = true
                        )
                    }
                    diff > 0 -> {
                        recordPendingFinLocked(seq)
                        RxResult(
                            data = ByteArray(0),
                            expectedRemoteSeq = expected,
                            sendAck = true,
                            sendDupAck = true,
                            finConsumed = false
                        )
                    }
                    else -> {
                        RxResult(
                            data = ByteArray(0),
                            expectedRemoteSeq = expected,
                            sendAck = true,
                            sendDupAck = true,
                            finConsumed = false
                        )
                    }
                }
            }

            if (diff > 0) {
                val buffered = bufferOooSegmentLocked(seq, payload)
                if (fin && buffered) {
                    recordPendingFinLocked(seqAdd(seq, payload.size))
                }
                return RxResult(
                    data = ByteArray(0),
                    expectedRemoteSeq = expected,
                    sendAck = true,
                    sendDupAck = true,
                    finConsumed = false
                )
            }

            val overlap = -diff.toLong()
            if (overlap >= payload.size.toLong()) {
                if (fin) {
                    val finSeq = seqAdd(seq, payload.size)
                    if (seqDiff(finSeq, expected) == 0) {
                        expected = seqAdd(expected, 1)
                        expectedRemoteSeqValue = expected
                        pendingFinSeq = null
                        return RxResult(
                            data = ByteArray(0),
                            expectedRemoteSeq = expected,
                            sendAck = true,
                            sendDupAck = false,
                            finConsumed = true
                        )
                    }
                }
                return RxResult(
                    data = ByteArray(0),
                    expectedRemoteSeq = expected,
                    sendAck = true,
                    sendDupAck = true,
                    finConsumed = false
                )
            }

            val firstChunk = if (overlap == 0L) {
                payload.copyOf()
            } else {
                payload.copyOfRange(overlap.toInt(), payload.size)
            }
            expected = seqAdd(expected, firstChunk.size)

            if (fin) {
                recordPendingFinLocked(seqAdd(seq, payload.size))
            }

            var outStream: ByteArrayOutputStream? = null
            while (oooSegments.isNotEmpty()) {
                var bestKey: Long? = null
                var bestDiff = 0
                for (entrySeq in oooSegments.keys) {
                    val d = seqDiff(entrySeq, expected)
                    if (d <= 0 && (bestKey == null || d < bestDiff)) {
                        bestKey = entrySeq
                        bestDiff = d
                    }
                }
                val chosenKey = bestKey ?: break
                val bufferedPayload = oooSegments.remove(chosenKey) ?: break
                oooBufferedBytes -= bufferedPayload.size

                val segOverlap = -bestDiff.toLong()
                if (segOverlap < bufferedPayload.size.toLong()) {
                    if (outStream == null) {
                        outStream = ByteArrayOutputStream(firstChunk.size + bufferedPayload.size)
                        outStream.write(firstChunk)
                    }
                    val startOffset = segOverlap.toInt()
                    val len = bufferedPayload.size - startOffset
                    outStream.write(bufferedPayload, startOffset, len)
                    expected = seqAdd(expected, len)
                }
            }

            var finConsumed = false
            val finTarget = pendingFinSeq
            if (finTarget != null && seqDiff(finTarget, expected) <= 0) {
                if (seqDiff(finTarget, expected) == 0) {
                    expected = seqAdd(expected, 1)
                }
                pendingFinSeq = null
                finConsumed = true
            }

            expectedRemoteSeqValue = expected
            val delivered = outStream?.toByteArray() ?: firstChunk
            return RxResult(
                data = delivered,
                expectedRemoteSeq = expected,
                sendAck = true,
                sendDupAck = false,
                finConsumed = finConsumed
            )
        }
    }

    private fun recordPendingFinLocked(finSeq: Long) {
        val current = pendingFinSeq
        if (current == null || seqDiff(finSeq, current) < 0) {
            pendingFinSeq = finSeq
        }
    }

    private fun bufferOooSegmentLocked(seq: Long, payload: ByteArray): Boolean {
        val existing = oooSegments[seq]
        if (existing != null) {
            if (payload.size <= existing.size) {
                return true
            }
            val delta = payload.size - existing.size
            if (oooBufferedBytes + delta > maxOooBytes) {
                return false
            }
            oooSegments[seq] = payload.copyOf()
            oooBufferedBytes += delta
            return true
        }
        if (oooSegments.size >= maxOooSegments) {
            return false
        }
        if (oooBufferedBytes + payload.size > maxOooBytes) {
            return false
        }
        oooSegments[seq] = payload.copyOf()
        oooBufferedBytes += payload.size
        return true
    }
}
