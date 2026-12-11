package io.github.anyims.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.telephony.SubscriptionManager
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.ike.IkeV2EpdgClient
import io.github.anyims.ims.AnyImsService
import io.github.anyims.net.CarrierEpdgSupportChecker
import io.github.anyims.net.DozeKeepaliveManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.poc.CarrierConfigHelper
import io.github.anyims.sim.PrivilegedUsimClient
import io.github.anyims.sip.ImsSipClient
import io.github.anyims.sip.SipMessageCodec
import io.github.anyims.tunnel.EspTunnel
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Actor-serialized per-SIM VoWiFi lifecycle controller.
 *
 * All state mutations happen strictly on [ctrlExecutor]; blocking ePDG / SIP I/O runs on
 * [ioExecutor] and is guarded at every step by monotonic [sessionGeneration] so stale results,
 * late network drops, or racing disable/reconnect actions can never corrupt active state.
 */
class VoWiFiSlotController(
    private val appContext: Context,
    val slotId: Int,
    private val initialCellularState: CellularBlockState = CellularBlockState.ACTIVE_NORMAL,
    private val onStatusChanged: (SlotStatusSnapshot) -> Unit
) {
    private val tag = "SlotCtrl[s$slotId]"
    private val sessionGeneration = AtomicLong(0L)

    private val ctrlExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AnyIMS-Ctrl-s$slotId").apply { isDaemon = true }
    }
    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "AnyIMS-IO-s$slotId").apply { isDaemon = true }
    }

    // All mutable fields below are accessed exclusively on ctrlExecutor (except volatile statusSnapshot)
    private var config: AnyImsConfigStore.SlotConfig = AnyImsConfigStore.load(appContext, slotId)
    private var slotCtx: AnyImsService.SlotContext? = null
    private var engineState: SlotEngineState = if (config.enabled) SlotEngineState.WAITING_NETWORK else SlotEngineState.DISABLED
    private var activeBinding: ActiveTransportBinding? = null
    private var pendingHandoff: Boolean = false
    private var pendingRekeyReconnect: Boolean = false
    private var consecutiveFailures: Int = 0
    private var backoffFuture: ScheduledFuture<*>? = null
    private var postCellularBlockReconnectFuture: ScheduledFuture<*>? = null
    private var lastObservedCellularState: CellularBlockState = initialCellularState
    private var carrierOverrideApplied: Boolean = false
    private var releasedServiceGen: Long = -1L
    private var deferredReleaseFuture: ScheduledFuture<*>? = null
    private var unexpectedUnbindRecoverFuture: ScheduledFuture<*>? = null
    private var lastKnownSubId: Int = -1

    private var activeTunnel: EspTunnel? = null
    private var activeSip: ImsSipClient? = null
    private var activeSim: PrivilegedUsimClient? = null

    private var imsLocalIp: String = ""
    private var pcscfIp: String = ""
    private var associatedNumber: String = ""
    private var lastError: String = ""

    companion object {
        const val UNSUPPORTED_CARRIER_PREFIX = "UNSUPPORTED_CARRIER_NO_EPDG:"
        private const val CARRIER_RELEASE_GRACE_MS = 3_000L
        private const val UNEXPECTED_UNBIND_RECOVER_DELAY_MS = 1_500L
    }

    @Volatile
    var statusSnapshot: SlotStatusSnapshot = buildSnapshotLocked()
        private set

    fun markCarrierOverrideApplied(applied: Boolean) {
        ctrlExecutor.execute {
            carrierOverrideApplied = applied
            if (applied) {
                releasedServiceGen = -1L
            } else {
                slotCtx?.serviceGeneration?.let { releasedServiceGen = it }
                cancelDeferredReleaseLocked()
                cancelUnexpectedUnbindRecoverLocked()
            }
            publishStatusLocked()
        }
    }

    fun onConfigUpdated(newConfig: AnyImsConfigStore.SlotConfig, forceReconnect: Boolean = false) {
        ctrlExecutor.execute {
            val prev = config
            config = newConfig
            slotCtx?.mmTelFeature?.mockLoopbackMode = newConfig.mockLoopbackMode

            if (!newConfig.enabled) {
                cancelDeferredReleaseLocked()
                cancelUnexpectedUnbindRecoverLocked()
                cancelPostCellularBlockReconnectLocked()
                lastError = ""
                teardownToStateLocked(SlotEngineState.DISABLED, ImsReasonInfo.CODE_LOCAL_POWER_OFF, "VoWiFi disabled by user")
                ensureCarrierOverrideLocked(false)
                publishStatusLocked()
                return@execute
            }

            if (!prev.enabled || prev.epdgHostOverride != newConfig.epdgHostOverride) {
                lastError = ""
            }

            val criticalChanged = forceReconnect ||
                prev.enabled != newConfig.enabled ||
                prev.epdgHostOverride != newConfig.epdgHostOverride ||
                prev.apn != newConfig.apn ||
                prev.naiOverride != newConfig.naiOverride ||
                prev.mockLoopbackMode != newConfig.mockLoopbackMode ||
                prev.vpnBypassBindUnderlying != newConfig.vpnBypassBindUnderlying

            if (criticalChanged && engineState != SlotEngineState.WAITING_NETWORK && engineState != SlotEngineState.DISABLED) {
                AnyImsLog.i(tag, "Critical config updated -> tearing down for clean reconnect")
                teardownTransportLocked(
                    deregisterAndroid = true,
                    reasonCode = ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                    reasonMsg = "Config updated",
                    terminateCalls = !newConfig.enabled
                )
                engineState = SlotEngineState.WAITING_NETWORK
                consecutiveFailures = 0
            } else if (engineState == SlotEngineState.DISABLED) {
                engineState = SlotEngineState.WAITING_NETWORK
                consecutiveFailures = 0
            }

            evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
        }
    }

    fun requestReconnect() {
        ctrlExecutor.execute {
            if (!config.enabled) {
                AnyImsLog.w(tag, "Ignoring reconnect: slot disabled")
                return@execute
            }
            AnyImsLog.i(tag, "Manual reconnect requested")
            cancelPostCellularBlockReconnectLocked()
            consecutiveFailures = 0
            pendingHandoff = false
            pendingRekeyReconnect = false
            teardownTransportLocked(
                deregisterAndroid = true,
                reasonCode = ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                reasonMsg = "Manual reconnect",
                terminateCalls = true
            )
            engineState = SlotEngineState.WAITING_NETWORK
            evaluateNetworkLocked(NetworkEnvironmentMonitor.refreshNow())
        }
    }

    fun onImsSlotBound(ctx: AnyImsService.SlotContext) {
        ctrlExecutor.execute {
            if (ctx.serviceGeneration == releasedServiceGen) {
                AnyImsLog.i(tag, "Ignoring onImsSlotBound for already-released gen=${ctx.serviceGeneration}")
                return@execute
            }
            AnyImsLog.i(tag, "ImsService bound (gen=${ctx.serviceGeneration}, subId=${ctx.subId})")
            cancelUnexpectedUnbindRecoverLocked()
            slotCtx = ctx
            if (ctx.subId >= 0) lastKnownSubId = ctx.subId
            carrierOverrideApplied = true
            ctx.mmTelFeature?.mockLoopbackMode = config.mockLoopbackMode
            if (config.enabled) {
                if (engineState == SlotEngineState.DISABLED) {
                    engineState = SlotEngineState.WAITING_NETWORK
                }
                evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
            } else {
                publishStatusLocked()
            }
        }
    }

    fun onImsSlotReadyOrEnabled(ctx: AnyImsService.SlotContext) {
        ctrlExecutor.execute {
            if (ctx.serviceGeneration == releasedServiceGen) {
                AnyImsLog.i(tag, "Ignoring late onImsSlotReadyOrEnabled for already-released gen=${ctx.serviceGeneration}")
                return@execute
            }
            cancelUnexpectedUnbindRecoverLocked()
            slotCtx = ctx
            if (ctx.subId >= 0) lastKnownSubId = ctx.subId
            carrierOverrideApplied = true
            ctx.mmTelFeature?.mockLoopbackMode = config.mockLoopbackMode
            if (config.enabled) {
                if (engineState == SlotEngineState.DISABLED) {
                    engineState = SlotEngineState.WAITING_NETWORK
                }
                evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
            } else {
                publishStatusLocked()
            }
        }
    }

    fun onImsSlotDisabledByFramework(serviceGen: Long, reason: String) {
        ctrlExecutor.execute {
            val cur = slotCtx
            if (cur != null && cur.serviceGeneration != serviceGen) return@execute
            AnyImsLog.i(tag, "Framework disabled/reset slot ($reason)")
            val nextState = if (config.enabled) SlotEngineState.WAITING_NETWORK else SlotEngineState.DISABLED
            teardownToStateLocked(nextState, ImsReasonInfo.CODE_LOCAL_POWER_OFF, reason)
        }
    }

    fun onImsSlotUnbound(serviceGen: Long) {
        ctrlExecutor.execute {
            val cur = slotCtx
            if (cur == null || cur.serviceGeneration != serviceGen) return@execute
            AnyImsLog.i(tag, "ImsService unbound (gen=$serviceGen, standby=${config.enabled && !carrierOverrideApplied})")
            slotCtx = null
            if (config.enabled && !carrierOverrideApplied) {
                // Expected unbind caused by our intentional on-demand release back to stock IMS
                if (engineState != SlotEngineState.WAITING_NETWORK) {
                    teardownToStateLocked(
                        SlotEngineState.WAITING_NETWORK,
                        ImsReasonInfo.CODE_LOCAL_NETWORK_NO_SERVICE,
                        "Standby on stock IMS"
                    )
                } else {
                    lastError = ""
                    publishStatusLocked()
                }
                return@execute
            }
            val shouldRecover = CarrierOverridePolicy.shouldRecoverUnexpectedUnbind(
                slotEnabled = config.enabled,
                carrierOverrideCurrentlyApplied = carrierOverrideApplied
            )
            if (shouldRecover) {
                // Framework dropped our binding unexpectedly (e.g., CarrierConfigLoader reloaded
                // during an EasyEUICC READY -> LOADED transition and cleared our non-persistent
                // override). Clear stale carrierOverrideApplied so re-evaluation can re-apply it.
                carrierOverrideApplied = false
                scheduleUnexpectedUnbindRecoveryLocked()
            }
            val nextState = if (config.enabled) SlotEngineState.WAITING_NETWORK else SlotEngineState.DISABLED
            teardownToStateLocked(nextState, ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "ImsService unbound")
        }
    }

    /**
     * Cold-start / app-open / wake runtime reconciliation entry point when persisted slot config
     * is `enabled = true` but the controller was just created or fell out of sync with ImsService.
     */
    internal fun reconcileEnabledRuntime(
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot,
        reason: String
    ) {
        ctrlExecutor.execute {
            config = AnyImsConfigStore.load(appContext, slotId)
            if (!config.enabled) {
                publishStatusLocked()
                return@execute
            }
            if (carrierOverrideApplied && slotCtx == null && !CarrierConfigHelper.isRecentSelfOverride(slotId)) {
                AnyImsLog.i(tag, "Clearing stale carrierOverrideApplied during reconcile ($reason)")
                carrierOverrideApplied = false
            }
            if (engineState == SlotEngineState.DISABLED) {
                engineState = SlotEngineState.WAITING_NETWORK
            }
            evaluateNetworkLocked(snapshot)
        }
    }

    fun onNetworkSnapshot(
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot,
        onEvaluated: (() -> Unit)? = null
    ) {
        ctrlExecutor.execute {
            try {
                evaluateNetworkLocked(snapshot)
            } finally {
                onEvaluated?.invoke()
            }
        }
    }

    fun onKeepaliveAlarm(kind: DozeKeepaliveManager.AlarmKind) {
        val handoffLatch = CountDownLatch(1)
        ctrlExecutor.execute {
            val myGen = sessionGeneration.get()
            val tunnel = activeTunnel
            val sip = activeSip
            val state = engineState

            val shouldExecute = when (kind) {
                DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE -> {
                    if (!config.enabled) {
                        false
                    } else if (tunnel != null && tunnel.isRunning() && tunnel.usesNatTraversalPort) {
                        true
                    } else if (state == SlotEngineState.REGISTERING_IMS && tunnel == null) {
                        // Initial SIP REGISTER still in progress; keep NAT alarm scheduled until REGISTERED
                        DozeKeepaliveManager.scheduleNatKeepalive(appContext, slotId)
                        handoffLatch.countDown()
                        return@execute
                    } else {
                        false
                    }
                }
                DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE -> {
                    config.enabled &&
                        state == SlotEngineState.REGISTERED &&
                        sip != null &&
                        sip.isRegistered &&
                        sip.isUsingTcp
                }
                DozeKeepaliveManager.AlarmKind.SIP_REREGISTER -> {
                    config.enabled &&
                        state == SlotEngineState.REGISTERED &&
                        sip != null &&
                        sip.isRegistered
                }
                DozeKeepaliveManager.AlarmKind.IKE_DPD -> {
                    if (!config.enabled) {
                        false
                    } else if (tunnel != null && tunnel.isRunning()) {
                        true
                    } else if (state == SlotEngineState.REGISTERING_IMS && tunnel == null) {
                        // Initial SIP REGISTER still in progress; keep IKE DPD alarm scheduled until REGISTERED
                        DozeKeepaliveManager.scheduleIkeDpd(appContext, slotId)
                        handoffLatch.countDown()
                        return@execute
                    } else {
                        false
                    }
                }
            }

            if (!shouldExecute) {
                DozeKeepaliveManager.cancelAlarm(appContext, slotId, kind)
                handoffLatch.countDown()
                return@execute
            }

            val wlTimeoutMs = when (kind) {
                DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE -> 4_000L
                DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE -> 8_000L
                DozeKeepaliveManager.AlarmKind.SIP_REREGISTER -> 20_000L
                DozeKeepaliveManager.AlarmKind.IKE_DPD -> 4_000L
            }
            try {
                ioExecutor.execute {
                    withShortWakeLock("AnyIMS:${kind.name}-s$slotId", wlTimeoutMs) {
                        handoffLatch.countDown()
                        if (myGen != sessionGeneration.get()) return@withShortWakeLock
                        val ok = when (kind) {
                            DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE ->
                                tunnel?.sendNatKeepaliveNow() == true
                            DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE ->
                                sip?.performTcpKeepaliveStep() == true
                            DozeKeepaliveManager.AlarmKind.SIP_REREGISTER ->
                                sip?.performReRegisterStep() == true
                            DozeKeepaliveManager.AlarmKind.IKE_DPD ->
                                tunnel?.performIkeDpdStep() == true
                        }
                        if (myGen != sessionGeneration.get()) return@withShortWakeLock
                        val rescheduleLatch = CountDownLatch(1)
                        try {
                            ctrlExecutor.execute {
                                try {
                                    if (myGen != sessionGeneration.get() || !config.enabled) return@execute
                                    when (kind) {
                                        DozeKeepaliveManager.AlarmKind.NAT_KEEPALIVE -> {
                                            val curTunnel = activeTunnel
                                            if (ok && curTunnel != null && curTunnel === tunnel && curTunnel.isRunning() && curTunnel.usesNatTraversalPort) {
                                                DozeKeepaliveManager.scheduleNatKeepalive(appContext, slotId)
                                            }
                                        }
                                        DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE -> {
                                            val curSip = activeSip
                                            if (ok && curSip != null && curSip === sip && curSip.isRegistered && curSip.isUsingTcp && engineState == SlotEngineState.REGISTERED) {
                                                DozeKeepaliveManager.scheduleSipTcpKeepalive(appContext, slotId)
                                            }
                                        }
                                        DozeKeepaliveManager.AlarmKind.SIP_REREGISTER -> {
                                            val curSip = activeSip
                                            if (ok && curSip != null && curSip === sip && curSip.isRegistered && engineState == SlotEngineState.REGISTERED) {
                                                if (curSip.hasPendingReRegRetry) {
                                                    DozeKeepaliveManager.scheduleAlarm(
                                                        appContext,
                                                        slotId,
                                                        DozeKeepaliveManager.AlarmKind.SIP_REREGISTER,
                                                        DozeKeepaliveManager.MIN_REREGISTER_INTERVAL_SEC * 1_000L
                                                    )
                                                } else {
                                                    DozeKeepaliveManager.scheduleSipReRegister(
                                                        appContext,
                                                        slotId,
                                                        curSip.currentRegExpiresSec
                                                    )
                                                }
                                                if (curSip.isUsingTcp) {
                                                    DozeKeepaliveManager.scheduleSipTcpKeepalive(appContext, slotId)
                                                } else {
                                                    DozeKeepaliveManager.cancelAlarm(
                                                        appContext,
                                                        slotId,
                                                        DozeKeepaliveManager.AlarmKind.SIP_TCP_KEEPALIVE
                                                    )
                                                }
                                            }
                                        }
                                        DozeKeepaliveManager.AlarmKind.IKE_DPD -> {
                                            val curTunnel = activeTunnel
                                            if (ok && curTunnel != null && curTunnel === tunnel && curTunnel.isRunning()) {
                                                DozeKeepaliveManager.scheduleIkeDpd(appContext, slotId)
                                            }
                                        }
                                    }
                                } finally {
                                    rescheduleLatch.countDown()
                                }
                            }
                            try {
                                rescheduleLatch.await(2_000L, TimeUnit.MILLISECONDS)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        } catch (t: Throwable) {
                            AnyImsLog.w(tag, "Failed rescheduling keepalive alarm $kind: ${t.message}")
                        }
                    }
                }
            } catch (t: Throwable) {
                AnyImsLog.w(tag, "Failed dispatching keepalive alarm $kind: ${t.message}")
                handoffLatch.countDown()
            }
        }
        try {
            handoffLatch.await(1_500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun onCellularBlockChanged(snapshot: CellularBlockSnapshot) {
        if (snapshot.slotId != slotId) return
        ctrlExecutor.execute {
            val prevState = lastObservedCellularState
            val newState = snapshot.state
            lastObservedCellularState = newState

            when (
                CellularBlockVoWiFiPolicy.decideOnCellularBlockChanged(
                    slotEnabled = config.enabled,
                    mockLoopbackMode = config.mockLoopbackMode,
                    engineState = engineState,
                    hasActiveCall = hasActiveCallLocked(),
                    previousState = prevState,
                    newState = newState
                )
            ) {
                CellularBlockVoWiFiAction.NO_OP -> Unit

                CellularBlockVoWiFiAction.CANCEL_PENDING_RECONNECT -> {
                    cancelPostCellularBlockReconnectLocked()
                }

                CellularBlockVoWiFiAction.DEFER_RECONNECT_UNTIL_CALL_IDLE -> {
                    cancelPostCellularBlockReconnectLocked()
                    AnyImsLog.i(
                        tag,
                        "Cellular search blocked ($prevState -> $newState/${snapshot.backend}) during active call -> deferring post-detach VoWiFi reconnect until call ends"
                    )
                    pendingRekeyReconnect = true
                    pendingHandoff = true
                    publishStatusLocked()
                }

                CellularBlockVoWiFiAction.SCHEDULE_POST_DETACH_RECONNECT -> {
                    cancelPostCellularBlockReconnectLocked()
                    val delayMs = CellularBlockVoWiFiPolicy.POST_DETACH_SETTLE_DELAY_MS
                    val scheduledGen = sessionGeneration.get()
                    AnyImsLog.i(
                        tag,
                        "Cellular search newly blocked ($prevState -> $newState/${snapshot.backend}) while VoWiFi $engineState -> scheduling post-detach VoWiFi reconnect in ${delayMs}ms"
                    )
                    postCellularBlockReconnectFuture = ctrlExecutor.schedule({
                        postCellularBlockReconnectFuture = null
                        if (!config.enabled || config.mockLoopbackMode || !lastObservedCellularState.isActivelyBlocked) {
                            return@schedule
                        }
                        if (scheduledGen != sessionGeneration.get()) {
                            return@schedule
                        }
                        val stillActiveOrConnecting =
                            engineState == SlotEngineState.REGISTERED ||
                                engineState == SlotEngineState.REGISTERING_IMS ||
                                engineState == SlotEngineState.CONNECTING_EPDG
                        if (!stillActiveOrConnecting) {
                            return@schedule
                        }
                        if (hasActiveCallLocked()) {
                            AnyImsLog.i(
                                tag,
                                "Post-detach VoWiFi reconnect due during active call -> deferring until call ends"
                            )
                            pendingRekeyReconnect = true
                            pendingHandoff = true
                            publishStatusLocked()
                            return@schedule
                        }
                        AnyImsLog.i(
                            tag,
                            "Post-detach settle complete ($lastObservedCellularState) -> refreshing ePDG + IMS SIP registration for HSS MT routing"
                        )
                        pendingRekeyReconnect = false
                        pendingHandoff = false
                        triggerSeamlessRekeyReconnectLocked()
                    }, delayMs, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    fun onActiveCallCountChanged(activeCalls: Int) {
        ctrlExecutor.execute {
            if (activeCalls == 0 && config.enabled) {
                if (pendingRekeyReconnect) {
                    AnyImsLog.i(tag, "Active call ended -> executing deferred SA rekey reconnect now!")
                    pendingRekeyReconnect = false
                    pendingHandoff = false
                    triggerSeamlessRekeyReconnectLocked()
                    return@execute
                }
                if (pendingHandoff) {
                    AnyImsLog.i(tag, "Active call ended -> executing deferred network handoff now!")
                    pendingHandoff = false
                    evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
                    return@execute
                }
            }
            publishStatusLocked()
        }
    }

    private fun canRegisterFrameworkLocked(): Boolean {
        val ctx = slotCtx ?: return false
        val feat = ctx.mmTelFeature ?: return false
        if (feat.isRemoved) return false
        if (ctx.frameworkDisabledExplicitly) return false
        return ctx.imsEnabledByFramework || feat.featureReady
    }

    private fun hasActiveCallLocked(): Boolean {
        val sipCall = activeSip?.hasActiveCall() == true
        val featCalls = (slotCtx?.mmTelFeature?.activeCallCount ?: 0) > 0
        return sipCall || featCalls
    }

    @SuppressLint("MissingPermission")
    private fun resolveSubIdLocked(): Int {
        val boundSub = slotCtx?.subId ?: -1
        if (boundSub >= 0) {
            lastKnownSubId = boundSub
            return boundSub
        }
        val activeSub = try {
            val sm = appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            sm?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slotId }?.subscriptionId ?: -1
        } catch (_: Throwable) {
            -1
        }
        if (activeSub >= 0) {
            lastKnownSubId = activeSub
        }
        return activeSub
    }

    private fun ensureCarrierOverrideLocked(wantOverride: Boolean): Boolean {
        if (wantOverride) {
            cancelDeferredReleaseLocked()
        }
        if (carrierOverrideApplied == wantOverride) return true
        if (wantOverride) {
            releasedServiceGen = -1L
            val ok = CarrierConfigHelper.applyForSlot(appContext, slotId, enableOverride = true)
            if (ok) {
                carrierOverrideApplied = true
                AnyImsLog.i(tag, "On-demand CarrierConfig applied -> taking over ImsService")
            } else {
                lastError = "CarrierConfig override failed"
            }
            return ok
        } else {
            cancelDeferredReleaseLocked()
            slotCtx?.serviceGeneration?.let { releasedServiceGen = it }
            carrierOverrideApplied = false
            CarrierConfigHelper.applyForSlot(appContext, slotId, enableOverride = false)
            AnyImsLog.i(tag, "On-demand CarrierConfig released -> returning slot to stock IMS (standby=${config.enabled})")
            return true
        }
    }

    private fun scheduleDeferredCarrierReleaseLocked() {
        if (deferredReleaseFuture != null || !carrierOverrideApplied) return
        AnyImsLog.i(tag, "No usable network -> scheduling CarrierConfig release to stock IMS in ${CARRIER_RELEASE_GRACE_MS}ms")
        deferredReleaseFuture = ctrlExecutor.schedule({
            deferredReleaseFuture = null
            if (!config.enabled || config.mockLoopbackMode || hasActiveCallLocked() || !carrierOverrideApplied) {
                return@schedule
            }
            val freshSnap = NetworkEnvironmentMonitor.currentSnapshot
            val subId = resolveSubIdLocked()
            val (recTech, recNet) = freshSnap.recommendForSlot(
                targetSubId = subId,
                allowCrossSim = config.allowCrossSim,
                allowSameSimCellular = config.allowSameSimCellular
            )
            val hasUsable = recTech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE && recNet != null
            if (!hasUsable) {
                lastError = ""
                ensureCarrierOverrideLocked(false)
                publishStatusLocked()
            }
        }, CARRIER_RELEASE_GRACE_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelDeferredReleaseLocked() {
        deferredReleaseFuture?.cancel(false)
        deferredReleaseFuture = null
    }

    private fun cancelUnexpectedUnbindRecoverLocked() {
        unexpectedUnbindRecoverFuture?.cancel(false)
        unexpectedUnbindRecoverFuture = null
    }

    private fun scheduleUnexpectedUnbindRecoveryLocked() {
        cancelUnexpectedUnbindRecoverLocked()
        unexpectedUnbindRecoverFuture = ctrlExecutor.schedule({
            unexpectedUnbindRecoverFuture = null
            if (!config.enabled || slotCtx != null || carrierOverrideApplied) {
                return@schedule
            }
            if (SimProfileManager.hasCardMismatchPending(appContext, slotId)) {
                return@schedule
            }
            AnyImsLog.i(tag, "Unexpected ImsService unbind recovery -> re-evaluating VoWiFi transport & CarrierConfig")
            evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
        }, UNEXPECTED_UNBIND_RECOVER_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun evaluateNetworkLocked(snapshot: NetworkEnvironmentMonitor.NetworkSnapshot) {
        if (!config.enabled) {
            cancelDeferredReleaseLocked()
            if (engineState != SlotEngineState.DISABLED) {
                teardownToStateLocked(SlotEngineState.DISABLED, ImsReasonInfo.CODE_LOCAL_POWER_OFF, "Disabled")
            }
            ensureCarrierOverrideLocked(false)
            publishStatusLocked()
            return
        }

        val subId = resolveSubIdLocked()
        val (recTech, recNet) = snapshot.recommendForSlot(
            targetSubId = subId,
            allowCrossSim = config.allowCrossSim,
            allowSameSimCellular = config.allowSameSimCellular
        )
        val hasUsableTarget = recTech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE && recNet != null
        val hadActiveSession = engineState == SlotEngineState.REGISTERED ||
            engineState == SlotEngineState.CONNECTING_EPDG ||
            engineState == SlotEngineState.REGISTERING_IMS ||
            deferredReleaseFuture != null

        when (
            CarrierOverridePolicy.decide(
                slotEnabled = config.enabled,
                mockLoopbackMode = config.mockLoopbackMode,
                hasUsableTransport = hasUsableTarget,
                hasActiveCall = hasActiveCallLocked(),
                carrierOverrideCurrentlyApplied = carrierOverrideApplied,
                hadActiveSessionOrConnecting = hadActiveSession
            )
        ) {
            CarrierOverrideAction.APPLY_OVERRIDE -> {
                ensureCarrierOverrideLocked(true)
            }
            CarrierOverrideAction.RELEASE_IMMEDIATELY -> {
                if (engineState != SlotEngineState.WAITING_NETWORK) {
                    teardownToStateLocked(
                        SlotEngineState.WAITING_NETWORK,
                        ImsReasonInfo.CODE_LOCAL_NETWORK_NO_SERVICE,
                        "Standby on stock IMS"
                    )
                }
                lastError = ""
                ensureCarrierOverrideLocked(false)
                publishStatusLocked()
                return
            }
            CarrierOverrideAction.SCHEDULE_DEFERRED_RELEASE -> {
                scheduleDeferredCarrierReleaseLocked()
            }
            CarrierOverrideAction.NO_OP -> {
                if (hasUsableTarget || config.mockLoopbackMode) {
                    cancelDeferredReleaseLocked()
                } else if (!carrierOverrideApplied) {
                    // Standing by cleanly on stock IMS while waiting for Wi-Fi / Cross-SIM
                    if (engineState != SlotEngineState.WAITING_NETWORK) {
                        engineState = SlotEngineState.WAITING_NETWORK
                    }
                    lastError = ""
                    publishStatusLocked()
                    return
                }
            }
        }

        if (!canRegisterFrameworkLocked()) {
            // Override is applied; wait quietly until AnyImsService binds and framework enables this slot
            if (engineState != SlotEngineState.WAITING_NETWORK) {
                teardownToStateLocked(SlotEngineState.WAITING_NETWORK, ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "Waiting for ImsService bind")
            } else {
                publishStatusLocked()
            }
            return
        }

        val currentAliveSameIp = activeBinding?.let { cur ->
            val found = snapshot.findNetworkByHandle(cur.networkHandle)
            found != null && found.addressFingerprint == cur.addressFingerprint
        } ?: false

        val action = VoWiFiHandoffDecider.decide(
            slotEnabled = config.enabled,
            engineState = engineState,
            activeBinding = activeBinding,
            hasActiveCall = hasActiveCallLocked(),
            recommendedTech = recTech,
            recommendedHandle = recNet?.handle,
            recommendedFingerprint = recNet?.addressFingerprint,
            recommendedValidated = recNet?.isValidated == true,
            vpnActiveNow = snapshot.vpnActive,
            vpnBypassNow = config.vpnBypassBindUnderlying,
            currentNetworkStillAliveWithSameIp = currentAliveSameIp
        )

        when (action) {
            NetworkChangeAction.NO_OP -> {
                publishStatusLocked()
            }

            NetworkChangeAction.DEFER_HANDOFF_DURING_CALL -> {
                if (!pendingHandoff) {
                    AnyImsLog.i(
                        tag,
                        "Voice call in progress on handle=${activeBinding?.networkHandle}; deferring handoff to tech=$recTech(if=${recNet?.interfaceName})"
                    )
                    pendingHandoff = true
                }
                publishStatusLocked()
            }

            NetworkChangeAction.TEARDOWN_TO_WAITING -> {
                AnyImsLog.i(tag, "No usable network available -> deregistering & entering WAITING_NETWORK (${snapshot.summary(subId)})")
                pendingHandoff = false
                consecutiveFailures = 0
                teardownToStateLocked(
                    SlotEngineState.WAITING_NETWORK,
                    ImsReasonInfo.CODE_LOCAL_NETWORK_NO_SERVICE,
                    "Network lost"
                )
            }

            NetworkChangeAction.START_CONNECT,
            NetworkChangeAction.RECONNECT_NOW -> {
                val target = recNet ?: return
                val isHandoff = action == NetworkChangeAction.RECONNECT_NOW &&
                    engineState == SlotEngineState.REGISTERED &&
                    activeBinding != null
                pendingHandoff = false
                if (action == NetworkChangeAction.START_CONNECT) {
                    consecutiveFailures = 0
                }
                startConnectLocked(
                    targetTech = recTech,
                    targetNet = target,
                    vpnActiveNow = snapshot.vpnActive,
                    isSeamlessHandoff = isHandoff
                )
            }
        }
    }

    private fun startConnectLocked(
        targetTech: Int,
        targetNet: NetworkEnvironmentMonitor.TrackedNetwork,
        vpnActiveNow: Boolean,
        isSeamlessHandoff: Boolean
    ) {
        val ctx = slotCtx ?: return
        val feat = ctx.mmTelFeature ?: return
        val cfg = config

        cancelBackoffLocked()
        cancelPostCellularBlockReconnectLocked()
        pendingRekeyReconnect = false
        val myGen = sessionGeneration.incrementAndGet()

        // Close any previous transport cleanly; during a clean RAT handoff keep Android registration
        // up until the new tunnel succeeds OR fails so ServiceStateTracker doesn't flicker.
        teardownTransportLocked(
            deregisterAndroid = !isSeamlessHandoff,
            reasonCode = ImsReasonInfo.CODE_LOCAL_NETWORK_IP_CHANGED,
            reasonMsg = "Reconnecting transport",
            terminateCalls = !isSeamlessHandoff
        )

        activeBinding = ActiveTransportBinding(
            tech = targetTech,
            networkHandle = targetNet.handle,
            addressFingerprint = targetNet.addressFingerprint,
            isValidatedAtConnect = targetNet.isValidated,
            vpnActiveAtConnect = vpnActiveNow,
            vpnBypassEnabled = cfg.vpnBypassBindUnderlying
        )
        lastError = ""

        if (cfg.mockLoopbackMode) {
            feat.mockLoopbackMode = true
            feat.attachTransports(call = null, sms = null)
            imsLocalIp = "10.0.0.2 (mock)"
            pcscfIp = "10.0.0.1 (mock)"
            associatedNumber = "+447700900123"
            engineState = SlotEngineState.REGISTERED
            ctx.registration.reportRegistering(targetTech)
            ctx.registration.reportRegistered(targetTech, associatedNumber)
            feat.reportCapabilities(voice = true, sms = true)
            AnyImsLog.i(tag, "Mock loopback REGISTERED on tech=$targetTech (if=${targetNet.interfaceName})")
            publishStatusLocked()
            return
        }

        feat.mockLoopbackMode = false
        engineState = SlotEngineState.CONNECTING_EPDG
        ctx.registration.reportRegistering(targetTech)
        AnyImsLog.i(
            tag,
            "Starting VoWiFi connect gen=$myGen tech=$targetTech if=${targetNet.interfaceName} " +
                "v4=${targetNet.hasIpv4} v6=${targetNet.hasIpv6} vpn=$vpnActiveNow bypass=${cfg.vpnBypassBindUnderlying}"
        )
        publishStatusLocked()

        val subId = ctx.subId
        ioExecutor.execute {
            runConnectPipeline(myGen, subId, targetTech, targetNet, cfg)
        }
    }

    private fun runConnectPipeline(
        myGen: Long,
        subId: Int,
        targetTech: Int,
        targetNet: NetworkEnvironmentMonitor.TrackedNetwork,
        cfg: AnyImsConfigStore.SlotConfig
    ) {
        withShortWakeLock("AnyIMS:Connect-s$slotId", 35_000L) {
            val isCancelled = { myGen != sessionGeneration.get() }
            if (isCancelled()) return@withShortWakeLock

            val logFn: (String) -> Unit = { msg -> AnyImsLog.i("Engine[s$slotId/g$myGen]", msg) }
            val simClient = PrivilegedUsimClient(appContext, slotId, subId)
            var tunnel: EspTunnel? = null
            var sip: ImsSipClient? = null
            var handoffToController = false

            try {
                // Step 1: Read SIM profile (USIM + optional ISIM)
                val profile = simClient.readProfileInfo(logFn)
                if (isCancelled()) return@withShortWakeLock
                if (profile == null) {
                    reportConnectFailure(myGen, "Failed to read USIM profile (IMSI unavailable)")
                    return@withShortWakeLock
                }

                // Step 2: IKEv2 + EAP-AKA/AKA' against carrier ePDG
                val boundNet = if (cfg.vpnBypassBindUnderlying) targetNet.network else null
                val epdgRes = IkeV2EpdgClient().connectAndAcquireImsConfig(
                    simClient = simClient,
                    profile = profile,
                    boundNetwork = boundNet,
                    networkHasIpv4 = targetNet.hasIpv4,
                    networkHasIpv6 = targetNet.hasIpv6,
                    epdgHostOverride = cfg.epdgHostOverride,
                    apn = cfg.apn,
                    naiOverride = cfg.naiOverride,
                    keepAlive = true,
                    isCancelled = isCancelled,
                    log = logFn
                )

                val live = epdgRes.liveTunnel
                if (isCancelled()) {
                    try { live?.socket?.close() } catch (_: Throwable) {}
                    return@withShortWakeLock
                }
                if (!epdgRes.success || live == null) {
                    try { live?.socket?.close() } catch (_: Throwable) {}
                    val reason = epdgRes.failureReason
                    if (cfg.epdgHostOverride.isBlank() &&
                        !cfg.mockLoopbackMode &&
                        targetNet.isValidated &&
                        reason.contains("DNS resolution failed", ignoreCase = true)
                    ) {
                        val support = CarrierEpdgSupportChecker.checkRuntime(
                            epdgFqdn = profile.defaultEpdgFqdn,
                            snapshot = NetworkEnvironmentMonitor.currentSnapshot,
                            bypassVpn = cfg.vpnBypassBindUnderlying
                        )
                        if (support.verdict == CarrierEpdgSupportChecker.EpdgSupportVerdict.UNSUPPORTED_NO_EPDG) {
                            autoDisableUnsupportedCarrier(myGen, profile.defaultEpdgFqdn)
                            return@withShortWakeLock
                        }
                    }
                    reportConnectFailure(myGen, "ePDG IKEv2 failed: $reason")
                    return@withShortWakeLock
                }

                // Step 3: Start user-space ESP tunnel
                tunnel = EspTunnel(live, logFn)
                tunnel.onTunnelClosed = { reason ->
                    onActiveTransportDropped(myGen, "ESP tunnel closed: $reason")
                }
                tunnel.onRekeyRequested = { reason ->
                    onTunnelRekeyRequested(myGen, reason)
                }
                tunnel.start()
                tunnel.setExternalNatKeepaliveActive(true)
                val useNatKeepalive = tunnel.usesNatTraversalPort

                if (isCancelled()) return@withShortWakeLock

                // Notify actor that we entered REGISTERING_IMS and arm Doze-safe NAT keepalive + IKE DPD
                val localIpStr = tunnel.localIpText
                val pcscfIpStr = tunnel.pcscfIpText
                ctrlExecutor.execute {
                    if (myGen == sessionGeneration.get()) {
                        engineState = SlotEngineState.REGISTERING_IMS
                        imsLocalIp = localIpStr
                        pcscfIp = pcscfIpStr
                        if (useNatKeepalive) {
                            DozeKeepaliveManager.scheduleNatKeepalive(appContext, slotId)
                        }
                        DozeKeepaliveManager.scheduleIkeDpd(appContext, slotId)
                        publishStatusLocked()
                    }
                }

                // Step 4: IMS SIP REGISTER + IMS-AKA + optional inner SIP IPsec
                val callListener = object : ImsSipClient.CallBridgeListener {
                    override fun onIncomingInvite(callId: String, callerNumber: String, callerName: String) {
                        val feat = slotCtx?.mmTelFeature
                        if (myGen != sessionGeneration.get() || feat == null) {
                            sip?.hangupOrRejectCall(callId)
                            return
                        }
                        if (!feat.deliverIncomingSipCall(callId, callerNumber, callerName)) {
                            sip?.hangupOrRejectCall(callId)
                        }
                    }

                    override fun onOutgoingProgressing(callId: String, codecName: String) {
                        if (myGen == sessionGeneration.get()) {
                            slotCtx?.mmTelFeature?.onSipOutgoingProgressing(callId, codecName)
                        }
                    }

                    override fun onCallConnected(callId: String, codecName: String) {
                        if (myGen == sessionGeneration.get()) {
                            slotCtx?.mmTelFeature?.onSipCallConnected(callId, codecName)
                        }
                    }

                    override fun onCallHeld(callId: String) {
                        AnyImsLog.i(tag, "SIP call held: $callId")
                    }

                    override fun onCallResumed(callId: String) {
                        AnyImsLog.i(tag, "SIP call resumed: $callId")
                    }

                    override fun onCallEnded(callId: String, sipStatusCode: Int, reason: String) {
                        if (myGen == sessionGeneration.get()) {
                            slotCtx?.mmTelFeature?.onSipCallEnded(callId, sipStatusCode, reason)
                        }
                    }
                }

                sip = ImsSipClient(
                    tunnel = tunnel,
                    simClient = simClient,
                    profile = profile,
                    log = logFn,
                    onIncomingMtRpData = { mt, msg ->
                        if (myGen == sessionGeneration.get()) {
                            slotCtx?.mmTelFeature?.smsImpl?.deliverIncomingMtSms(mt, msg)
                        }
                    },
                    onMoRpReport = { rpMr, ok, rpCause ->
                        if (myGen == sessionGeneration.get()) {
                            slotCtx?.mmTelFeature?.smsImpl?.onMoRpReport(rpMr, ok, rpCause)
                        }
                    },
                    callListener = callListener,
                    onRegistrationLost = { reason ->
                        onActiveTransportDropped(myGen, "SIP registration lost: $reason")
                    },
                    useExternalKeepaliveScheduling = true,
                    appContext = appContext
                )

                val regOk = sip.register()
                if (isCancelled()) return@withShortWakeLock
                if (!regOk) {
                    reportConnectFailure(myGen, "IMS SIP REGISTER failed")
                    return@withShortWakeLock
                }

                // Success! Hand ownership of simClient, tunnel, sip to ctrlExecutor atomically.
                val finalTunnel = tunnel
                val finalSip = sip
                val resolvedNumber = finalSip.associatedTelUri?.removePrefix("tel:")?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: profile.msisdn.orEmpty()

                handoffToController = true
                ctrlExecutor.execute {
                    if (myGen != sessionGeneration.get() || !config.enabled || !canRegisterFrameworkLocked()) {
                        // Cancelled while queued on ctrlExecutor -> clean up immediately
                        if (myGen == sessionGeneration.get()) {
                            DozeKeepaliveManager.cancelAllForSlot(appContext, slotId)
                        }
                        closeQuietly(finalSip, finalTunnel, simClient)
                        return@execute
                    }
                    activeSim = simClient
                    activeTunnel = finalTunnel
                    activeSip = finalSip
                    imsLocalIp = finalTunnel.localIpText
                    pcscfIp = finalTunnel.pcscfIpText
                    associatedNumber = resolvedNumber
                    lastError = ""
                    consecutiveFailures = 0
                    engineState = SlotEngineState.REGISTERED

                    val smsBridge = object : SmsTransportBridge {
                        override fun sendRawMoSms(smscInput: String, rawSubmitTpdu: ByteArray): ImsSipClient.RawMoSmsSubmitResult =
                            finalSip.sendRawMoSms(smscInput, rawSubmitTpdu, smscFallback = cfg.smscOverride)

                        override fun sendMtRpAck(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int) =
                            finalSip.sendMtRpAck(incomingMsg, rpMsgRef)

                        override fun sendMtRpError(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int, rpCause: Int) =
                            finalSip.sendMtRpError(incomingMsg, rpMsgRef, rpCause)
                    }
                    val callBridge = object : CallTransportBridge {
                        override fun placeCall(destNumber: String): String? = finalSip.placeCall(destNumber)
                        override fun answerIncomingCall(sipCallId: String): Boolean = finalSip.answerIncomingCall(sipCallId)
                        override fun hangupOrRejectCall(sipCallId: String?) = finalSip.hangupOrRejectCall(sipCallId)
                        override fun setCallHold(sipCallId: String, hold: Boolean) = finalSip.setCallHold(sipCallId, hold)
                        override fun setCallMuted(sipCallId: String, muted: Boolean) = finalSip.setCallMuted(sipCallId, muted)
                        override fun sendDtmf(sipCallId: String, digit: Char) = finalSip.sendDtmf(sipCallId, digit)
                    }

                    val ctx = slotCtx
                    val feat = ctx?.mmTelFeature
                    if (ctx != null && feat != null && !feat.isRemoved) {
                        feat.attachTransports(call = callBridge, sms = smsBridge)
                        ctx.registration.reportRegistered(targetTech, resolvedNumber.ifBlank { null }, finalSip.associatedSipUri)
                        feat.reportCapabilities(voice = true, sms = true)
                    }
                    if (finalTunnel.usesNatTraversalPort) {
                        DozeKeepaliveManager.scheduleNatKeepalive(appContext, slotId)
                    }
                    DozeKeepaliveManager.scheduleIkeDpd(appContext, slotId)
                    if (finalSip.isUsingTcp) {
                        DozeKeepaliveManager.scheduleSipTcpKeepalive(appContext, slotId)
                    }
                    DozeKeepaliveManager.scheduleSipReRegister(appContext, slotId, finalSip.currentRegExpiresSec)
                    AnyImsLog.i(
                        tag,
                        "=== VoWiFi REGISTERED! gen=$myGen tech=$targetTech localIp=$imsLocalIp pcscf=$pcscfIp tel=$associatedNumber ==="
                    )
                    publishStatusLocked()
                }
            } catch (t: Throwable) {
                if (!isCancelled()) {
                    AnyImsLog.e(tag, "Connect pipeline gen=$myGen threw", t)
                    reportConnectFailure(myGen, "${t.javaClass.simpleName}: ${t.message}")
                }
            } finally {
                if (!handoffToController) {
                    closeQuietly(sip, tunnel, simClient)
                }
            }
        }
    }

    private fun autoDisableUnsupportedCarrier(myGen: Long, fqdn: String) {
        ctrlExecutor.execute {
            if (myGen != sessionGeneration.get() || !config.enabled) return@execute
            AnyImsLog.w(
                tag,
                "Carrier has no public ePDG ($fqdn, confirmed NXDOMAIN) -> auto-disabling slot and restoring stock IMS"
            )
            cancelDeferredReleaseLocked()
            config = AnyImsConfigStore.update(appContext, slotId) { it.copy(enabled = false) }
            lastError = "$UNSUPPORTED_CARRIER_PREFIX$fqdn"
            teardownToStateLocked(
                SlotEngineState.DISABLED,
                ImsReasonInfo.CODE_LOCAL_POWER_OFF,
                "Carrier does not support VoWiFi (no ePDG)"
            )
            ensureCarrierOverrideLocked(false)
            publishStatusLocked()
        }
    }

    private fun reportConnectFailure(myGen: Long, reason: String) {
        ctrlExecutor.execute {
            if (myGen != sessionGeneration.get()) return@execute
            AnyImsLog.w(tag, "Connect gen=$myGen failed: $reason")
            lastError = reason
            teardownTransportLocked(
                deregisterAndroid = true,
                reasonCode = ImsReasonInfo.CODE_LOCAL_NETWORK_NO_SERVICE,
                reasonMsg = reason,
                terminateCalls = true
            )
            scheduleBackoffOrWaitLocked()
        }
    }

    private fun onTunnelRekeyRequested(myGen: Long, reason: String) {
        ctrlExecutor.execute {
            if (myGen != sessionGeneration.get() || !config.enabled) return@execute
            if (hasActiveCallLocked()) {
                if (!pendingRekeyReconnect) {
                    AnyImsLog.i(tag, "SA rekey requested ($reason) during active call -> deferring reconnect until call ends")
                }
                pendingRekeyReconnect = true
                pendingHandoff = true
                publishStatusLocked()
                return@execute
            }
            AnyImsLog.i(tag, "SA rekey requested ($reason) -> performing clean seamless reconnect")
            pendingRekeyReconnect = false
            pendingHandoff = false
            triggerSeamlessRekeyReconnectLocked()
        }
    }

    private fun triggerSeamlessRekeyReconnectLocked() {
        if (!config.enabled || !canRegisterFrameworkLocked()) {
            evaluateNetworkLocked(NetworkEnvironmentMonitor.currentSnapshot)
            return
        }
        val snap = NetworkEnvironmentMonitor.currentSnapshot
        val (recTech, recNet) = snap.recommendForSlot(
            targetSubId = resolveSubIdLocked(),
            allowCrossSim = config.allowCrossSim,
            allowSameSimCellular = config.allowSameSimCellular
        )
        if (recTech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE && recNet != null) {
            consecutiveFailures = 0
            startConnectLocked(
                targetTech = recTech,
                targetNet = recNet,
                vpnActiveNow = snap.vpnActive,
                isSeamlessHandoff = true
            )
        } else {
            evaluateNetworkLocked(snap)
        }
    }

    private fun onActiveTransportDropped(myGen: Long, reason: String) {
        ctrlExecutor.execute {
            if (myGen != sessionGeneration.get()) return@execute
            AnyImsLog.w(tag, "Active transport dropped (gen=$myGen): $reason")
            lastError = reason
            // Increment generation immediately so duplicate callbacks from both ESP and SIP are ignored
            sessionGeneration.incrementAndGet()
            teardownTransportLocked(
                deregisterAndroid = true,
                reasonCode = ImsReasonInfo.CODE_LOCAL_NETWORK_NO_SERVICE,
                reasonMsg = reason,
                terminateCalls = true
            )
            scheduleBackoffOrWaitLocked()
        }
    }

    private fun scheduleBackoffOrWaitLocked() {
        cancelBackoffLocked()
        if (!config.enabled) {
            engineState = SlotEngineState.DISABLED
            publishStatusLocked()
            return
        }
        if (!canRegisterFrameworkLocked()) {
            engineState = SlotEngineState.WAITING_NETWORK
            publishStatusLocked()
            return
        }
        val snap = NetworkEnvironmentMonitor.currentSnapshot
        val (recTech, recNet) = snap.recommendForSlot(
            targetSubId = resolveSubIdLocked(),
            allowCrossSim = config.allowCrossSim,
            allowSameSimCellular = config.allowSameSimCellular
        )
        if (recTech == ImsRegistrationImplBase.REGISTRATION_TECH_NONE || recNet == null) {
            engineState = SlotEngineState.WAITING_NETWORK
            consecutiveFailures = 0
            scheduleDeferredCarrierReleaseLocked()
            publishStatusLocked()
            return
        }

        consecutiveFailures++
        val delayMs = VoWiFiBackoffPolicy.delayMsForFailureCount(consecutiveFailures)
        engineState = SlotEngineState.RECONNECTING_BACKOFF
        AnyImsLog.i(tag, "Scheduling reconnect attempt #$consecutiveFailures in ${delayMs}ms")
        publishStatusLocked()

        val scheduledGen = sessionGeneration.get()
        backoffFuture = ctrlExecutor.schedule({
            if (scheduledGen != sessionGeneration.get() || !config.enabled || !canRegisterFrameworkLocked()) return@schedule
            val freshSnap = NetworkEnvironmentMonitor.currentSnapshot
            val (tech, net) = freshSnap.recommendForSlot(
                targetSubId = slotCtx?.subId ?: -1,
                allowCrossSim = config.allowCrossSim,
                allowSameSimCellular = config.allowSameSimCellular
            )
            if (tech != ImsRegistrationImplBase.REGISTRATION_TECH_NONE && net != null) {
                startConnectLocked(tech, net, freshSnap.vpnActive, isSeamlessHandoff = false)
            } else {
                engineState = SlotEngineState.WAITING_NETWORK
                publishStatusLocked()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun teardownToStateLocked(targetState: SlotEngineState, reasonCode: Int, reasonMsg: String) {
        cancelBackoffLocked()
        cancelPostCellularBlockReconnectLocked()
        sessionGeneration.incrementAndGet()
        pendingHandoff = false
        pendingRekeyReconnect = false
        teardownTransportLocked(
            deregisterAndroid = true,
            reasonCode = reasonCode,
            reasonMsg = reasonMsg,
            terminateCalls = true
        )
        activeBinding = null
        imsLocalIp = ""
        pcscfIp = ""
        associatedNumber = ""
        engineState = targetState
        publishStatusLocked()
    }

    private fun teardownTransportLocked(
        deregisterAndroid: Boolean,
        reasonCode: Int,
        reasonMsg: String,
        terminateCalls: Boolean
    ) {
        DozeKeepaliveManager.cancelAllForSlot(appContext, slotId)

        val oldSip = activeSip
        val oldTunnel = activeTunnel
        val oldSim = activeSim
        activeSip = null
        activeTunnel = null
        activeSim = null

        val ctx = slotCtx
        val feat = ctx?.mmTelFeature
        if (feat != null) {
            feat.attachTransports(call = null, sms = null)
            if (terminateCalls) {
                feat.terminateAllActiveCalls(reasonCode, reasonMsg)
            }
            if (deregisterAndroid) {
                feat.reportCapabilities(voice = false, sms = false)
            }
        }
        if (deregisterAndroid && ctx != null) {
            ctx.registration.reportDeregistered(reasonCode, reasonMsg)
        }

        if (oldSip != null || oldTunnel != null || oldSim != null) {
            // Perform SIP deregister (Expires: 0) + IKEv2 DELETE + socket close off the actor thread
            ioExecutor.execute {
                withShortWakeLock("AnyIMS:Teardown-s$slotId", 5_000L) {
                    closeQuietly(oldSip, oldTunnel, oldSim)
                }
            }
        }
    }

    private fun closeQuietly(sip: ImsSipClient?, tunnel: EspTunnel?, sim: PrivilegedUsimClient?) {
        try { sip?.close() } catch (_: Throwable) {}
        try { tunnel?.close() } catch (_: Throwable) {}
        try { sim?.close() } catch (_: Throwable) {}
    }

    private fun cancelBackoffLocked() {
        backoffFuture?.cancel(false)
        backoffFuture = null
    }

    private fun cancelPostCellularBlockReconnectLocked() {
        postCellularBlockReconnectFuture?.cancel(false)
        postCellularBlockReconnectFuture = null
    }

    private fun buildSnapshotLocked(): SlotStatusSnapshot {
        val ctx = slotCtx
        return SlotStatusSnapshot(
            slotId = slotId,
            subId = ctx?.subId ?: lastKnownSubId,
            enabled = config.enabled,
            boundToImsService = ctx != null && ctx.mmTelFeature?.isRemoved == false,
            engineState = engineState,
            activeTech = activeBinding?.tech ?: ImsRegistrationImplBase.REGISTRATION_TECH_NONE,
            imsLocalIp = imsLocalIp,
            pcscfIp = pcscfIp,
            associatedNumber = associatedNumber,
            lastError = lastError,
            activeCalls = ctx?.mmTelFeature?.activeCallCount ?: 0,
            pendingHandoff = pendingHandoff,
            mockLoopbackMode = config.mockLoopbackMode,
            carrierOverrideActive = carrierOverrideApplied
        )
    }

    private fun publishStatusLocked() {
        val snap = buildSnapshotLocked()
        statusSnapshot = snap
        try {
            onStatusChanged(snap)
        } catch (_: Throwable) {
        }
    }

    private inline fun withShortWakeLock(tagName: String, timeoutMs: Long, block: () -> Unit) {
        val wl = try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tagName)?.apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (_: Throwable) {
            null
        }
        try {
            block()
        } finally {
            try {
                if (wl != null && wl.isHeld) wl.release()
            } catch (_: Throwable) {
            }
        }
    }
}
