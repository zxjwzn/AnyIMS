package io.github.anyims.ims

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.telephony.ims.ImsCallProfile
import android.telephony.ims.ImsCallSessionListener
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsStreamMediaProfile
import android.telephony.ims.stub.ImsCallSessionImplBase
import io.github.anyims.engine.CallSessionStateMachine
import io.github.anyims.engine.CallTransportBridge
import io.github.anyims.engine.SipReasonMapper
import io.github.anyims.media.CallAudioRoutePolicy
import io.github.anyims.util.AnyImsLog
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Race-free call session state machine bridging Android Telecom/ImsPhoneCallTracker
 * to either AnyIMS's real IMS SIP/RTP engine ([callBridge]) or PoC 1 loopback mode.
 *
 * Concurrency guarantees:
 * - State legality & once-only termination are enforced by [CallSessionStateMachine].
 * - Listener callbacks are ALWAYS invoked outside locks to prevent Binder lock-inversion deadlocks.
 * - Blocking/network SIP operations run on [actionExecutor], never on Binder or EspRX threads.
 * - Handles user-hangup-during-placeCall race by immediately issuing SIP CANCEL/BYE if terminated early.
 */
class SoftImsCallSessionImpl(
    private val context: Context,
    private val slotId: Int,
    private val callProfile: ImsCallProfile,
    private val isIncoming: Boolean,
    private val callBridge: CallTransportBridge?,
    private val mockLoopbackMode: Boolean,
    private val actionExecutor: Executor,
    initialSipCallId: String? = null,
    private val onSipCallIdAssigned: (String, SoftImsCallSessionImpl) -> Unit = { _, _ -> },
    private val onApplyAudioHandler: () -> Unit = {},
    private val onSessionClosed: (SoftImsCallSessionImpl) -> Unit = {}
) : ImsCallSessionImplBase() {

    private val id = initialSipCallId ?: "anyims-call-${UUID.randomUUID().toString().take(8)}"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val sm = CallSessionStateMachine(isIncoming)

    @Volatile
    var sipCallId: String? = initialSipCallId
        private set

    private var listener: ImsCallSessionListener? = null
    private var mediaProfile = buildMediaProfile(ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB)

    private fun buildMediaProfile(audioQuality: Int): ImsStreamMediaProfile = ImsStreamMediaProfile(
        audioQuality,
        ImsStreamMediaProfile.DIRECTION_SEND_RECEIVE,
        ImsStreamMediaProfile.VIDEO_QUALITY_NONE,
        ImsStreamMediaProfile.DIRECTION_INACTIVE,
        ImsStreamMediaProfile.RTT_MODE_DISABLED
    )

    private fun audioQualityFromCodec(codecName: String): Int = when {
        codecName.contains("AMR-WB", ignoreCase = true) -> ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB
        codecName.contains("AMR", ignoreCase = true) -> ImsStreamMediaProfile.AUDIO_QUALITY_AMR
        codecName.contains("PCMU", ignoreCase = true) -> ImsStreamMediaProfile.AUDIO_QUALITY_G711U
        codecName.contains("PCMA", ignoreCase = true) -> ImsStreamMediaProfile.AUDIO_QUALITY_G711A
        else -> ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB
    }

    override fun setListener(listener: ImsCallSessionListener?) {
        synchronized(stateLock) {
            this.listener = listener
        }
        AnyImsLog.i("Call[s$slotId/$id]", "setListener(attached=${listener != null})")
    }

    override fun getCallId(): String = id
    override fun getCallProfile(): ImsCallProfile = callProfile
    override fun getLocalCallProfile(): ImsCallProfile = callProfile
    override fun getRemoteCallProfile(): ImsCallProfile = callProfile

    override fun getState(): Int = sm.currentState()
    override fun isInCall(): Boolean = sm.isInCall()
    override fun isMultiparty(): Boolean = false
    fun isTerminated(): Boolean = sm.isTerminated()

    override fun start(callee: String?, profile: ImsCallProfile?) {
        val activeProfile = profile ?: callProfile
        if (!sm.tryStartOutgoing()) {
            AnyImsLog.w("Call[s$slotId/$id]", "Ignoring MO start() in state=${sm.currentState()}")
            return
        }
        val targetListener = synchronized(stateLock) { listener }

        val targetNumber = callee?.trim().orEmpty()
            .ifEmpty { activeProfile.getCallExtra(ImsCallProfile.EXTRA_OI).orEmpty().trim() }

        AnyImsLog.i("Call[s$slotId/$id]", "<<< MO start(callee=$targetNumber, callType=${activeProfile.callType}, realSip=${callBridge != null})")
        activeProfile.setCallExtra(ImsCallProfile.EXTRA_CALL_RAT_TYPE, "18")
        activeProfile.setCallExtraInt(ImsCallProfile.EXTRA_CALL_NETWORK_TYPE, 18)

        safeNotify { targetListener?.callSessionInitiating(activeProfile) }
        postIfAlive(0) { onApplyAudioHandler() }
        postIfAlive(100) { onApplyAudioHandler() }

        val bridge = callBridge
        if (bridge != null) {
            if (targetNumber.isEmpty()) {
                terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_LOCAL_ILLEGAL_ARGUMENT, 0, "Empty callee"))
                return
            }
            actionExecutor.execute {
                val assigned = try {
                    bridge.placeCall(targetNumber)
                } catch (t: Throwable) {
                    AnyImsLog.e("Call[s$slotId/$id]", "placeCall($targetNumber) threw", t)
                    null
                }
                if (assigned == null) {
                    AnyImsLog.w("Call[s$slotId/$id]", "placeCall($targetNumber) failed -> terminating session")
                    terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, 0, "SIP INVITE failed"))
                    return@execute
                }
                val alreadyTerminated: Boolean
                synchronized(stateLock) {
                    sipCallId = assigned
                    alreadyTerminated = sm.isTerminated()
                }
                if (alreadyTerminated) {
                    AnyImsLog.w("Call[s$slotId/$id]", "Call terminated during placeCall -> immediately cancelling $assigned")
                    try {
                        bridge.hangupOrRejectCall(assigned)
                    } catch (_: Throwable) {
                    }
                } else {
                    onSipCallIdAssigned(assigned, this)
                }
            }
            return
        }

        if (!mockLoopbackMode) {
            AnyImsLog.w("Call[s$slotId/$id]", "MO start() while SIP transport unavailable and mockLoopbackMode=false")
            terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, 0, "VoWiFi SIP not registered"))
            return
        }

        // PoC 1 mock loopback progression: Dialing -> Alerting -> Connected
        postIfAlive(300) {
            if (!sm.tryProgressing()) return@postIfAlive
            val l = synchronized(stateLock) { listener }
            AnyImsLog.i("Call[s$slotId/$id]", ">>> Mock loopback: callSessionProgressing()")
            safeNotify { l?.callSessionProgressing(mediaProfile) }
            onApplyAudioHandler()
            logSystemAudioMode("after-progressing")
        }

        postIfAlive(1500) {
            if (!sm.tryEstablishFromOutgoing()) return@postIfAlive
            val l = synchronized(stateLock) { listener }
            AnyImsLog.i("Call[s$slotId/$id]", ">>> Mock loopback: callSessionInitiated() [ACTIVE]")
            safeNotify { l?.callSessionInitiated(activeProfile) }
            onApplyAudioHandler()
            postIfAlive(500) { logSystemAudioMode("after-active-500ms") }
            postIfAlive(2000) { logSystemAudioMode("after-active-2000ms") }
        }
    }

    /** Called by SoftMmTelFeature when remote SIP 180/183 arrives for an MO call. */
    fun onRemoteProgressing(codecName: String) {
        if (!sm.tryProgressing()) return
        val prof = buildMediaProfile(audioQualityFromCodec(codecName))
        val targetListener: ImsCallSessionListener?
        synchronized(stateLock) {
            mediaProfile = prof
            targetListener = listener
        }
        AnyImsLog.i("Call[s$slotId/$id]", ">>> SIP 180/183 progressing (codec=$codecName)")
        safeNotify { targetListener?.callSessionProgressing(prof) }
        onApplyAudioHandler()
        logSystemAudioMode("sip-progressing")
    }

    /** Called by SoftMmTelFeature when remote SIP 200 OK arrives for an MO call. */
    fun onRemoteConnected(codecName: String) {
        if (!sm.tryEstablishFromOutgoing()) return
        val prof = buildMediaProfile(audioQualityFromCodec(codecName))
        val targetListener: ImsCallSessionListener?
        synchronized(stateLock) {
            mediaProfile = prof
            targetListener = listener
        }
        AnyImsLog.i("Call[s$slotId/$id]", ">>> SIP 200 OK connected (codec=$codecName)")
        onApplyAudioHandler()
        safeNotify { targetListener?.callSessionInitiated(callProfile) }
        postIfAlive(150) { onApplyAudioHandler() }
        postIfAlive(500) { logSystemAudioMode("sip-active-500ms") }
    }

    /** Called by SoftMmTelFeature when remote sends BYE, CANCEL, or 4xx/5xx/6xx. */
    fun onRemoteTerminated(sipStatusCode: Int, reason: String) {
        val imsCode = SipReasonMapper.toImsReasonCode(sipStatusCode)
        AnyImsLog.i("Call[s$slotId/$id]", ">>> Remote SIP ended (sip=$sipStatusCode -> ims=$imsCode, reason=$reason)")
        terminateOnce(ImsReasonInfo(imsCode, sipStatusCode, reason))
    }

    override fun accept(callType: Int, profile: ImsStreamMediaProfile?) {
        if (!sm.tryAcceptIncoming()) {
            AnyImsLog.w("Call[s$slotId/$id]", "Ignoring MT accept() in state=${sm.currentState()}")
            return
        }
        val targetListener = synchronized(stateLock) { listener }
        AnyImsLog.i("Call[s$slotId/$id]", "<<< MT accept(callType=$callType, sipCallId=$sipCallId)")
        onApplyAudioHandler()
        safeNotify { targetListener?.callSessionInitiated(callProfile) }
        postIfAlive(100) { onApplyAudioHandler() }
        postIfAlive(500) { logSystemAudioMode("after-mt-accept-500ms") }

        val bridge = callBridge
        val cid = sipCallId
        if (bridge != null && cid != null) {
            actionExecutor.execute {
                val ok = try {
                    bridge.answerIncomingCall(cid)
                } catch (t: Throwable) {
                    AnyImsLog.e("Call[s$slotId/$id]", "answerIncomingCall($cid) threw", t)
                    false
                }
                if (!ok) {
                    terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_LOCAL_CALL_TERMINATED, 0, "SIP 200 OK answer failed"))
                }
            }
        }
    }

    override fun reject(reason: Int) {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< MT reject(reason=$reason)")
        dispatchHangupToSip()
        terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_USER_DECLINE, reason, "User declined"))
    }

    override fun terminate(reason: Int) {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< terminate(reason=$reason)")
        dispatchHangupToSip()
        terminateOnce(ImsReasonInfo(ImsReasonInfo.CODE_USER_TERMINATED, reason, "User hung up"))
    }

    fun forceTerminate(reasonCode: Int, message: String) {
        AnyImsLog.w("Call[s$slotId/$id]", ">>> forceTerminate(code=$reasonCode, msg=$message)")
        dispatchHangupToSip()
        terminateOnce(ImsReasonInfo(reasonCode, 0, message))
    }

    private fun dispatchHangupToSip() {
        val bridge = callBridge ?: return
        val cid = sipCallId ?: return
        try {
            actionExecutor.execute {
                try {
                    bridge.hangupOrRejectCall(cid)
                } catch (t: Throwable) {
                    AnyImsLog.w("Call[s$slotId/$id]", "SIP hangup/reject failed: ${t.message}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun terminateOnce(reasonInfo: ImsReasonInfo) {
        if (!sm.tryTerminate()) {
            synchronized(stateLock) {
                mainHandler.removeCallbacksAndMessages(null)
            }
            return
        }
        val targetListener: ImsCallSessionListener?
        synchronized(stateLock) {
            mainHandler.removeCallbacksAndMessages(null)
            targetListener = listener
        }
        safeNotify { targetListener?.callSessionTerminated(reasonInfo) }
    }

    override fun hold(profile: ImsStreamMediaProfile?) {
        if (!sm.tryHold()) return
        val targetListener = synchronized(stateLock) { listener }
        AnyImsLog.i("Call[s$slotId/$id]", "<<< hold()")
        val bridge = callBridge
        val cid = sipCallId
        if (bridge != null && cid != null) {
            actionExecutor.execute {
                try { bridge.setCallHold(cid, true) } catch (_: Throwable) {}
            }
        }
        safeNotify { targetListener?.callSessionHeld(callProfile) }
    }

    override fun resume(profile: ImsStreamMediaProfile?) {
        if (!sm.tryResume()) return
        val targetListener = synchronized(stateLock) { listener }
        AnyImsLog.i("Call[s$slotId/$id]", "<<< resume()")
        val bridge = callBridge
        val cid = sipCallId
        if (bridge != null && cid != null) {
            actionExecutor.execute {
                try { bridge.setCallHold(cid, false) } catch (_: Throwable) {}
            }
        }
        onApplyAudioHandler()
        safeNotify { targetListener?.callSessionResumed(callProfile) }
        postIfAlive(100) { onApplyAudioHandler() }
        postIfAlive(300) { logSystemAudioMode("after-resume-300ms") }
    }

    override fun setMute(muted: Boolean) {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< setMute(muted=$muted)")
        val bridge = callBridge ?: return
        val cid = sipCallId ?: return
        actionExecutor.execute {
            try { bridge.setCallMuted(cid, muted) } catch (_: Throwable) {}
        }
    }

    override fun sendDtmf(c: Char, result: Message?) {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< sendDtmf('$c')")
        val bridge = callBridge
        val cid = sipCallId
        if (bridge != null && cid != null) {
            actionExecutor.execute {
                try { bridge.sendDtmf(cid, c) } catch (_: Throwable) {}
            }
        }
        result?.sendToTarget()
    }

    override fun startDtmf(c: Char) {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< startDtmf('$c')")
        val bridge = callBridge ?: return
        val cid = sipCallId ?: return
        actionExecutor.execute {
            try { bridge.sendDtmf(cid, c) } catch (_: Throwable) {}
        }
    }

    override fun stopDtmf() {
        AnyImsLog.i("Call[s$slotId/$id]", "<<< stopDtmf()")
    }

    override fun close() {
        val shouldNotifyClose = sm.tryClose()
        synchronized(stateLock) {
            mainHandler.removeCallbacksAndMessages(null)
            listener = null
        }
        AnyImsLog.i("Call[s$slotId/$id]", "close()")
        if (shouldNotifyClose) {
            onSessionClosed(this)
        }
    }

    private fun postIfAlive(delayMs: Long, action: () -> Unit) {
        synchronized(stateLock) {
            if (sm.isTerminated()) return
            mainHandler.postDelayed({
                if (sm.isTerminated()) return@postDelayed
                action()
            }, delayMs)
        }
    }

    private inline fun safeNotify(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            AnyImsLog.w("Call[s$slotId/$id]", "Listener callback threw: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun logSystemAudioMode(phase: String) {
        if (sm.isTerminated()) return
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val modeStr = CallAudioRoutePolicy.audioModeName(am.mode)
            val commDev = try {
                am.communicationDevice?.let {
                    val name = it.productName?.toString().orEmpty()
                    "${CallAudioRoutePolicy.deviceTypeName(it.type)}[id=${it.id}${if (name.isNotBlank()) ",$name" else ""}]"
                } ?: "null"
            } catch (_: Throwable) {
                "err"
            }
            val scoOn = try { am.isBluetoothScoOn } catch (_: Throwable) { false }
            val spkOn = try { am.isSpeakerphoneOn } catch (_: Throwable) { false }
            AnyImsLog.i("Call[s$slotId/$id]", "AudioState[$phase]: mode=$modeStr, commDevice=$commDev, sco=$scoOn, spk=$spkOn")
        } catch (t: Throwable) {
            AnyImsLog.w("Call[s$slotId/$id]", "AudioState[$phase] query failed: ${t.message}")
        }
    }
}
