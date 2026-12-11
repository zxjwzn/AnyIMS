package io.github.anyims.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.DeleteProfileOutcome
import io.github.anyims.config.DeleteProfileStatus
import io.github.anyims.config.SaveProfileOutcome
import io.github.anyims.config.SaveProfileStatus
import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimCardProfile
import io.github.anyims.config.SimProfileStore
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.ims.AnyImsService
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.util.AnyImsLog
import java.lang.reflect.Method
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime orchestrator for per-SIM/eSIM auto-memory, auto-switch, inactive eSIM discovery,
 * and profile management.
 *
 * Concurrency & Deadlock-Free Hierarchy:
 * - [serialExecutor] (`AnyIMS-SimProfile`) serializes all subscription scans, card switches,
 *   and profile saves.
 * - May synchronously invoke [VoWiFiSessionManager] and [CellularSearchController] (never the
 *   reverse).
 * - User/engine config mutations mirror into [SimProfileStore] directly via
 *   [recordSlotConfigMutation] under [SimProfileStore]'s leaf lock without blocking on
 *   [serialExecutor].
 * - Zero raw ICCID or raw IMSI values are ever written to [AnyImsLog].
 */
object SimProfileManager {
    private const val TAG = "SimProfile"
    private const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
    private const val DEBOUNCE_INIT_MS = 300L
    private const val DEBOUNCE_READY_MS = 450L
    private const val DEBOUNCE_ABSENT_MS = 700L
    private const val TRANSIENT_SWITCH_RETRY_DELAY_MS = 1_500L
    private const val MAX_TRANSIENT_SWITCH_RETRIES = 4

    private const val INITIAL_SUB_CALLBACK_SUPPRESS_WINDOW_MS = 1_000L

    private val started = AtomicBoolean(false)
    private val syncInProgress = AtomicBoolean(false)
    private val completedAnySyncInProcess = AtomicBoolean(false)
    private val suppressInitialSubCallback = AtomicBoolean(false)

    @Volatile
    private var observerRegisteredElapsedMs: Long = 0L

    @Volatile
    private var appContext: Context? = null

    private val serialExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AnyIMS-SimProfile").apply { isDaemon = true }
        }

    /** Live slotId -> active cardKey observed from Telephony (independent of boundCardKey). */
    private val activeSlotCardKeys = ConcurrentHashMap<Int, String>()

    /** Slots that have completed at least one non-transient sync in this process. */
    private val syncedSlotsInProcess = ConcurrentHashMap.newKeySet<Int>()

    /** Slots whose card switch was deferred due to active calls > 0. */
    private val deferredCallSwitchSlots = ConcurrentHashMap.newKeySet<Int>()

    /** Bounded per-slot retry count for transient EasyEUICC apply failures. */
    private val transientApplyRetryCounts = ConcurrentHashMap<Int, Int>()

    private val profilesListeners = CopyOnWriteArraySet<(SimProfilesSnapshot) -> Unit>()

    private val scheduleLock = Any()
    private var pendingSyncFuture: ScheduledFuture<*>? = null

    @Volatile
    private var lastEmittedSnapshot: SimProfilesSnapshot? = null

    @Volatile
    private var subscriptionsChangedListener: SubscriptionManager.OnSubscriptionsChangedListener? = null

    private val getAllSubscriptionInfoListMethod: Method? by lazy {
        try {
            SubscriptionManager::class.java.getMethod("getAllSubscriptionInfoList")
        } catch (t: Throwable) {
            AnyImsLog.i(TAG, "SubscriptionManager.getAllSubscriptionInfoList unavailable: ${t.message}")
            null
        }
    }

    private val simStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_SIM_STATE_CHANGED) return
            val ctx = appContext ?: context.applicationContext
            val state = intent.getStringExtra("ss").orEmpty()
            val delay = when (state) {
                "LOADED", "READY" -> DEBOUNCE_READY_MS
                "ABSENT", "NOT_READY", "CARD_IO_ERROR", "CARD_RESTRICTED" -> DEBOUNCE_ABSENT_MS
                else -> return
            }
            scheduleSync(ctx, "simState($state)", delayMs = delay)
        }
    }

    fun ensureStarted(context: Context) {
        ensureStartedInternal(context, scheduleInitialSync = true)
    }

    private fun ensureStartedInternal(context: Context, scheduleInitialSync: Boolean) {
        val ctx = context.applicationContext
        appContext = ctx
        AnyImsLog.init(ctx)
        AnyImsConfigStore.onSlotConfigSavedListener = { savedCtx, savedCfg ->
            recordSlotConfigMutation(savedCtx, savedCfg.slotId, savedCfg)
        }
        if (!started.compareAndSet(false, true)) return

        // Android invokes OnSubscriptionsChangedListener once immediately on registration.
        // Suppress that initial callback so boot pre-sync (scheduleInitialSync=false) cannot be
        // raced by a premature applyRuntime=true sync, and normal init doesn't double-sync.
        suppressInitialSubCallback.set(true)
        observerRegisteredElapsedMs = SystemClock.elapsedRealtime()
        registerReceiversAndObservers(ctx)
        if (scheduleInitialSync) {
            scheduleSync(ctx, "init", delayMs = DEBOUNCE_INIT_MS)
        }
        AnyImsLog.i(TAG, "SimProfileManager started (scheduleInitialSync=$scheduleInitialSync)")
    }

    /**
     * Cancels any queued debounced auto-sync (e.g. cold-start `"init"` queued by
     * `AnyImsApp.onCreate()`) so [BootReceiver] can run `syncActiveSlotsForBoot(..., applyRuntime=false)`
     * first without any premature runtime VoWiFi/cellular activation.
     */
    internal fun cancelPendingAutoSyncForBoot() {
        synchronized(scheduleLock) {
            pendingSyncFuture?.cancel(false)
            pendingSyncFuture = null
        }
    }

    // ---- Public UI & Query API ----

    fun getAllProfiles(context: Context): List<SimCardProfile> {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        return SimProfileStore.getAllProfiles(ctx)
    }

    fun getActiveSlotCardKeys(context: Context): Map<Int, String> {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        if (activeSlotCardKeys.isEmpty() && Looper.myLooper() != Looper.getMainLooper()) {
            refreshLiveActiveKeysQuick(ctx)
        }
        return LinkedHashMap(activeSlotCardKeys)
    }

    fun getProfile(context: Context, cardKey: String): SimCardProfile? {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        return SimProfileStore.getProfile(ctx, cardKey)
    }

    fun getActiveProfileForSlot(context: Context, slotId: Int): SimCardProfile? {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val cachedKey = activeSlotCardKeys[slotId]
        val activeKey = when {
            cachedKey != null -> cachedKey
            Looper.myLooper() != Looper.getMainLooper() && activeSlotCardKeys.isEmpty() ->
                refreshLiveActiveKeysQuick(ctx)[slotId] ?: SimProfileStore.getBoundCardKey(ctx, slotId)
            else -> SimProfileStore.getBoundCardKey(ctx, slotId)
        } ?: return null
        return SimProfileStore.getProfile(ctx, activeKey)
    }

    fun getSnapshot(context: Context): SimProfilesSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        return buildCurrentSnapshot(ctx)
    }

    fun isAutoSwitchEnabled(context: Context): Boolean {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        return SimProfileStore.isAutoSwitchEnabled(ctx)
    }

    fun setAutoSwitchEnabled(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val prev = SimProfileStore.isAutoSwitchEnabled(ctx)
        SimProfileStore.setAutoSwitchEnabled(ctx, enabled)
        AnyImsLog.i(TAG, "setAutoSwitchEnabled($enabled) (prev=$prev)")
        serialExecutor.execute {
            if (enabled) {
                syncActiveSlotsLocked(ctx, reason = "autoSwitchEnabled", applyRuntime = true)
            } else {
                emitSnapshotLocked(ctx, force = true)
            }
        }
    }

    fun addProfilesListener(listener: (SimProfilesSnapshot) -> Unit) {
        profilesListeners.add(listener)
    }

    fun removeProfilesListener(listener: (SimProfilesSnapshot) -> Unit) {
        profilesListeners.remove(listener)
    }

    /**
     * Persists edits to [profile] and, when [applyIfActive] is true and this card is currently
     * active in a SIM slot, applies changes to that slot with proper VoWiFi/cellular ordering.
     *
     * Call on a background executor (e.g. `UiExecutors.actionExecutor`) when `applyIfActive = true`.
     */
    fun saveProfile(
        context: Context,
        profile: SimCardProfile,
        applyIfActive: Boolean = true
    ): SaveProfileOutcome {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val normalized = profile.normalized()
        if (normalized.cardKey.isEmpty()) {
            return SaveProfileOutcome(SaveProfileStatus.FAILED_INVALID_KEY, normalized)
        }

        // Defensive main-thread guard: persist immediately and apply live changes asynchronously
        // so callers can never cause an ANR if they accidentally invoke saveProfile on main thread.
        if (applyIfActive && Looper.myLooper() == Looper.getMainLooper()) {
            val merged = mergePreservingMetadata(ctx, normalized)
            SimProfileStore.saveProfile(ctx, merged)
            val activeSlot = findActiveSlotForCardKeyQuick(ctx, merged.cardKey)
            serialExecutor.execute {
                saveProfileLocked(ctx, merged, applyIfActive = true)
            }
            return SaveProfileOutcome(
                status = if (activeSlot != null) SaveProfileStatus.SAVED_AND_APPLIED else SaveProfileStatus.SAVED_ONLY,
                profile = merged,
                appliedSlotId = activeSlot
            )
        }

        return try {
            serialExecutor.submit(Callable {
                saveProfileLocked(ctx, normalized, applyIfActive)
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "saveProfile(${SimCardIdentity.formatForLog(normalized.cardKey, normalized.iccidTail)}) failed", t)
            val fallback = SimProfileStore.getProfile(ctx, normalized.cardKey) ?: normalized
            SaveProfileOutcome(
                status = SaveProfileStatus.SAVED_PARTIAL_WARNING,
                profile = fallback,
                voWifiMessage = t.message.orEmpty()
            )
        }
    }

    /**
     * Deletes an inactive remembered card profile and records a tombstone so background
     * subscription discovery will not resurrect it unless re-inserted into a slot.
     * Refuses to delete a card that is currently active in any SIM slot.
     *
     * Serialized on [serialExecutor] with a fresh live Telephony active-slot check so deletion
     * can never race with [syncActiveSlotsLocked] or delete a newly inserted active card.
     */
    fun deleteProfile(context: Context, cardKey: String): DeleteProfileOutcome {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val key = cardKey.trim()
        if (key.isEmpty()) {
            return DeleteProfileOutcome(DeleteProfileStatus.NOT_FOUND, key)
        }

        // Defensive main-thread guard: avoid blocking main thread on serialExecutor/Telephony IPC
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val cachedActiveSlot = activeSlotCardKeys.entries.firstOrNull { it.value == key }?.key
            if (cachedActiveSlot != null) {
                return DeleteProfileOutcome(
                    status = DeleteProfileStatus.REFUSED_ACTIVE_CARD,
                    cardKey = key,
                    activeSlotId = cachedActiveSlot
                )
            }
            val exists = SimProfileStore.getProfile(ctx, key) != null
            if (!exists) {
                return DeleteProfileOutcome(DeleteProfileStatus.NOT_FOUND, key)
            }
            serialExecutor.execute { deleteProfileLocked(ctx, key) }
            return DeleteProfileOutcome(DeleteProfileStatus.DELETED, key)
        }

        return try {
            serialExecutor.submit(Callable {
                deleteProfileLocked(ctx, key)
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "deleteProfile(${SimCardIdentity.formatForLog(key)}) failed", t)
            DeleteProfileOutcome(DeleteProfileStatus.NOT_FOUND, key)
        }
    }

    private fun deleteProfileLocked(ctx: Context, key: String): DeleteProfileOutcome {
        val (activeBySlot, _) = readDeviceSubscriptions(ctx, includeInactive = false)
        updateLiveActiveKeysFromObservation(activeBySlot)

        val activeSlot = activeSlotCardKeys.entries.firstOrNull { it.value == key }?.key
        if (activeSlot != null) {
            AnyImsLog.i(TAG, "Refused deleting active card ${SimCardIdentity.formatForLog(key)} on slot=$activeSlot")
            return DeleteProfileOutcome(
                status = DeleteProfileStatus.REFUSED_ACTIVE_CARD,
                cardKey = key,
                activeSlotId = activeSlot
            )
        }

        val deleted = SimProfileStore.deleteProfile(ctx, key, markDismissed = true)
        if (!deleted) {
            return DeleteProfileOutcome(DeleteProfileStatus.NOT_FOUND, key)
        }
        AutoDataSimController.onProfileDeleted(ctx, key)
        AnyImsLog.i(TAG, "Deleted inactive card profile ${SimCardIdentity.formatForLog(key)}")
        emitSnapshotLocked(ctx, force = true)
        return DeleteProfileOutcome(DeleteProfileStatus.DELETED, key)
    }

    /**
     * Synchronously scans active & inactive subscriptions, reconciles card profiles, and applies
     * any switched card configuration. Call on a background executor.
     */
    fun syncActiveSlotsNow(context: Context, reason: String = "manual"): SimProfilesSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scheduleSync(ctx, reason, delayMs = 0L)
            return buildCurrentSnapshot(ctx)
        }
        return try {
            serialExecutor.submit(Callable {
                syncActiveSlotsLocked(ctx, reason = reason, applyRuntime = true)
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "syncActiveSlotsNow($reason) failed", t)
            buildCurrentSnapshot(ctx)
        }
    }

    // ---- Internal Engine Hooks ----

    /**
     * Invoked by [BootReceiver] BEFORE computing `cellularPlan` / `voWifiPlan`.
     * Updates [SimProfileStore] & [AnyImsConfigStore] for any SIM swapped while powered off
     * without prematurely kicking off runtime VoWiFi/modem operations (letting BootReceiver's
     * retry loop own early-boot bring-up cleanly).
     */
    internal fun syncActiveSlotsForBoot(context: Context, reason: String = "boot"): SimProfilesSnapshot {
        val ctx = context.applicationContext
        cancelPendingAutoSyncForBoot()
        ensureStartedInternal(ctx, scheduleInitialSync = false)
        cancelPendingAutoSyncForBoot()
        return try {
            serialExecutor.submit(Callable {
                cancelPendingAutoSyncForBoot()
                val snap = syncActiveSlotsLocked(ctx, reason = "boot:$reason", applyRuntime = false)
                cancelPendingAutoSyncForBoot()
                snap
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "syncActiveSlotsForBoot($reason) failed", t)
            buildCurrentSnapshot(ctx)
        }
    }

    internal fun isStarted(): Boolean = started.get()

    internal fun isSyncInProgress(): Boolean = syncInProgress.get()

    internal fun hasCompletedAnySyncInProcess(): Boolean = completedAnySyncInProcess.get()

    internal fun isSlotSyncedInCurrentProcess(slotId: Int): Boolean {
        return syncedSlotsInProcess.contains(slotId)
    }

    internal fun isSlotPendingCardSwitch(context: Context, slotId: Int, liveCardKey: String): Boolean {
        val ctx = context.applicationContext
        if (!SimProfileStore.isAutoSwitchEnabled(ctx)) return false
        if (deferredCallSwitchSlots.contains(slotId)) return false
        val bound = SimProfileStore.getBoundCardKey(ctx, slotId) ?: return false
        return bound != liveCardKey
    }

    internal fun hasAnyCardMismatchPending(context: Context): Boolean {
        val ctx = context.applicationContext
        if (!SimProfileStore.isAutoSwitchEnabled(ctx)) return false
        val modemCount = queryModemCount(ctx)
        for (slotId in 0 until modemCount) {
            if (hasCardMismatchPending(ctx, slotId)) return true
        }
        return false
    }

    /**
     * Mirrors a live `AnyImsConfigStore` mutation into the bound card's remembered profile
     * synchronously under [SimProfileStore]'s leaf lock (zero blocking on [serialExecutor]).
     *
     * Never writes to a mismatched live card or hijacks `boundCardKey` during `DEFER_ACTIVE_CALL`,
     * `autoSwitchEnabled == false`, or pre-debounce switch windows.
     */
    internal fun recordSlotConfigMutation(
        context: Context,
        slotId: Int,
        slotConfig: AnyImsConfigStore.SlotConfig
    ) {
        val ctx = context.applicationContext
        val liveActiveKey = activeSlotCardKeys[slotId]
        val boundKey = SimProfileStore.getBoundCardKey(ctx, slotId)
        val decision = SimProfileSwitchPolicy.decideConfigMutationTarget(
            boundCardKey = boundKey,
            liveActiveCardKey = liveActiveKey,
            autoSwitchEnabled = SimProfileStore.isAutoSwitchEnabled(ctx),
            isDeferredForActiveCall = deferredCallSwitchSlots.contains(slotId)
        )

        when (decision.action) {
            ConfigMutationTargetAction.UPDATE_BOUND_PROFILE -> {
                val targetKey = decision.targetCardKey ?: return
                val updated = SimProfileStore.updateProfileConfigIfPresent(
                    context = ctx,
                    cardKey = targetKey,
                    newConfig = SimCardConfig.fromSlotConfig(slotConfig)
                )
                if (updated != null) {
                    serialExecutor.execute {
                        emitSnapshotLocked(ctx, force = true)
                    }
                }
            }

            ConfigMutationTargetAction.SCHEDULE_SYNC_UNBOUND -> {
                scheduleSync(ctx, "configMutationUnbound(slot=$slotId)", delayMs = 150L)
            }

            ConfigMutationTargetAction.IGNORE_CARD_MISMATCH -> {
                if (decision.shouldScheduleSync) {
                    scheduleSync(ctx, "configMutationMismatch(slot=$slotId)", delayMs = 0L)
                }
            }
        }
    }

    internal fun onActiveCallCountChanged(slotId: Int, activeCalls: Int) {
        if (activeCalls > 0) return
        val ctx = appContext ?: return
        val shouldSync = if (slotId >= 0) {
            deferredCallSwitchSlots.contains(slotId)
        } else {
            deferredCallSwitchSlots.isNotEmpty()
        }
        if (shouldSync) {
            AnyImsLog.i(TAG, "Calls became idle (slot=$slotId) -> resuming deferred SIM profile switch")
            scheduleSync(ctx, "callIdle(slot=$slotId)", delayMs = 100L)
        }
    }

    /**
     * Lightweight, deadlock-free read-only check used by [CellularSearchController] SSR
     * reconciliation so a SIM/eSIM switch never gets clobbered by stale cellular-block retries.
     */
    internal fun hasCardMismatchPending(context: Context, slotId: Int): Boolean {
        val ctx = context.applicationContext
        if (!SimProfileStore.isAutoSwitchEnabled(ctx)) return false
        val bound = SimProfileStore.getBoundCardKey(ctx, slotId) ?: return false
        val sub = readActiveSubscriptionForSlot(ctx, slotId) ?: return false
        val key = sub.resolveCardKey() ?: return false
        return key != bound
    }

    internal fun scheduleSync(context: Context, reason: String, delayMs: Long = DEBOUNCE_READY_MS) {
        val ctx = context.applicationContext
        synchronized(scheduleLock) {
            pendingSyncFuture?.cancel(false)
            pendingSyncFuture = serialExecutor.schedule(
                {
                    try {
                        syncActiveSlotsLocked(ctx, reason = reason, applyRuntime = true)
                    } catch (t: Throwable) {
                        AnyImsLog.e(TAG, "Scheduled SIM profile sync ($reason) failed", t)
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS
            )
        }
    }

    // ---- Serialized Core Logic (runs strictly on serialExecutor) ----

    private fun saveProfileLocked(
        ctx: Context,
        incoming: SimCardProfile,
        applyIfActive: Boolean
    ): SaveProfileOutcome {
        val merged = mergePreservingMetadata(ctx, incoming)
        SimProfileStore.saveProfile(ctx, merged)

        // Refresh live active slot mapping before checking whether this card is currently inserted
        val (activeBySlot, _) = readDeviceSubscriptions(ctx)
        updateLiveActiveKeysFromObservation(activeBySlot)

        val activeSlotId = activeSlotCardKeys.entries.firstOrNull { it.value == merged.cardKey }?.key
        if (!applyIfActive || activeSlotId == null) {
            AnyImsLog.i(
                TAG,
                "Saved inactive profile ${SimCardIdentity.formatForLog(merged.cardKey, merged.iccidTail)} " +
                    "(label=${merged.effectiveLabel}, voWifi=${merged.config.enabled}, cellBlock=${merged.config.disableCellularSearch})"
            )
            emitSnapshotLocked(ctx, force = true)
            return SaveProfileOutcome(
                status = SaveProfileStatus.SAVED_ONLY,
                profile = merged,
                appliedSlotId = null
            )
        }

        val currentSlotCfg = SimCardConfig.fromSlotConfig(AnyImsConfigStore.load(ctx, activeSlotId))
        val applyOrder = SimProfileSwitchPolicy.decideApplyOrder(
            from = currentSlotCfg,
            to = merged.config,
            isCardSwitch = false
        )
        SimProfileStore.setBoundCardKey(ctx, activeSlotId, merged.cardKey)

        AnyImsLog.i(
            TAG,
            "Applying edited active profile ${SimCardIdentity.formatForLog(merged.cardKey, merged.iccidTail)} " +
                "to slot=$activeSlotId order=$applyOrder (voWifi=${merged.config.enabled}, cellBlock=${merged.config.disableCellularSearch})"
        )

        val runtimeResult = applySlotConfigRuntimeLocked(
            ctx = ctx,
            slotId = activeSlotId,
            targetConfig = merged.config,
            applyOrder = applyOrder,
            isCardSwitch = false,
            cardKey = merged.cardKey
        )

        val finalProfile = SimProfileStore.getProfile(ctx, merged.cardKey) ?: merged
        val voWifiWarn = runtimeResult.voWifiOutcome != null && !runtimeResult.voWifiOutcome.isEnabled
        val cellSnap = runtimeResult.cellularSnapshot
        val cellWarn = cellSnap != null && (
            cellSnap.state == CellularBlockState.UNSUPPORTED ||
                cellSnap.state == CellularBlockState.PENDING_CALL_IDLE
            )

        val status = if (voWifiWarn || cellWarn) {
            SaveProfileStatus.SAVED_PARTIAL_WARNING
        } else {
            SaveProfileStatus.SAVED_AND_APPLIED
        }
        val voWifiMsg = runtimeResult.voWifiOutcome?.message.orEmpty()
        val cellMsg = when (cellSnap?.state) {
            CellularBlockState.UNSUPPORTED -> cellSnap.lastError.ifBlank { "当前设备基带不支持禁止搜网" }
            CellularBlockState.PENDING_CALL_IDLE -> "当前正在通话，挂断后自动生效"
            else -> ""
        }

        emitSnapshotLocked(ctx, force = true)
        return SaveProfileOutcome(
            status = status,
            profile = finalProfile,
            appliedSlotId = activeSlotId,
            voWifiMessage = voWifiMsg,
            cellularMessage = cellMsg
        )
    }

    private fun syncActiveSlotsLocked(
        ctx: Context,
        reason: String,
        applyRuntime: Boolean
    ): SimProfilesSnapshot {
        syncInProgress.set(true)
        var anyCardSwitched = false
        val snap: SimProfilesSnapshot
        try {
            val nowMs = System.currentTimeMillis()

            // Phase 1 (OUTSIDE SimProfileStore.lock): Gather all Telephony/Binder inputs first
            val (activeBySlot, inactiveSubs) = readDeviceSubscriptions(ctx)
            updateLiveActiveKeysFromObservation(activeBySlot)

            val modemCount = queryModemCount(ctx)
            val preScanBoundSlots = SimProfileStore.getAllBoundCardKeys(ctx).keys
            val preScanSlots = LinkedHashSet<Int>().apply {
                for (s in 0 until modemCount) add(s)
                addAll(activeBySlot.keys)
                addAll(preScanBoundSlots)
            }
            val activeCallsBySlot = HashMap<Int, Int>(preScanSlots.size)
            for (slotId in preScanSlots) {
                activeCallsBySlot[slotId] = getActiveCallCountForSlot(ctx, slotId)
            }
            val liveActiveCardKeys = activeSlotCardKeys.values.toSet()

            // Phase 2 (INSIDE SimProfileStore.lock): Pure-JVM policy evaluation + atomic commit so
            // concurrent recordSlotConfigMutation / deleteProfile updates can NEVER be clobbered.
            val decisions = SimProfileStore.withAtomicTransaction(ctx) { state ->
                val managedSlots = LinkedHashSet<Int>(preScanSlots).apply {
                    addAll(state.boundCardKeys.keys)
                }
                val nextProfiles = LinkedHashMap(state.profiles)
                val boundUpdates = LinkedHashMap<Int, String?>()
                val dismissedKeys = LinkedHashSet(state.dismissedCardKeys)
                val slotDecisions = ArrayList<SlotSwitchDecision>(managedSlots.size)

                // Re-inserted active cards clear any historical dismissal tombstone
                for (activeKey in liveActiveCardKeys) {
                    dismissedKeys.remove(activeKey)
                }

                for (slotId in managedSlots.sorted()) {
                    val observed = activeBySlot[slotId]
                    val currentSlotCfg = SimCardConfig.fromSlotConfig(AnyImsConfigStore.load(ctx, slotId))
                    val activeCalls = activeCallsBySlot[slotId] ?: 0
                    val decision = SimProfileSwitchPolicy.evaluateSlot(
                        slotId = slotId,
                        observed = observed,
                        boundCardKey = state.boundCardKeys[slotId],
                        existingProfiles = nextProfiles,
                        currentSlotConfig = currentSlotCfg,
                        autoSwitchEnabled = state.autoSwitchEnabled,
                        activeCallsOnSlot = activeCalls,
                        nowMs = nowMs
                    )
                    slotDecisions.add(decision)

                    decision.updatedPreviousProfile?.let { prevProf ->
                        nextProfiles[prevProf.cardKey] = prevProf
                    }
                    decision.updatedTargetProfile?.let { targetProf ->
                        nextProfiles[targetProf.cardKey] = targetProf
                    }
                    if (decision.newBoundCardKey != state.boundCardKeys[slotId]) {
                        boundUpdates[slotId] = decision.newBoundCardKey
                    }
                }

                // Pre-discover inactive downloaded eSIMs & historical subscriptions (AFTER active slot
                // evaluation so first-time legacy migration always runs cleanly first).
                val reconciledProfiles = SimProfileSwitchPolicy.reconcileInactiveSubscriptions(
                    observedInactive = inactiveSubs,
                    existingProfiles = nextProfiles,
                    activeCardKeys = liveActiveCardKeys,
                    dismissedCardKeys = dismissedKeys,
                    nowMs = nowMs
                )

                val profilesChanged = reconciledProfiles != state.profiles
                val dismissedChanged = dismissedKeys != state.dismissedCardKeys
                val mutation = if (profilesChanged || boundUpdates.isNotEmpty() || dismissedChanged) {
                    SimProfileStore.StoreMutation(
                        profiles = if (profilesChanged) reconciledProfiles else null,
                        boundSlotUpdates = boundUpdates,
                        dismissedKeys = if (dismissedChanged) dismissedKeys else null
                    )
                } else {
                    null
                }
                slotDecisions to mutation
            }

            // Phase 3 (OUTSIDE SimProfileStore.lock): Update tracking sets & execute runtime apply
            for (decision in decisions) {
                val slotId = decision.slotId
                if (decision.action == SlotSwitchActionType.DEFER_ACTIVE_CALL) {
                    deferredCallSwitchSlots.add(slotId)
                } else {
                    deferredCallSwitchSlots.remove(slotId)
                }
                if (decision.action != SlotSwitchActionType.HOLD_TRANSIENT_EMPTY &&
                    decision.action != SlotSwitchActionType.DEFER_ACTIVE_CALL
                ) {
                    syncedSlotsInProcess.add(slotId)
                }
            }

            // Execute runtime actions (or boot pre-sync slot config updates)
            for (decision in decisions) {
                val slotId = decision.slotId
                when (decision.action) {
                    SlotSwitchActionType.HOLD_TRANSIENT_EMPTY -> {
                        if (applyRuntime && decision.shouldSuspendStaleVoWifi) {
                            AnyImsLog.i(
                                TAG,
                                "Slot $slotId transiently absent ($reason) -> suspending stale VoWiFi session without modifying saved profile"
                            )
                            VoWiFiSessionManager.suspendStaleSessionOnSimAbsent(slotId)
                        }
                    }

                    SlotSwitchActionType.MIGRATE_FROM_LEGACY_SLOT -> {
                        val p = decision.updatedTargetProfile
                        AnyImsLog.i(
                            TAG,
                            "Slot $slotId migrated legacy config -> ${SimCardIdentity.formatForLog(decision.targetCardKey, p?.iccidTail.orEmpty())} " +
                                "[${p?.effectiveLabel}] (voWifi=${p?.config?.enabled}, cellBlock=${p?.config?.disableCellularSearch})"
                        )
                        if (applyRuntime) {
                            reconcileSameCardRuntimeLocked(ctx, slotId, activeBySlot[slotId]?.subId ?: -1, reason)
                        }
                    }

                    SlotSwitchActionType.DEFER_ACTIVE_CALL -> {
                        val p = decision.updatedTargetProfile
                        AnyImsLog.w(
                            TAG,
                            "Slot $slotId card changed -> ${SimCardIdentity.formatForLog(decision.targetCardKey, p?.iccidTail.orEmpty())} " +
                                "during active call ($reason) -> deferring runtime apply until call idle"
                        )
                    }

                    SlotSwitchActionType.SYNC_METADATA_ONLY -> {
                        val p = decision.updatedTargetProfile
                        AnyImsLog.i(
                            TAG,
                            "Slot $slotId card observed (${SimCardIdentity.formatForLog(decision.targetCardKey, p?.iccidTail.orEmpty())}) " +
                                "while autoSwitch=false ($reason) -> metadata synced only"
                        )
                    }

                    SlotSwitchActionType.APPLY_NEW_CARD_DEFAULTS,
                    SlotSwitchActionType.APPLY_REMEMBERED_CARD -> {
                        val targetCfg = decision.targetSlotConfig ?: continue
                        val targetKey = decision.targetCardKey ?: continue
                        val p = decision.updatedTargetProfile
                        anyCardSwitched = true
                        AnyImsLog.i(
                            TAG,
                            "Slot $slotId card switch [${decision.action}] ($reason): " +
                                "${SimCardIdentity.formatForLog(decision.previousBoundCardKey)} -> " +
                                "${SimCardIdentity.formatForLog(targetKey, p?.iccidTail.orEmpty())} [${p?.effectiveLabel}] " +
                                "(voWifi=${targetCfg.enabled}, cellBlock=${targetCfg.disableCellularSearch}, order=${decision.applyOrder}, applyRuntime=$applyRuntime)"
                        )
                        if (!applyRuntime) {
                            AnyImsConfigStore.saveWithoutProfileSync(ctx, targetCfg.toSlotConfig(slotId))
                        } else {
                            applySlotConfigRuntimeLocked(
                                ctx = ctx,
                                slotId = slotId,
                                targetConfig = targetCfg,
                                applyOrder = decision.applyOrder,
                                isCardSwitch = true,
                                cardKey = targetKey
                            )
                        }
                    }

                    SlotSwitchActionType.KEEP_CURRENT_CARD -> {
                        if (applyRuntime) {
                            reconcileSameCardRuntimeLocked(ctx, slotId, activeBySlot[slotId]?.subId ?: -1, reason)
                        }
                    }
                }
            }

            if (applyRuntime) {
                completedAnySyncInProcess.set(true)
            }
            snap = emitSnapshotLocked(ctx, force = false)
        } finally {
            syncInProgress.set(false)
        }

        if (applyRuntime) {
            AutoDataSimController.onSimProfileSyncCompleted(ctx, anyCardSwitched = anyCardSwitched)
        }
        return snap
    }

    private fun reconcileSameCardRuntimeLocked(
        ctx: Context,
        slotId: Int,
        subId: Int,
        reason: String
    ) {
        val cfg = AnyImsConfigStore.load(ctx, slotId)
        if (!cfg.enabled && !cfg.disableCellularSearch) return

        val cellSnap = CellularSearchController.getCellularBlockSnapshot(ctx, slotId)
        val modemEnabled = if (cfg.disableCellularSearch && !cellSnap.isActivelyBlocked) {
            CellularSearchController.queryHardwareModemEnabledInternal(ctx, slotId)
        } else {
            null
        }
        val netSnap = NetworkEnvironmentMonitor.currentSnapshot
        val (recTech, recNet) = netSnap.recommendForSlot(
            targetSubId = subId,
            allowCrossSim = cfg.allowCrossSim,
            allowSameSimCellular = cfg.allowSameSimCellular
        )
        val hasUsable = cfg.mockLoopbackMode ||
            (recTech != android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_NONE && recNet != null)

        val action = SlotRuntimeReconcilePolicy.decideForSameCard(
            persistedVoWifiEnabled = cfg.enabled,
            persistedCellularBlocked = cfg.disableCellularSearch,
            voWifiControllerCreated = VoWiFiSessionManager.hasController(slotId),
            voWifiHasUsableTransport = hasUsable,
            voWifiImsServiceBound = AnyImsService.slots[slotId] != null,
            modemCurrentlyEnabled = modemEnabled,
            cellularBlockCurrentlyActive = cellSnap.isActivelyBlocked,
            inEmergencyRestoreWindow = CellularSearchController.isEmergencyRestoreActiveInternal(ctx),
            hasActiveCall = getActiveCallCountForSlot(ctx, slotId) > 0
        )

        if (action == SlotRuntimeReconcileAction.NO_OP) return
        AnyImsLog.i(
            TAG,
            "Slot $slotId same-card runtime reconcile ($reason) -> $action " +
                "(voWifi=${cfg.enabled}, cellBlock=${cfg.disableCellularSearch}, bound=${AnyImsService.slots[slotId] != null}, hasUsable=$hasUsable)"
        )

        when (action) {
            SlotRuntimeReconcileAction.RECONCILE_CELLULAR_ONLY -> {
                CellularSearchController.reconcilePersistedBlockIfDrifted(ctx, slotId, "sameCard($reason)")
            }

            SlotRuntimeReconcileAction.RECONCILE_VOWIFI_ONLY -> {
                VoWiFiSessionManager.reconcilePersistedSlotRuntime(ctx, slotId, "sameCard($reason)")
            }

            SlotRuntimeReconcileAction.RECONCILE_CELLULAR_THEN_VOWIFI -> {
                CellularSearchController.reconcilePersistedBlockIfDrifted(ctx, slotId, "sameCard($reason)")
                VoWiFiSessionManager.reconcilePersistedSlotRuntime(ctx, slotId, "sameCard($reason)")
            }

            SlotRuntimeReconcileAction.NO_OP -> Unit
        }
    }

    private data class ApplyRuntimeResult(
        val voWifiOutcome: EnableSlotOutcome? = null,
        val cellularSnapshot: CellularBlockSnapshot? = null
    )

    private fun applySlotConfigRuntimeLocked(
        ctx: Context,
        slotId: Int,
        targetConfig: SimCardConfig,
        applyOrder: RuntimeApplyOrder,
        isCardSwitch: Boolean,
        cardKey: String
    ): ApplyRuntimeResult {
        val normTarget = targetConfig.normalized()
        var voWifiOutcome: EnableSlotOutcome? = null
        var cellSnap: CellularBlockSnapshot? = null

        when (applyOrder) {
            RuntimeApplyOrder.NONE -> {
                AnyImsConfigStore.saveWithoutProfileSync(ctx, normTarget.toSlotConfig(slotId))
            }

            RuntimeApplyOrder.VOWIFI_ONLY -> {
                voWifiOutcome = VoWiFiSessionManager.applyConfigFromProfile(
                    context = ctx,
                    slotId = slotId,
                    target = normTarget,
                    forceReconnectIfEnabled = isCardSwitch
                )
            }

            RuntimeApplyOrder.CELLULAR_ONLY -> {
                writeNonToggleSlotFields(ctx, slotId, normTarget)
                cellSnap = CellularSearchController.setCellularSearchDisabledFromProfile(
                    context = ctx,
                    slotId = slotId,
                    disabled = normTarget.disableCellularSearch,
                    persistRevertOnUnsupported = true
                )
            }

            RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR -> {
                voWifiOutcome = VoWiFiSessionManager.applyConfigFromProfile(
                    context = ctx,
                    slotId = slotId,
                    target = normTarget,
                    forceReconnectIfEnabled = isCardSwitch
                )
                cellSnap = CellularSearchController.setCellularSearchDisabledFromProfile(
                    context = ctx,
                    slotId = slotId,
                    disabled = false,
                    persistRevertOnUnsupported = true
                )
            }

            RuntimeApplyOrder.DISABLE_VOWIFI_THEN_BLOCK_CELLULAR -> {
                voWifiOutcome = VoWiFiSessionManager.applyConfigFromProfile(
                    context = ctx,
                    slotId = slotId,
                    target = normTarget,
                    forceReconnectIfEnabled = isCardSwitch
                )
                cellSnap = CellularSearchController.setCellularSearchDisabledFromProfile(
                    context = ctx,
                    slotId = slotId,
                    disabled = true,
                    persistRevertOnUnsupported = true
                )
            }

            RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI -> {
                // CRITICAL: Block cellular search BEFORE enabling VoWiFi so EPS/IMSI DETACH
                // completes ahead of initial ePDG + IMS SIP REGISTER (HSS MT routing fix).
                cellSnap = CellularSearchController.setCellularSearchDisabledFromProfile(
                    context = ctx,
                    slotId = slotId,
                    disabled = true,
                    persistRevertOnUnsupported = true
                )
                voWifiOutcome = VoWiFiSessionManager.applyConfigFromProfile(
                    context = ctx,
                    slotId = slotId,
                    target = normTarget,
                    forceReconnectIfEnabled = isCardSwitch
                )
            }

            RuntimeApplyOrder.RESTORE_CELLULAR_THEN_ENABLE_VOWIFI -> {
                cellSnap = CellularSearchController.setCellularSearchDisabledFromProfile(
                    context = ctx,
                    slotId = slotId,
                    disabled = false,
                    persistRevertOnUnsupported = true
                )
                voWifiOutcome = VoWiFiSessionManager.applyConfigFromProfile(
                    context = ctx,
                    slotId = slotId,
                    target = normTarget,
                    forceReconnectIfEnabled = isCardSwitch
                )
            }
        }

        val postApply = SimProfileSwitchPolicy.decidePostApplyReconcile(
            isCardSwitch = isCardSwitch,
            voWifiOutcomeStatus = voWifiOutcome?.status,
            cellularState = cellSnap?.state
        )

        if (postApply.shouldPersistRevertToProfile) {
            // Reconcile permanent rejections (e.g. UNSUPPORTED_NO_EPDG / UNSUPPORTED baseband)
            // or explicit user-edit failures back into SimProfileStore so store & slot stay aligned.
            val actualAfter = SimCardConfig.fromSlotConfig(AnyImsConfigStore.load(ctx, slotId))
            if (actualAfter != normTarget) {
                SimProfileStore.updateProfileConfigIfPresent(ctx, cardKey, actualAfter)
            }
            transientApplyRetryCounts.remove(slotId)
        } else if (postApply.shouldScheduleTransientRetry) {
            // Preserve intended VoWiFi enabled flag on transient EasyEUICC mid-switch failure and
            // retry cleanly once Telephony/CarrierConfig settles (never corrupt saved profile!).
            AnyImsConfigStore.saveWithoutProfileSync(ctx, normTarget.toSlotConfig(slotId))
            val retryCount = (transientApplyRetryCounts[slotId] ?: 0) + 1
            if (retryCount <= MAX_TRANSIENT_SWITCH_RETRIES) {
                transientApplyRetryCounts[slotId] = retryCount
                AnyImsLog.w(
                    TAG,
                    "Slot $slotId transient VoWiFi apply failure during card switch (${voWifiOutcome?.message}); " +
                        "preserving saved profile and scheduling retry #$retryCount/$MAX_TRANSIENT_SWITCH_RETRIES"
                )
                scheduleSync(
                    ctx,
                    "retryTransientSwitch(slot=$slotId,#$retryCount)",
                    delayMs = TRANSIENT_SWITCH_RETRY_DELAY_MS
                )
            } else {
                AnyImsLog.w(
                    TAG,
                    "Slot $slotId transient VoWiFi apply retries exhausted ($MAX_TRANSIENT_SWITCH_RETRIES); saved profile preserved"
                )
            }
        } else {
            transientApplyRetryCounts.remove(slotId)
        }

        return ApplyRuntimeResult(voWifiOutcome = voWifiOutcome, cellularSnapshot = cellSnap)
    }

    private fun writeNonToggleSlotFields(ctx: Context, slotId: Int, target: SimCardConfig) {
        val norm = target.normalized()
        AnyImsConfigStore.updateWithoutProfileSync(ctx, slotId) { cur ->
            cur.copy(
                allowCrossSim = norm.allowCrossSim,
                allowSameSimCellular = norm.allowSameSimCellular,
                vpnBypassBindUnderlying = norm.vpnBypassBindUnderlying,
                epdgHostOverride = norm.epdgHostOverride,
                apn = norm.apn,
                naiOverride = norm.naiOverride,
                smscOverride = norm.smscOverride,
                mockLoopbackMode = norm.mockLoopbackMode
            )
        }
    }

    private fun mergePreservingMetadata(ctx: Context, incoming: SimCardProfile): SimCardProfile {
        val existing = SimProfileStore.getProfile(ctx, incoming.cardKey) ?: return incoming
        return incoming.copy(
            displayName = incoming.displayName.ifBlank { existing.displayName },
            carrierName = incoming.carrierName.ifBlank { existing.carrierName },
            mcc = incoming.mcc.ifBlank { existing.mcc },
            mnc = incoming.mnc.ifBlank { existing.mnc },
            iccidTail = incoming.iccidTail.ifBlank { existing.iccidTail },
            isEmbedded = incoming.isEmbedded || existing.isEmbedded,
            lastSlotId = if (incoming.lastSlotId >= 0) incoming.lastSlotId else existing.lastSlotId,
            lastSubId = if (incoming.lastSubId >= 0) incoming.lastSubId else existing.lastSubId,
            lastSeenAtMs = maxOf(incoming.lastSeenAtMs, existing.lastSeenAtMs)
        ).normalized()
    }

    private fun buildCurrentSnapshot(ctx: Context): SimProfilesSnapshot {
        return SimProfilesSnapshot(
            profiles = SimProfileStore.getAllProfiles(ctx),
            activeSlotCardKeys = LinkedHashMap(activeSlotCardKeys),
            autoSwitchEnabled = SimProfileStore.isAutoSwitchEnabled(ctx)
        )
    }

    private fun emitSnapshotLocked(ctx: Context, force: Boolean): SimProfilesSnapshot {
        val snap = buildCurrentSnapshot(ctx)
        if (!force && snap == lastEmittedSnapshot) {
            return snap
        }
        lastEmittedSnapshot = snap
        for (l in profilesListeners) {
            try {
                l(snap)
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "Profile listener threw: ${t.message}")
            }
        }
        return snap
    }

    // ---- Telephony Discovery & Observers ----

    @SuppressLint("MissingPermission")
    private fun registerReceiversAndObservers(ctx: Context) {
        try {
            val filter = IntentFilter(ACTION_SIM_STATE_CHANGED)
            ctx.registerReceiver(simStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed registering SIM_STATE_CHANGED receiver: ${t.message}")
        }

        try {
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            if (sm != null) {
                val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        if (suppressInitialSubCallback.compareAndSet(true, false)) {
                            val elapsed = SystemClock.elapsedRealtime() - observerRegisteredElapsedMs
                            if (elapsed in 0L until INITIAL_SUB_CALLBACK_SUPPRESS_WINDOW_MS) {
                                return
                            }
                        }
                        scheduleSync(ctx, "subscriptionsChanged", delayMs = DEBOUNCE_READY_MS)
                    }
                }
                sm.addOnSubscriptionsChangedListener(serialExecutor, listener)
                subscriptionsChangedListener = listener
            }
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed registering OnSubscriptionsChangedListener: ${t.message}")
        }
    }

    private fun updateLiveActiveKeysFromObservation(activeBySlot: Map<Int, ObservedSubscription>) {
        val fresh = HashMap<Int, String>(activeBySlot.size)
        for ((slotId, sub) in activeBySlot) {
            val key = sub.resolveCardKey()
            if (key != null) {
                fresh[slotId] = key
            }
        }
        for (existingSlot in activeSlotCardKeys.keys.toList()) {
            if (existingSlot !in fresh) {
                activeSlotCardKeys.remove(existingSlot)
            }
        }
        activeSlotCardKeys.putAll(fresh)
    }

    private fun refreshLiveActiveKeysQuick(ctx: Context): Map<Int, String> {
        val (activeBySlot, _) = readDeviceSubscriptions(ctx, includeInactive = false)
        updateLiveActiveKeysFromObservation(activeBySlot)
        return LinkedHashMap(activeSlotCardKeys)
    }

    private fun findActiveSlotForCardKeyQuick(ctx: Context, cardKey: String): Int? {
        val current = activeSlotCardKeys.entries.firstOrNull { it.value == cardKey }?.key
        if (current != null) return current
        val refreshed = refreshLiveActiveKeysQuick(ctx)
        return refreshed.entries.firstOrNull { it.value == cardKey }?.key
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readActiveSubscriptionForSlot(ctx: Context, slotId: Int): ObservedSubscription? {
        val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return null
        val baseTm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val sub = try {
            sm.activeSubscriptionInfoList.orEmpty().firstOrNull { it.simSlotIndex == slotId }
        } catch (_: Throwable) {
            null
        } ?: return null
        return toObservedActiveSubscription(sub, baseTm)
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readDeviceSubscriptions(
        ctx: Context,
        includeInactive: Boolean = true
    ): Pair<Map<Int, ObservedSubscription>, List<ObservedSubscription>> {
        val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return emptyMap<Int, ObservedSubscription>() to emptyList()
        val baseTm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

        val activeList = try {
            sm.activeSubscriptionInfoList.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

        val activeBySlot = LinkedHashMap<Int, ObservedSubscription>(activeList.size)
        val activeSubIds = HashSet<Int>(activeList.size)
        for (sub in activeList) {
            val slotId = sub.simSlotIndex
            if (slotId < 0) continue
            activeSubIds.add(sub.subscriptionId)
            activeBySlot[slotId] = toObservedActiveSubscription(sub, baseTm)
        }

        if (!includeInactive) {
            return activeBySlot to emptyList()
        }

        val inactiveBySubId = LinkedHashMap<Int, ObservedSubscription>()

        // 1. Native downloaded eSIMs via public privileged API (even before first activation)
        val accessibleSubs = try {
            sm.accessibleSubscriptionInfoList.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        for (sub in accessibleSubs) {
            if (sub.simSlotIndex >= 0 || sub.subscriptionId in activeSubIds) continue
            inactiveBySubId[sub.subscriptionId] = toObservedInactiveSubscription(sub)
        }

        // 2. Full SubscriptionDatabaseManager records via privileged getAllSubscriptionInfoList()
        //    (discovers inactive profiles on removable eUICC adapters & historical SIMs)
        val allSubs = invokeGetAllSubscriptionInfoList(sm)
        for (sub in allSubs) {
            if (sub.simSlotIndex >= 0 || sub.subscriptionId in activeSubIds) continue
            val existing = inactiveBySubId[sub.subscriptionId]
            val candidate = toObservedInactiveSubscription(sub)
            inactiveBySubId[sub.subscriptionId] = if (existing == null) {
                candidate
            } else {
                existing.copy(
                    iccId = existing.iccId.ifBlank { candidate.iccId },
                    displayName = existing.displayName.ifBlank { candidate.displayName },
                    carrierName = existing.carrierName.ifBlank { candidate.carrierName },
                    mcc = existing.mcc.ifBlank { candidate.mcc },
                    mnc = existing.mnc.ifBlank { candidate.mnc },
                    isEmbedded = existing.isEmbedded || candidate.isEmbedded
                )
            }
        }

        return activeBySlot to inactiveBySubId.values.toList()
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun toObservedActiveSubscription(
        sub: SubscriptionInfo,
        baseTm: TelephonyManager?
    ): ObservedSubscription {
        val slotId = sub.simSlotIndex
        val subId = sub.subscriptionId
        val tmForSub = if (baseTm != null && subId >= 0) {
            try {
                baseTm.createForSubscriptionId(subId)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        var iccId = try {
            sub.iccId.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (SimCardIdentity.normalizeIccid(iccId).isEmpty() && tmForSub != null) {
            iccId = try {
                tmForSub.simSerialNumber.orEmpty()
            } catch (_: Throwable) {
                ""
            }
        }

        // Only read IMSI if ICCID is unavailable
        val imsi = if (SimCardIdentity.normalizeIccid(iccId).isEmpty() && tmForSub != null) {
            try {
                tmForSub.subscriberId.orEmpty()
            } catch (_: Throwable) {
                ""
            }
        } else {
            ""
        }

        val simState = if (baseTm != null && slotId >= 0) {
            try {
                baseTm.getSimState(slotId)
            } catch (_: Throwable) {
                TelephonyManager.SIM_STATE_UNKNOWN
            }
        } else {
            TelephonyManager.SIM_STATE_UNKNOWN
        }

        val displayName = sub.displayName?.toString().orEmpty()
        val carrierName = sub.carrierName?.toString().orEmpty()
        val mcc = sub.mccString.orEmpty()
        val mnc = sub.mncString.orEmpty()

        // Only permit subId last-resort fallback once SIM is READY and metadata (PLMN or name)
        // has finished loading, so transient READY->LOADED transitions never create bogus sub: keys.
        val allowSubIdFallback = simState == TelephonyManager.SIM_STATE_READY &&
            (mcc.isNotBlank() || displayName.isNotBlank())

        return ObservedSubscription(
            slotId = slotId,
            subId = subId,
            iccId = iccId,
            imsi = imsi,
            displayName = displayName,
            carrierName = carrierName,
            mcc = mcc,
            mnc = mnc,
            isEmbedded = sub.isEmbedded,
            allowSubIdFallback = allowSubIdFallback
        )
    }

    private fun toObservedInactiveSubscription(sub: SubscriptionInfo): ObservedSubscription {
        val iccId = try {
            sub.iccId.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return ObservedSubscription(
            slotId = -1,
            subId = sub.subscriptionId,
            iccId = iccId,
            imsi = "",
            displayName = sub.displayName?.toString().orEmpty(),
            carrierName = sub.carrierName?.toString().orEmpty(),
            mcc = sub.mccString.orEmpty(),
            mnc = sub.mncString.orEmpty(),
            isEmbedded = sub.isEmbedded,
            allowSubIdFallback = false
        )
    }

    private fun invokeGetAllSubscriptionInfoList(sm: SubscriptionManager): List<SubscriptionInfo> {
        val method = getAllSubscriptionInfoListMethod ?: return emptyList()
        return try {
            val raw = method.invoke(sm) as? List<*> ?: return emptyList()
            raw.filterIsInstance<SubscriptionInfo>()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun queryModemCount(ctx: Context): Int {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return try {
            maxOf(tm?.activeModemCount ?: 0, tm?.supportedModemCount ?: 0)
        } catch (_: Throwable) {
            2
        }.coerceIn(2, 4)
    }

    private fun getActiveCallCountForSlot(ctx: Context, slotId: Int): Int {
        val voWifiCalls = VoWiFiSessionManager.getActiveCallsCountIfCreated(slotId)
        if (voWifiCalls > 0) return voWifiCalls
        return if (CellularSearchController.isCallActiveForSlotInternal(ctx, slotId)) 1 else 0
    }
}
