package io.github.anyims.tunnel

/**
 * Pure-JVM thread-safe liveness tracker for client-initiated IKEv2 active DPD probes
 * and RFC 7296 CREATE_CHILD_SA temporary-failure notification builder.
 */
class IkeTunnelLiveness(
    private val dpdTimeoutMs: Long = DEFAULT_DPD_TIMEOUT_MS,
    private val maxConsecutiveMisses: Int = DEFAULT_MAX_CONSECUTIVE_MISSES
) {

    init {
        require(dpdTimeoutMs > 0L) { "dpdTimeoutMs must be > 0" }
        require(maxConsecutiveMisses > 0) { "maxConsecutiveMisses must be > 0" }
    }

    enum class DpdAction {
        SEND_PROBE,
        WAIT_PENDING,
        DECLARE_DEAD
    }

    companion object {
        const val DEFAULT_DPD_TIMEOUT_MS: Long = 12_000L
        const val DEFAULT_MAX_CONSECUTIVE_MISSES: Int = 2
        const val NOTIFY_TEMPORARY_FAILURE: Int = 43

        /**
         * Builds the 4-byte RFC 7296 Notify payload body (Protocol ID=0, SPI Size=0,
         * Notify Message Type=43 TEMPORARY_FAILURE) used to politely defer peer-initiated
         * CREATE_CHILD_SA rekeys without tearing down an active VoWiFi call.
         */
        fun buildCreateChildSaTempFailNotify(): ByteArray =
            byteArrayOf(0, 0, 0, NOTIFY_TEMPORARY_FAILURE.toByte())
    }

    private val lock = Any()
    private var pendingMsgIdValue: Int? = null
    private var sentAtMsValue: Long = 0L
    private var consecutiveMissesValue: Int = 0

    val pendingMsgId: Int?
        get() = synchronized(lock) { pendingMsgIdValue }

    val sentAtMs: Long
        get() = synchronized(lock) { sentAtMsValue }

    val consecutiveMisses: Int
        get() = synchronized(lock) { consecutiveMissesValue }

    fun evaluateBeforeSend(nowMs: Long): DpdAction = synchronized(lock) {
        if (pendingMsgIdValue != null) {
            val elapsed = nowMs - sentAtMsValue
            if (elapsed < 0L) {
                sentAtMsValue = nowMs
                return@synchronized DpdAction.WAIT_PENDING
            }
            if (elapsed < dpdTimeoutMs) {
                return@synchronized DpdAction.WAIT_PENDING
            }
            pendingMsgIdValue = null
            consecutiveMissesValue++
        }
        if (consecutiveMissesValue >= maxConsecutiveMisses) {
            DpdAction.DECLARE_DEAD
        } else {
            DpdAction.SEND_PROBE
        }
    }

    fun onProbeSent(msgId: Int, nowMs: Long) {
        synchronized(lock) {
            pendingMsgIdValue = msgId
            sentAtMsValue = nowMs
        }
    }

    fun onReplyReceived(msgId: Int): Boolean = synchronized(lock) {
        if (pendingMsgIdValue != null && pendingMsgIdValue == msgId) {
            pendingMsgIdValue = null
            consecutiveMissesValue = 0
            true
        } else {
            false
        }
    }

    fun reset() {
        synchronized(lock) {
            pendingMsgIdValue = null
            sentAtMsValue = 0L
            consecutiveMissesValue = 0
        }
    }
}
