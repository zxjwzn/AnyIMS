package io.github.anyims.ims

import android.net.Uri
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsRegistrationAttributes
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executor

/**
 * Thread-safe, actor-serialized IMS registration state machine for a single SIM slot.
 *
 * All state mutations and Android framework callbacks (onRegistering / onRegistered / onDeregistered)
 * are serialized on [runSerialized] to prevent split-brain or out-of-order Binder notifications
 * across Wi-Fi/Cellular handoffs, Airplane Mode toggles, and framework disableIms/resetIms calls.
 */
class SoftImsRegistrationImpl(
    private val slotId: Int,
    executor: Executor,
    private val runSerialized: (() -> Unit) -> Unit,
    private val canRegisterProvider: () -> Boolean
) : ImsRegistrationImplBase(executor) {

    enum class RegState {
        IDLE,
        REGISTERING,
        REGISTERED
    }

    @Volatile
    var state: RegState = RegState.IDLE
        private set

    val isRegistered: Boolean
        get() = state == RegState.REGISTERED

    @Volatile
    var currentTech: Int = REGISTRATION_TECH_NONE
        private set

    @Volatile
    var associatedNumber: String? = null
        private set

    fun reportRegistering(tech: Int) {
        runSerialized {
            if (!canRegisterProvider()) {
                AnyImsLog.w("Reg[s$slotId]", "Ignoring reportRegistering(${techName(tech)}): slot not enabled or removed")
                return@runSerialized
            }
            if (state == RegState.REGISTERED) {
                // Already registered: avoid sending onRegistering() during RAT handoff (e.g. IWLAN <-> CROSS_SIM)
                // because Telephony ServiceStateTracker interprets onRegistering() as a temporary loss of IMS.
                AnyImsLog.i("Reg[s$slotId]", "Already REGISTERED (${techName(currentTech)}); deferring handoff to onRegistered(${techName(tech)})")
                return@runSerialized
            }
            if (state == RegState.REGISTERING && currentTech == tech) {
                return@runSerialized
            }
            state = RegState.REGISTERING
            currentTech = tech
            AnyImsLog.i("Reg[s$slotId]", "-> onRegistering(tech=${techName(tech)})")
            try {
                onRegistering(tech)
            } catch (t: Throwable) {
                AnyImsLog.e("Reg[s$slotId]", "onRegistering failed", t)
            }
        }
    }

    fun reportRegistered(tech: Int, phoneNumber: String? = null, sipUri: String? = null) {
        runSerialized {
            if (!canRegisterProvider()) {
                AnyImsLog.w("Reg[s$slotId]", "Ignoring reportRegistered(${techName(tech)}): slot not enabled or removed")
                return@runSerialized
            }
            val prevState = state
            val prevTech = currentTech
            val prevNum = associatedNumber

            state = RegState.REGISTERED
            currentTech = tech
            if (!phoneNumber.isNullOrBlank()) {
                associatedNumber = phoneNumber
            }

            // Avoid redundant identical registration notifications unless tech or state changed
            if (prevState != RegState.REGISTERED || prevTech != tech) {
                try {
                    val attrs = ImsRegistrationAttributes.Builder(tech).build()
                    val label = if (prevState == RegState.REGISTERED) "RAT-handoff" else "registered"
                    AnyImsLog.i("Reg[s$slotId]", "-> onRegistered[$label](attrs: tech=${techName(tech)})")
                    onRegistered(attrs)
                } catch (t: Throwable) {
                    AnyImsLog.w("Reg[s$slotId]", "onRegistered(attrs) failed (${t.message}), falling back to int")
                    try {
                        onRegistered(tech)
                    } catch (t2: Throwable) {
                        AnyImsLog.e("Reg[s$slotId]", "onRegistered(int) fallback failed", t2)
                    }
                }
            }

            // Mirror IMS registration into WLAN NetworkService + QNS so ServiceStateTracker
            // reports DATA_IN_SERVICE (IWLAN) even when cellular is blocked or powered off.
            IwlanServiceStateBridge.setSlotRegistered(slotId, true)

            val effectiveNumber = associatedNumber
            if (!effectiveNumber.isNullOrBlank() && (prevState != RegState.REGISTERED || prevNum != effectiveNumber)) {
                val resolvedSip = sipUri?.takeIf { it.startsWith("sip:", ignoreCase = true) }
                    ?: "sip:$effectiveNumber@ims.anyims.local"
                val uris = arrayOf(
                    Uri.parse("tel:$effectiveNumber"),
                    Uri.parse(resolvedSip)
                )
                AnyImsLog.i("Reg[s$slotId]", "-> onSubscriberAssociatedUriChanged(${uris.joinToString()})")
                try {
                    onSubscriberAssociatedUriChanged(uris)
                } catch (t: Throwable) {
                    AnyImsLog.w("Reg[s$slotId]", "onSubscriberAssociatedUriChanged failed: ${t.message}")
                }
            }
        }
    }

    fun reportDeregistered(
        reasonCode: Int = ImsReasonInfo.CODE_LOCAL_POWER_OFF,
        msg: String = "Manual deregister",
        forceNotify: Boolean = false
    ) {
        runSerialized {
            IwlanServiceStateBridge.setSlotRegistered(slotId, false)
            if (state == RegState.IDLE && !forceNotify) {
                return@runSerialized
            }
            state = RegState.IDLE
            currentTech = REGISTRATION_TECH_NONE
            AnyImsLog.i("Reg[s$slotId]", "-> onDeregistered(code=$reasonCode, msg=$msg)")
            try {
                onDeregistered(ImsReasonInfo(reasonCode, 0, msg))
            } catch (t: Throwable) {
                AnyImsLog.e("Reg[s$slotId]", "onDeregistered failed", t)
            }
        }
    }

    /**
     * Synchronous deregister used during service teardown right before the executor shuts down.
     */
    fun forceDeregisterImmediate(reasonCode: Int, msg: String) {
        IwlanServiceStateBridge.setSlotRegistered(slotId, false)
        if (state == RegState.IDLE) return
        state = RegState.IDLE
        currentTech = REGISTRATION_TECH_NONE
        AnyImsLog.i("Reg[s$slotId]", "-> onDeregistered[teardown](code=$reasonCode, msg=$msg)")
        try {
            onDeregistered(ImsReasonInfo(reasonCode, 0, msg))
        } catch (t: Throwable) {
            AnyImsLog.e("Reg[s$slotId]", "onDeregistered[teardown] failed", t)
        }
    }

    companion object {
        fun techName(tech: Int): String = when (tech) {
            REGISTRATION_TECH_LTE -> "LTE(0)"
            REGISTRATION_TECH_IWLAN -> "IWLAN(1)"
            REGISTRATION_TECH_CROSS_SIM -> "CROSS_SIM(2)"
            REGISTRATION_TECH_NR -> "NR(3)"
            REGISTRATION_TECH_NONE -> "NONE(-1)"
            else -> "TECH($tech)"
        }
    }
}
