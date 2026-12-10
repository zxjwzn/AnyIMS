package io.github.anyims.ims

import android.telephony.ims.stub.ImsSmsImplBase
import io.github.anyims.engine.SmsTransportBridge
import io.github.anyims.sip.SipMessageCodec
import io.github.anyims.sms.Sms3gppCodec
import io.github.anyims.sms.SmsPduBuilder
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM thread-safe coordinator for MO SMS `RP-ACK` pacing/serialization and
 * 202-Accepted vs fast-RP-ACK race handling.
 *
 * Guarantees that multi-part MO SMS segments wait on a per-segment [CountDownLatch] until the
 * previous segment's `RP-ACK`/`RP-ERROR`, 30s timeout, or teardown completes — without ever
 * holding internal locks across blocking waits or framework callbacks.
 */
class MoSmsSerializationGate(
    private val earlyReportTtlMs: Long = 30_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    data class EarlyMoReport(
        val ok: Boolean,
        val rpCause: Int,
        val timestampMs: Long
    )

    class PendingMoSms(
        val rpMr: Int,
        val token: Int,
        val messageRef: Int,
        val completionLatch: CountDownLatch = CountDownLatch(1),
        @Volatile var timeoutFuture: ScheduledFuture<*>? = null
    ) {
        fun signalCompleted() {
            completionLatch.countDown()
        }
    }

    sealed class RegisterResult {
        data class CompletedEarly(val report: EarlyMoReport) : RegisterResult()
        data class AwaitingReport(val pending: PendingMoSms) : RegisterResult()
        object Rejected : RegisterResult()
    }

    private val lock = Any()
    private val pendingMoByRpMr = HashMap<Int, PendingMoSms>()
    private val earlyMoReports = HashMap<Int, EarlyMoReport>()

    /**
     * Atomically verifies [isStillValid], consumes any early RP report for [rpMr], or registers
     * a new [PendingMoSms] whose [PendingMoSms.completionLatch] will be released on completion.
     */
    fun registerAfterSipAccepted(
        rpMr: Int,
        token: Int,
        messageRef: Int,
        isStillValid: () -> Boolean = { true },
        scheduleTimeout: (PendingMoSms) -> ScheduledFuture<*>? = { null }
    ): RegisterResult {
        val replaced: PendingMoSms?
        val result: RegisterResult
        synchronized(lock) {
            pruneExpiredEarlyReportsLocked(clockMs())
            if (!isStillValid()) {
                return RegisterResult.Rejected
            }
            val early = earlyMoReports.remove(rpMr)
            if (early != null) {
                return RegisterResult.CompletedEarly(early)
            }
            replaced = pendingMoByRpMr.remove(rpMr)
            val entry = PendingMoSms(rpMr = rpMr, token = token, messageRef = messageRef)
            entry.timeoutFuture = scheduleTimeout(entry)
            pendingMoByRpMr[rpMr] = entry
            result = RegisterResult.AwaitingReport(entry)
        }
        if (replaced != null) {
            replaced.timeoutFuture?.cancel(false)
            replaced.signalCompleted()
        }
        return result
    }

    /**
     * Records an incoming `RP-ACK` or `RP-ERROR`. Returns the matched [PendingMoSms] (whose
     * caller must invoke [PendingMoSms.signalCompleted] after handling), or `null` if the
     * report arrived ahead of `SIP 202` and was buffered as an early report.
     */
    fun takePendingOrBufferEarly(rpMr: Int, ok: Boolean, rpCause: Int): PendingMoSms? {
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredEarlyReportsLocked(now)
            val found = pendingMoByRpMr.remove(rpMr)
            if (found == null) {
                earlyMoReports[rpMr] = EarlyMoReport(ok, rpCause, now)
                return null
            }
            return found
        }
    }

    /**
     * Removes [entry] only if it is still the active pending entry for its 8-bit `rpMr`.
     */
    fun removeIfStillPending(entry: PendingMoSms): Boolean {
        synchronized(lock) {
            if (pendingMoByRpMr[entry.rpMr] === entry) {
                pendingMoByRpMr.remove(entry.rpMr)
                return true
            }
            return false
        }
    }

    /**
     * Drains all pending MO SMS entries and clears buffered early reports.
     */
    fun drainAllPending(): List<PendingMoSms> {
        synchronized(lock) {
            val all = pendingMoByRpMr.values.toList()
            pendingMoByRpMr.clear()
            earlyMoReports.clear()
            return all
        }
    }

    fun pendingCount(): Int = synchronized(lock) { pendingMoByRpMr.size }

    private fun pruneExpiredEarlyReportsLocked(nowMs: Long) {
        val it = earlyMoReports.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.timestampMs > earlyReportTtlMs) {
                it.remove()
            }
        }
    }
}

/**
 * Pure-JVM thread-safe token map with bounded TTL pruning so unacknowledged MT SMS /
 * SMS-STATUS-REPORT entries cannot leak indefinitely if the framework never calls back.
 */
class PendingMtTokenStore<T>(
    private val ttlMs: Long = 60_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry<T>(
        val value: T,
        val createdAtMs: Long
    )

    private val entries = ConcurrentHashMap<Int, Entry<T>>()

    fun put(token: Int, value: T, nowMs: Long = clockMs()) {
        pruneExpired(nowMs)
        entries[token] = Entry(value, nowMs)
    }

    fun remove(token: Int, nowMs: Long = clockMs()): T? {
        pruneExpired(nowMs)
        return entries.remove(token)?.value
    }

    fun pruneExpired(nowMs: Long = clockMs()): Int {
        var removed = 0
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.createdAtMs > ttlMs) {
                it.remove()
                removed++
            }
        }
        return removed
    }

    fun contains(token: Int): Boolean = entries.containsKey(token)

    fun size(): Int = entries.size

    fun clear() {
        entries.clear()
    }
}

/**
 * Native Android ImsSmsImplBase bridging Android's ImsSmsDispatcher / GsmInboundSmsHandler
 * directly to AnyIMS's 3GPP TS 24.011 IMS SIP MESSAGE transport (and PoC 1 loopback mode).
 *
 * Concurrency guarantees:
 * - Blocking SIP MESSAGE exchanges never run on the Binder/IMS executor or EspTunnel RX thread.
 * - MO SMS segments are strictly serialized through `smsIoExecutor` until `RP-ACK`/`RP-ERROR`
 *   arrives (avoiding carrier `RP-ERROR(41)` on multi-part SMS), while MT `RP-ACK`/`RP-ERROR`
 *   reports run on a separate `mtReportExecutor` so inbound ACKs are never starved behind MO waits.
 * - Eliminates the 202-Accepted vs fast-RP-ACK race via synchronized early-report buffering.
 * - Every pending MO SMS has a bounded 30s timeout and is immediately failed with retry on teardown.
 * - Pending MT SMS / SMS-STATUS-REPORT tokens expire after 60s to prevent unbounded memory leaks.
 */
class SoftImsSmsImpl(
    private val slotId: Int,
    executor: Executor
) : ImsSmsImplBase(executor) {

    companion object {
        private const val MO_RP_ACK_TIMEOUT_SEC = 30L
        private const val MO_SERIALIZATION_WAIT_SEC = 31L
        private const val MT_TOKEN_TTL_MS = 60_000L
    }

    private data class PendingMtSms(
        val rpMsgRef: Int,
        val incomingSipMsg: SipMessageCodec.SipMessage,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val incomingTokenCounter = AtomicInteger(100)
    private val stateLock = Any()

    private val moGate = MoSmsSerializationGate(earlyReportTtlMs = MO_RP_ACK_TIMEOUT_SEC * 1_000L)
    private val pendingMtByToken = PendingMtTokenStore<PendingMtSms>(ttlMs = MT_TOKEN_TTL_MS)

    private val smsIoExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-SmsIO-s$slotId").apply { isDaemon = true }
    }
    private val mtReportExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-SmsMtAck-s$slotId").apply { isDaemon = true }
    }
    private val timeoutScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AnyIMS-SmsTimer-s$slotId").apply { isDaemon = true }
    }

    @Volatile
    private var transportBridge: SmsTransportBridge? = null

    @Volatile
    var mockLoopbackMode: Boolean = false

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var lastMoSmsSummary: String = "(none)"
        private set

    @Volatile
    var lastMtAckSummary: String = "(none)"
        private set

    fun attachTransport(bridge: SmsTransportBridge?) {
        transportBridge = bridge
        if (bridge == null) {
            failAllPendingMo("IMS SMS transport detached")
            pendingMtByToken.clear()
        }
    }

    override fun getSmsFormat(): String = "3gpp"

    override fun onReady() {
        synchronized(stateLock) {
            isReady = true
        }
        AnyImsLog.i("Sms[s$slotId]", "onReady() called by Telephony ImsSmsDispatcher")
    }

    fun markUnavailable() {
        synchronized(stateLock) {
            isReady = false
        }
        transportBridge = null
        failAllPendingMo("ImsSmsImpl marked unavailable")
        pendingMtByToken.clear()
        smsIoExecutor.shutdownNow()
        mtReportExecutor.shutdownNow()
        timeoutScheduler.shutdownNow()
    }

    override fun sendSms(
        token: Int,
        messageRef: Int,
        format: String?,
        smsc: String?,
        isRetry: Boolean,
        pdu: ByteArray?
    ) {
        val hex = SmsPduBuilder.toHex(pdu)
        val summary = "token=$token msgRef=$messageRef format=$format smsc=$smsc retry=$isRetry pduLen=${pdu?.size ?: 0}"
        lastMoSmsSummary = summary
        AnyImsLog.i("Sms[s$slotId]", "<<< MO sendSms(): $summary pduHex=$hex")

        if (!isReady) {
            AnyImsLog.w("Sms[s$slotId]", "sendSms() while unavailable -> SEND_STATUS_ERROR_RETRY")
            safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
            return
        }

        if (pdu == null || pdu.isEmpty()) {
            AnyImsLog.w("Sms[s$slotId]", "sendSms() empty PDU -> SEND_STATUS_ERROR")
            safeSendMoError(token, messageRef, SEND_STATUS_ERROR, RESULT_NO_NETWORK_ERROR)
            return
        }

        if (mockLoopbackMode) {
            safeSendMoSuccess(token, messageRef)
            AnyImsLog.i("Sms[s$slotId]", ">>> Mock loopback: onSendSmsResultSuccess(token=$token, msgRef=$messageRef)")
            return
        }

        val bridge = transportBridge
        if (bridge == null) {
            AnyImsLog.w("Sms[s$slotId]", "sendSms() while SIP transport not registered -> SEND_STATUS_ERROR_RETRY")
            safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
            return
        }

        val tpduCopy = pdu.copyOf()
        val smscSafe = smsc.orEmpty()
        try {
            smsIoExecutor.execute {
                if (!isReady || transportBridge !== bridge) {
                    AnyImsLog.w("Sms[s$slotId]", "MO SMS skipped: transport detached while queued (token=$token)")
                    safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
                    return@execute
                }
                val res = try {
                    bridge.sendRawMoSms(smscSafe, tpduCopy)
                } catch (t: Throwable) {
                    AnyImsLog.e("Sms[s$slotId]", "MO SMS send threw", t)
                    safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
                    return@execute
                }

                if (!res.sipAccepted) {
                    AnyImsLog.w("Sms[s$slotId]", "MO SMS SIP failed (code=${res.sipStatusCode}): ${res.error}")
                    val status = if (res.sipStatusCode in 400..499 && res.sipStatusCode != 408) {
                        SEND_STATUS_ERROR
                    } else {
                        SEND_STATUS_ERROR_RETRY
                    }
                    safeSendMoError(token, messageRef, status, res.sipStatusCode)
                    return@execute
                }

                // SIP 202/200 accepted! Check if RP-ACK/RP-ERROR already raced ahead, else await report
                // before sending the next queued multi-part segment.
                when (
                    val reg = moGate.registerAfterSipAccepted(
                        rpMr = res.rpMr,
                        token = token,
                        messageRef = messageRef,
                        isStillValid = { isReady && transportBridge === bridge },
                        scheduleTimeout = { entry ->
                            try {
                                timeoutScheduler.schedule({
                                    if (moGate.removeIfStillPending(entry)) {
                                        try {
                                            AnyImsLog.w(
                                                "Sms[s$slotId]",
                                                "MO SMS RP-ACK timeout (RP-MR=${entry.rpMr}, token=${entry.token})"
                                            )
                                            safeSendMoError(
                                                entry.token,
                                                entry.messageRef,
                                                SEND_STATUS_ERROR_RETRY,
                                                RESULT_NO_NETWORK_ERROR
                                            )
                                        } finally {
                                            entry.signalCompleted()
                                        }
                                    }
                                }, MO_RP_ACK_TIMEOUT_SEC, TimeUnit.SECONDS)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    )
                ) {
                    is MoSmsSerializationGate.RegisterResult.Rejected -> {
                        AnyImsLog.w("Sms[s$slotId]", "MO SMS transport detached before RP-ACK wait (RP-MR=${res.rpMr})")
                        safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
                    }

                    is MoSmsSerializationGate.RegisterResult.CompletedEarly -> {
                        deliverMoRpOutcome(token, messageRef, res.rpMr, reg.report.ok, reg.report.rpCause)
                    }

                    is MoSmsSerializationGate.RegisterResult.AwaitingReport -> {
                        try {
                            val completed = reg.pending.completionLatch.await(
                                MO_SERIALIZATION_WAIT_SEC,
                                TimeUnit.SECONDS
                            )
                            if (!completed && moGate.removeIfStillPending(reg.pending)) {
                                reg.pending.timeoutFuture?.cancel(false)
                                AnyImsLog.w(
                                    "Sms[s$slotId]",
                                    "MO SMS serialization fallback timeout (${MO_SERIALIZATION_WAIT_SEC}s, RP-MR=${res.rpMr}, token=$token)"
                                )
                                safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
                                reg.pending.signalCompleted()
                            }
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            AnyImsLog.w("Sms[s$slotId]", "MO SMS enqueue rejected: ${t.message}")
            safeSendMoError(token, messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
        }
    }

    /**
     * Called by ImsSipClient when network sends RP-ACK or RP-ERROR for a previously submitted MO SMS.
     */
    fun onMoRpReport(rpMr: Int, ok: Boolean, rpCause: Int) {
        val pending = moGate.takePendingOrBufferEarly(rpMr, ok, rpCause) ?: return
        try {
            pending.timeoutFuture?.cancel(false)
            deliverMoRpOutcome(pending.token, pending.messageRef, rpMr, ok, rpCause)
        } finally {
            pending.signalCompleted()
        }
    }

    private fun deliverMoRpOutcome(token: Int, messageRef: Int, rpMr: Int, ok: Boolean, rpCause: Int) {
        if (ok) {
            AnyImsLog.i("Sms[s$slotId]", ">>> MO SMS confirmed via RP-ACK (RP-MR=$rpMr, token=$token)")
            safeSendMoSuccess(token, messageRef)
        } else {
            AnyImsLog.w("Sms[s$slotId]", ">>> MO SMS rejected via RP-ERROR (RP-MR=$rpMr, cause=$rpCause, token=$token)")
            val status = if (rpCause == 41 || rpCause == 42 || rpCause == 96) SEND_STATUS_ERROR_RETRY else SEND_STATUS_ERROR
            safeSendMoError(token, messageRef, status, rpCause)
        }
    }

    /**
     * Called by ImsSipClient when a real 3GPP MT SMS or SMS-STATUS-REPORT (RP-DATA) arrives via SIP MESSAGE.
     * Delivers the raw 3GPP PDU directly to Android's native SMS stack.
     */
    fun deliverIncomingMtSms(
        mt: Sms3gppCodec.DecodedRpPacket.MtRpData,
        incomingSipMsg: SipMessageCodec.SipMessage
    ): Boolean {
        val now = System.currentTimeMillis()
        pendingMtByToken.pruneExpired(now)
        if (!isReady) {
            AnyImsLog.w("Sms[s$slotId]", "MT SMS arrived while ImsSmsDispatcher not ready -> sending RP-ERROR(41)")
            sendMtReportAsync(incomingSipMsg, mt.rpMsgRef, ok = false, rpCause = 41)
            return false
        }
        val token = incomingTokenCounter.incrementAndGet()
        val isStatusReport = Sms3gppCodec.isSmsStatusReportTpdu(mt.rawTpdu)
        pendingMtByToken.put(token, PendingMtSms(mt.rpMsgRef, incomingSipMsg, createdAtMs = now), nowMs = now)
        if (isStatusReport) {
            AnyImsLog.i(
                "Sms[s$slotId]",
                ">>> Delivering SMS-STATUS-REPORT to Android: token=$token rpMr=${mt.rpMsgRef} smsc=${mt.smscNumber} pduLen=${mt.androidDeliverPdu.size}"
            )
            return try {
                onSmsStatusReportReceived(token, "3gpp", mt.androidDeliverPdu)
                true
            } catch (t: Throwable) {
                pendingMtByToken.remove(token)
                AnyImsLog.e("Sms[s$slotId]", "onSmsStatusReportReceived failed -> sending RP-ERROR(41)", t)
                sendMtReportAsync(incomingSipMsg, mt.rpMsgRef, ok = false, rpCause = 41)
                false
            }
        }
        AnyImsLog.i(
            "Sms[s$slotId]",
            ">>> Delivering real MT SMS to Android: token=$token rpMr=${mt.rpMsgRef} smsc=${mt.smscNumber} pduLen=${mt.androidDeliverPdu.size}"
        )
        return try {
            onSmsReceived(token, "3gpp", mt.androidDeliverPdu)
            true
        } catch (t: Throwable) {
            pendingMtByToken.remove(token)
            AnyImsLog.e("Sms[s$slotId]", "onSmsReceived failed -> sending RP-ERROR(41)", t)
            sendMtReportAsync(incomingSipMsg, mt.rpMsgRef, ok = false, rpCause = 41)
            false
        }
    }

    override fun acknowledgeSms(token: Int, messageRef: Int, result: Int) {
        handleMtAck(token, messageRef, result, pduLen = 0)
    }

    override fun acknowledgeSms(token: Int, messageRef: Int, result: Int, pdu: ByteArray?) {
        handleMtAck(token, messageRef, result, pduLen = pdu?.size ?: 0)
    }

    private fun handleMtAck(token: Int, messageRef: Int, result: Int, pduLen: Int) {
        lastMtAckSummary = "token=$token msgRef=$messageRef result=$result pduLen=$pduLen"
        AnyImsLog.i("Sms[s$slotId]", "<<< acknowledgeSms($lastMtAckSummary) [1=OK]")
        val pending = pendingMtByToken.remove(token) ?: return
        val ok = result == DELIVER_STATUS_OK
        val cause = when (result) {
            DELIVER_STATUS_ERROR_NO_MEMORY -> 22
            DELIVER_STATUS_ERROR_REQUEST_NOT_SUPPORTED -> 69
            else -> 41
        }
        sendMtReportAsync(pending.incomingSipMsg, pending.rpMsgRef, ok = ok, rpCause = cause)
    }

    private fun sendMtReportAsync(
        incomingSipMsg: SipMessageCodec.SipMessage,
        rpMsgRef: Int,
        ok: Boolean,
        rpCause: Int
    ) {
        val bridge = transportBridge ?: return
        try {
            mtReportExecutor.execute {
                try {
                    if (ok) {
                        bridge.sendMtRpAck(incomingSipMsg, rpMsgRef)
                    } else {
                        bridge.sendMtRpError(incomingSipMsg, rpMsgRef, rpCause)
                    }
                } catch (t: Throwable) {
                    AnyImsLog.w("Sms[s$slotId]", "MT RP report send failed: ${t.message}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun acknowledgeSmsReport(token: Int, messageRef: Int, result: Int) {
        lastMtAckSummary = "report token=$token msgRef=$messageRef result=$result"
        AnyImsLog.i("Sms[s$slotId]", "<<< acknowledgeSmsReport(token=$token, msgRef=$messageRef, result=$result) [1=OK]")
        val pending = pendingMtByToken.remove(token) ?: return
        val ok = result == STATUS_REPORT_STATUS_OK
        sendMtReportAsync(pending.incomingSipMsg, pending.rpMsgRef, ok = ok, rpCause = 41)
    }

    fun injectMockIncomingSms(sender: String, body: String): Boolean {
        if (!isReady) {
            AnyImsLog.w("Sms[s$slotId]", "Cannot inject MT SMS: ImsSmsDispatcher has not called onReady() yet")
            return false
        }
        val token = incomingTokenCounter.incrementAndGet()
        val tpdu = SmsPduBuilder.buildSmsDeliverTpdu(sender, body)
        AnyImsLog.i(
            "Sms[s$slotId]",
            ">>> Injecting mock MT SMS: token=$token sender='$sender' body='$body' tpdu(${tpdu.size}B)=${SmsPduBuilder.toHex(tpdu)}"
        )
        return try {
            onSmsReceived(token, "3gpp", tpdu)
            true
        } catch (t: Throwable) {
            AnyImsLog.e("Sms[s$slotId]", "onSmsReceived failed", t)
            false
        }
    }

    private fun failAllPendingMo(reason: String) {
        val toFail = moGate.drainAllPending()
        for (p in toFail) {
            try {
                p.timeoutFuture?.cancel(false)
                AnyImsLog.w("Sms[s$slotId]", "Failing pending MO SMS token=${p.token} ($reason)")
                safeSendMoError(p.token, p.messageRef, SEND_STATUS_ERROR_RETRY, RESULT_NO_NETWORK_ERROR)
            } finally {
                p.signalCompleted()
            }
        }
    }

    private fun safeSendMoSuccess(token: Int, messageRef: Int) {
        try {
            onSendSmsResultSuccess(token, messageRef)
        } catch (t: Throwable) {
            AnyImsLog.e("Sms[s$slotId]", "onSendSmsResultSuccess failed", t)
        }
    }

    private fun safeSendMoError(token: Int, messageRef: Int, status: Int, networkErrorCode: Int) {
        try {
            onSendSmsResultError(token, messageRef, status, 0, networkErrorCode)
        } catch (t: Throwable) {
            AnyImsLog.e("Sms[s$slotId]", "onSendSmsResultError failed", t)
        }
    }
}
