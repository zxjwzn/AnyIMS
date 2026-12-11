package io.github.anyims.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.AutoDataSimConfig
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.AutoDataSimState
import io.github.anyims.config.AutoDataSimStore
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.util.AnyImsLog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime orchestrator for priority-based automatic default mobile-data SIM (DDS) switching.
 *
 * Architecture & Concurrency:
 * - Operates strictly through Android's privileged Telephony APIs
 *   (`SubscriptionManager.setDefaultDataSubId(int)` / `ISub.setDefaultDataSubId(int)` via
 *   `MODIFY_PHONE_STATE`) — zero runtime `su`, Direct-Boot safe.
 * - All evaluations and DDS switches execute serially on [serialExecutor] (`AnyIMS-AutoDataSim`).
 * - Listeners from [SimProfileManager], [CellularSearchController], system DDS broadcasts, and
 *   `Settings.Global.multi_sim_data_call` only enqueue debounced async tasks so cross-manager
 *   lock cycles are impossible.
 */
object AutoDataSimController {
    private const val TAG = "AutoDataSim"
    private const val ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED =
        "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"
    private const val SETTING_MULTI_SIM_DATA_CALL = "multi_sim_data_call"

    private const val DEBOUNCE_INIT_MS = 450L
    private const val DEBOUNCE_SIM_EVENT_MS = 600L
    private const val DEBOUNCE_DDS_EVENT_MS = 450L
    private const val DEBOUNCE_CELL_BLOCK_MS = 400L
    private const val DEBOUNCE_CONFIG_MS = 120L

    private const val VERIFY_POLL_ATTEMPTS = 6
    private const val VERIFY_POLL_DELAY_MS = 150L
    private const val BOOT_MAX_ATTEMPTS = 5
    private const val BOOT_RETRY_DELAY_MS = 2_000L
    private const val WAKE_MAX_ATTEMPTS = 4
    private const val WAKE_RETRY_DELAY_MS = 600L

    private val started = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val serialExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AnyIMS-AutoDataSim").apply { isDaemon = true }
        }

    private val scheduleLock = Any()
    private var pendingEvalFuture: ScheduledFuture<*>? = null
    private var pendingEvalTrigger: AutoDataTrigger? = null

    private val listeners = CopyOnWriteArraySet<(AutoDataSimSnapshot) -> Unit>()

    @Volatile
    private var latestSnapshot: AutoDataSimSnapshot = AutoDataSimSnapshot()

    // Owned strictly by serialExecutor (except volatile read in self-echo fast path)
    private var retryState: AutoDataRetryState = AutoDataRetryState.CLEAN
    private var pendingDeferredSwitch: Boolean = false
    private var consecutiveTransientRetries: Int = 0
    private var lastSwitchedCardKey: String? = null
    private var lastSwitchedAtMs: Long = 0L

    @Volatile
    private var lastSelfSwitchedSubId: Int = -1

    @Volatile
    private var lastSelfSwitchElapsedMs: Long = 0L

    private val setDefaultDataSubIdMethod: Method? by lazy {
        try {
            SubscriptionManager::class.java.getMethod(
                "setDefaultDataSubId",
                Int::class.javaPrimitiveType
            )
        } catch (t: Throwable) {
            AnyImsLog.i(TAG, "SubscriptionManager.setDefaultDataSubId reflection unavailable: ${t.message}")
            null
        }
    }

    private val defaultDataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED) return
            val ctx = appContext ?: context.applicationContext
            val curDds = readCurrentDefaultDataSubId(ctx)
            if (AutoDataSimPolicy.isSelfEchoDefaultDataChange(
                    currentDefaultDataSubId = curDds,
                    lastSelfSwitchedSubId = lastSelfSwitchedSubId,
                    lastSelfSwitchElapsedMs = lastSelfSwitchElapsedMs,
                    nowElapsedMs = SystemClock.elapsedRealtime()
                )
            ) {
                return
            }
            scheduleEvaluate(ctx, AutoDataTrigger.DEFAULT_DATA_CHANGED, DEBOUNCE_DDS_EVENT_MS)
        }
    }

    private var dataSettingObserver: ContentObserver? = null

    fun ensureStarted(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        AnyImsLog.init(ctx)
        if (!started.compareAndSet(false, true)) return

        // Seed initial snapshot synchronously from DE config without blocking on IPC
        val initialCfg = AutoDataSimStore.loadConfig(ctx)
        latestSnapshot = AutoDataSimSnapshot(
            config = initialCfg,
            state = if (initialCfg.mode == AutoDataSimMode.OFF) {
                AutoDataSimState.DISABLED
            } else {
                AutoDataSimState.IDLE_AWAITING_SIM_CHANGE
            }
        )

        registerObservers(ctx)
        scheduleEvaluate(ctx, AutoDataTrigger.INIT, DEBOUNCE_INIT_MS)
        AnyImsLog.i(
            TAG,
            "AutoDataSimController started (mode=${initialCfg.mode}, priorityCount=${initialCfg.priorityCardKeys.size}, skipBlocked=${initialCfg.skipCellularBlockedCards})"
        )
    }

    private fun registerObservers(ctx: Context) {
        SimProfileManager.addProfilesListener {
            scheduleEvaluate(ctx, AutoDataTrigger.SIM_EVENT, DEBOUNCE_SIM_EVENT_MS)
        }

        CellularSearchController.addListener { snap ->
            if (snap.state != CellularBlockState.APPLYING) {
                scheduleEvaluate(ctx, AutoDataTrigger.CELLULAR_BLOCK_CHANGED, DEBOUNCE_CELL_BLOCK_MS)
            }
        }

        try {
            val filter = IntentFilter(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED)
            ctx.registerReceiver(defaultDataReceiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed registering default data sub receiver: ${t.message}")
        }

        try {
            val uri = Settings.Global.getUriFor(SETTING_MULTI_SIM_DATA_CALL)
            if (uri != null) {
                val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val curDds = readCurrentDefaultDataSubId(ctx)
                        if (AutoDataSimPolicy.isSelfEchoDefaultDataChange(
                                currentDefaultDataSubId = curDds,
                                lastSelfSwitchedSubId = lastSelfSwitchedSubId,
                                lastSelfSwitchElapsedMs = lastSelfSwitchElapsedMs,
                                nowElapsedMs = SystemClock.elapsedRealtime()
                            )
                        ) {
                            return
                        }
                        scheduleEvaluate(ctx, AutoDataTrigger.DEFAULT_DATA_CHANGED, DEBOUNCE_DDS_EVENT_MS)
                    }
                }
                ctx.contentResolver.registerContentObserver(uri, false, obs)
                dataSettingObserver = obs
            }
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed registering multi_sim_data_call observer: ${t.message}")
        }
    }

    // ---- Public Listener & Query API ----

    fun addListener(listener: (AutoDataSimSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (AutoDataSimSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun getConfig(context: Context): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        return AutoDataSimStore.loadConfig(ctx)
    }

    fun getSnapshot(context: Context): AutoDataSimSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val storedCfg = AutoDataSimStore.loadConfig(ctx)
        val cur = latestSnapshot
        return if (cur.config == storedCfg) cur else cur.copy(config = storedCfg)
    }

    fun refreshSnapshotAsync(context: Context) {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        scheduleEvaluate(ctx, AutoDataTrigger.INIT, delayMs = 0L)
    }

    // ---- Public Configuration Mutations ----

    fun setEnabled(context: Context, enabled: Boolean): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            val targetMode = if (enabled) cur.effectiveActiveMode else AutoDataSimMode.OFF
            cur.copy(mode = targetMode)
        }
        AnyImsLog.i(TAG, "setEnabled($enabled -> mode=${updated.mode})")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun setMode(context: Context, mode: AutoDataSimMode): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            cur.copy(
                mode = mode,
                lastActiveMode = if (mode != AutoDataSimMode.OFF) mode else cur.effectiveActiveMode
            )
        }
        AnyImsLog.i(TAG, "setMode($mode)")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun setSkipCellularBlocked(context: Context, skip: Boolean): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { it.copy(skipCellularBlockedCards = skip) }
        AnyImsLog.i(TAG, "setSkipCellularBlocked($skip)")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun addCardsToPriority(context: Context, cardKeys: List<String>): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val cleaned = cardKeys.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return AutoDataSimStore.loadConfig(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            cur.copy(priorityCardKeys = cur.priorityCardKeys + cleaned)
        }
        AnyImsLog.i(TAG, "addCardsToPriority(added=${cleaned.size}, total=${updated.priorityCardKeys.size})")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun removeCardFromPriority(context: Context, cardKey: String): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val key = cardKey.trim()
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            cur.copy(priorityCardKeys = cur.priorityCardKeys.filterNot { it == key })
        }
        AnyImsLog.i(
            TAG,
            "removeCardFromPriority(${SimCardIdentity.formatForLog(key)}, total=${updated.priorityCardKeys.size})"
        )
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun movePriorityCard(context: Context, fromIndex: Int, toIndex: Int): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            cur.copy(
                priorityCardKeys = AutoDataSimPolicy.movePriorityItem(
                    cur.priorityCardKeys,
                    fromIndex,
                    toIndex
                )
            )
        }
        AnyImsLog.i(TAG, "movePriorityCard($fromIndex -> $toIndex)")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    fun setPriorityCardKeys(context: Context, cardKeys: List<String>): AutoDataSimConfig {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val updated = AutoDataSimStore.updateConfig(ctx) { cur ->
            cur.copy(priorityCardKeys = cardKeys)
        }
        AnyImsLog.i(TAG, "setPriorityCardKeys(total=${updated.priorityCardKeys.size})")
        publishSnapshot(latestSnapshot.copy(config = updated))
        scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
        return updated
    }

    /**
     * Immediately evaluates the priority list and switches the default data SIM to the highest
     * priority eligible active card (even in `ON_SIM_CHANGE` mode). Call on a background executor
     * for synchronous result, or safely from main thread (falls back to async).
     */
    fun applyNow(context: Context): AutoDataSimSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scheduleEvaluate(ctx, AutoDataTrigger.MANUAL_APPLY, delayMs = 0L)
            return getSnapshot(ctx)
        }
        if (!SimProfileManager.hasCompletedAnySyncInProcess() ||
            SimProfileManager.hasAnyCardMismatchPending(ctx)
        ) {
            SimProfileManager.syncActiveSlotsNow(ctx, "autoDataManualApply")
        }
        return try {
            serialExecutor.submit(Callable {
                evaluateLocked(ctx, AutoDataTrigger.MANUAL_APPLY)
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "applyNow failed", t)
            getSnapshot(ctx)
        }
    }

    // ---- Internal Engine Hooks ----

    internal fun isRecentSelfEchoNow(context: Context): Boolean {
        val curDds = readCurrentDefaultDataSubId(context.applicationContext)
        return AutoDataSimPolicy.isSelfEchoDefaultDataChange(
            currentDefaultDataSubId = curDds,
            lastSelfSwitchedSubId = lastSelfSwitchedSubId,
            lastSelfSwitchElapsedMs = lastSelfSwitchElapsedMs,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    /**
     * Invoked by [SimProfileManager] after every runtime `syncActiveSlotsLocked()` pass finishes
     * updating slot bindings, cellular blocking, and VoWiFi state — even when the UI snapshot did
     * not change — so `AutoDataSimController` never stalls in `TRANSIENT_SIM_LOADING` after a
     * profile switch or SIM `LOADED` event.
     */
    internal fun onSimProfileSyncCompleted(context: Context, anyCardSwitched: Boolean) {
        val ctx = context.applicationContext
        if (!started.get()) return
        val delay = if (anyCardSwitched) 150L else DEBOUNCE_SIM_EVENT_MS
        scheduleEvaluate(ctx, AutoDataTrigger.SIM_EVENT, delayMs = delay)
    }

    /**
     * Blocking wake-phase evaluation invoked by [SimEventWakeReceiver] after [SimProfileManager]
     * completes profile/cellular sync so killed-process EasyEUICC switches finish switching DDS
     * before `PendingResult.finish()`.
     */
    internal fun evaluateForWakeBlocking(
        context: Context,
        trigger: AutoDataTrigger,
        reason: String
    ): AutoDataSimSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val cfg = AutoDataSimStore.loadConfig(ctx)
        if (cfg.mode == AutoDataSimMode.OFF || cfg.priorityCardKeys.isEmpty()) {
            return getSnapshot(ctx)
        }
        return try {
            serialExecutor.submit(Callable {
                var snap = evaluateLocked(ctx, trigger)
                var attempt = 1
                while (attempt < WAKE_MAX_ATTEMPTS &&
                    snap.state == AutoDataSimState.TRANSIENT_SIM_LOADING
                ) {
                    attempt++
                    AnyImsLog.i(
                        TAG,
                        "wake($reason): SIM/profile still settling (attempt $attempt/$WAKE_MAX_ATTEMPTS), waiting ${WAKE_RETRY_DELAY_MS}ms..."
                    )
                    try {
                        Thread.sleep(WAKE_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    snap = evaluateLocked(ctx, trigger)
                }
                snap
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "evaluateForWakeBlocking($reason) failed", t)
            getSnapshot(ctx)
        }
    }

    internal fun cancelPendingAutoEvalForBoot() {
        synchronized(scheduleLock) {
            pendingEvalFuture?.cancel(false)
            pendingEvalFuture = null
            pendingEvalTrigger = null
        }
    }

    internal fun onProfileDeleted(context: Context, cardKey: String) {
        val ctx = context.applicationContext
        val removed = AutoDataSimStore.removeCardKeyFromPriority(ctx, cardKey)
        if (removed) {
            AnyImsLog.i(
                TAG,
                "Removed deleted profile ${SimCardIdentity.formatForLog(cardKey)} from auto-data priority list"
            )
            if (started.get()) {
                scheduleEvaluate(ctx, AutoDataTrigger.CONFIG_CHANGED, DEBOUNCE_CONFIG_MS)
            }
        }
    }

    internal fun onActiveCallCountChanged(activeCalls: Int) {
        if (activeCalls > 0) return
        val ctx = appContext ?: return
        if (!started.get()) return
        serialExecutor.execute {
            if (pendingDeferredSwitch || latestSnapshot.state == AutoDataSimState.DEFERRED_ACTIVE_CALL) {
                AnyImsLog.i(TAG, "Active calls became idle -> resuming deferred auto-data SIM switch")
                evaluateLocked(ctx, AutoDataTrigger.CALL_IDLE)
            }
        }
    }

    /**
     * Blocking boot-phase evaluation invoked by [BootReceiver] after SIM profile sync and
     * cellular-search-block restore so Cross-SIM VoWiFi boots with the right default data SIM.
     */
    internal fun evaluateForBootBlocking(context: Context, reason: String): AutoDataSimSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val cfg = AutoDataSimStore.loadConfig(ctx)
        if (cfg.mode == AutoDataSimMode.OFF || cfg.priorityCardKeys.isEmpty()) {
            return getSnapshot(ctx)
        }
        return try {
            serialExecutor.submit(Callable {
                var snap = evaluateLocked(ctx, AutoDataTrigger.BOOT_RESTORE)
                var attempt = 1
                while (attempt < BOOT_MAX_ATTEMPTS &&
                    snap.state == AutoDataSimState.TRANSIENT_SIM_LOADING
                ) {
                    attempt++
                    AnyImsLog.i(
                        TAG,
                        "boot($reason): active SIM still loading (attempt $attempt/$BOOT_MAX_ATTEMPTS), waiting ${BOOT_RETRY_DELAY_MS}ms..."
                    )
                    try {
                        Thread.sleep(BOOT_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    snap = evaluateLocked(ctx, AutoDataTrigger.BOOT_RESTORE)
                }
                snap
            }).get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "evaluateForBootBlocking($reason) failed", t)
            getSnapshot(ctx)
        }
    }

    // ---- Serialized Core Evaluation & DDS Switching ----

    private fun scheduleEvaluate(ctx: Context, trigger: AutoDataTrigger, delayMs: Long) {
        synchronized(scheduleLock) {
            val effectiveTrigger = mergePendingTrigger(pendingEvalTrigger, trigger)
            pendingEvalTrigger = effectiveTrigger
            pendingEvalFuture?.cancel(false)
            pendingEvalFuture = serialExecutor.schedule(
                {
                    val runTrigger = synchronized(scheduleLock) {
                        val t = pendingEvalTrigger ?: trigger
                        pendingEvalTrigger = null
                        pendingEvalFuture = null
                        t
                    }
                    try {
                        evaluateLocked(ctx, runTrigger)
                    } catch (t: Throwable) {
                        AnyImsLog.e(TAG, "Scheduled auto-data evaluation ($runTrigger) failed", t)
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun mergePendingTrigger(
        existing: AutoDataTrigger?,
        incoming: AutoDataTrigger
    ): AutoDataTrigger {
        if (existing == null) return incoming
        // Preserve higher-intent triggers when multiple broadcasts coalesce within the debounce window
        return if (triggerPriority(incoming) >= triggerPriority(existing)) incoming else existing
    }

    private fun triggerPriority(trigger: AutoDataTrigger): Int = when (trigger) {
        AutoDataTrigger.MANUAL_APPLY -> 100
        AutoDataTrigger.SIM_EVENT -> 80
        AutoDataTrigger.BOOT_RESTORE -> 75
        AutoDataTrigger.CALL_IDLE -> 70
        AutoDataTrigger.CONFIG_CHANGED -> 60
        AutoDataTrigger.CELLULAR_BLOCK_CHANGED -> 50
        AutoDataTrigger.DEFAULT_DATA_CHANGED -> 40
        AutoDataTrigger.INIT -> 10
    }

    private fun evaluateLocked(ctx: Context, trigger: AutoDataTrigger): AutoDataSimSnapshot {
        val config = AutoDataSimStore.loadConfig(ctx)
        val scan = readActiveCandidates(ctx, trigger)
        val candidates = scan.candidates
        val currentDds = readCurrentDefaultDataSubId(ctx)
        val currentDdsCandidate = candidates.firstOrNull { it.subId == currentDds }
        val lastBaseline = AutoDataSimStore.getLastObservedActiveCardKeys(ctx)
        val anyCall = hasAnyActiveCall(ctx, candidates)
        val nowElapsed = SystemClock.elapsedRealtime()

        val decision = AutoDataSimPolicy.evaluate(
            AutoDataEvaluationInput(
                config = config,
                trigger = trigger,
                activeCandidates = candidates,
                hasUnresolvedActiveSlot = scan.hasUnresolved,
                currentDefaultDataSubId = currentDds,
                lastObservedActiveCardKeys = lastBaseline,
                anyActiveCall = anyCall,
                nowElapsedMs = nowElapsed,
                retryState = retryState,
                hasPendingDeferredSwitch = pendingDeferredSwitch,
                hasPendingProfileOrBlockTransition = scan.hasPendingProfileOrBlockTransition
            )
        )

        if (decision.action != AutoDataDecisionAction.HOLD_TRANSIENT) {
            consecutiveTransientRetries = 0
        }
        if (decision.resetRetryState) {
            retryState = AutoDataRetryState.CLEAN
        }
        if (decision.clearPendingDeferred) {
            pendingDeferredSwitch = false
        }
        if (decision.newBaselineActiveCardKeys != null &&
            decision.newBaselineActiveCardKeys != lastBaseline
        ) {
            AutoDataSimStore.setLastObservedActiveCardKeys(ctx, decision.newBaselineActiveCardKeys)
        }

        return when (decision.action) {
            AutoDataDecisionAction.HOLD_TRANSIENT -> {
                if (consecutiveTransientRetries == 0) {
                    AnyImsLog.i(
                        TAG,
                        "Holding auto-data evaluation (${decision.reason}); preserving baseline until SIM/profile settles"
                    )
                }
                if (scan.hasPendingProfileOrBlockTransition && !SimProfileManager.isSyncInProgress()) {
                    SimProfileManager.scheduleSync(ctx, "autoDataAwaitProfile", delayMs = 0L)
                }
                if (trigger != AutoDataTrigger.BOOT_RESTORE &&
                    AutoDataSimPolicy.shouldScheduleTransientRetry(decision, consecutiveTransientRetries)
                ) {
                    consecutiveTransientRetries++
                    scheduleEvaluate(ctx, trigger, AutoDataSimPolicy.TRANSIENT_RETRY_DELAY_MS)
                }
                val snap = buildSnapshot(
                    config = config,
                    state = decision.resultingState,
                    currentDdsSubId = currentDds,
                    currentDdsCandidate = currentDdsCandidate,
                    target = null,
                    skippedBlocked = emptySet(),
                    reason = decision.reason,
                    error = ""
                )
                publishSnapshot(snap)
                snap
            }

            AutoDataDecisionAction.DEFER_ACTIVE_CALL -> {
                pendingDeferredSwitch = true
                AnyImsLog.i(
                    TAG,
                    "Deferring DDS switch -> ${formatCandidate(decision.target)} during active call (${decision.reason})"
                )
                val snap = buildSnapshot(
                    config = config,
                    state = AutoDataSimState.DEFERRED_ACTIVE_CALL,
                    currentDdsSubId = currentDds,
                    currentDdsCandidate = currentDdsCandidate,
                    target = decision.target,
                    skippedBlocked = decision.skippedBlockedCardKeys,
                    reason = decision.reason,
                    error = ""
                )
                publishSnapshot(snap)
                snap
            }

            AutoDataDecisionAction.COOLDOWN_SKIP -> {
                val errMsg = latestSnapshot.lastError.ifBlank { "切换默认上网卡未生效，已暂缓重试" }
                val snap = buildSnapshot(
                    config = config,
                    state = AutoDataSimState.COOLDOWN_ERROR,
                    currentDdsSubId = currentDds,
                    currentDdsCandidate = currentDdsCandidate,
                    target = decision.target,
                    skippedBlocked = decision.skippedBlockedCardKeys,
                    reason = decision.reason,
                    error = errMsg
                )
                publishSnapshot(snap)
                snap
            }

            AutoDataDecisionAction.NO_OP -> {
                val snap = buildSnapshot(
                    config = config,
                    state = decision.resultingState,
                    currentDdsSubId = currentDds,
                    currentDdsCandidate = currentDdsCandidate,
                    target = decision.target,
                    skippedBlocked = decision.skippedBlockedCardKeys,
                    reason = decision.reason,
                    error = ""
                )
                publishSnapshot(snap)
                snap
            }

            AutoDataDecisionAction.SWITCH_DEFAULT_DATA -> {
                val target = decision.target ?: return latestSnapshot
                executeDefaultDataSwitchLocked(
                    ctx = ctx,
                    config = config,
                    target = target,
                    currentDdsBefore = currentDds,
                    currentDdsCandidateBefore = currentDdsCandidate,
                    skippedBlocked = decision.skippedBlockedCardKeys,
                    reason = decision.reason
                )
            }
        }
    }

    private fun executeDefaultDataSwitchLocked(
        ctx: Context,
        config: AutoDataSimConfig,
        target: ActiveDataCandidate,
        currentDdsBefore: Int,
        currentDdsCandidateBefore: ActiveDataCandidate?,
        skippedBlocked: Set<String>,
        reason: String
    ): AutoDataSimSnapshot {
        val applyingSnap = buildSnapshot(
            config = config,
            state = AutoDataSimState.APPLYING,
            currentDdsSubId = currentDdsBefore,
            currentDdsCandidate = currentDdsCandidateBefore,
            target = target,
            skippedBlocked = skippedBlocked,
            reason = reason,
            error = ""
        )
        publishSnapshot(applyingSnap)

        AnyImsLog.i(
            TAG,
            "Switching default data SIM: subId=$currentDdsBefore -> ${formatCandidate(target)} ($reason)"
        )

        val (invokedOk, invokeErr) = invokeSetDefaultDataSubId(ctx, target.subId)
        var verifiedDds = readCurrentDefaultDataSubId(ctx)
        if (invokedOk) {
            for (attempt in 1..VERIFY_POLL_ATTEMPTS) {
                if (verifiedDds == target.subId) break
                try {
                    Thread.sleep(VERIFY_POLL_DELAY_MS)
                } catch (_: InterruptedException) {
                    break
                }
                verifiedDds = readCurrentDefaultDataSubId(ctx)
            }
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val succeeded = invokedOk && verifiedDds == target.subId
        retryState = AutoDataSimPolicy.recordSwitchAttemptResult(
            prev = retryState,
            targetSubId = target.subId,
            succeeded = succeeded,
            nowElapsedMs = nowElapsed
        )

        return if (succeeded) {
            lastSelfSwitchedSubId = target.subId
            lastSelfSwitchElapsedMs = nowElapsed
            lastSwitchedCardKey = target.cardKey
            lastSwitchedAtMs = System.currentTimeMillis()
            AnyImsLog.i(
                TAG,
                "Default data SIM switched -> ${formatCandidate(target)} (verified defaultDataSubId=$verifiedDds)"
            )
            // Notify NetworkEnvironmentMonitor so Cross-SIM VoWiFi & Home UI refresh promptly
            try {
                NetworkEnvironmentMonitor.refreshNow()
            } catch (_: Throwable) {
            }
            val finalSnap = buildSnapshot(
                config = config,
                state = AutoDataSimState.IDLE_MATCHED,
                currentDdsSubId = verifiedDds,
                currentDdsCandidate = target,
                target = target,
                skippedBlocked = skippedBlocked,
                reason = "switched($reason)",
                error = ""
            )
            publishSnapshot(finalSnap)
            finalSnap
        } else {
            val detail = invokeErr
                ?: "系统默认上网卡仍为 subId=$verifiedDds（目标 subId=${target.subId}）"
            AnyImsLog.w(
                TAG,
                "Failed switching default data SIM -> ${formatCandidate(target)}: $detail " +
                    "(failures=${retryState.consecutiveFailures}/${AutoDataSimPolicy.MAX_CONSECUTIVE_FAILURES})"
            )
            val finalSnap = buildSnapshot(
                config = config,
                state = AutoDataSimState.COOLDOWN_ERROR,
                currentDdsSubId = verifiedDds,
                currentDdsCandidate = if (verifiedDds == currentDdsBefore) currentDdsCandidateBefore else null,
                target = target,
                skippedBlocked = skippedBlocked,
                reason = "switchFailed($reason)",
                error = detail
            )
            publishSnapshot(finalSnap)
            finalSnap
        }
    }

    // ---- Privileged Telephony Helpers ----

    private data class CandidateScanResult(
        val candidates: List<ActiveDataCandidate>,
        val hasUnresolved: Boolean,
        val hasPendingProfileOrBlockTransition: Boolean
    )

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readActiveCandidates(ctx: Context, trigger: AutoDataTrigger): CandidateScanResult {
        val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return CandidateScanResult(emptyList(), hasUnresolved = false, hasPendingProfileOrBlockTransition = false)
        val baseTm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

        val activeSubs = try {
            sm.activeSubscriptionInfoList.orEmpty()
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "readActiveCandidates failed: ${t.message}")
            return CandidateScanResult(emptyList(), hasUnresolved = false, hasPendingProfileOrBlockTransition = false)
        }

        var hasUnresolved = false
        // Wait for SimProfileManager to finish initial sync or any in-flight card switch so we
        // never evaluate against stale pre-switch slot cellular-block flags (e.g. VOXI -> Holafly).
        var hasPendingTransition = trigger != AutoDataTrigger.BOOT_RESTORE && (
            SimProfileManager.isSyncInProgress() ||
                (SimProfileManager.isStarted() && !SimProfileManager.hasCompletedAnySyncInProcess())
            )
        val candidates = ArrayList<ActiveDataCandidate>(activeSubs.size)

        // Detect transiently loading SIM slots (e.g. mid eSIM switch before SubscriptionInfo settles)
        if (baseTm != null) {
            val modemCount = try {
                baseTm.activeModemCount.coerceIn(1, 4)
            } catch (_: Throwable) {
                2
            }
            for (slot in 0 until modemCount) {
                val simState = try {
                    baseTm.getSimState(slot)
                } catch (_: Throwable) {
                    TelephonyManager.SIM_STATE_UNKNOWN
                }
                if (simState == TelephonyManager.SIM_STATE_NOT_READY) {
                    hasUnresolved = true
                }
            }
        }

        for (sub in activeSubs) {
            val slotId = sub.simSlotIndex
            val subId = sub.subscriptionId
            if (slotId < 0 || subId < 0) continue

            val cardKey = resolveCardKey(sub, baseTm)
            if (cardKey == null) {
                hasUnresolved = true
                continue
            }

            if (trigger != AutoDataTrigger.BOOT_RESTORE &&
                SimProfileManager.isSlotPendingCardSwitch(ctx, slotId, cardKey)
            ) {
                hasPendingTransition = true
            }

            val cfgBlocked = AnyImsConfigStore.load(ctx, slotId).disableCellularSearch
            val cellSnap = CellularSearchController.getCellularBlockSnapshot(ctx, slotId)
            if (cellSnap.state == CellularBlockState.APPLYING) {
                hasPendingTransition = true
            }
            candidates.add(
                ActiveDataCandidate(
                    slotId = slotId,
                    subId = subId,
                    cardKey = cardKey,
                    isCellularBlocked = cfgBlocked || cellSnap.isActivelyBlocked
                )
            )
        }
        return CandidateScanResult(
            candidates = candidates,
            hasUnresolved = hasUnresolved,
            hasPendingProfileOrBlockTransition = hasPendingTransition
        )
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun resolveCardKey(sub: SubscriptionInfo, baseTm: TelephonyManager?): String? {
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
        val allowSubFallback = simState == TelephonyManager.SIM_STATE_READY &&
            (!sub.mccString.isNullOrBlank() || !sub.displayName.isNullOrBlank())

        return SimCardIdentity.buildCardKey(
            iccId = iccId,
            imsi = imsi,
            subId = subId,
            allowSubIdFallback = allowSubFallback
        )
    }

    private fun readCurrentDefaultDataSubId(ctx: Context): Int {
        val direct = try {
            SubscriptionManager.getDefaultDataSubscriptionId()
        } catch (_: Throwable) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        if (direct != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            return direct
        }
        return try {
            Settings.Global.getInt(
                ctx.contentResolver,
                SETTING_MULTI_SIM_DATA_CALL,
                SubscriptionManager.INVALID_SUBSCRIPTION_ID
            )
        } catch (_: Throwable) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
    }

    @SuppressLint("PrivateApi")
    private fun invokeSetDefaultDataSubId(ctx: Context, targetSubId: Int): Pair<Boolean, String?> {
        val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return false to "SubscriptionManager 不可用"

        // Primary: privileged SubscriptionManager.setDefaultDataSubId(int)
        val directMethod = setDefaultDataSubIdMethod
        if (directMethod != null) {
            try {
                directMethod.invoke(sm, targetSubId)
                return true to null
            } catch (ite: InvocationTargetException) {
                val cause = ite.targetException ?: ite
                val msg = "${cause.javaClass.simpleName}: ${cause.message}"
                AnyImsLog.w(TAG, "SubscriptionManager.setDefaultDataSubId($targetSubId) threw $msg")
                if (cause is SecurityException) {
                    return false to "缺少 MODIFY_PHONE_STATE 特权权限（请检查 Root 模块）"
                }
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "SubscriptionManager.setDefaultDataSubId($targetSubId) failed: ${t.message}")
            }
        }

        // Fallback: direct ISub Binder interface (`isub`)
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "isub") as? IBinder
                ?: return false to "isub 系统服务不可用"
            val stubClass = Class.forName("com.android.internal.telephony.ISub\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val iSub = asInterface.invoke(null, binder)
                ?: return false to "ISub 接口绑定失败"
            val m = iSub.javaClass.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType)
            m.invoke(iSub, targetSubId)
            true to null
        } catch (ite: InvocationTargetException) {
            val cause = ite.targetException ?: ite
            val msg = if (cause is SecurityException) {
                "缺少 MODIFY_PHONE_STATE 特权权限（请检查 Root 模块）"
            } else {
                "${cause.javaClass.simpleName}: ${cause.message}"
            }
            false to msg
        } catch (t: Throwable) {
            false to "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun hasAnyActiveCall(ctx: Context, candidates: List<ActiveDataCandidate>): Boolean {
        val slots = LinkedHashSet<Int>().apply {
            add(0)
            add(1)
            for (c in candidates) {
                if (c.slotId >= 0) add(c.slotId)
            }
        }
        for (slot in slots) {
            if (VoWiFiSessionManager.getActiveCallsCountIfCreated(slot) > 0) return true
            if (CellularSearchController.isCallActiveForSlotInternal(ctx, slot)) return true
        }
        return false
    }

    private fun buildSnapshot(
        config: AutoDataSimConfig,
        state: AutoDataSimState,
        currentDdsSubId: Int,
        currentDdsCandidate: ActiveDataCandidate?,
        target: ActiveDataCandidate?,
        skippedBlocked: Set<String>,
        reason: String,
        error: String
    ): AutoDataSimSnapshot {
        return AutoDataSimSnapshot(
            config = config,
            state = state,
            currentDefaultDataSubId = currentDdsSubId,
            currentDefaultDataSlotId = currentDdsCandidate?.slotId,
            currentDefaultDataCardKey = currentDdsCandidate?.cardKey,
            resolvedTargetCardKey = target?.cardKey,
            resolvedTargetSlotId = target?.slotId,
            resolvedTargetSubId = target?.subId,
            skippedBlockedCardKeys = skippedBlocked,
            lastSwitchedCardKey = lastSwitchedCardKey,
            lastSwitchedAtMs = lastSwitchedAtMs,
            lastReason = reason,
            lastError = error
        )
    }

    private fun publishSnapshot(snapshot: AutoDataSimSnapshot) {
        val prev = latestSnapshot
        latestSnapshot = snapshot
        if (prev == snapshot) return
        for (l in listeners) {
            try {
                l(snapshot)
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "AutoDataSim listener threw: ${t.message}")
            }
        }
    }

    private fun formatCandidate(c: ActiveDataCandidate?): String {
        if (c == null) return "(none)"
        return "slot=${c.slotId},subId=${c.subId},${SimCardIdentity.formatForLog(c.cardKey)}"
    }
}
