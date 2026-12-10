package io.github.anyims.ims

import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Adapter around an active [AnyImsNetworkService] slot provider so [IwlanServiceStateCoordinator]
 * remains pure-JVM testable without Android Binder dependencies.
 */
interface IwlanNetworkProviderAdapter {
    fun notifyNetworkRegistrationInfoChanged()
}

/**
 * Adapter around an active [AnyImsQualifiedNetworksService] slot provider.
 */
interface IwlanQnsProviderAdapter {
    fun updateIwlanPreferred(iwlanPreferred: Boolean)
}

/**
 * Lightweight handle for cancelling scheduled debounced re-notification tasks.
 */
fun interface IwlanScheduledHandle {
    fun cancel()
}

/**
 * Scheduler abstraction for debounced/settle IWLAN notifications.
 */
fun interface IwlanDelayedScheduler {
    fun schedule(delayMs: Long, task: Runnable): IwlanScheduledHandle
}

/**
 * Per-slot coordinator bridging AnyIMS's IMS registration state ([SoftImsRegistrationImpl])
 * to Android Telephony's WLAN [android.telephony.NetworkService] and
 * [android.telephony.data.QualifiedNetworksService].
 *
 * Why both services and strict ordering are required (AOSP Android 14–16):
 * - When cellular is out-of-service or powered off (Cellular Search Block, Airplane Mode + Wi-Fi,
 *   or no-signal areas), `GsmCdmaPhone.mergeVoiceServiceStates()` promotes `imsSs == IN_SERVICE`
 *   to voice `STATE_IN_SERVICE` ONLY if `baseSs.getDataRegistrationState() == STATE_IN_SERVICE`.
 * - `ServiceStateTracker.combinePsRegistrationStates()` sets `dataRegState = STATE_IN_SERVICE`
 *   from WLAN PS registration ONLY when BOTH:
 *     1) `AccessNetworksManager.isAnyApnOnIwlan()` is `true` (via QNS), AND
 *     2) WLAN `NetworkService` reports `REGISTRATION_STATE_HOME` + `NETWORK_TYPE_IWLAN`.
 * - Furthermore, `ServiceStateTracker`'s `onPreferredTransportChanged` callback does NOT re-run
 *   `combinePsRegistrationStates()`, so QNS MUST be updated BEFORE `NetworkService` triggers
 *   `notifyNetworkRegistrationInfoChanged()`, plus a short debounced follow-up notify ensures
 *   cross-Binder Handler ordering settles cleanly.
 */
class IwlanServiceStateCoordinator(
    private val scheduler: IwlanDelayedScheduler,
    private val logger: (String) -> Unit = {}
) {
    companion object {
        const val FOLLOW_UP_NOTIFY_DELAY_MS = 200L
        const val BIND_SETTLE_NOTIFY_DELAY_MS = 150L
        const val BIND_RETRY_NOTIFY_DELAY_MS = 500L
        const val REPUBLISH_SETTLE_DELAY_MS = 600L
    }

    private class SlotEntry {
        val lock = Any()
        @Volatile
        var registered: Boolean = false
        var generation: Long = 0L
        var networkProvider: IwlanNetworkProviderAdapter? = null
        var qnsProvider: IwlanQnsProviderAdapter? = null
        val pendingTasks = mutableListOf<IwlanScheduledHandle>()

        fun cancelPendingLocked() {
            for (handle in pendingTasks) {
                try {
                    handle.cancel()
                } catch (_: Throwable) {
                }
            }
            pendingTasks.clear()
        }
    }

    private val slots = ConcurrentHashMap<Int, SlotEntry>()

    private fun entryFor(slotId: Int): SlotEntry =
        slots.computeIfAbsent(slotId) { SlotEntry() }

    /**
     * Lock-free read used by [AnyImsNetworkService] when `ServiceStateTracker` polls WLAN PS state.
     */
    fun isSlotRegistered(slotId: Int): Boolean =
        slots[slotId]?.registered == true

    /**
     * Updates the VoWiFi registration state for [slotId].
     *
     * On transition to `true`, pushes QNS IWLAN preference first, notifies `NetworkService`,
     * and schedules one debounced follow-up notify so `AccessNetworksManager` has processed the
     * QNS update before `ServiceStateTracker.combinePsRegistrationStates()` runs.
     *
     * On transition to `false`, cancels any pending follow-ups, clears QNS preference, and
     * notifies `NetworkService` so `ServiceState` immediately reverts to WWAN state.
     */
    fun setSlotRegistered(slotId: Int, registered: Boolean) {
        if (slotId < 0) return
        val entry = entryFor(slotId)
        val qns: IwlanQnsProviderAdapter?
        val net: IwlanNetworkProviderAdapter?
        val gen: Long

        synchronized(entry.lock) {
            if (entry.registered == registered) {
                if (!registered) {
                    entry.cancelPendingLocked()
                }
                return
            }
            entry.registered = registered
            entry.generation++
            entry.cancelPendingLocked()
            qns = entry.qnsProvider
            net = entry.networkProvider
            gen = entry.generation
        }

        logger("slot=$slotId registered=$registered (qns=${qns != null}, net=${net != null})")

        // 1. Update QNS FIRST so AccessNetworksManager.isAnyApnOnIwlan() matches before SST polls.
        safeInvokeQns(slotId, qns, registered)

        // 2. Immediately notify NetworkService so ServiceStateTracker polls WLAN PS state.
        safeInvokeNet(slotId, net)

        // 3. When entering registered state, schedule one follow-up notify after cross-Binder
        //    QNS handling completes on AccessNetworksManager's Handler thread.
        if (registered && net != null) {
            scheduleGuardedNetNotify(slotId, entry, gen, net, FOLLOW_UP_NOTIFY_DELAY_MS)
        }
    }

    /**
     * Re-asserts QNS + NetworkService notifications if [slotId] is currently registered.
     * Used when Cellular Search Block activates while VoWiFi is already registered (guards
     * against `RADIO_POWER_OFF` / `MODEM_DISABLE` transition poll races).
     * Complete no-op when [slotId] is not registered.
     */
    fun republishIfRegistered(slotId: Int) {
        if (slotId < 0) return
        val entry = slots[slotId] ?: return
        val qns: IwlanQnsProviderAdapter?
        val net: IwlanNetworkProviderAdapter?
        val gen: Long

        synchronized(entry.lock) {
            if (!entry.registered) return
            entry.generation++
            entry.cancelPendingLocked()
            qns = entry.qnsProvider
            net = entry.networkProvider
            gen = entry.generation
        }

        logger("slot=$slotId republishIfRegistered (qns=${qns != null}, net=${net != null})")

        safeInvokeQns(slotId, qns, true)
        safeInvokeNet(slotId, net)
        if (net != null) {
            scheduleGuardedNetNotify(slotId, entry, gen, net, FOLLOW_UP_NOTIFY_DELAY_MS)
            scheduleGuardedNetNotify(slotId, entry, gen, net, REPUBLISH_SETTLE_DELAY_MS)
        }
    }

    /**
     * Attaches a newly created [AnyImsQualifiedNetworksService] provider for [slotId] and
     * immediately replays the slot's current IWLAN preference.
     */
    fun attachQnsProvider(slotId: Int, provider: IwlanQnsProviderAdapter) {
        if (slotId < 0) return
        val entry = entryFor(slotId)
        val registered: Boolean
        val net: IwlanNetworkProviderAdapter?
        val gen: Long

        synchronized(entry.lock) {
            entry.qnsProvider = provider
            registered = entry.registered
            net = entry.networkProvider
            if (registered) {
                entry.generation++
                entry.cancelPendingLocked()
            }
            gen = entry.generation
        }

        logger("slot=$slotId QNS provider attached (registered=$registered, net=${net != null})")

        // Always replay current preference immediately on attach (including false -> emptyList()).
        safeInvokeQns(slotId, provider, registered)

        // If already registered, also nudge NetworkService so SST re-runs combinePsRegistrationStates()
        // after AccessNetworksManager processes the QNS update.
        if (registered && net != null) {
            safeInvokeNet(slotId, net)
            scheduleGuardedNetNotify(slotId, entry, gen, net, FOLLOW_UP_NOTIFY_DELAY_MS)
        }
    }

    /**
     * Detaches a closed QNS provider for [slotId] using identity matching so a stale `close()`
     * cannot clobber a freshly bound provider.
     */
    fun detachQnsProvider(slotId: Int, provider: IwlanQnsProviderAdapter) {
        val entry = slots[slotId] ?: return
        var detached = false
        synchronized(entry.lock) {
            if (entry.qnsProvider === provider) {
                entry.qnsProvider = null
                detached = true
            }
        }
        if (detached) {
            logger("slot=$slotId QNS provider detached")
        }
    }

    /**
     * Attaches a newly created [AnyImsNetworkService] provider for [slotId].
     *
     * Note: AOSP `NetworkRegistrationManager.onServiceConnected()` calls
     * `createNetworkServiceProvider(slotId)` followed by `registerForNetworkRegistrationInfoChanged()`.
     * Scheduling settle notifies (150ms and 500ms) guarantees the framework callback is registered
     * before `notifyNetworkRegistrationInfoChanged()` fires when binding occurs after VoWiFi
     * has already registered.
     */
    fun attachNetworkProvider(slotId: Int, provider: IwlanNetworkProviderAdapter) {
        if (slotId < 0) return
        val entry = entryFor(slotId)
        val registered: Boolean
        val qns: IwlanQnsProviderAdapter?
        val gen: Long

        synchronized(entry.lock) {
            entry.networkProvider = provider
            registered = entry.registered
            qns = entry.qnsProvider
            entry.generation++
            entry.cancelPendingLocked()
            gen = entry.generation
        }

        logger("slot=$slotId NetworkService provider attached (registered=$registered, qns=${qns != null})")

        if (registered) {
            safeInvokeQns(slotId, qns, true)
            scheduleGuardedNetNotify(slotId, entry, gen, provider, BIND_SETTLE_NOTIFY_DELAY_MS)
            scheduleGuardedNetNotify(slotId, entry, gen, provider, BIND_RETRY_NOTIFY_DELAY_MS)
        }
    }

    /**
     * Detaches a closed NetworkService provider for [slotId] using identity matching.
     */
    fun detachNetworkProvider(slotId: Int, provider: IwlanNetworkProviderAdapter) {
        val entry = slots[slotId] ?: return
        var detached = false
        synchronized(entry.lock) {
            if (entry.networkProvider === provider) {
                entry.networkProvider = null
                entry.cancelPendingLocked()
                detached = true
            }
        }
        if (detached) {
            logger("slot=$slotId NetworkService provider detached")
        }
    }

    private fun scheduleGuardedNetNotify(
        slotId: Int,
        entry: SlotEntry,
        expectedGen: Long,
        expectedProvider: IwlanNetworkProviderAdapter,
        delayMs: Long
    ) {
        val handle = scheduler.schedule(delayMs) {
            val shouldFire = synchronized(entry.lock) {
                entry.registered &&
                    entry.generation == expectedGen &&
                    entry.networkProvider === expectedProvider
            }
            if (shouldFire) {
                safeInvokeNet(slotId, expectedProvider)
            }
        }
        synchronized(entry.lock) {
            if (entry.registered &&
                entry.generation == expectedGen &&
                entry.networkProvider === expectedProvider
            ) {
                entry.pendingTasks.add(handle)
            } else {
                try {
                    handle.cancel()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun safeInvokeQns(slotId: Int, provider: IwlanQnsProviderAdapter?, preferred: Boolean) {
        if (provider == null) return
        try {
            provider.updateIwlanPreferred(preferred)
        } catch (t: Throwable) {
            logger("slot=$slotId QNS updateIwlanPreferred($preferred) failed: ${t.message}")
        }
    }

    private fun safeInvokeNet(slotId: Int, provider: IwlanNetworkProviderAdapter?) {
        if (provider == null) return
        try {
            provider.notifyNetworkRegistrationInfoChanged()
        } catch (t: Throwable) {
            logger("slot=$slotId NetworkService notifyNetworkRegistrationInfoChanged failed: ${t.message}")
        }
    }
}

/**
 * Process-wide singleton bridge connecting [SoftImsRegistrationImpl], [VoWiFiSessionManager],
 * [io.github.anyims.poc.CarrierConfigHelper], [AnyImsNetworkService], and
 * [AnyImsQualifiedNetworksService].
 */
object IwlanServiceStateBridge {
    private const val TAG = "IwlanBridge"

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AnyIMS-IwlanBridge").apply { isDaemon = true }
    }

    private val coordinator = IwlanServiceStateCoordinator(
        scheduler = IwlanDelayedScheduler { delayMs, task ->
            val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            IwlanScheduledHandle { future.cancel(false) }
        },
        logger = { msg -> AnyImsLog.i(TAG, msg) }
    )

    fun isSlotRegistered(slotId: Int): Boolean = coordinator.isSlotRegistered(slotId)

    fun setSlotRegistered(slotId: Int, registered: Boolean) =
        coordinator.setSlotRegistered(slotId, registered)

    fun republishIfRegistered(slotId: Int) =
        coordinator.republishIfRegistered(slotId)

    fun attachQnsProvider(slotId: Int, provider: IwlanQnsProviderAdapter) =
        coordinator.attachQnsProvider(slotId, provider)

    fun detachQnsProvider(slotId: Int, provider: IwlanQnsProviderAdapter) =
        coordinator.detachQnsProvider(slotId, provider)

    fun attachNetworkProvider(slotId: Int, provider: IwlanNetworkProviderAdapter) =
        coordinator.attachNetworkProvider(slotId, provider)

    fun detachNetworkProvider(slotId: Int, provider: IwlanNetworkProviderAdapter) =
        coordinator.detachNetworkProvider(slotId, provider)
}
