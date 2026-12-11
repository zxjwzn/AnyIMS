package io.github.anyims.engine

import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.sip.ImsSipClient
import io.github.anyims.sip.SipMessageCodec
import io.github.anyims.sms.Sms3gppCodec

/**
 * Pure-JVM VoWiFi state machine policies, handoff decision logic, backoff schedule,
 * SIP->ImsReasonInfo mapping, and decoupled transport bridge interfaces.
 *
 * Kept free of Android runtime framework calls so every state transition and race guard
 * can be exhaustively verified in pure-JVM JUnit tests.
 */
enum class SlotEngineState {
    DISABLED,
    WAITING_NETWORK,
    CONNECTING_EPDG,
    REGISTERING_IMS,
    REGISTERED,
    RECONNECTING_BACKOFF
}

enum class NetworkChangeAction {
    NO_OP,
    START_CONNECT,
    TEARDOWN_TO_WAITING,
    RECONNECT_NOW,
    DEFER_HANDOFF_DURING_CALL
}

enum class CarrierOverrideAction {
    NO_OP,
    APPLY_OVERRIDE,
    RELEASE_IMMEDIATELY,
    SCHEDULE_DEFERRED_RELEASE
}

enum class CellularBlockVoWiFiAction {
    NO_OP,
    CANCEL_PENDING_RECONNECT,
    SCHEDULE_POST_DETACH_RECONNECT,
    DEFER_RECONNECT_UNTIL_CALL_IDLE
}

/**
 * Pure-JVM policy coordinating per-SIM cellular search blocking ("禁止搜索信号") with an active
 * VoWiFi session on the same slot.
 *
 * When a SIM transitions from normal cellular service into an actively blocked state
 * (`BLOCKED_MODEM`, `BLOCKED_RADIO_OFF`, or `BLOCKED_PLMN`), the baseband sends an EPS/IMSI
 * DETACH (`Purge-UE`) to the visited MME/VLR -> home HSS/HLR. On carriers such as Vodafone UK,
 * an ePDG/IMS registration created *before* that cellular detach can lose HSS/IP-SM-GW MT SMS
 * and MT voice routing until VoWiFi establishes a fresh ePDG + SIP REGISTER *after* the detach
 * settles.
 */
object CellularBlockVoWiFiPolicy {
    const val POST_DETACH_SETTLE_DELAY_MS = 3_000L

    fun decideOnCellularBlockChanged(
        slotEnabled: Boolean,
        mockLoopbackMode: Boolean,
        engineState: SlotEngineState,
        hasActiveCall: Boolean,
        previousState: CellularBlockState?,
        newState: CellularBlockState
    ): CellularBlockVoWiFiAction {
        if (!newState.isActivelyBlocked) {
            return CellularBlockVoWiFiAction.CANCEL_PENDING_RECONNECT
        }
        // Only trigger on a genuine transition INTO a blocked state, never on startup observation
        // of already-blocked hardware (`previousState == null`) or backend switches while blocked
        // (e.g., BLOCKED_MODEM -> BLOCKED_RADIO_OFF when the peer slot is also blocked).
        if (previousState == null || previousState.isActivelyBlocked) {
            return CellularBlockVoWiFiAction.NO_OP
        }
        if (!slotEnabled || mockLoopbackMode) {
            return CellularBlockVoWiFiAction.NO_OP
        }
        val hasActiveOrInFlightSession =
            engineState == SlotEngineState.REGISTERED ||
                engineState == SlotEngineState.REGISTERING_IMS ||
                engineState == SlotEngineState.CONNECTING_EPDG
        if (!hasActiveOrInFlightSession) {
            return CellularBlockVoWiFiAction.NO_OP
        }
        return if (hasActiveCall) {
            CellularBlockVoWiFiAction.DEFER_RECONNECT_UNTIL_CALL_IDLE
        } else {
            CellularBlockVoWiFiAction.SCHEDULE_POST_DETACH_RECONNECT
        }
    }
}

/**
 * Pure-JVM on-demand CarrierConfig takeover policy.
 *
 * Keeps stock hardware VoLTE/VoNR intact whenever a slot has no usable VoWiFi transport,
 * and applies a short grace period before releasing CarrierConfig on transient drops so
 * brief Wi-Fi flickers do not thrash Android's ImsService binding.
 */
object CarrierOverridePolicy {
    fun decide(
        slotEnabled: Boolean,
        mockLoopbackMode: Boolean,
        hasUsableTransport: Boolean,
        hasActiveCall: Boolean,
        carrierOverrideCurrentlyApplied: Boolean,
        hadActiveSessionOrConnecting: Boolean
    ): CarrierOverrideAction {
        if (!slotEnabled) {
            return if (carrierOverrideCurrentlyApplied) {
                CarrierOverrideAction.RELEASE_IMMEDIATELY
            } else {
                CarrierOverrideAction.NO_OP
            }
        }
        if (mockLoopbackMode || hasUsableTransport) {
            return if (!carrierOverrideCurrentlyApplied) {
                CarrierOverrideAction.APPLY_OVERRIDE
            } else {
                CarrierOverrideAction.NO_OP
            }
        }
        if (!carrierOverrideCurrentlyApplied || hasActiveCall) {
            return CarrierOverrideAction.NO_OP
        }
        return if (hadActiveSessionOrConnecting) {
            CarrierOverrideAction.SCHEDULE_DEFERRED_RELEASE
        } else {
            CarrierOverrideAction.RELEASE_IMMEDIATELY
        }
    }

    /**
     * Returns `true` when `ImsService` unbound unexpectedly while the slot is still enabled and
     * our CarrierConfig override was believed active (e.g., `CarrierConfigLoader` reloaded during
     * an EasyEUICC `READY -> LOADED` transition and wiped our non-persistent override).
     */
    fun shouldRecoverUnexpectedUnbind(
        slotEnabled: Boolean,
        carrierOverrideCurrentlyApplied: Boolean
    ): Boolean = slotEnabled && carrierOverrideCurrentlyApplied
}

enum class SlotRuntimeReconcileAction {
    NO_OP,
    RECONCILE_CELLULAR_ONLY,
    RECONCILE_VOWIFI_ONLY,
    RECONCILE_CELLULAR_THEN_VOWIFI
}

/**
 * Pure-JVM cold-start / app-open / wake reconciliation policy for slots whose persisted card
 * binding (`boundCardKey`) already matches the currently active SIM/eSIM (`KEEP_CURRENT_CARD`).
 *
 * Ensures that after process death, standby kills, or modem/CarrierConfig reloads, reopening the
 * app or waking via static broadcast automatically restores drifted cellular blocking and/or
 * reconnects enabled VoWiFi slots without waiting for an unrelated network change.
 */
object SlotRuntimeReconcilePolicy {
    fun decideForSameCard(
        persistedVoWifiEnabled: Boolean,
        persistedCellularBlocked: Boolean,
        voWifiControllerCreated: Boolean,
        voWifiHasUsableTransport: Boolean,
        voWifiImsServiceBound: Boolean,
        modemCurrentlyEnabled: Boolean?,
        cellularBlockCurrentlyActive: Boolean,
        inEmergencyRestoreWindow: Boolean,
        hasActiveCall: Boolean
    ): SlotRuntimeReconcileAction {
        val needsCellular = persistedCellularBlocked &&
            !inEmergencyRestoreWindow &&
            !hasActiveCall &&
            !cellularBlockCurrentlyActive &&
            modemCurrentlyEnabled == true

        val needsVoWifi = persistedVoWifiEnabled && (
            !voWifiControllerCreated ||
                (voWifiHasUsableTransport && !voWifiImsServiceBound)
            )

        return when {
            needsCellular && needsVoWifi -> SlotRuntimeReconcileAction.RECONCILE_CELLULAR_THEN_VOWIFI
            needsCellular -> SlotRuntimeReconcileAction.RECONCILE_CELLULAR_ONLY
            needsVoWifi -> SlotRuntimeReconcileAction.RECONCILE_VOWIFI_ONLY
            else -> SlotRuntimeReconcileAction.NO_OP
        }
    }
}

data class ActiveTransportBinding(
    val tech: Int,
    val networkHandle: Long,
    val addressFingerprint: String,
    val isValidatedAtConnect: Boolean,
    val vpnActiveAtConnect: Boolean,
    val vpnBypassEnabled: Boolean
) {
    fun matchesTarget(
        targetTech: Int,
        targetHandle: Long,
        targetFingerprint: String,
        vpnActiveNow: Boolean,
        vpnBypassNow: Boolean
    ): Boolean {
        if (tech != targetTech) return false
        if (networkHandle != targetHandle) return false
        if (addressFingerprint != targetFingerprint) return false
        if (vpnBypassEnabled != vpnBypassNow) return false
        // When NOT bypassing VPN, toggling VPN changes the default route so the binding is stale.
        // When bypassing VPN via Network.bindSocket(), toggling VPN does NOT affect our bound socket!
        if (!vpnBypassNow && vpnActiveAtConnect != vpnActiveNow) return false
        return true
    }
}

object VoWiFiBackoffPolicy {
    private val DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)

    fun delayMsForFailureCount(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 1) return DELAYS_MS[0]
        val idx = (consecutiveFailures - 1).coerceIn(0, DELAYS_MS.lastIndex)
        return DELAYS_MS[idx]
    }
}

object VoWiFiHandoffDecider {

    fun decide(
        slotEnabled: Boolean,
        engineState: SlotEngineState,
        activeBinding: ActiveTransportBinding?,
        hasActiveCall: Boolean,
        recommendedTech: Int,
        recommendedHandle: Long?,
        recommendedFingerprint: String?,
        recommendedValidated: Boolean,
        vpnActiveNow: Boolean,
        vpnBypassNow: Boolean,
        currentNetworkStillAliveWithSameIp: Boolean
    ): NetworkChangeAction {
        if (!slotEnabled || engineState == SlotEngineState.DISABLED) {
            return NetworkChangeAction.NO_OP
        }

        val hasUsableTarget =
            recommendedTech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE &&
                recommendedHandle != null &&
                recommendedFingerprint != null

        if (!hasUsableTarget) {
            return if (engineState == SlotEngineState.WAITING_NETWORK) {
                NetworkChangeAction.NO_OP
            } else {
                NetworkChangeAction.TEARDOWN_TO_WAITING
            }
        }

        val targetHandle = recommendedHandle!!
        val targetFp = recommendedFingerprint!!

        return when (engineState) {
            SlotEngineState.WAITING_NETWORK -> NetworkChangeAction.START_CONNECT

            SlotEngineState.RECONNECTING_BACKOFF -> {
                val prev = activeBinding
                if (prev == null) {
                    NetworkChangeAction.START_CONNECT
                } else {
                    val sameTransport = prev.matchesTarget(
                        recommendedTech, targetHandle, targetFp, vpnActiveNow, vpnBypassNow
                    )
                    val newlyValidated = !prev.isValidatedAtConnect && recommendedValidated
                    if (!sameTransport || newlyValidated) {
                        // A different network, new IP, VPN change, or Wi-Fi validation arrived:
                        // cancel backoff and retry immediately!
                        NetworkChangeAction.START_CONNECT
                    } else {
                        // Exact same network that just failed: honor exponential backoff timer.
                        NetworkChangeAction.NO_OP
                    }
                }
            }

            SlotEngineState.CONNECTING_EPDG,
            SlotEngineState.REGISTERING_IMS,
            SlotEngineState.REGISTERED -> {
                val cur = activeBinding
                if (cur != null && cur.matchesTarget(
                        recommendedTech, targetHandle, targetFp, vpnActiveNow, vpnBypassNow
                    )
                ) {
                    NetworkChangeAction.NO_OP
                } else if (hasActiveCall && currentNetworkStillAliveWithSameIp &&
                    (cur == null || cur.vpnBypassEnabled == vpnBypassNow)
                ) {
                    // Do not drop an in-progress voice call when a better network (e.g. Wi-Fi)
                    // appears while our current underlying network + IP is still healthy!
                    NetworkChangeAction.DEFER_HANDOFF_DURING_CALL
                } else {
                    NetworkChangeAction.RECONNECT_NOW
                }
            }

            SlotEngineState.DISABLED -> NetworkChangeAction.NO_OP
        }
    }
}

object SipReasonMapper {
    fun toImsReasonCode(sipStatusCode: Int): Int = when (sipStatusCode) {
        200 -> ImsReasonInfo.CODE_USER_TERMINATED_BY_REMOTE
        403 -> ImsReasonInfo.CODE_SIP_FORBIDDEN
        404 -> ImsReasonInfo.CODE_SIP_NOT_FOUND
        408 -> ImsReasonInfo.CODE_SIP_REQUEST_TIMEOUT
        480 -> ImsReasonInfo.CODE_SIP_TEMPRARILY_UNAVAILABLE
        484 -> ImsReasonInfo.CODE_SIP_BAD_ADDRESS
        486, 600 -> ImsReasonInfo.CODE_SIP_BUSY
        487 -> ImsReasonInfo.CODE_SIP_REQUEST_CANCELLED
        488 -> ImsReasonInfo.CODE_SIP_NOT_ACCEPTABLE
        500 -> ImsReasonInfo.CODE_SIP_SERVER_INTERNAL_ERROR
        503 -> ImsReasonInfo.CODE_SIP_SERVICE_UNAVAILABLE
        504 -> ImsReasonInfo.CODE_SIP_SERVER_TIMEOUT
        603 -> ImsReasonInfo.CODE_SIP_USER_REJECTED
        in 400..499 -> ImsReasonInfo.CODE_SIP_CLIENT_ERROR
        in 500..599 -> ImsReasonInfo.CODE_SIP_SERVER_ERROR
        in 600..699 -> ImsReasonInfo.CODE_SIP_GLOBAL_ERROR
        else -> ImsReasonInfo.CODE_LOCAL_CALL_TERMINATED
    }
}

/**
 * Pure-JVM thread-safe call lifecycle transition guard used by SoftImsCallSessionImpl.
 * Guarantees once-only termination and strict state machine legality under concurrent SIP/UI events.
 */
class CallSessionStateMachine(isIncoming: Boolean) {
    companion object {
        const val STATE_IDLE = 0
        const val STATE_INITIATED = 1
        const val STATE_NEGOTIATING = 2
        const val STATE_ESTABLISHED = 4
        const val STATE_TERMINATING = 7
        const val STATE_TERMINATED = 8
    }

    private val lock = Any()
    private var state: Int = if (isIncoming) STATE_INITIATED else STATE_IDLE
    private var terminatedOnce: Boolean = false
    private var closedOnce: Boolean = false
    private var held: Boolean = false

    fun currentState(): Int = synchronized(lock) { state }
    fun isInCall(): Boolean = synchronized(lock) { state == STATE_ESTABLISHED || state == STATE_NEGOTIATING }
    fun isTerminated(): Boolean = synchronized(lock) {
        state == STATE_TERMINATED || state == STATE_TERMINATING || terminatedOnce || closedOnce
    }
    fun isHeld(): Boolean = synchronized(lock) { held }

    fun tryStartOutgoing(): Boolean = synchronized(lock) {
        if (state != STATE_IDLE || terminatedOnce || closedOnce) return false
        state = STATE_INITIATED
        true
    }

    fun tryProgressing(): Boolean = synchronized(lock) {
        if (terminatedOnce || closedOnce) return false
        if (state != STATE_INITIATED) return false
        state = STATE_NEGOTIATING
        true
    }

    fun tryEstablishFromOutgoing(): Boolean = synchronized(lock) {
        if (terminatedOnce || closedOnce) return false
        if (state != STATE_INITIATED && state != STATE_NEGOTIATING) return false
        state = STATE_ESTABLISHED
        true
    }

    fun tryAcceptIncoming(): Boolean = synchronized(lock) {
        if (terminatedOnce || closedOnce) return false
        if (state != STATE_INITIATED) return false
        state = STATE_ESTABLISHED
        true
    }

    fun tryHold(): Boolean = synchronized(lock) {
        if (terminatedOnce || closedOnce || state != STATE_ESTABLISHED || held) return false
        held = true
        true
    }

    fun tryResume(): Boolean = synchronized(lock) {
        if (terminatedOnce || closedOnce || state != STATE_ESTABLISHED || !held) return false
        held = false
        true
    }

    /** Returns true strictly ONCE across all concurrent terminate/reject/remote-BYE/forceTerminate calls. */
    fun tryTerminate(): Boolean = synchronized(lock) {
        state = STATE_TERMINATED
        if (terminatedOnce) return false
        terminatedOnce = true
        true
    }

    /** Returns true strictly ONCE on close(). */
    fun tryClose(): Boolean = synchronized(lock) {
        state = STATE_TERMINATED
        terminatedOnce = true
        if (closedOnce) return false
        closedOnce = true
        true
    }
}

interface SmsTransportBridge {
    fun sendRawMoSms(smscInput: String, rawSubmitTpdu: ByteArray): ImsSipClient.RawMoSmsSubmitResult
    fun sendMtRpAck(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int)
    fun sendMtRpError(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int, rpCause: Int = 41)
}

interface CallTransportBridge {
    fun placeCall(destNumber: String): String?
    fun answerIncomingCall(sipCallId: String): Boolean
    fun hangupOrRejectCall(sipCallId: String?)
    fun setCallHold(sipCallId: String, hold: Boolean)
    fun setCallMuted(sipCallId: String, muted: Boolean)
    fun sendDtmf(sipCallId: String, digit: Char)
}

data class SlotStatusSnapshot(
    val slotId: Int,
    val subId: Int,
    val enabled: Boolean,
    val boundToImsService: Boolean,
    val engineState: SlotEngineState,
    val activeTech: Int,
    val imsLocalIp: String,
    val pcscfIp: String,
    val associatedNumber: String,
    val lastError: String,
    val activeCalls: Int,
    val pendingHandoff: Boolean,
    val mockLoopbackMode: Boolean,
    val carrierOverrideActive: Boolean = boundToImsService
) {
    val isStandbyOnStockIms: Boolean
        get() = enabled && engineState == SlotEngineState.WAITING_NETWORK && !carrierOverrideActive
}
