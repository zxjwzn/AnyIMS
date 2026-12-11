package io.github.anyims.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.telephony.emergency.EmergencyNumber
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.util.AnyImsLog
import java.lang.reflect.InvocationTargetException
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
 * Per-SIM cellular network search controller ("禁止搜索信号").
 *
 * Completely independent of VoWiFi (`SlotConfig.enabled`) and operates purely through Android's
 * privileged Telephony APIs (zero runtime `su`, zero SIM flash writes):
 *
 * 1. Primary backend (`MODEM_DISABLE`): `TelephonyManager.enableModemForSlot(slotId, false/true)`
 *    + `isModemEnabledForSlot(slotId)` on the base `TelephonyManager`. Disables the logical modem
 *    stack for a single slot in < 1s while keeping USIM/ISIM authentication, PhoneAccount, and the
 *    other DSDS slot 100% intact.
 * 2. All-SIMs fast backend (`RADIO_POWER_OFF`): Qualcomm DSDS HALs reject disabling the last
 *    remaining enabled logical modem (`GENERIC_FAILURE`). When ALL active SIMs are marked
 *    `disableCellularSearch = true` (including single-SIM phones or DSDS blocking the 2nd SIM),
 *    invokes `tmForSub.requestRadioPowerOffForReason(RADIO_POWER_REASON_USER)` across EVERY active
 *    subscription simultaneously so neither `SST` fights the other (zero ping-pong, < 1s RF off,
 *    zero RF scans, zero "No service" notifications, Wi-Fi / Bluetooth / SIM AKA / VoWiFi intact).
 *    Restoring any single SIM re-enables its modem, locks still-blocked slots with `MODEM_DISABLE`,
 *    and clears `RADIO_POWER_REASON_USER` across all subscriptions (unless Airplane Mode is ON).
 * 3. Fallback backend (`MANUAL_PLMN_00101`): Only if both `enableModemForSlot` and
 *    `RADIO_POWER_OFF` fail/do not apply on an exotic vendor HAL, falls back on [serialExecutor]
 *    to `tmForSub.setNetworkSelectionModeManual("00101", false)` verified via
 *    `ServiceState.getIsManualSelection()` / `getNetworkSelectionMode() == 2`, and restores via
 *    `setNetworkSelectionModeAutomatic()`.
 * 4. Safety guards:
 *    - Emergency call auto-restore via three layers:
 *      (a) Dynamic `ACTION_EMERGENCY_CALL_STATE_CHANGED` & `ACTION_EMERGENCY_CALLBACK_MODE_CHANGED`
 *      (b) `TelecomManager.isInEmergencyCall()` check inside `TelephonyCallback.CallStateListener`
 *      (c) Isolated `TelephonyCallback.OutgoingEmergencyCallListener` registration (`try/catch`)
 *      Immediately restores ALL disabled slots for a 120s emergency window without mutating user prefs.
 *    - Active-call deferral (`PENDING_CALL_IDLE`) across both VoWiFi active calls and subscription
 *      cellular call state, automatically applied once calls return to idle.
 *    - Modem subsystem restart (SSR) reconciliation via `ACTION_SIM_STATE_CHANGED` with a 15s
 *      per-slot debounce.
 */
object CellularSearchController {
    private const val TAG = "CellSearch"

    private const val EMERGENCY_RESTORE_WINDOW_MS = 120_000L
    private const val SSR_RECONCILE_DEBOUNCE_MS = 15_000L
    private const val SSR_SETTLE_DELAY_MS = 2_000L
    private const val MODEM_VERIFY_POLL_ATTEMPTS = 5
    private const val MODEM_VERIFY_POLL_DELAY_MS = 150L
    private const val RADIO_OFF_VERIFY_POLL_ATTEMPTS = 6
    private const val RADIO_OFF_VERIFY_POLL_DELAY_MS = 150L
    private const val RADIO_POWER_REASON_USER = 0
    private const val BASE_CALL_LISTENER_KEY = -1

    private const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
    private const val ACTION_EMERGENCY_CALL_STATE_CHANGED =
        "android.intent.action.EMERGENCY_CALL_STATE_CHANGED"
    private const val ACTION_EMERGENCY_CALLBACK_MODE_CHANGED =
        "android.intent.action.EMERGENCY_CALLBACK_MODE_CHANGED"
    private const val EXTRA_PHONE_IN_EMERGENCY_CALL =
        "android.telephony.extra.PHONE_IN_EMERGENCY_CALL"
    private const val EXTRA_PHONE_IN_EMERGENCY_CALL_LEGACY = "phone_in_emergency_call"
    private const val EXTRA_PHONE_IN_ECM_STATE = "android.telephony.extra.PHONE_IN_ECM_STATE"
    private const val EXTRA_PHONE_IN_ECM_STATE_LEGACY = "phoneinECMState"

    private val started = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var emergencyRestoreUntilMs: Long = 0L

    private val serialExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AnyIMS-CellSearch").apply { isDaemon = true }
        }

    private val snapshots = ConcurrentHashMap<Int, CellularBlockSnapshot>()
    private val listeners = CopyOnWriteArraySet<(CellularBlockSnapshot) -> Unit>()
    private val lastSsrReconcileElapsedMs = ConcurrentHashMap<Int, Long>()
    private val pendingSsrTasks = ConcurrentHashMap<Int, ScheduledFuture<*>>()
    private val callStateCallbacks =
        ConcurrentHashMap<Int, Pair<TelephonyManager, SlotCallStateCallback>>()

    @Volatile
    private var outgoingEmergencyCallback: OutgoingEmergencyCallback? = null

    @Volatile
    private var emergencyWindowExpiryFuture: ScheduledFuture<*>? = null

    private val enableModemForSlotMethod: Method? by lazy {
        try {
            TelephonyManager::class.java.getMethod(
                "enableModemForSlot",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType
            )
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "TelephonyManager.enableModemForSlot reflection unavailable: ${t.message}")
            null
        }
    }

    private val isModemEnabledForSlotMethod: Method? by lazy {
        try {
            TelephonyManager::class.java.getMethod(
                "isModemEnabledForSlot",
                Int::class.javaPrimitiveType
            )
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "TelephonyManager.isModemEnabledForSlot reflection unavailable: ${t.message}")
            null
        }
    }

    private val requestRadioPowerOffForReasonMethod: Method? by lazy {
        try {
            TelephonyManager::class.java.getMethod(
                "requestRadioPowerOffForReason",
                Int::class.javaPrimitiveType
            )
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "TelephonyManager.requestRadioPowerOffForReason unavailable: ${t.message}")
            null
        }
    }

    private val clearRadioPowerOffForReasonMethod: Method? by lazy {
        try {
            TelephonyManager::class.java.getMethod(
                "clearRadioPowerOffForReason",
                Int::class.javaPrimitiveType
            )
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "TelephonyManager.clearRadioPowerOffForReason unavailable: ${t.message}")
            null
        }
    }

    private val getRadioPowerOffReasonsMethod: Method? by lazy {
        try {
            TelephonyManager::class.java.getMethod("getRadioPowerOffReasons")
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "TelephonyManager.getRadioPowerOffReasons unavailable: ${t.message}")
            null
        }
    }

    private val telecomIsInEmergencyCallMethod: Method? by lazy {
        try {
            TelecomManager::class.java.getMethod("isInEmergencyCall")
        } catch (_: Throwable) {
            null
        }
    }

    internal class OutgoingEmergencyCallback :
        TelephonyCallback(),
        TelephonyCallback.OutgoingEmergencyCallListener {
        override fun onOutgoingEmergencyCall(
            placedEmergencyNumber: EmergencyNumber,
            subscriptionId: Int
        ) {
            AnyImsLog.w(
                TAG,
                "OutgoingEmergencyCallListener triggered (subId=$subscriptionId, num=${placedEmergencyNumber.number}) -> auto-restoring ALL cellular slots"
            )
            onEmergencyCallDetected("OutgoingEmergencyCallListener(subId=$subscriptionId)")
        }
    }

    internal class SlotCallStateCallback(private val boundSubId: Int) :
        TelephonyCallback(),
        TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            val ctx = appContext ?: return
            if (state != TelephonyManager.CALL_STATE_IDLE) {
                if (isTelecomInEmergencyCall(ctx)) {
                    AnyImsLog.w(
                        TAG,
                        "CallStateListener(subId=$boundSubId) detected emergency call (state=$state) -> auto-restoring ALL cellular slots"
                    )
                    onEmergencyCallDetected("TelecomManager.isInEmergencyCall(subId=$boundSubId)")
                }
                return
            }
            val hasPending = snapshots.values.any { it.state == CellularBlockState.PENDING_CALL_IDLE }
            if (hasPending) {
                AnyImsLog.i(
                    TAG,
                    "CallStateListener(subId=$boundSubId) -> CALL_STATE_IDLE; reconciling pending slots"
                )
                serialExecutor.execute {
                    reconcilePendingCallIdleSlotsLocked(
                        ctx,
                        reason = "CallStateListener-idle(subId=$boundSubId)"
                    )
                }
            }
            SimProfileManager.onActiveCallCountChanged(slotId = -1, activeCalls = 0)
            AutoDataSimController.onActiveCallCountChanged(activeCalls = 0)
        }
    }

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            val ctx = appContext ?: context.applicationContext
            when (action) {
                ACTION_EMERGENCY_CALL_STATE_CHANGED -> {
                    val inEmergency = when {
                        intent.hasExtra(EXTRA_PHONE_IN_EMERGENCY_CALL) ->
                            intent.getBooleanExtra(EXTRA_PHONE_IN_EMERGENCY_CALL, true)
                        intent.hasExtra(EXTRA_PHONE_IN_EMERGENCY_CALL_LEGACY) ->
                            intent.getBooleanExtra(EXTRA_PHONE_IN_EMERGENCY_CALL_LEGACY, true)
                        else -> true
                    }
                    if (inEmergency) {
                        AnyImsLog.w(
                            TAG,
                            "ACTION_EMERGENCY_CALL_STATE_CHANGED(inEmergency=true) -> auto-restoring ALL cellular slots"
                        )
                        onEmergencyCallDetected("ACTION_EMERGENCY_CALL_STATE_CHANGED")
                    }
                }

                ACTION_EMERGENCY_CALLBACK_MODE_CHANGED -> {
                    val inEcm = when {
                        intent.hasExtra(EXTRA_PHONE_IN_ECM_STATE) ->
                            intent.getBooleanExtra(EXTRA_PHONE_IN_ECM_STATE, false)
                        else -> intent.getBooleanExtra(EXTRA_PHONE_IN_ECM_STATE_LEGACY, false)
                    }
                    if (inEcm) {
                        AnyImsLog.w(
                            TAG,
                            "ACTION_EMERGENCY_CALLBACK_MODE_CHANGED(inEcm=true) -> auto-restoring ALL cellular slots"
                        )
                        onEmergencyCallDetected("ACTION_EMERGENCY_CALLBACK_MODE_CHANGED")
                    }
                }

                Intent.ACTION_AIRPLANE_MODE_CHANGED -> {
                    val airplaneOn = intent.getBooleanExtra("state", false)
                    if (!airplaneOn) {
                        AnyImsLog.i(TAG, "Airplane mode turned OFF -> scheduling cellular-block reconciliation")
                        for (slot in collectSlotIds(ctx)) {
                            scheduleSsrReconcile(ctx, slot, "AIRPLANE_OFF")
                        }
                    }
                }

                ACTION_SIM_STATE_CHANGED -> {
                    val simState = intent.getStringExtra("ss").orEmpty()
                    val slotId = extractSlotId(intent)
                    val isReadyState = simState == "LOADED" || simState == "READY" || simState.isEmpty()
                    if (!isReadyState) {
                        if (slotId >= 0) {
                            pendingSsrTasks.remove(slotId)?.cancel(false)
                        }
                        return
                    }
                    if (simState == "LOADED" || simState == "READY") {
                        serialExecutor.execute { refreshCallStateListenersLocked(ctx) }
                    }
                    if (slotId >= 0) {
                        scheduleSsrReconcile(ctx, slotId, simState)
                    } else {
                        for (slot in collectSlotIds(ctx)) {
                            scheduleSsrReconcile(ctx, slot, simState)
                        }
                    }
                }
            }
        }
    }

    fun ensureStarted(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!started.compareAndSet(false, true)) return

        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_SIM_STATE_CHANGED)
                addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                addAction(ACTION_EMERGENCY_CALL_STATE_CHANGED)
                addAction(ACTION_EMERGENCY_CALLBACK_MODE_CHANGED)
            }
            ctx.registerReceiver(systemEventReceiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed to register cellular system BroadcastReceiver: ${t.message}")
        }

        serialExecutor.execute {
            registerOutgoingEmergencyCallbackLocked(ctx)
            refreshCallStateListenersLocked(ctx)
            for (slot in collectSlotIds(ctx)) {
                syncSnapshotFromSystemLocked(ctx, slot)
            }
            AnyImsLog.i(TAG, "CellularSearchController started")
        }
    }

    fun addListener(listener: (CellularBlockSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (CellularBlockSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun getCellularBlockSnapshot(context: Context, slotId: Int): CellularBlockSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        snapshots[slotId]?.let { return it }

        val desired = AnyImsConfigStore.load(ctx, slotId).disableCellularSearch
        val baseTm = baseTelephony(ctx)
        val modemEnabled = baseTm?.let { queryModemEnabledForSlot(it, slotId) }
        val subId = getActiveSubIdForSlot(ctx, slotId)
        val tmForSub = if (baseTm != null && subId >= 0) baseTm.createForSubscriptionId(subId) else null
        val radioOffActive = desired && isRadioPowerOffByUserReason(ctx, tmForSub)
        val manualActive = isManualSelectionActive(tmForSub)
        val initial = buildObservedSnapshot(slotId, desired, modemEnabled, radioOffActive, manualActive)
        return snapshots.putIfAbsent(slotId, initial) ?: initial
    }

    fun setCellularSearchDisabled(
        context: Context,
        slotId: Int,
        disabled: Boolean
    ): CellularBlockSnapshot {
        return setCellularSearchDisabledInternal(
            context = context,
            slotId = slotId,
            disabled = disabled,
            persistRevertOnUnsupported = true,
            syncProfile = true,
            reason = "userToggle(disabled=$disabled)"
        )
    }

    /**
     * Invoked by [SimProfileManager] during eSIM switch or active-card profile edit without
     * re-entrantly mutating [io.github.anyims.config.SimProfileStore].
     */
    internal fun setCellularSearchDisabledFromProfile(
        context: Context,
        slotId: Int,
        disabled: Boolean,
        persistRevertOnUnsupported: Boolean = true
    ): CellularBlockSnapshot {
        return setCellularSearchDisabledInternal(
            context = context,
            slotId = slotId,
            disabled = disabled,
            persistRevertOnUnsupported = persistRevertOnUnsupported,
            syncProfile = false,
            reason = "profileApply(disabled=$disabled)"
        )
    }

    private fun setCellularSearchDisabledInternal(
        context: Context,
        slotId: Int,
        disabled: Boolean,
        persistRevertOnUnsupported: Boolean,
        syncProfile: Boolean,
        reason: String
    ): CellularBlockSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        if (syncProfile) {
            SimProfileManager.ensureStarted(ctx)
            AnyImsConfigStore.update(ctx, slotId) { cur ->
                cur.copy(disableCellularSearch = disabled)
            }
        } else {
            AnyImsConfigStore.updateWithoutProfileSync(ctx, slotId) { cur ->
                cur.copy(disableCellularSearch = disabled)
            }
        }
        AnyImsLog.i(TAG, "setCellularSearchDisabled(slot=$slotId, disabled=$disabled, reason=$reason)")

        val prev = snapshots[slotId] ?: CellularBlockSnapshot(slotId = slotId)
        val applying = prev.copy(
            desiredDisabled = disabled,
            state = CellularBlockState.APPLYING,
            lastError = ""
        )
        publishSnapshot(applying)

        val task = Callable {
            refreshCallStateListenersLocked(ctx)
            reconcileSlotLocked(
                ctx = ctx,
                slotId = slotId,
                reason = reason,
                persistRevertOnUnsupported = persistRevertOnUnsupported,
                syncProfileOnRevert = syncProfile
            )
        }
        val future = serialExecutor.submit(task)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return applying
        }
        return try {
            future.get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "setCellularSearchDisabled(slot=$slotId) execution failed", t)
            snapshots[slotId] ?: applying
        }
    }

    fun restoreAllCellularSearch(context: Context) {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        SimProfileManager.ensureStarted(ctx)
        val future = serialExecutor.submit {
            val slots = collectSlotIds(ctx)
            AnyImsLog.i(TAG, "restoreAllCellularSearch: restoring slots=$slots")
            for (slot in slots) {
                AnyImsConfigStore.update(ctx, slot) { cur ->
                    cur.copy(disableCellularSearch = false)
                }
            }
            val baseTm = baseTelephony(ctx)
            if (baseTm != null) {
                for (slot in slots) {
                    val (ok, err) = invokeEnableModemForSlot(baseTm, slot, enable = true)
                    AnyImsLog.i(
                        TAG,
                        "Slot $slot restore (restoreAllCellularSearch): enableModemForSlot(true) -> ok=$ok" +
                            if (err != null) " err=$err" else ""
                    )
                }
                if (!isAirplaneModeOn(ctx)) {
                    clearRadioPowerOffAllActiveSubsLocked(ctx, baseTm, reason = "restoreAllCellularSearch")
                }
            }
            for (slot in slots) {
                restoreNormalLocked(
                    ctx = ctx,
                    slotId = slot,
                    desiredDisabledAfter = false,
                    reason = "restoreAllCellularSearch",
                    skipGlobalRadioClear = true
                )
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            try {
                future.get()
            } catch (t: Throwable) {
                AnyImsLog.e(TAG, "restoreAllCellularSearch failed", t)
            }
        }
    }

    fun onActiveCallCountChanged(slotId: Int, activeCalls: Int) {
        val ctx = appContext ?: return
        if (activeCalls > 0) return
        val cur = snapshots[slotId]
        if (cur?.state == CellularBlockState.PENDING_CALL_IDLE) {
            AnyImsLog.i(TAG, "VoWiFi slot $slotId activeCalls -> 0; reconciling pending cellular state")
            serialExecutor.execute {
                reconcileSlotLocked(
                    ctx = ctx,
                    slotId = slotId,
                    reason = "VoWiFiCallIdle",
                    persistRevertOnUnsupported = true
                )
            }
        }
    }

    /**
     * Invoked by [BootReceiver] when `autoRestoreOnBoot == true` for slots with
     * `disableCellularSearch == true`. Preserves persisted user preference on transient early-boot
     * errors so subsequent retries or `BOOT_COMPLETED` can recover cleanly.
     */
    internal fun reapplySlotForBoot(
        context: Context,
        slotId: Int,
        allowPlmnFallback: Boolean = true
    ): CellularBlockSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val future = serialExecutor.submit(Callable {
            refreshCallStateListenersLocked(ctx)
            reconcileSlotLocked(
                ctx = ctx,
                slotId = slotId,
                reason = "bootRestore(fallback=$allowPlmnFallback)",
                persistRevertOnUnsupported = false,
                allowPlmnFallback = allowPlmnFallback
            )
        })
        return try {
            future.get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "reapplySlotForBoot(slot=$slotId) failed", t)
            getCellularBlockSnapshot(ctx, slotId)
        }
    }

    /**
     * Invoked by [BootReceiver] when `autoRestoreOnBoot == false`: clears stale
     * `disableCellularSearch` and explicitly re-enables the logical modem so vendor RIL caches
     * cannot leave a slot stranded after reboot.
     */
    internal fun clearAndRestoreSlotForBoot(context: Context, slotId: Int) {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val future = serialExecutor.submit {
            AnyImsConfigStore.update(ctx, slotId) { cur ->
                cur.copy(disableCellularSearch = false)
            }
            restoreNormalLocked(
                ctx = ctx,
                slotId = slotId,
                desiredDisabledAfter = false,
                reason = "bootClearStale"
            )
        }
        try {
            future.get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "clearAndRestoreSlotForBoot(slot=$slotId) failed", t)
        }
    }

    private fun onEmergencyCallDetected(source: String) {
        val ctx = appContext ?: return
        val until = SystemClock.elapsedRealtime() + EMERGENCY_RESTORE_WINDOW_MS
        emergencyRestoreUntilMs = until

        serialExecutor.execute {
            val baseTm = baseTelephony(ctx)
            val slots = collectSlotIds(ctx)
            AnyImsLog.w(
                TAG,
                "EMERGENCY AUTO-RESTORE [$source]: window=${EMERGENCY_RESTORE_WINDOW_MS / 1000}s; scanning slots=$slots"
            )
            // First re-enable all logical modems and clear radio power-off globally in one atomic sweep
            if (baseTm != null) {
                var needsGlobalClear = false
                for (slot in slots) {
                    val cfg = AnyImsConfigStore.load(ctx, slot)
                    val modemEnabled = queryModemEnabledForSlot(baseTm, slot)
                    val subId = getActiveSubIdForSlot(ctx, slot)
                    val tmForSub = if (subId >= 0) baseTm.createForSubscriptionId(subId) else null
                    val radioOffActive = queryRadioPowerOffHasUserReason(tmForSub)
                    val cachedBlocked = snapshots[slot]?.isActivelyBlocked == true
                    if (cfg.disableCellularSearch || cachedBlocked || modemEnabled == false || radioOffActive) {
                        val (ok, err) = invokeEnableModemForSlot(baseTm, slot, enable = true)
                        AnyImsLog.w(
                            TAG,
                            "EMERGENCY AUTO-RESTORE [$source]: enableModemForSlot($slot, true) -> ok=$ok" +
                                if (err != null) " err=$err" else ""
                        )
                        if (radioOffActive || snapshots[slot]?.backend == CellularBlockBackend.RADIO_POWER_OFF) {
                            needsGlobalClear = true
                        }
                    }
                }
                if (needsGlobalClear) {
                    clearRadioPowerOffAllActiveSubsLocked(ctx, baseTm, reason = "EMERGENCY:$source")
                }
            }
            for (slot in slots) {
                val cfg = AnyImsConfigStore.load(ctx, slot)
                val modemEnabled = baseTm?.let { queryModemEnabledForSlot(it, slot) }
                val subId = getActiveSubIdForSlot(ctx, slot)
                val tmForSub = if (baseTm != null && subId >= 0) baseTm.createForSubscriptionId(subId) else null
                val radioOffActive = isRadioPowerOffByUserReason(ctx, tmForSub)
                val manualActive = isManualSelectionActive(tmForSub)
                val cachedBlocked = snapshots[slot]?.isActivelyBlocked == true

                if (cfg.disableCellularSearch || cachedBlocked || modemEnabled == false || radioOffActive || manualActive) {
                    AnyImsLog.w(
                        TAG,
                        "EMERGENCY AUTO-RESTORE [$source]: finalizing slot=$slot " +
                            "(savedDisable=${cfg.disableCellularSearch}, modemEn=$modemEnabled, radioOff=$radioOffActive, manual=$manualActive)"
                    )
                    // Do NOT mutate AnyImsConfigStore — preserve user's saved preference!
                    restoreNormalLocked(
                        ctx = ctx,
                        slotId = slot,
                        desiredDisabledAfter = cfg.disableCellularSearch,
                        reason = "EMERGENCY:$source",
                        forceClearRadioOff = true,
                        keepOtherBlockedModems = false,
                        skipGlobalRadioClear = true
                    )
                }
            }
            scheduleEmergencyWindowExpiryLocked(ctx)
        }
    }

    private fun scheduleEmergencyWindowExpiryLocked(ctx: Context) {
        emergencyWindowExpiryFuture?.cancel(false)
        emergencyWindowExpiryFuture = serialExecutor.schedule(
            {
                if (isEmergencyRestoreActive(ctx)) {
                    scheduleEmergencyWindowExpiryLocked(ctx)
                    return@schedule
                }
                AnyImsLog.i(TAG, "Emergency auto-restore window expired -> reconciling slots")
                for (slot in collectSlotIds(ctx)) {
                    val cfg = AnyImsConfigStore.load(ctx, slot)
                    if (cfg.disableCellularSearch) {
                        reconcileSlotLocked(
                            ctx = ctx,
                            slotId = slot,
                            reason = "emergencyWindowExpired",
                            persistRevertOnUnsupported = false
                        )
                    }
                }
            },
            EMERGENCY_RESTORE_WINDOW_MS + 1_000L,
            TimeUnit.MILLISECONDS
        )
    }

    private fun scheduleSsrReconcile(ctx: Context, slotId: Int, simState: String) {
        val cfg = AnyImsConfigStore.load(ctx, slotId)
        val cached = snapshots[slotId]
        if (!cfg.disableCellularSearch && cached?.isActivelyBlocked != true &&
            cached?.state != CellularBlockState.PENDING_CALL_IDLE
        ) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        val last = lastSsrReconcileElapsedMs[slotId] ?: 0L
        if (last != 0L && now - last < SSR_RECONCILE_DEBOUNCE_MS) {
            return
        }

        pendingSsrTasks.remove(slotId)?.cancel(false)
        val scheduled = serialExecutor.schedule(
            {
                pendingSsrTasks.remove(slotId)
                val nowRun = SystemClock.elapsedRealtime()
                val lastRun = lastSsrReconcileElapsedMs[slotId] ?: 0L
                if (lastRun != 0L && nowRun - lastRun < SSR_RECONCILE_DEBOUNCE_MS) {
                    return@schedule
                }
                if (SimProfileManager.hasCardMismatchPending(ctx, slotId)) {
                    AnyImsLog.i(
                        TAG,
                        "Slot $slotId SSR reconcile skipped ($simState): SIM card switch pending profile sync"
                    )
                    SimProfileManager.scheduleSync(ctx, "ssrCardMismatch(slot=$slotId)", delayMs = 0L)
                    return@schedule
                }
                val latestCfg = AnyImsConfigStore.load(ctx, slotId)
                if (!latestCfg.disableCellularSearch) {
                    return@schedule
                }
                val result = reconcileSlotLocked(
                    ctx = ctx,
                    slotId = slotId,
                    reason = "SSR_SIM_STATE($simState)",
                    persistRevertOnUnsupported = false
                )
                if (result.state != CellularBlockState.UNSUPPORTED) {
                    lastSsrReconcileElapsedMs[slotId] = SystemClock.elapsedRealtime()
                }
            },
            SSR_SETTLE_DELAY_MS,
            TimeUnit.MILLISECONDS
        )
        pendingSsrTasks[slotId] = scheduled
    }

    private fun reconcilePendingCallIdleSlotsLocked(ctx: Context, reason: String) {
        for ((slotId, snap) in snapshots) {
            if (snap.state == CellularBlockState.PENDING_CALL_IDLE) {
                reconcileSlotLocked(
                    ctx = ctx,
                    slotId = slotId,
                    reason = reason,
                    persistRevertOnUnsupported = true
                )
            }
        }
    }

    private fun reconcileSlotLocked(
        ctx: Context,
        slotId: Int,
        reason: String,
        persistRevertOnUnsupported: Boolean,
        allowPlmnFallback: Boolean = true,
        syncProfileOnRevert: Boolean = true
    ): CellularBlockSnapshot {
        val cfg = AnyImsConfigStore.load(ctx, slotId)
        val baseTm = baseTelephony(ctx)
        val modemEnabled = baseTm?.let { queryModemEnabledForSlot(it, slotId) }
        val subId = getActiveSubIdForSlot(ctx, slotId)
        val tmForSub = if (baseTm != null && subId >= 0) baseTm.createForSubscriptionId(subId) else null
        val radioOffActive = isRadioPowerOffByUserReason(ctx, tmForSub)
        val manualActive = isManualSelectionActive(tmForSub)
        val callActive = isCallActiveForSlot(ctx, slotId)
        val emergencyActive = isEmergencyRestoreActive(ctx)

        val action = CellularSearchPolicy.decideReconcileAction(
            desiredDisabled = cfg.disableCellularSearch,
            modemCurrentlyEnabled = modemEnabled,
            manualSelectionActive = manualActive,
            isCallActive = callActive,
            emergencyRestoreActive = emergencyActive,
            radioPowerOffActive = radioOffActive
        )

        AnyImsLog.i(
            TAG,
            "reconcile(slot=$slotId, reason=$reason): desired=${cfg.disableCellularSearch} " +
                "modemEn=$modemEnabled radioOff=$radioOffActive manual=$manualActive call=$callActive emerg=$emergencyActive -> $action"
        )

        return when (action) {
            CellularSearchPolicy.ReconcileAction.APPLY_BLOCK -> {
                applyBlockLocked(
                    ctx = ctx,
                    slotId = slotId,
                    baseTm = baseTm,
                    tmForSub = tmForSub,
                    subId = subId,
                    persistRevertOnUnsupported = persistRevertOnUnsupported,
                    allowPlmnFallback = allowPlmnFallback,
                    syncProfileOnRevert = syncProfileOnRevert
                )
            }

            CellularSearchPolicy.ReconcileAction.RESTORE_NORMAL -> {
                restoreNormalLocked(
                    ctx = ctx,
                    slotId = slotId,
                    desiredDisabledAfter = cfg.disableCellularSearch,
                    reason = reason,
                    forceClearRadioOff = emergencyActive,
                    keepOtherBlockedModems = !emergencyActive
                )
            }

            CellularSearchPolicy.ReconcileAction.DEFER_UNTIL_CALL_IDLE -> {
                val backend = when {
                    radioOffActive -> CellularBlockBackend.RADIO_POWER_OFF
                    modemEnabled == false -> CellularBlockBackend.MODEM_DISABLE
                    manualActive -> CellularBlockBackend.MANUAL_PLMN_00101
                    else -> CellularBlockBackend.NONE
                }
                val deferred = CellularBlockSnapshot(
                    slotId = slotId,
                    desiredDisabled = cfg.disableCellularSearch,
                    state = CellularBlockState.PENDING_CALL_IDLE,
                    backend = backend,
                    lastError = ""
                )
                publishSnapshot(deferred)
                deferred
            }

            CellularSearchPolicy.ReconcileAction.NO_OP -> {
                val snap = buildObservedSnapshot(
                    slotId = slotId,
                    desiredDisabled = cfg.disableCellularSearch,
                    modemEnabled = modemEnabled,
                    radioOffActive = radioOffActive,
                    manualActive = manualActive
                )
                publishSnapshot(snap)
                snap
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun applyBlockLocked(
        ctx: Context,
        slotId: Int,
        baseTm: TelephonyManager?,
        tmForSub: TelephonyManager?,
        subId: Int,
        persistRevertOnUnsupported: Boolean,
        allowPlmnFallback: Boolean = true,
        syncProfileOnRevert: Boolean = true
    ): CellularBlockSnapshot {
        if (baseTm == null) {
            return publishUnsupported(
                ctx = ctx,
                slotId = slotId,
                error = "TelephonyManager 不可用",
                persistRevert = persistRevertOnUnsupported,
                syncProfile = syncProfileOnRevert
            )
        }

        val currentBackend = snapshots[slotId]?.backend ?: CellularBlockBackend.NONE
        publishSnapshot(
            CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = true,
                state = CellularBlockState.APPLYING,
                backend = currentBackend
            )
        )

        // 1. Primary path: Per-Slot Logical Modem Disable (enableModemForSlot)
        val firstPrimary = attemptSingleSlotModemDisableLocked(baseTm, slotId, retryIndex = 0)
        if (firstPrimary.snapshot != null) {
            return firstPrimary.snapshot
        }
        var primaryErr = firstPrimary.error

        // 2. All-SIMs fast path: when ALL active SIMs want cellular search disabled (DSDS last SIM
        //    or single-SIM device), Qualcomm rejects disabling the last logical modem. Powering off
        //    cellular radio across ALL active subscriptions via requestRadioPowerOffForReason(USER)
        //    finishes in < 1s with zero ping-pong, zero RF scans, and zero "No service" notifications
        //    while keeping Wi-Fi, Bluetooth, USIM/ISIM AKA, and VoWiFi over Wi-Fi intact.
        val activeSlotToSub = getActiveSlotToSubMap(ctx)
        val desiredDisabledSlots = activeSlotToSub.keys
            .filter { AnyImsConfigStore.load(ctx, it).disableCellularSearch }
            .toSet()
        if (CellularSearchPolicy.shouldUseAllRadioPowerOff(activeSlotToSub.keys, desiredDisabledSlots)) {
            val allRadioOffSnap = applyAllRadioPowerOffLocked(ctx, baseTm, slotId, activeSlotToSub)
            if (allRadioOffSnap != null) {
                return allRadioOffSnap
            }
        } else if (
            CellularSearchPolicy.shouldRetrySingleSlotModemDisable(
                activeSlotIds = activeSlotToSub.keys,
                desiredDisabledSlots = desiredDisabledSlots,
                invokedWithoutException = primaryErr == null
            )
        ) {
            // Single-slot transient RIL rejection (e.g., Qualcomm RIL_E_DEVICE_IN_USE during brief
            // RRC/NAS activity): retry briefly before falling into the 60s manual PLMN "00101" path.
            for ((idx, delayMs) in CellularSearchPolicy.MODEM_DISABLE_RETRY_BACKOFF_MS.withIndex()) {
                val retryNum = idx + 1
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (!AnyImsConfigStore.load(ctx, slotId).disableCellularSearch || isEmergencyRestoreActive(ctx)) {
                    AnyImsLog.i(
                        TAG,
                        "Slot $slotId aborting enableModemForSlot(false) retry #$retryNum (config changed or emergency)"
                    )
                    val observed = buildObservedSnapshot(
                        slotId = slotId,
                        desiredDisabled = AnyImsConfigStore.load(ctx, slotId).disableCellularSearch,
                        modemEnabled = queryModemEnabledForSlot(baseTm, slotId),
                        radioOffActive = isRadioPowerOffByUserReason(ctx, tmForSub),
                        manualActive = isManualSelectionActive(tmForSub)
                    )
                    publishSnapshot(observed)
                    return observed
                }
                if (queryModemEnabledForSlot(baseTm, slotId) == false) {
                    AnyImsLog.i(
                        TAG,
                        "Slot $slotId cellular search DISABLED via MODEM_DISABLE (observed before retry #$retryNum)"
                    )
                    val snap = CellularBlockSnapshot(
                        slotId = slotId,
                        desiredDisabled = true,
                        state = CellularBlockState.BLOCKED_MODEM,
                        backend = CellularBlockBackend.MODEM_DISABLE,
                        lastError = ""
                    )
                    publishSnapshot(snap)
                    return snap
                }
                val retryAttempt = attemptSingleSlotModemDisableLocked(baseTm, slotId, retryIndex = retryNum)
                if (retryAttempt.snapshot != null) {
                    return retryAttempt.snapshot
                }
                if (retryAttempt.error != null) {
                    primaryErr = retryAttempt.error
                    break
                }
            }
        }

        // 3. Fallback path: Manual PLMN "00101" (runs strictly on serialExecutor, never UI/Binder!)
        AnyImsLog.w(
            TAG,
            "Slot $slotId falling back to manual PLMN ${CellularSearchPolicy.FALLBACK_BLOCK_PLMN}"
        )
        if (!allowPlmnFallback) {
            val pendingSnap = CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = true,
                state = CellularBlockState.ACTIVE_NORMAL,
                backend = CellularBlockBackend.NONE,
                lastError = primaryErr ?: "等待基带就绪"
            )
            publishSnapshot(pendingSnap)
            return pendingSnap
        }

        if (tmForSub == null || subId < 0) {
            return publishUnsupported(
                ctx = ctx,
                slotId = slotId,
                error = primaryErr ?: "未检测到可用 SIM 卡",
                persistRevert = persistRevertOnUnsupported,
                syncProfile = syncProfileOnRevert
            )
        }

        var fallbackErr: String? = null
        val t0 = SystemClock.elapsedRealtime()
        try {
            val manualRet = tmForSub.setNetworkSelectionModeManual(
                CellularSearchPolicy.FALLBACK_BLOCK_PLMN,
                false
            )
            val elapsed = SystemClock.elapsedRealtime() - t0
            AnyImsLog.i(
                TAG,
                "Slot $slotId (subId=$subId) setNetworkSelectionModeManual(${CellularSearchPolicy.FALLBACK_BLOCK_PLMN}, false) -> $manualRet (${elapsed}ms)"
            )
        } catch (t: Throwable) {
            fallbackErr = t.message ?: t.javaClass.simpleName
            AnyImsLog.w(TAG, "Slot $slotId manual PLMN fallback threw: $fallbackErr")
        }

        // Verify ground truth via ServiceState.isManualSelection / networkSelectionMode == 2
        if (isManualSelectionActive(tmForSub)) {
            AnyImsLog.i(
                TAG,
                "Slot $slotId (subId=$subId) cellular search DISABLED via fallback MANUAL_PLMN_00101"
            )
            val snap = CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = true,
                state = CellularBlockState.BLOCKED_PLMN,
                backend = CellularBlockBackend.MANUAL_PLMN_00101,
                lastError = ""
            )
            publishSnapshot(snap)
            return snap
        }

        return publishUnsupported(
            ctx = ctx,
            slotId = slotId,
            error = fallbackErr ?: primaryErr ?: "当前设备基带不支持禁止搜网",
            persistRevert = persistRevertOnUnsupported,
            syncProfile = syncProfileOnRevert
        )
    }

    private data class PrimaryModemDisableAttempt(
        val snapshot: CellularBlockSnapshot?,
        val error: String?
    )

    private fun attemptSingleSlotModemDisableLocked(
        baseTm: TelephonyManager,
        slotId: Int,
        retryIndex: Int
    ): PrimaryModemDisableAttempt {
        val retrySuffix = if (retryIndex > 0) ", retry #$retryIndex" else ""
        val (primaryOk, primaryErr) = invokeEnableModemForSlot(baseTm, slotId, enable = false)
        if (primaryOk) {
            var verifiedDisabled = false
            for (attempt in 1..MODEM_VERIFY_POLL_ATTEMPTS) {
                val enabledNow = queryModemEnabledForSlot(baseTm, slotId)
                if (enabledNow == false) {
                    verifiedDisabled = true
                    break
                }
                if (attempt < MODEM_VERIFY_POLL_ATTEMPTS) {
                    try {
                        Thread.sleep(MODEM_VERIFY_POLL_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            if (verifiedDisabled) {
                AnyImsLog.i(
                    TAG,
                    "Slot $slotId cellular search DISABLED via MODEM_DISABLE (enableModemForSlot=false$retrySuffix)"
                )
                val snap = CellularBlockSnapshot(
                    slotId = slotId,
                    desiredDisabled = true,
                    state = CellularBlockState.BLOCKED_MODEM,
                    backend = CellularBlockBackend.MODEM_DISABLE,
                    lastError = ""
                )
                publishSnapshot(snap)
                return PrimaryModemDisableAttempt(snapshot = snap, error = null)
            }
            AnyImsLog.w(
                TAG,
                "Slot $slotId enableModemForSlot(false$retrySuffix) returned true but isModemEnabledForSlot stayed enabled"
            )
            return PrimaryModemDisableAttempt(snapshot = null, error = null)
        }
        AnyImsLog.w(
            TAG,
            "Slot $slotId enableModemForSlot(false$retrySuffix) failed (${primaryErr ?: "returned false"})"
        )
        return PrimaryModemDisableAttempt(snapshot = null, error = primaryErr)
    }

    @SuppressLint("MissingPermission")
    private fun applyAllRadioPowerOffLocked(
        ctx: Context,
        baseTm: TelephonyManager,
        triggerSlotId: Int,
        activeSlotToSub: Map<Int, Int>
    ): CellularBlockSnapshot? {
        if (activeSlotToSub.isEmpty()) return null
        val t0 = SystemClock.elapsedRealtime()

        if (!isAirplaneModeOn(ctx)) {
            val reqMethod = requestRadioPowerOffForReasonMethod ?: return null
            var invokedAny = false
            for ((slot, subId) in activeSlotToSub) {
                if (subId < 0) continue
                try {
                    val tmForSub = baseTm.createForSubscriptionId(subId)
                    reqMethod.invoke(tmForSub, RADIO_POWER_REASON_USER)
                    invokedAny = true
                } catch (e: InvocationTargetException) {
                    val cause = e.targetException ?: e
                    AnyImsLog.w(
                        TAG,
                        "Slot $slot (subId=$subId) requestRadioPowerOffForReason(USER) failed: ${cause.message}"
                    )
                    return null
                } catch (t: Throwable) {
                    AnyImsLog.w(
                        TAG,
                        "Slot $slot (subId=$subId) requestRadioPowerOffForReason(USER) failed: ${t.message}"
                    )
                    return null
                }
            }
            if (!invokedAny) return null

            var verified = false
            for (attempt in 1..RADIO_OFF_VERIFY_POLL_ATTEMPTS) {
                val allOff = activeSlotToSub.values.all { subId ->
                    subId < 0 || queryRadioPowerOffHasUserReason(baseTm.createForSubscriptionId(subId))
                }
                if (allOff) {
                    verified = true
                    break
                }
                if (attempt < RADIO_OFF_VERIFY_POLL_ATTEMPTS) {
                    try {
                        Thread.sleep(RADIO_OFF_VERIFY_POLL_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            if (!verified) {
                AnyImsLog.w(TAG, "requestRadioPowerOffForReason(USER) did not verify across active subs=$activeSlotToSub")
                return null
            }
        }

        val elapsed = SystemClock.elapsedRealtime() - t0
        AnyImsLog.i(
            TAG,
            "All active SIMs (${activeSlotToSub.keys}) cellular search DISABLED via RADIO_POWER_OFF in ${elapsed}ms"
        )
        var triggerSnap: CellularBlockSnapshot? = null
        for (slot in activeSlotToSub.keys.sorted()) {
            val snap = CellularBlockSnapshot(
                slotId = slot,
                desiredDisabled = true,
                state = CellularBlockState.BLOCKED_RADIO_OFF,
                backend = CellularBlockBackend.RADIO_POWER_OFF,
                lastError = ""
            )
            publishSnapshot(snap)
            if (slot == triggerSlotId) {
                triggerSnap = snap
            }
        }
        return triggerSnap ?: CellularBlockSnapshot(
            slotId = triggerSlotId,
            desiredDisabled = true,
            state = CellularBlockState.BLOCKED_RADIO_OFF,
            backend = CellularBlockBackend.RADIO_POWER_OFF,
            lastError = ""
        )
    }

    @SuppressLint("MissingPermission")
    private fun clearRadioPowerOffAllActiveSubsLocked(
        ctx: Context,
        baseTm: TelephonyManager,
        reason: String
    ) {
        val clearMethod = clearRadioPowerOffForReasonMethod ?: return
        val activeSlotToSub = getActiveSlotToSubMap(ctx)
        for ((slot, subId) in activeSlotToSub) {
            if (subId < 0) continue
            try {
                clearMethod.invoke(baseTm.createForSubscriptionId(subId), RADIO_POWER_REASON_USER)
                AnyImsLog.i(TAG, "Slot $slot (subId=$subId) restore ($reason): clearRadioPowerOffForReason(USER) issued")
            } catch (e: InvocationTargetException) {
                val cause = e.targetException ?: e
                AnyImsLog.w(TAG, "Slot $slot clearRadioPowerOffForReason(USER) failed: ${cause.message}")
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "Slot $slot clearRadioPowerOffForReason(USER) failed: ${t.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun restoreNormalLocked(
        ctx: Context,
        slotId: Int,
        desiredDisabledAfter: Boolean,
        reason: String,
        forceClearRadioOff: Boolean = false,
        keepOtherBlockedModems: Boolean = true,
        skipGlobalRadioClear: Boolean = false
    ): CellularBlockSnapshot {
        val baseTm = baseTelephony(ctx)
        val prev = snapshots[slotId]
        val subId = getActiveSubIdForSlot(ctx, slotId)
        val tmForSub = if (baseTm != null && subId >= 0) baseTm.createForSubscriptionId(subId) else null
        val wasRadioOff = prev?.backend == CellularBlockBackend.RADIO_POWER_OFF ||
            isRadioPowerOffByUserReason(ctx, tmForSub)

        if (baseTm != null) {
            // 1. Always re-enable the target slot's logical modem first so enabledModemCount >= 1.
            val (ok, err) = invokeEnableModemForSlot(baseTm, slotId, enable = true)
            AnyImsLog.i(
                TAG,
                "Slot $slotId restore ($reason): enableModemForSlot(true) -> ok=$ok" +
                    if (err != null) " err=$err" else ""
            )

            // 2. When transitioning out of ALL-SIMs RADIO_POWER_OFF back to partial blocking,
            //    lock any still-disabled peer slots with MODEM_DISABLE BEFORE powering RF back ON,
            //    then clear RADIO_POWER_REASON_USER across ALL active subscriptions so neither SST
            //    fights the other, and re-verify peer modem locks immediately after.
            if (wasRadioOff && !skipGlobalRadioClear) {
                val stillBlockedPeers = if (keepOtherBlockedModems) {
                    getActiveSlotToSubMap(ctx).keys.filter { other ->
                        other != slotId && AnyImsConfigStore.load(ctx, other).disableCellularSearch
                    }
                } else {
                    emptyList()
                }
                for (peer in stillBlockedPeers) {
                    val (peerOk, peerErr) = invokeEnableModemForSlot(baseTm, peer, enable = false)
                    AnyImsLog.i(
                        TAG,
                        "Peer slot $peer pre-lock before radio-on ($reason): enableModemForSlot(false) -> ok=$peerOk" +
                            if (peerErr != null) " err=$peerErr" else ""
                    )
                }

                if (forceClearRadioOff || !isAirplaneModeOn(ctx)) {
                    clearRadioPowerOffAllActiveSubsLocked(ctx, baseTm, reason)
                } else {
                    AnyImsLog.i(TAG, "Slot $slotId restore ($reason): Airplane Mode is ON; skipping clearRadioPowerOffForReason")
                }

                for (peer in stillBlockedPeers) {
                    var peerModemEnabled = queryModemEnabledForSlot(baseTm, peer)
                    if (peerModemEnabled != false) {
                        val (retryOk, retryErr) = invokeEnableModemForSlot(baseTm, peer, enable = false)
                        AnyImsLog.i(
                            TAG,
                            "Peer slot $peer post-radio-on lock ($reason): enableModemForSlot(false) -> ok=$retryOk" +
                                if (retryErr != null) " err=$retryErr" else ""
                        )
                        if (retryOk) {
                            for (attempt in 1..MODEM_VERIFY_POLL_ATTEMPTS) {
                                peerModemEnabled = queryModemEnabledForSlot(baseTm, peer)
                                if (peerModemEnabled == false) break
                                if (attempt < MODEM_VERIFY_POLL_ATTEMPTS) {
                                    try {
                                        Thread.sleep(MODEM_VERIFY_POLL_DELAY_MS)
                                    } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        break
                                    }
                                }
                            }
                        } else {
                            peerModemEnabled = queryModemEnabledForSlot(baseTm, peer)
                        }
                    }
                    if (peerModemEnabled == false) {
                        publishSnapshot(
                            CellularBlockSnapshot(
                                slotId = peer,
                                desiredDisabled = true,
                                state = CellularBlockState.BLOCKED_MODEM,
                                backend = CellularBlockBackend.MODEM_DISABLE,
                                lastError = ""
                            )
                        )
                    } else {
                        reconcileSlotLocked(
                            ctx = ctx,
                            slotId = peer,
                            reason = "peerTransitionFromRadioOff($reason)",
                            persistRevertOnUnsupported = false
                        )
                    }
                }
            }
        }

        val needsAutoPlmn = prev?.backend == CellularBlockBackend.MANUAL_PLMN_00101 ||
            isManualSelectionActive(tmForSub)
        if (tmForSub != null && needsAutoPlmn) {
            try {
                tmForSub.setNetworkSelectionModeAutomatic()
                AnyImsLog.i(
                    TAG,
                    "Slot $slotId (subId=$subId) restore ($reason): setNetworkSelectionModeAutomatic() issued"
                )
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "Slot $slotId setNetworkSelectionModeAutomatic() failed: ${t.message}")
            }
        }

        val snap = CellularBlockSnapshot(
            slotId = slotId,
            desiredDisabled = desiredDisabledAfter,
            state = CellularBlockState.ACTIVE_NORMAL,
            backend = CellularBlockBackend.NONE,
            lastError = ""
        )
        publishSnapshot(snap)
        return snap
    }

    private fun publishUnsupported(
        ctx: Context,
        slotId: Int,
        error: String,
        persistRevert: Boolean,
        syncProfile: Boolean = true
    ): CellularBlockSnapshot {
        if (persistRevert) {
            if (syncProfile) {
                AnyImsConfigStore.update(ctx, slotId) { cur ->
                    cur.copy(disableCellularSearch = false)
                }
            } else {
                AnyImsConfigStore.updateWithoutProfileSync(ctx, slotId) { cur ->
                    cur.copy(disableCellularSearch = false)
                }
            }
        }
        val snap = CellularBlockSnapshot(
            slotId = slotId,
            desiredDisabled = !persistRevert,
            state = CellularBlockState.UNSUPPORTED,
            backend = CellularBlockBackend.NONE,
            lastError = error
        )
        publishSnapshot(snap)
        return snap
    }

    private fun syncSnapshotFromSystemLocked(ctx: Context, slotId: Int) {
        val cfg = AnyImsConfigStore.load(ctx, slotId)
        val baseTm = baseTelephony(ctx)
        val modemEnabled = baseTm?.let { queryModemEnabledForSlot(it, slotId) }
        val subId = getActiveSubIdForSlot(ctx, slotId)
        val tmForSub = if (baseTm != null && subId >= 0) baseTm.createForSubscriptionId(subId) else null
        val radioOffActive = cfg.disableCellularSearch && isRadioPowerOffByUserReason(ctx, tmForSub)
        val manualActive = isManualSelectionActive(tmForSub)
        val snap = buildObservedSnapshot(slotId, cfg.disableCellularSearch, modemEnabled, radioOffActive, manualActive)
        publishSnapshot(snap)
    }

    private fun buildObservedSnapshot(
        slotId: Int,
        desiredDisabled: Boolean,
        modemEnabled: Boolean?,
        radioOffActive: Boolean,
        manualActive: Boolean
    ): CellularBlockSnapshot {
        return when {
            radioOffActive -> CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = desiredDisabled,
                state = CellularBlockState.BLOCKED_RADIO_OFF,
                backend = CellularBlockBackend.RADIO_POWER_OFF
            )

            modemEnabled == false -> CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = desiredDisabled,
                state = CellularBlockState.BLOCKED_MODEM,
                backend = CellularBlockBackend.MODEM_DISABLE
            )

            manualActive -> CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = desiredDisabled,
                state = CellularBlockState.BLOCKED_PLMN,
                backend = CellularBlockBackend.MANUAL_PLMN_00101
            )

            else -> CellularBlockSnapshot(
                slotId = slotId,
                desiredDisabled = desiredDisabled,
                state = CellularBlockState.ACTIVE_NORMAL,
                backend = CellularBlockBackend.NONE
            )
        }
    }

    private fun publishSnapshot(snapshot: CellularBlockSnapshot) {
        val prev = snapshots.put(snapshot.slotId, snapshot)
        if (prev == snapshot) return
        for (l in listeners) {
            try {
                l(snapshot)
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerOutgoingEmergencyCallbackLocked(ctx: Context) {
        if (outgoingEmergencyCallback != null) return
        val baseTm = baseTelephony(ctx) ?: return
        val cb = OutgoingEmergencyCallback()
        try {
            baseTm.registerTelephonyCallback(serialExecutor, cb)
            outgoingEmergencyCallback = cb
            AnyImsLog.i(TAG, "Registered TelephonyCallback.OutgoingEmergencyCallListener")
        } catch (t: Throwable) {
            // Expected on non-platform-signed builds lacking signature-level READ_ACTIVE_EMERGENCY_SESSION;
            // ACTION_EMERGENCY_CALL_STATE_CHANGED + TelecomManager.isInEmergencyCall() remain active.
            AnyImsLog.i(
                TAG,
                "OutgoingEmergencyCallListener registration skipped (${t.javaClass.simpleName}: ${t.message}); " +
                    "ACTION_EMERGENCY_CALL_STATE_CHANGED & TelecomManager fallback active"
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshCallStateListenersLocked(ctx: Context) {
        val baseTm = baseTelephony(ctx) ?: return
        val desiredKeys = LinkedHashSet<Int>()
        desiredKeys.add(BASE_CALL_LISTENER_KEY)
        try {
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            sm?.activeSubscriptionInfoList?.forEach { info ->
                if (info.subscriptionId >= 0) {
                    desiredKeys.add(info.subscriptionId)
                }
            }
        } catch (_: Throwable) {
        }

        // Remove stale subscription callbacks
        val existingKeys = callStateCallbacks.keys.toList()
        for (key in existingKeys) {
            if (key !in desiredKeys) {
                callStateCallbacks.remove(key)?.let { (tm, cb) ->
                    try {
                        tm.unregisterTelephonyCallback(cb)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        // Register missing callbacks (each strictly implements only CallStateListener)
        for (key in desiredKeys) {
            if (callStateCallbacks.containsKey(key)) continue
            val tm = if (key == BASE_CALL_LISTENER_KEY) baseTm else baseTm.createForSubscriptionId(key)
            val cb = SlotCallStateCallback(key)
            try {
                tm.registerTelephonyCallback(serialExecutor, cb)
                callStateCallbacks[key] = tm to cb
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "CallStateListener registration failed (subId=$key): ${t.message}")
            }
        }
    }

    private fun baseTelephony(context: Context): TelephonyManager? {
        return context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    }

    @SuppressLint("MissingPermission")
    private fun getActiveSubIdForSlot(context: Context, slotId: Int): Int {
        return try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            sm?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slotId }?.subscriptionId
                ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
        } catch (_: Throwable) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
    }

    @SuppressLint("MissingPermission")
    private fun getActiveSlotToSubMap(context: Context): Map<Int, Int> {
        val result = LinkedHashMap<Int, Int>()
        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            sm?.activeSubscriptionInfoList?.forEach { info ->
                if (info.simSlotIndex >= 0 && info.subscriptionId >= 0) {
                    result[info.simSlotIndex] = info.subscriptionId
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun isAirplaneModeOn(context: Context): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun queryRadioPowerOffHasUserReason(tmForSub: TelephonyManager?): Boolean {
        if (tmForSub == null) return false
        val method = getRadioPowerOffReasonsMethod ?: return false
        return try {
            val reasons = method.invoke(tmForSub) as? Collection<*> ?: return false
            reasons.any { it == RADIO_POWER_REASON_USER }
        } catch (_: Throwable) {
            false
        }
    }

    private fun isRadioPowerOffByUserReason(context: Context, tmForSub: TelephonyManager?): Boolean {
        if (isAirplaneModeOn(context)) return false
        return queryRadioPowerOffHasUserReason(tmForSub)
    }

    private fun collectSlotIds(context: Context): List<Int> {
        val tm = baseTelephony(context)
        val modemCount = try {
            maxOf(tm?.activeModemCount ?: 0, tm?.supportedModemCount ?: 0)
        } catch (_: Throwable) {
            2
        }.coerceIn(2, 4)
        val ids = LinkedHashSet<Int>(modemCount + snapshots.size)
        for (i in 0 until modemCount) {
            ids.add(i)
        }
        ids.addAll(snapshots.keys)
        return ids.sorted()
    }

    private fun queryModemEnabledForSlot(tm: TelephonyManager, slotId: Int): Boolean? {
        val method = isModemEnabledForSlotMethod ?: return null
        return try {
            method.invoke(tm, slotId) as? Boolean
        } catch (e: InvocationTargetException) {
            AnyImsLog.w(
                TAG,
                "isModemEnabledForSlot($slotId) failed: ${e.targetException?.message ?: e.message}"
            )
            null
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "isModemEnabledForSlot($slotId) failed: ${t.message}")
            null
        }
    }

    private fun invokeEnableModemForSlot(
        tm: TelephonyManager,
        slotId: Int,
        enable: Boolean
    ): Pair<Boolean, String?> {
        val method = enableModemForSlotMethod
            ?: return false to "enableModemForSlot API 不可用"
        return try {
            val result = method.invoke(tm, slotId, enable) as? Boolean ?: false
            result to null
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            false to (cause.message ?: cause.javaClass.simpleName)
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    @SuppressLint("MissingPermission")
    private fun isManualSelectionActive(tmForSub: TelephonyManager?): Boolean {
        if (tmForSub == null) return false
        try {
            if (tmForSub.serviceState?.getIsManualSelection() == true) {
                return true
            }
        } catch (_: Throwable) {
        }
        try {
            if (tmForSub.networkSelectionMode == TelephonyManager.NETWORK_SELECTION_MODE_MANUAL) {
                return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    private fun isTelecomInEmergencyCall(context: Context): Boolean {
        val method = telecomIsInEmergencyCallMethod ?: return false
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                ?: return false
            (method.invoke(telecom) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isEmergencyRestoreActive(context: Context): Boolean {
        return SystemClock.elapsedRealtime() < emergencyRestoreUntilMs || isTelecomInEmergencyCall(context)
    }

    internal fun isCallActiveForSlotInternal(context: Context, slotId: Int): Boolean {
        return isCallActiveForSlot(context, slotId)
    }

    internal fun queryHardwareModemEnabledInternal(context: Context, slotId: Int): Boolean? {
        val baseTm = baseTelephony(context.applicationContext) ?: return null
        return queryModemEnabledForSlot(baseTm, slotId)
    }

    internal fun isEmergencyRestoreActiveInternal(context: Context): Boolean {
        return isEmergencyRestoreActive(context.applicationContext)
    }

    /**
     * Reconciles a persisted `disableCellularSearch = true` slot whose logical modem drifted back
     * to enabled while the AnyIMS process was dead (e.g., after an EasyEUICC reset or RIL restart).
     */
    internal fun reconcilePersistedBlockIfDrifted(
        context: Context,
        slotId: Int,
        reason: String = "coldStartReconcile"
    ): CellularBlockSnapshot {
        val ctx = context.applicationContext
        ensureStarted(ctx)
        val future = serialExecutor.submit(Callable {
            refreshCallStateListenersLocked(ctx)
            reconcileSlotLocked(
                ctx = ctx,
                slotId = slotId,
                reason = reason,
                persistRevertOnUnsupported = false
            )
        })
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return getCellularBlockSnapshot(ctx, slotId)
        }
        return try {
            future.get()
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "reconcilePersistedBlockIfDrifted(slot=$slotId) failed", t)
            getCellularBlockSnapshot(ctx, slotId)
        }
    }

    @SuppressLint("MissingPermission")
    private fun isCallActiveForSlot(context: Context, slotId: Int): Boolean {
        if (VoWiFiSessionManager.getActiveCallsCountIfCreated(slotId) > 0) {
            return true
        }
        val baseTm = baseTelephony(context) ?: return false
        val subId = getActiveSubIdForSlot(context, slotId)
        if (subId >= 0) {
            try {
                val tmForSub = baseTm.createForSubscriptionId(subId)
                if (tmForSub.callStateForSubscription != TelephonyManager.CALL_STATE_IDLE) {
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun extractSlotId(intent: Intent): Int {
        val candidates = listOf(
            "android.telephony.extra.SLOT_INDEX",
            "phone",
            "slot"
        )
        for (key in candidates) {
            if (intent.hasExtra(key)) {
                val v = intent.getIntExtra(key, -1)
                if (v >= 0) return v
            }
        }
        return -1
    }
}
