package io.github.anyims.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.github.anyims.poc.CarrierConfigHelper
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM classifier deciding whether a static telephony broadcast should wake and reconcile
 * SIM card profiles and/or priority-based automatic default data SIM switching.
 */
enum class SimWakeDispatchKind {
    IGNORE,
    SYNC_PROFILES_AND_DATA,
    EVALUATE_DATA_AFTER_PROFILE_CHECK
}

data class SimWakeDecision(
    val kind: SimWakeDispatchKind,
    val settleDelayMs: Long = 0L,
    val reason: String = ""
)

object SimEventWakePolicy {
    const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
    const val ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED =
        "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"
    const val ACTION_CARRIER_CONFIG_CHANGED = "android.telephony.action.CARRIER_CONFIG_CHANGED"

    private const val SETTLE_READY_MS = 350L
    private const val SETTLE_ABSENT_MS = 600L
    private const val SETTLE_CARRIER_CONFIG_MS = 300L
    private const val SETTLE_DDS_MS = 300L

    fun classifyBroadcast(
        action: String?,
        simStateExtra: String? = null,
        slotId: Int = -1,
        subId: Int = -1
    ): SimWakeDecision {
        return when (action) {
            ACTION_SIM_STATE_CHANGED -> {
                val state = simStateExtra?.trim().orEmpty()
                when (state) {
                    "LOADED", "READY" -> SimWakeDecision(
                        kind = SimWakeDispatchKind.SYNC_PROFILES_AND_DATA,
                        settleDelayMs = SETTLE_READY_MS,
                        reason = "wake:simState($state)"
                    )
                    "ABSENT", "NOT_READY", "CARD_IO_ERROR", "CARD_RESTRICTED" -> SimWakeDecision(
                        kind = SimWakeDispatchKind.SYNC_PROFILES_AND_DATA,
                        settleDelayMs = SETTLE_ABSENT_MS,
                        reason = "wake:simState($state)"
                    )
                    else -> SimWakeDecision(SimWakeDispatchKind.IGNORE)
                }
            }

            ACTION_CARRIER_CONFIG_CHANGED -> {
                if (slotId >= 0 || subId >= 0) {
                    SimWakeDecision(
                        kind = SimWakeDispatchKind.SYNC_PROFILES_AND_DATA,
                        settleDelayMs = SETTLE_CARRIER_CONFIG_MS,
                        reason = "wake:carrierConfig(s$slotId/sub$subId)"
                    )
                } else {
                    SimWakeDecision(SimWakeDispatchKind.IGNORE)
                }
            }

            ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED -> SimWakeDecision(
                kind = SimWakeDispatchKind.EVALUATE_DATA_AFTER_PROFILE_CHECK,
                settleDelayMs = SETTLE_DDS_MS,
                reason = "wake:defaultDataChanged"
            )

            else -> SimWakeDecision(SimWakeDispatchKind.IGNORE)
        }
    }
}

/**
 * Direct-Boot-aware static BroadcastReceiver that wakes `io.github.anyims` when EasyEUICC /
 * system eSIM switches, physical SIM swaps, or default data SIM changes occur while the app
 * process is not running (e.g., after LMK/OEM cleanup while `AnyImsService` is unbound).
 *
 * Uses `goAsync()` + a short bounded partial WakeLock on a dedicated serialized worker so both
 * [SimProfileManager] (per-card VoWiFi + cellular-search-block reconciliation) and
 * [AutoDataSimController] (priority-based DDS switching) complete cleanly before the process
 * returns to idle.
 */
class SimEventWakeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SimWakeRecv"
        private const val WAKELOCK_TIMEOUT_MS = 10_000L
        private const val EXTRA_SLOT_INDEX = "android.telephony.extra.SLOT_INDEX"
        private const val EXTRA_SUBSCRIPTION_INDEX = "android.telephony.extra.SUBSCRIPTION_INDEX"

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AnyIMS-SimWake").apply { isDaemon = true }
        }
        private val latestWakeSeq = AtomicLong(0L)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val simState = intent.getStringExtra("ss")
        val slotId = extractSlotIndex(intent)
        val subId = intent.getIntExtra(EXTRA_SUBSCRIPTION_INDEX, -1)

        val decision = SimEventWakePolicy.classifyBroadcast(
            action = action,
            simStateExtra = simState,
            slotId = slotId,
            subId = subId
        )
        if (decision.kind == SimWakeDispatchKind.IGNORE) return

        // Never race BootReceiver during initial boot restore
        if (BootReceiver.isBootRestoreInProgress()) return

        val appCtx = context.applicationContext

        // Fast-path suppression for our own self-induced broadcasts when already running
        if (decision.kind == SimWakeDispatchKind.EVALUATE_DATA_AFTER_PROFILE_CHECK &&
            AutoDataSimController.isRecentSelfEchoNow(appCtx)
        ) {
            return
        }
        if (action == SimEventWakePolicy.ACTION_CARRIER_CONFIG_CHANGED &&
            SimProfileManager.isStarted() &&
            slotId >= 0 &&
            CarrierConfigHelper.isRecentSelfOverride(slotId) &&
            !SimProfileManager.hasCardMismatchPending(appCtx, slotId)
        ) {
            return
        }

        val mySeq = latestWakeSeq.incrementAndGet()
        val wakeLock = acquireShortWakeLock(appCtx)
        val pending = try {
            goAsync()
        } catch (t: Throwable) {
            releaseQuietly(wakeLock)
            throw t
        }

        try {
            worker.execute {
                try {
                    if (mySeq != latestWakeSeq.get()) {
                        return@execute
                    }
                    AnyImsLog.init(appCtx)
                    VoWiFiSessionManager.ensureInitialized(appCtx)

                    if (decision.settleDelayMs > 0L) {
                        try {
                            Thread.sleep(decision.settleDelayMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return@execute
                        }
                    }
                    if (mySeq != latestWakeSeq.get() || BootReceiver.isBootRestoreInProgress()) {
                        return@execute
                    }

                    AnyImsLog.i(TAG, "Handling static wake broadcast: ${decision.reason}")
                    when (decision.kind) {
                        SimWakeDispatchKind.SYNC_PROFILES_AND_DATA -> {
                            SimProfileManager.syncActiveSlotsNow(appCtx, decision.reason)
                            AutoDataSimController.evaluateForWakeBlocking(
                                context = appCtx,
                                trigger = AutoDataTrigger.SIM_EVENT,
                                reason = decision.reason
                            )
                        }

                        SimWakeDispatchKind.EVALUATE_DATA_AFTER_PROFILE_CHECK -> {
                            if (!SimProfileManager.hasCompletedAnySyncInProcess() ||
                                SimProfileManager.hasAnyCardMismatchPending(appCtx)
                            ) {
                                SimProfileManager.syncActiveSlotsNow(appCtx, decision.reason)
                            }
                            AutoDataSimController.evaluateForWakeBlocking(
                                context = appCtx,
                                trigger = AutoDataTrigger.DEFAULT_DATA_CHANGED,
                                reason = decision.reason
                            )
                        }

                        SimWakeDispatchKind.IGNORE -> Unit
                    }
                } catch (t: Throwable) {
                    AnyImsLog.e(TAG, "Static SIM wake dispatch failed (${decision.reason})", t)
                } finally {
                    releaseQuietly(wakeLock)
                    try {
                        pending.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "Failed queuing static SIM wake (${decision.reason})", t)
            releaseQuietly(wakeLock)
            try {
                pending.finish()
            } catch (_: Throwable) {
            }
        }
    }

    private fun extractSlotIndex(intent: Intent): Int {
        val extras = listOf(EXTRA_SLOT_INDEX, "phone", "slot")
        for (key in extras) {
            if (intent.hasExtra(key)) {
                val idx = intent.getIntExtra(key, -1)
                if (idx >= 0) return idx
            }
        }
        return -1
    }

    private fun acquireShortWakeLock(appCtx: Context): PowerManager.WakeLock? {
        return try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyIMS:SimEventWake")?.apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseQuietly(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock != null && wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (_: Throwable) {
        }
    }
}
