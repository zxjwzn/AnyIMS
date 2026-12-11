package io.github.anyims.engine

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.SimCardConfig
import io.github.anyims.ims.AnyImsService
import io.github.anyims.ims.IwlanServiceStateBridge
import io.github.anyims.net.CarrierEpdgSupportChecker
import io.github.anyims.net.DozeKeepaliveManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.poc.CarrierConfigHelper
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class EnableSlotStatus {
    ENABLED_CONNECTING,
    ENABLED_STANDBY_STOCK,
    REJECTED_UNSUPPORTED_CARRIER,
    FAILED_PRIVILEGE_OR_SIM
}

data class EnableSlotOutcome(
    val status: EnableSlotStatus,
    val message: String = "",
    val testedFqdn: String = ""
) {
    val isEnabled: Boolean
        get() = status == EnableSlotStatus.ENABLED_CONNECTING ||
            status == EnableSlotStatus.ENABLED_STANDBY_STOCK
}

/**
 * Process-wide orchestrator for per-SIM VoWiFiSlotControllers.
 *
 * Coordinates:
 * - NetworkEnvironmentMonitor -> per-slot VoWiFiSlotController fan-out
 * - AnyImsService lifecycle events (slot bound / feature ready / disabled / removed)
 * - Persistent per-slot AnyImsConfigStore + CarrierConfigHelper dynamic binding
 * - Status notifications for UI & diagnostic tools
 */
object VoWiFiSessionManager {
    private const val TAG = "VoWiFiMgr"
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val controllers = ConcurrentHashMap<Int, VoWiFiSlotController>()
    private val statusListeners = CopyOnWriteArraySet<(SlotStatusSnapshot) -> Unit>()

    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        AnyImsLog.init(ctx)
        NetworkEnvironmentMonitor.ensureStarted(ctx)
        CellularSearchController.ensureStarted(ctx)
        SimProfileManager.ensureStarted(ctx)
        AutoDataSimController.ensureStarted(ctx)
        if (initialized.compareAndSet(false, true)) {
            NetworkEnvironmentMonitor.addListener { snapshot ->
                for (ctrl in controllers.values) {
                    ctrl.onNetworkSnapshot(snapshot)
                }
                syncStandbyNetworkWake(ctx, snapshot)
            }
            CellularSearchController.addListener { snapshot ->
                if (snapshot.state.isActivelyBlocked) {
                    IwlanServiceStateBridge.republishIfRegistered(snapshot.slotId)
                }
                controllers[snapshot.slotId]?.onCellularBlockChanged(snapshot)
            }
            AnyImsLog.i(TAG, "VoWiFiSessionManager initialized")
        }
        syncStandbyNetworkWake(ctx)
    }

    private fun collectManagedSlotIds(): Set<Int> {
        val ids = HashSet<Int>(4)
        ids.add(0)
        ids.add(1)
        ids.addAll(controllers.keys)
        return ids
    }

    private fun syncStandbyNetworkWake(
        context: Context,
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot = NetworkEnvironmentMonitor.currentSnapshot
    ) {
        val appCtx = context.applicationContext
        val slotStates = collectManagedSlotIds().map { id ->
            val cfg = AnyImsConfigStore.load(appCtx, id)
            val overrideActive = controllers[id]?.statusSnapshot?.carrierOverrideActive == true
            DozeKeepaliveManager.StandbySlotState(
                enabled = cfg.enabled,
                carrierOverrideActive = overrideActive,
                allowCellularFallback = cfg.allowCrossSim || cfg.allowSameSimCellular
            )
        }
        val hasValidatedWifi = snapshot.bestWifi?.let { it.isValidated && !it.isCaptivePortal } == true
        val hasValidatedCellular = snapshot.bestCellular?.isValidated == true
        val plan = DozeKeepaliveManager.computeStandbyWakePlan(
            slots = slotStates,
            hasValidatedWifiNow = hasValidatedWifi,
            hasValidatedCellularNow = hasValidatedCellular
        )
        DozeKeepaliveManager.syncStandbyNetworkWake(appCtx, plan)
    }

    private fun getOrCreateController(slotId: Int): VoWiFiSlotController {
        val ctx = appContext ?: throw IllegalStateException("VoWiFiSessionManager not initialized")
        return controllers.computeIfAbsent(slotId) { id ->
            val initialCellState = CellularSearchController.getCellularBlockSnapshot(ctx, id).state
            VoWiFiSlotController(ctx, id, initialCellularState = initialCellState) { snap ->
                syncStandbyNetworkWake(ctx)
                for (l in statusListeners) {
                    try {
                        l(snap)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    fun enableSlot(context: Context, slotId: Int, mockLoopback: Boolean? = null): Boolean {
        return enableSlotDetailed(context, slotId, mockLoopback).isEnabled
    }

    @SuppressLint("MissingPermission")
    fun enableSlotDetailed(
        context: Context,
        slotId: Int,
        mockLoopback: Boolean? = null
    ): EnableSlotOutcome {
        return enableSlotDetailedInternal(
            context = context,
            slotId = slotId,
            mockLoopback = mockLoopback,
            syncProfile = true,
            forceReconnect = false
        )
    }

    @SuppressLint("MissingPermission")
    private fun enableSlotDetailedInternal(
        context: Context,
        slotId: Int,
        mockLoopback: Boolean?,
        syncProfile: Boolean,
        forceReconnect: Boolean
    ): EnableSlotOutcome {
        ensureInitialized(context)
        val curCfg = AnyImsConfigStore.load(context, slotId)
        val effectiveMock = mockLoopback ?: curCfg.mockLoopbackMode

        val subInfo = try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            sm?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slotId }
        } catch (_: Throwable) {
            null
        }

        if (!effectiveMock && subInfo == null) {
            AnyImsLog.w(TAG, "enableSlot(slot=$slotId): no active SIM subscription")
            return EnableSlotOutcome(EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM, "未检测到 SIM 卡")
        }

        // 1. Pre-flight carrier ePDG DNS check (skipped when user set custom ePDG or Mock mode)
        if (!effectiveMock && curCfg.epdgHostOverride.isBlank() && subInfo != null) {
            val fqdn = CarrierEpdgSupportChecker.build3gppEpdgFqdn(
                mcc = subInfo.mccString.orEmpty(),
                mnc = subInfo.mncString.orEmpty()
            )
            if (fqdn != null) {
                val netSnap = NetworkEnvironmentMonitor.currentSnapshot
                val support = CarrierEpdgSupportChecker.checkRuntime(
                    epdgFqdn = fqdn,
                    snapshot = netSnap,
                    bypassVpn = curCfg.vpnBypassBindUnderlying
                )
                AnyImsLog.i(TAG, "Pre-flight ePDG check slot=$slotId ($fqdn) -> ${support.verdict} (${support.detail})")
                if (support.verdict == CarrierEpdgSupportChecker.EpdgSupportVerdict.UNSUPPORTED_NO_EPDG) {
                    return EnableSlotOutcome(
                        status = EnableSlotStatus.REJECTED_UNSUPPORTED_CARRIER,
                        message = "该运营商不支持 VoWiFi（未找到 ePDG），可点「配置」手动填地址",
                        testedFqdn = fqdn
                    )
                }
            }
        }

        // 2. Check whether a usable VoWiFi transport exists RIGHT NOW for on-demand takeover
        val subId = subInfo?.subscriptionId ?: -1
        val netSnap = NetworkEnvironmentMonitor.currentSnapshot
        val (recTech, recNet) = netSnap.recommendForSlot(
            targetSubId = subId,
            allowCrossSim = curCfg.allowCrossSim,
            allowSameSimCellular = curCfg.allowSameSimCellular
        )
        val hasUsableTransport = recTech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE && recNet != null

        val cfg = if (syncProfile) {
            AnyImsConfigStore.update(context, slotId) { cur ->
                cur.copy(
                    enabled = true,
                    mockLoopbackMode = effectiveMock
                )
            }
        } else {
            AnyImsConfigStore.updateWithoutProfileSync(context, slotId) { cur ->
                cur.copy(
                    enabled = true,
                    mockLoopbackMode = effectiveMock
                )
            }
        }
        val ctrl = getOrCreateController(slotId)

        if (effectiveMock || hasUsableTransport) {
            AnyImsLog.i(TAG, "enableSlot(slot=$slotId, mock=$effectiveMock) -> usable transport ready, applying CarrierConfig")
            val ccOk = CarrierConfigHelper.applyForSlot(context, slotId, enableOverride = true)
            if (!ccOk) {
                if (syncProfile) {
                    AnyImsConfigStore.update(context, slotId) { it.copy(enabled = false) }
                } else {
                    AnyImsConfigStore.updateWithoutProfileSync(context, slotId) { it.copy(enabled = false) }
                }
                ctrl.markCarrierOverrideApplied(false)
                syncStandbyNetworkWake(context)
                return EnableSlotOutcome(
                    status = EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM,
                    message = "开启失败，请检查 Root 模块是否生效"
                )
            }
            ctrl.markCarrierOverrideApplied(true)
            AnyImsService.slots[slotId]?.let { existingCtx ->
                ctrl.onImsSlotReadyOrEnabled(existingCtx)
            }
            ctrl.onConfigUpdated(cfg, forceReconnect = forceReconnect)
            return EnableSlotOutcome(EnableSlotStatus.ENABLED_CONNECTING)
        } else {
            AnyImsLog.i(TAG, "enableSlot(slot=$slotId) -> no usable VoWiFi network yet; standing by on stock IMS")
            if (AnyImsService.slots[slotId] != null) {
                CarrierConfigHelper.applyForSlot(context, slotId, enableOverride = false)
            }
            ctrl.markCarrierOverrideApplied(false)
            ctrl.onConfigUpdated(cfg, forceReconnect = forceReconnect)
            syncStandbyNetworkWake(context)
            return EnableSlotOutcome(
                status = EnableSlotStatus.ENABLED_STANDBY_STOCK,
                message = "已开启，当前无可用 Wi-Fi，暂使用原厂网络待机"
            )
        }
    }

    fun disableSlot(context: Context, slotId: Int): Boolean {
        return disableSlotInternal(context, slotId, syncProfile = true)
    }

    private fun disableSlotInternal(context: Context, slotId: Int, syncProfile: Boolean): Boolean {
        ensureInitialized(context)
        val cfg = if (syncProfile) {
            AnyImsConfigStore.update(context, slotId) { cur ->
                cur.copy(enabled = false)
            }
        } else {
            AnyImsConfigStore.updateWithoutProfileSync(context, slotId) { cur ->
                cur.copy(enabled = false)
            }
        }
        AnyImsLog.i(TAG, "disableSlot(slot=$slotId) -> tearing down VoWiFi & clearing CarrierConfig override")
        DozeKeepaliveManager.cancelAllForSlot(context, slotId)
        controllers[slotId]?.let { ctrl ->
            ctrl.markCarrierOverrideApplied(false)
            ctrl.onConfigUpdated(cfg, forceReconnect = false)
        }
        syncStandbyNetworkWake(context)
        return CarrierConfigHelper.applyForSlot(context, slotId, enableOverride = false)
    }

    /**
     * Applies a SIM card profile's VoWiFi configuration to [slotId] without re-entrantly writing
     * back into [SimProfileStore] (caller [SimProfileManager] owns store reconciliation).
     */
    internal fun applyConfigFromProfile(
        context: Context,
        slotId: Int,
        target: SimCardConfig,
        forceReconnectIfEnabled: Boolean
    ): EnableSlotOutcome? {
        ensureInitialized(context)
        val norm = target.normalized()
        val prev = AnyImsConfigStore.load(context, slotId)
        AnyImsConfigStore.updateWithoutProfileSync(context, slotId) { cur ->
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

        return if (norm.enabled) {
            if (!prev.enabled || forceReconnectIfEnabled) {
                val outcome = enableSlotDetailedInternal(
                    context = context,
                    slotId = slotId,
                    mockLoopback = norm.mockLoopbackMode,
                    syncProfile = false,
                    forceReconnect = forceReconnectIfEnabled
                )
                if (!outcome.isEnabled && (prev.enabled || forceReconnectIfEnabled)) {
                    disableSlotInternal(context, slotId, syncProfile = false)
                }
                outcome
            } else {
                val updated = AnyImsConfigStore.load(context, slotId)
                syncStandbyNetworkWake(context)
                getOrCreateController(slotId).onConfigUpdated(updated, forceReconnect = false)
                EnableSlotOutcome(EnableSlotStatus.ENABLED_CONNECTING)
            }
        } else {
            disableSlotInternal(context, slotId, syncProfile = false)
            null
        }
    }

    /**
     * Suspends a stale VoWiFi session while a SIM slot is transiently absent during eSIM
     * switching without mutating persisted slot or card-profile config.
     */
    internal fun suspendStaleSessionOnSimAbsent(slotId: Int) {
        if (getActiveCallsCountIfCreated(slotId) > 0) return
        val boundGen = AnyImsService.slots[slotId]?.serviceGeneration ?: -1L
        controllers[slotId]?.onImsSlotDisabledByFramework(boundGen, "SIM transiently absent/switching")
    }

    fun reconnectSlot(context: Context, slotId: Int) {
        ensureInitialized(context)
        val ctrl = getOrCreateController(slotId)
        AnyImsService.slots[slotId]?.let { ctrl.onImsSlotReadyOrEnabled(it) }
        ctrl.requestReconnect()
    }

    fun updateSlotConfig(
        context: Context,
        slotId: Int,
        transform: (AnyImsConfigStore.SlotConfig) -> AnyImsConfigStore.SlotConfig
    ): AnyImsConfigStore.SlotConfig {
        ensureInitialized(context)
        val updated = AnyImsConfigStore.update(context, slotId, transform)
        syncStandbyNetworkWake(context)
        getOrCreateController(slotId).onConfigUpdated(updated, forceReconnect = false)
        return updated
    }

    fun getSlotStatus(context: Context, slotId: Int): SlotStatusSnapshot {
        ensureInitialized(context)
        return getOrCreateController(slotId).statusSnapshot
    }

    fun addStatusListener(listener: (SlotStatusSnapshot) -> Unit) {
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: (SlotStatusSnapshot) -> Unit) {
        statusListeners.remove(listener)
    }

    // ---- Per-SIM Cellular Network Search Blocking (independent of VoWiFi) ----

    fun setCellularSearchDisabled(
        context: Context,
        slotId: Int,
        disabled: Boolean
    ): CellularBlockSnapshot {
        ensureInitialized(context)
        return CellularSearchController.setCellularSearchDisabled(context, slotId, disabled)
    }

    fun getCellularBlockSnapshot(context: Context, slotId: Int): CellularBlockSnapshot {
        ensureInitialized(context)
        return CellularSearchController.getCellularBlockSnapshot(context, slotId)
    }

    fun addCellularBlockListener(listener: (CellularBlockSnapshot) -> Unit) {
        CellularSearchController.addListener(listener)
    }

    fun removeCellularBlockListener(listener: (CellularBlockSnapshot) -> Unit) {
        CellularSearchController.removeListener(listener)
    }

    fun restoreAllCellularSearch(context: Context) {
        ensureInitialized(context)
        CellularSearchController.restoreAllCellularSearch(context)
    }

    internal fun getActiveCallsCountIfCreated(slotId: Int): Int {
        return controllers[slotId]?.statusSnapshot?.activeCalls ?: 0
    }

    internal fun hasController(slotId: Int): Boolean {
        return controllers.containsKey(slotId)
    }

    /**
     * Reconciles a slot whose persisted `enabled=true` config is already bound to the active card
     * (e.g. after cold start, process kill during standby, app open, or CarrierConfig reload).
     */
    internal fun reconcilePersistedSlotRuntime(context: Context, slotId: Int, reason: String) {
        val ctx = context.applicationContext
        ensureInitialized(ctx)
        val cfg = AnyImsConfigStore.load(ctx, slotId)
        if (!cfg.enabled) {
            syncStandbyNetworkWake(ctx)
            return
        }
        val snap = NetworkEnvironmentMonitor.currentSnapshot
        val ctrl = getOrCreateController(slotId)
        ctrl.reconcileEnabledRuntime(snap, reason)
        syncStandbyNetworkWake(ctx, snap)
    }

    // ---- Hooks invoked by AnyImsService & SoftMmTelFeature ----

    fun onImsSlotBound(context: Context, ctx: AnyImsService.SlotContext) {
        ensureInitialized(context)
        getOrCreateController(ctx.slotId).onImsSlotBound(ctx)
    }

    fun onImsSlotReadyOrEnabled(context: Context, ctx: AnyImsService.SlotContext) {
        ensureInitialized(context)
        getOrCreateController(ctx.slotId).onImsSlotReadyOrEnabled(ctx)
    }

    fun onImsSlotDisabledByFramework(slotId: Int, serviceGen: Long, reason: String) {
        controllers[slotId]?.onImsSlotDisabledByFramework(serviceGen, reason)
    }

    fun onImsSlotUnbound(slotId: Int, serviceGen: Long) {
        controllers[slotId]?.onImsSlotUnbound(serviceGen)
    }

    fun onActiveCallCountChanged(slotId: Int, activeCalls: Int) {
        controllers[slotId]?.onActiveCallCountChanged(activeCalls)
        CellularSearchController.onActiveCallCountChanged(slotId, activeCalls)
        SimProfileManager.onActiveCallCountChanged(slotId, activeCalls)
        AutoDataSimController.onActiveCallCountChanged(activeCalls)
    }

    // ---- Hooks invoked by DozeKeepalive / Standby Wake Receivers ----

    fun handleKeepaliveAlarm(context: Context, slotId: Int, kind: DozeKeepaliveManager.AlarmKind) {
        val appCtx = context.applicationContext
        AnyImsLog.init(appCtx)
        val ctrl = controllers[slotId]
        if (ctrl == null) {
            AnyImsLog.i(TAG, "Ignoring keepalive alarm ($kind) for inactive slot=$slotId -> cancelling stale alarms")
            DozeKeepaliveManager.cancelAllForSlot(appCtx, slotId)
            return
        }
        ctrl.onKeepaliveAlarm(kind)
    }

    fun onStandbyNetworkWake(context: Context) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        DozeKeepaliveManager.onStandbyWakeTriggered()
        val enabledSlots = collectManagedSlotIds().filter { AnyImsConfigStore.load(appCtx, it).enabled }
        val snap = NetworkEnvironmentMonitor.refreshNow(notifyListeners = false)
        if (enabledSlots.isEmpty()) {
            syncStandbyNetworkWake(appCtx, snap)
            AnyImsLog.i(TAG, "Standby network wake received with no enabled slots -> ignoring")
            return
        }
        AnyImsLog.i(TAG, "Standby network wake -> evaluating enabled slots=$enabledSlots (${snap.summary()})")
        val latch = CountDownLatch(enabledSlots.size)
        for (slotId in enabledSlots) {
            getOrCreateController(slotId).onNetworkSnapshot(snap) {
                latch.countDown()
            }
        }
        try {
            latch.await(4_000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        syncStandbyNetworkWake(appCtx, snap)
    }
}
