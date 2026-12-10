package io.github.anyims.ims

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.telephony.TelephonyManager
import android.telephony.ims.ImsCallProfile
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsStreamMediaProfile
import android.telephony.ims.feature.CapabilityChangeRequest
import android.telephony.ims.feature.ImsFeature
import android.telephony.ims.feature.MmTelFeature
import android.telephony.ims.stub.ImsCallSessionImplBase
import android.telephony.ims.stub.ImsRegistrationImplBase
import android.telephony.ims.stub.ImsSmsImplBase
import io.github.anyims.engine.CallTransportBridge
import io.github.anyims.engine.SmsTransportBridge
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class SoftMmTelFeature(
    private val appContext: Context,
    private val slotId: Int,
    val subId: Int,
    private val registration: SoftImsRegistrationImpl,
    executor: Executor,
    private val runSerialized: (() -> Unit) -> Unit,
    private val onRemovedCallback: (SoftMmTelFeature) -> Unit,
    private val onReadyCallback: () -> Unit = {},
    private val onActiveCallCountChanged: (Int) -> Unit = {}
) : MmTelFeature(executor) {

    val smsImpl = SoftImsSmsImpl(slotId, executor)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSessions = CopyOnWriteArraySet<SoftImsCallSessionImpl>()
    private val sessionsBySipCallId = ConcurrentHashMap<String, SoftImsCallSessionImpl>()
    private val callActionExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-CallAct-s$slotId").apply { isDaemon = true }
    }

    @Volatile
    private var callBridge: CallTransportBridge? = null

    @Volatile
    var mockLoopbackMode: Boolean = false
        set(value) {
            field = value
            smsImpl.mockLoopbackMode = value
        }

    /**
     * Tracks framework-requested capability enable/disable preferences from Settings
     * keyed by (capability, radioTech). Defaults to enabled for VOICE & SMS over IWLAN / CROSS_SIM.
     */
    private val capabilityConfig = ConcurrentHashMap<Pair<Int, Int>, Boolean>().apply {
        put(MmTelCapabilities.CAPABILITY_TYPE_VOICE to ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, true)
        put(MmTelCapabilities.CAPABILITY_TYPE_SMS to ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN, true)
        put(MmTelCapabilities.CAPABILITY_TYPE_VOICE to ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM, true)
        put(MmTelCapabilities.CAPABILITY_TYPE_SMS to ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM, true)
    }

    @Volatile
    var featureReady: Boolean = false
        private set

    @Volatile
    var isRemoved: Boolean = false
        private set

    @Volatile
    var audioHandlerMode: Int = AUDIO_HANDLER_ANDROID
        private set

    @Volatile
    var lastDialedNumber: String = "(none)"
        private set

    @Volatile
    var lastCapabilitiesMask: Int = 0
        private set

    val activeCallCount: Int
        get() = activeSessions.count { !it.isTerminated() }

    init {
        // ImsFeature defaults to STATE_UNAVAILABLE; FeatureConnector (ImsPhoneCallTracker,
        // ImsSmsDispatcher, MiuiImsRegistrationMonitor) will NOT connect or call setListener()
        // (which triggers onFeatureReady()) until STATE_READY is reported here.
        AnyImsLog.i("MmTel[s$slotId/sub$subId]", "init -> setFeatureState(STATE_READY)")
        setFeatureState(ImsFeature.STATE_READY)
    }

    fun attachTransports(call: CallTransportBridge?, sms: SmsTransportBridge?) {
        callBridge = call
        smsImpl.attachTransport(sms)
    }

    override fun onFeatureReady() {
        if (isRemoved) return
        featureReady = true
        AnyImsLog.i("MmTel[s$slotId/sub$subId]", "onFeatureReady() called by framework (listener attached)")
        setFeatureState(ImsFeature.STATE_READY)
        applyAudioHandler(audioHandlerMode)
        onReadyCallback()
    }

    override fun onFeatureRemoved() {
        if (isRemoved) return
        isRemoved = true
        featureReady = false
        mainHandler.removeCallbacksAndMessages(null)
        callBridge = null
        smsImpl.markUnavailable()
        AnyImsLog.i("MmTel[s$slotId/sub$subId]", "onFeatureRemoved() -> tearing down activeCalls=$activeCallCount")
        terminateAllActiveCalls(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "ImsFeature removed")
        callActionExecutor.shutdownNow()
        try {
            setFeatureState(ImsFeature.STATE_UNAVAILABLE)
        } catch (_: Throwable) {
        }
        onRemovedCallback(this)
    }

    fun terminateAllActiveCalls(reasonCode: Int, message: String) {
        val snapshot = activeSessions.toList()
        for (session in snapshot) {
            if (!session.isTerminated()) {
                session.forceTerminate(reasonCode, message)
            }
        }
        activeSessions.removeAll { it.isTerminated() }
        sessionsBySipCallId.entries.removeIf { it.value.isTerminated() }
        onActiveCallCountChanged(activeCallCount)
    }

    fun applyAudioHandler(handlerMode: Int): Boolean {
        audioHandlerMode = handlerMode
        if (isRemoved || !featureReady) {
            AnyImsLog.w("MmTel[s$slotId]", "Deferring setCallAudioHandler($handlerMode): removed=$isRemoved ready=$featureReady")
            return false
        }
        return try {
            setCallAudioHandler(handlerMode)
            val name = if (handlerMode == AUDIO_HANDLER_ANDROID) "AUDIO_HANDLER_ANDROID(0/VoIP)" else "AUDIO_HANDLER_BASEBAND(1/Modem)"
            AnyImsLog.i("MmTel[s$slotId]", "setCallAudioHandler($name) -> SUCCESS")
            true
        } catch (t: Throwable) {
            AnyImsLog.w("MmTel[s$slotId]", "setCallAudioHandler($handlerMode) failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    fun reportCapabilities(voice: Boolean, sms: Boolean) {
        runSerialized {
            if (isRemoved) {
                AnyImsLog.w("MmTel[s$slotId]", "Ignoring reportCapabilities(voice=$voice, sms=$sms): feature removed")
                return@runSerialized
            }
            var mask = 0
            if (voice) mask = mask or MmTelCapabilities.CAPABILITY_TYPE_VOICE
            if (sms) mask = mask or MmTelCapabilities.CAPABILITY_TYPE_SMS
            if (mask == lastCapabilitiesMask) {
                return@runSerialized
            }
            lastCapabilitiesMask = mask
            val caps = MmTelCapabilities(mask)
            AnyImsLog.i("MmTel[s$slotId]", "-> notifyCapabilitiesStatusChanged(voice=$voice, sms=$sms, mask=$mask)")
            try {
                notifyCapabilitiesStatusChanged(caps)
            } catch (t: Throwable) {
                AnyImsLog.e("MmTel[s$slotId]", "notifyCapabilitiesStatusChanged failed", t)
            }
        }
    }

    override fun queryCapabilityConfiguration(capability: Int, radioTech: Int): Boolean {
        val supported = capabilityConfig[capability to radioTech] == true
        AnyImsLog.i("MmTel[s$slotId]", "queryCapabilityConfiguration(cap=$capability, tech=$radioTech) -> $supported")
        return supported
    }

    override fun changeEnabledCapabilities(
        request: CapabilityChangeRequest?,
        c: CapabilityCallbackProxy?
    ) {
        val toEnable = request?.capabilitiesToEnable.orEmpty()
        val toDisable = request?.capabilitiesToDisable.orEmpty()
        for (pair in toEnable) {
            if ((pair.capability == MmTelCapabilities.CAPABILITY_TYPE_VOICE ||
                    pair.capability == MmTelCapabilities.CAPABILITY_TYPE_SMS) &&
                (pair.radioTech == ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN ||
                    pair.radioTech == ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM)
            ) {
                capabilityConfig[pair.capability to pair.radioTech] = true
            }
        }
        for (pair in toDisable) {
            if ((pair.capability == MmTelCapabilities.CAPABILITY_TYPE_VOICE ||
                    pair.capability == MmTelCapabilities.CAPABILITY_TYPE_SMS) &&
                (pair.radioTech == ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN ||
                    pair.radioTech == ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM)
            ) {
                capabilityConfig[pair.capability to pair.radioTech] = false
            }
        }
        val en = toEnable.joinToString { "(cap=${it.capability},tech=${it.radioTech})" }
        val dis = toDisable.joinToString { "(cap=${it.capability},tech=${it.radioTech})" }
        AnyImsLog.i("MmTel[s$slotId]", "changeEnabledCapabilities(enable=[$en], disable=[$dis])")
    }

    override fun shouldProcessCall(numbers: Array<out String>?): Int {
        val numList = numbers?.joinToString() ?: ""
        if (numbers.isNullOrEmpty() || isRemoved || !featureReady) {
            AnyImsLog.i("MmTel[s$slotId]", "shouldProcessCall([$numList], removed=$isRemoved, ready=$featureReady) -> CSFB(1)")
            return PROCESS_CALL_CSFB
        }
        val tm = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val isEmergency = numbers.any { num ->
            try {
                tm?.isEmergencyNumber(num) == true
            } catch (_: Throwable) {
                false
            }
        }
        val voiceCapable = (lastCapabilitiesMask and MmTelCapabilities.CAPABILITY_TYPE_VOICE) != 0

        val decision = when {
            isEmergency -> PROCESS_CALL_CSFB
            registration.isRegistered && voiceCapable -> PROCESS_CALL_IMS
            else -> PROCESS_CALL_CSFB
        }
        AnyImsLog.i(
            "MmTel[s$slotId]",
            "shouldProcessCall([$numList], emergency=$isEmergency, reg=${registration.isRegistered}, voiceCap=$voiceCapable) -> ${if (decision == PROCESS_CALL_IMS) "IMS(0)" else "CSFB(1)"}"
        )
        return decision
    }

    override fun createCallProfile(callSessionType: Int, callType: Int): ImsCallProfile {
        AnyImsLog.i("MmTel[s$slotId]", "createCallProfile(serviceType=$callSessionType, callType=$callType)")
        val media = ImsStreamMediaProfile(
            ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB,
            ImsStreamMediaProfile.DIRECTION_SEND_RECEIVE,
            ImsStreamMediaProfile.VIDEO_QUALITY_NONE,
            ImsStreamMediaProfile.DIRECTION_INACTIVE,
            ImsStreamMediaProfile.RTT_MODE_DISABLED
        )
        val profile = ImsCallProfile(callSessionType, callType, Bundle(), media)
        val rat = currentCallRatNetworkType()
        profile.setCallExtra(ImsCallProfile.EXTRA_CALL_RAT_TYPE, rat.toString())
        profile.setCallExtraInt(ImsCallProfile.EXTRA_CALL_NETWORK_TYPE, rat)
        return profile
    }

    override fun createCallSession(profile: ImsCallProfile?): ImsCallSessionImplBase {
        val actualProfile = profile ?: createCallProfile(ImsCallProfile.SERVICE_TYPE_NORMAL, ImsCallProfile.CALL_TYPE_VOICE)
        lastDialedNumber = actualProfile.getCallExtra(ImsCallProfile.EXTRA_OI) ?: "(outgoing)"
        AnyImsLog.i("MmTel[s$slotId]", "<<< createCallSession(MO) called! realSip=${callBridge != null} audioHandler=$audioHandlerMode")
        val session = SoftImsCallSessionImpl(
            context = appContext,
            slotId = slotId,
            callProfile = actualProfile,
            isIncoming = false,
            callBridge = callBridge,
            mockLoopbackMode = mockLoopbackMode,
            actionExecutor = callActionExecutor,
            onSipCallIdAssigned = { assignedId, s ->
                sessionsBySipCallId[assignedId] = s
            },
            onApplyAudioHandler = { applyAudioHandler(audioHandlerMode) },
            onSessionClosed = { closed ->
                activeSessions.remove(closed)
                closed.sipCallId?.let { sessionsBySipCallId.remove(it, closed) }
                onActiveCallCountChanged(activeCallCount)
            }
        )
        activeSessions.add(session)
        onActiveCallCountChanged(activeCallCount)
        return session
    }

    /**
     * Dispatches a real incoming SIP INVITE to Android's native Telecom dialer UI.
     */
    fun deliverIncomingSipCall(sipCallId: String, callerNumber: String, callerName: String): Boolean {
        return dispatchIncomingCallInternal(
            sipCallId = sipCallId,
            callerNumber = callerNumber,
            callerName = callerName,
            bridge = callBridge
        )
    }

    /**
     * Routes SIP 180/183 progressing for an MO call.
     */
    fun onSipOutgoingProgressing(sipCallId: String, codecName: String) {
        findSessionForSipCall(sipCallId)?.onRemoteProgressing(codecName)
    }

    /**
     * Routes SIP 200 OK connected for an MO call.
     */
    fun onSipCallConnected(sipCallId: String, codecName: String) {
        findSessionForSipCall(sipCallId)?.onRemoteConnected(codecName)
    }

    /**
     * Routes SIP BYE / CANCEL / 4xx-6xx termination for any active call.
     */
    fun onSipCallEnded(sipCallId: String, sipStatusCode: Int, reason: String) {
        val session = findSessionForSipCall(sipCallId)
        sessionsBySipCallId.remove(sipCallId)
        session?.onRemoteTerminated(sipStatusCode, reason)
        onActiveCallCountChanged(activeCallCount)
    }

    private fun findSessionForSipCall(sipCallId: String): SoftImsCallSessionImpl? {
        sessionsBySipCallId[sipCallId]?.let { return it }
        // Fallback if a fast SIP response arrived before onSipCallIdAssigned completed
        return activeSessions.firstOrNull { !it.isTerminated() && it.sipCallId == null }
    }

    fun simulateIncomingCall(callerNumber: String, callerName: String = "AnyIMS Test"): Boolean {
        return dispatchIncomingCallInternal(
            sipCallId = null,
            callerNumber = callerNumber,
            callerName = callerName,
            bridge = null
        )
    }

    private fun dispatchIncomingCallInternal(
        sipCallId: String?,
        callerNumber: String,
        callerName: String,
        bridge: CallTransportBridge?
    ): Boolean {
        if (isRemoved || !featureReady || !registration.isRegistered) {
            AnyImsLog.w(
                "MmTel[s$slotId]",
                "Refusing incoming call($callerNumber): removed=$isRemoved ready=$featureReady reg=${registration.isRegistered}"
            )
            return false
        }
        AnyImsLog.i("MmTel[s$slotId]", ">>> dispatchIncomingCall(caller=$callerNumber, sipCallId=$sipCallId)")
        val media = ImsStreamMediaProfile(
            ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB,
            ImsStreamMediaProfile.DIRECTION_SEND_RECEIVE,
            ImsStreamMediaProfile.VIDEO_QUALITY_NONE,
            ImsStreamMediaProfile.DIRECTION_INACTIVE,
            ImsStreamMediaProfile.RTT_MODE_DISABLED
        )
        val profile = ImsCallProfile(
            ImsCallProfile.SERVICE_TYPE_NORMAL,
            ImsCallProfile.CALL_TYPE_VOICE,
            Bundle(),
            media
        )
        val rat = currentCallRatNetworkType()
        profile.setCallExtra(ImsCallProfile.EXTRA_OI, callerNumber)
        profile.setCallExtraInt(ImsCallProfile.EXTRA_OIR, ImsCallProfile.OIR_PRESENTATION_NOT_RESTRICTED)
        profile.setCallExtra(ImsCallProfile.EXTRA_CNA, callerName)
        profile.setCallExtraInt(ImsCallProfile.EXTRA_CNAP, ImsCallProfile.OIR_PRESENTATION_NOT_RESTRICTED)
        profile.setCallExtra(ImsCallProfile.EXTRA_CALL_RAT_TYPE, rat.toString())
        profile.setCallExtraInt(ImsCallProfile.EXTRA_CALL_NETWORK_TYPE, rat)

        val session = SoftImsCallSessionImpl(
            context = appContext,
            slotId = slotId,
            callProfile = profile,
            isIncoming = true,
            callBridge = bridge,
            mockLoopbackMode = bridge == null && mockLoopbackMode,
            actionExecutor = callActionExecutor,
            initialSipCallId = sipCallId,
            onApplyAudioHandler = { applyAudioHandler(audioHandlerMode) },
            onSessionClosed = { closed ->
                activeSessions.remove(closed)
                closed.sipCallId?.let { sessionsBySipCallId.remove(it, closed) }
                onActiveCallCountChanged(activeCallCount)
            }
        )
        activeSessions.add(session)
        if (sipCallId != null) {
            sessionsBySipCallId[sipCallId] = session
        }
        onActiveCallCountChanged(activeCallCount)

        val extras = Bundle().apply {
            putString(ImsCallProfile.EXTRA_CALL_RAT_TYPE, rat.toString())
            putInt(ImsCallProfile.EXTRA_CALL_NETWORK_TYPE, rat)
        }
        return try {
            notifyIncomingCall(session, extras)
            AnyImsLog.i("MmTel[s$slotId]", ">>> notifyIncomingCall() dispatched to Telecom!")
            // Apply VoIP audio handler AFTER ImsPhoneCallTracker registers the ringing ImsCall
            mainHandler.postDelayed({
                if (!isRemoved && !session.isTerminated()) {
                    applyAudioHandler(audioHandlerMode)
                }
            }, 150)
            true
        } catch (t: Throwable) {
            activeSessions.remove(session)
            if (sipCallId != null) sessionsBySipCallId.remove(sipCallId, session)
            onActiveCallCountChanged(activeCallCount)
            AnyImsLog.e("MmTel[s$slotId]", "notifyIncomingCall failed", t)
            false
        }
    }

    private fun currentCallRatNetworkType(): Int {
        // TelephonyManager.NETWORK_TYPE_IWLAN = 18 (used by Android Telecom for both IWLAN & CROSS_SIM calls)
        return when (registration.currentTech) {
            ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
            ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM -> 18
            ImsRegistrationImplBase.REGISTRATION_TECH_NR -> 20
            else -> 18
        }
    }

    override fun getSmsImplementation(): ImsSmsImplBase = smsImpl

    override fun setUiTtyMode(mode: Int, onCompleteMessage: Message?) {
        AnyImsLog.i("MmTel[s$slotId]", "setUiTtyMode(mode=$mode)")
        onCompleteMessage?.sendToTarget()
    }
}
