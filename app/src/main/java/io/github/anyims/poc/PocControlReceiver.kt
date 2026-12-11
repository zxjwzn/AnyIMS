package io.github.anyims.poc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.ims.feature.MmTelFeature
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimProfileStore
import io.github.anyims.engine.AutoDataSimController
import io.github.anyims.engine.BootReceiver
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ims.AnyImsService
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.sim.PrivilegedSimProbe
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executors

class PocControlReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_STATUS = "io.github.anyims.ACTION_STATUS"
        const val ACTION_ENABLE_VOWIFI = "io.github.anyims.ACTION_ENABLE_VOWIFI"
        const val ACTION_DISABLE_VOWIFI = "io.github.anyims.ACTION_DISABLE_VOWIFI"
        const val ACTION_RECONNECT = "io.github.anyims.ACTION_RECONNECT"
        const val ACTION_SET_CONFIG = "io.github.anyims.ACTION_SET_CONFIG"
        const val ACTION_BOOT_RESTORE = "io.github.anyims.ACTION_BOOT_RESTORE"
        const val ACTION_SET_CELLULAR_BLOCK = "io.github.anyims.ACTION_SET_CELLULAR_BLOCK"
        const val ACTION_RESTORE_ALL_CELLULAR = "io.github.anyims.ACTION_RESTORE_ALL_CELLULAR"
        const val ACTION_SET_AUTO_DATA_SIM = "io.github.anyims.ACTION_SET_AUTO_DATA_SIM"

        // PoC 1 manual/mock diagnostic actions (still supported for testing)
        const val ACTION_REGISTER = "io.github.anyims.ACTION_REGISTER"
        const val ACTION_DEREGISTER = "io.github.anyims.ACTION_DEREGISTER"
        const val ACTION_INJECT_SMS = "io.github.anyims.ACTION_INJECT_SMS"
        const val ACTION_INJECT_CALL = "io.github.anyims.ACTION_INJECT_CALL"
        const val ACTION_PROBE_SIM = "io.github.anyims.ACTION_PROBE_SIM"
        const val ACTION_APPLY_CARRIER_CONFIG = "io.github.anyims.ACTION_APPLY_CARRIER_CONFIG"
        const val ACTION_SET_AUDIO_HANDLER = "io.github.anyims.ACTION_SET_AUDIO_HANDLER"

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AnyIMS-CtrlRecv").apply { isDaemon = true }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        val action = intent.action ?: return
        if (action == ACTION_BOOT_RESTORE) {
            AnyImsLog.init(appCtx)
            SimProfileManager.cancelPendingAutoSyncForBoot()
            AutoDataSimController.cancelPendingAutoEvalForBoot()
        } else {
            VoWiFiSessionManager.ensureInitialized(appCtx)
        }
        val slotId = intent.getIntExtra("slot", 0)
        AnyImsLog.i("CtrlRecv", "Received action=$action slot=$slotId")

        val pending = goAsync()
        worker.execute {
            try {
                handleAction(appCtx, action, slotId, intent)
            } catch (t: Throwable) {
                AnyImsLog.e("CtrlRecv", "Action $action failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    private fun handleAction(context: Context, action: String, slotId: Int, intent: Intent) {
        when (action) {
            ACTION_STATUS -> dumpStatus(context)

            ACTION_BOOT_RESTORE -> {
                BootReceiver.runBootRestoreBlocking(context, action, isUnlockedBoot = true)
            }

            ACTION_SET_CELLULAR_BLOCK -> {
                val disable = intent.getBooleanExtra("disable", true)
                val snap = VoWiFiSessionManager.setCellularSearchDisabled(context, slotId, disable)
                AnyImsLog.i(
                    "CtrlRecv",
                    "ACTION_SET_CELLULAR_BLOCK(slot=$slotId, disable=$disable) -> " +
                        "state=${snap.state} backend=${snap.backend} err=${snap.lastError.ifEmpty { "(none)" }}"
                )
            }

            ACTION_RESTORE_ALL_CELLULAR -> {
                VoWiFiSessionManager.restoreAllCellularSearch(context)
                AnyImsLog.i("CtrlRecv", "ACTION_RESTORE_ALL_CELLULAR completed")
            }

            ACTION_SET_AUTO_DATA_SIM -> {
                if (intent.hasExtra("mode")) {
                    val mode = AutoDataSimMode.fromStoredName(intent.getStringExtra("mode"))
                    AutoDataSimController.setMode(context, mode)
                }
                if (intent.hasExtra("skip_blocked")) {
                    AutoDataSimController.setSkipCellularBlocked(
                        context,
                        intent.getBooleanExtra("skip_blocked", true)
                    )
                }
                if (intent.hasExtra("priority")) {
                    val raw = intent.getStringExtra("priority").orEmpty()
                    val keys = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    AutoDataSimController.setPriorityCardKeys(context, keys)
                }
                if (intent.getBooleanExtra("apply_now", false)) {
                    val snap = AutoDataSimController.applyNow(context)
                    AnyImsLog.i(
                        "CtrlRecv",
                        "ACTION_SET_AUTO_DATA_SIM applyNow -> state=${snap.state} " +
                            "dds=${snap.currentDefaultDataSubId} target=${snap.resolvedTargetSubId} " +
                            "err=${snap.lastError.ifEmpty { "(none)" }}"
                    )
                }
            }

            ACTION_ENABLE_VOWIFI -> {
                val mockExtra = if (intent.hasExtra("mock")) intent.getBooleanExtra("mock", false) else null
                VoWiFiSessionManager.enableSlot(context, slotId, mockLoopback = mockExtra)
            }

            ACTION_DISABLE_VOWIFI -> {
                VoWiFiSessionManager.disableSlot(context, slotId)
            }

            ACTION_RECONNECT -> {
                VoWiFiSessionManager.reconnectSlot(context, slotId)
            }

            ACTION_SET_CONFIG -> {
                val updated = VoWiFiSessionManager.updateSlotConfig(context, slotId) { cur ->
                    cur.copy(
                        allowCrossSim = if (intent.hasExtra("allow_cross_sim")) intent.getBooleanExtra("allow_cross_sim", cur.allowCrossSim) else cur.allowCrossSim,
                        allowSameSimCellular = if (intent.hasExtra("allow_same_sim_cell")) intent.getBooleanExtra("allow_same_sim_cell", cur.allowSameSimCellular) else cur.allowSameSimCellular,
                        vpnBypassBindUnderlying = if (intent.hasExtra("vpn_bypass")) intent.getBooleanExtra("vpn_bypass", cur.vpnBypassBindUnderlying) else cur.vpnBypassBindUnderlying,
                        epdgHostOverride = intent.getStringExtra("epdg_host") ?: cur.epdgHostOverride,
                        apn = intent.getStringExtra("apn") ?: cur.apn,
                        naiOverride = intent.getStringExtra("nai") ?: cur.naiOverride,
                        smscOverride = intent.getStringExtra("smsc") ?: cur.smscOverride,
                        mockLoopbackMode = if (intent.hasExtra("mock")) intent.getBooleanExtra("mock", cur.mockLoopbackMode) else cur.mockLoopbackMode
                    )
                }
                AnyImsLog.i("CtrlRecv", "Updated Slot $slotId config: $updated")
            }

            ACTION_REGISTER -> {
                val tech = intent.getIntExtra("tech", ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN)
                val number = intent.getStringExtra("number") ?: "+447700900123"
                val ctx = AnyImsService.slots[slotId]
                if (ctx == null) {
                    AnyImsLog.w("CtrlRecv", "Slot $slotId is NOT bound to AnyImsService yet!")
                    return
                }
                ctx.registration.reportRegistering(tech)
                ctx.registration.reportRegistered(tech, number)
                ctx.mmTelFeature?.reportCapabilities(voice = true, sms = true)
            }

            ACTION_DEREGISTER -> {
                val ctx = AnyImsService.slots[slotId]
                if (ctx == null) {
                    AnyImsLog.w("CtrlRecv", "Slot $slotId is NOT bound to AnyImsService")
                    return
                }
                ctx.mmTelFeature?.reportCapabilities(voice = false, sms = false)
                ctx.registration.reportDeregistered()
            }

            ACTION_INJECT_SMS -> {
                val sender = intent.getStringExtra("sender") ?: "+447700900999"
                val body = intent.getStringExtra("body") ?: "Your AnyIMS verification code is 849201."
                val feature = AnyImsService.slots[slotId]?.mmTelFeature
                if (feature == null) {
                    AnyImsLog.w("CtrlRecv", "Cannot inject SMS: slot $slotId MmTelFeature not ready")
                    return
                }
                feature.smsImpl.injectMockIncomingSms(sender, body)
            }

            ACTION_INJECT_CALL -> {
                val caller = intent.getStringExtra("caller") ?: "+447700900888"
                val name = intent.getStringExtra("name") ?: "AnyIMS VoWiFi Test"
                val feature = AnyImsService.slots[slotId]?.mmTelFeature
                if (feature == null) {
                    AnyImsLog.w("CtrlRecv", "Cannot inject Call: slot $slotId MmTelFeature not ready")
                    return
                }
                feature.simulateIncomingCall(caller, name)
            }

            ACTION_SET_AUDIO_HANDLER -> {
                val handler = intent.getIntExtra("handler", MmTelFeature.AUDIO_HANDLER_ANDROID)
                val feature = AnyImsService.slots[slotId]?.mmTelFeature
                if (feature == null) {
                    AnyImsLog.w("CtrlRecv", "Cannot set audio handler: slot $slotId MmTelFeature not ready")
                    return
                }
                feature.applyAudioHandler(handler)
            }

            ACTION_PROBE_SIM -> {
                PrivilegedSimProbe(context).runProbe()
            }

            ACTION_APPLY_CARRIER_CONFIG -> {
                val enable = intent.getBooleanExtra("enable", true)
                CarrierConfigHelper.applyForSlot(context, slotId, enable)
            }
        }
    }

    private fun dumpStatus(context: Context) {
        val svc = AnyImsService.instance
        val netSnap = NetworkEnvironmentMonitor.refreshNow()
        val profilesSnap = SimProfileManager.syncActiveSlotsNow(context, reason = "statusDump")
        val profileByKey = profilesSnap.profiles.associateBy { it.cardKey }
        val activeSummary = profilesSnap.activeSlotCardKeys.entries
            .sortedBy { it.key }
            .joinToString(", ") { (s, k) ->
                val p = profileByKey[k]
                "s$s=${SimCardIdentity.formatForLog(k, p?.iccidTail.orEmpty())}"
            }
            .ifEmpty { "(none)" }
        AnyImsLog.i("Status", "=== AnyIMS Status ===")
        AnyImsLog.i("Status", "AnyImsService bound/alive: ${svc != null}")
        AnyImsLog.i("Status", "Network: ${netSnap.summary()}")
        AnyImsLog.i(
            "Status",
            "SimProfiles: autoSwitch=${profilesSnap.autoSwitchEnabled} remembered=${profilesSnap.profiles.size} active=[$activeSummary]"
        )
        val autoDataSnap = AutoDataSimController.getSnapshot(context)
        val prioritySummary = autoDataSnap.config.priorityCardKeys.mapIndexed { idx, key ->
            val p = profileByKey[key]
            "#${idx + 1}=${SimCardIdentity.formatForLog(key, p?.iccidTail.orEmpty())}"
        }.joinToString(", ").ifEmpty { "(empty)" }
        AnyImsLog.i(
            "Status",
            "AutoDataSim: mode=${autoDataSnap.config.mode} skipBlocked=${autoDataSnap.config.skipCellularBlockedCards} " +
                "state=${autoDataSnap.state} curDds=${autoDataSnap.currentDefaultDataSubId} " +
                "target=${autoDataSnap.resolvedTargetSubId} priority=[$prioritySummary] " +
                "reason=${autoDataSnap.lastReason.ifEmpty { "(none)" }} err=${autoDataSnap.lastError.ifEmpty { "(none)" }}"
        )
        for (slot in 0..1) {
            val st = VoWiFiSessionManager.getSlotStatus(context, slot)
            val cellSt = VoWiFiSessionManager.getCellularBlockSnapshot(context, slot)
            val cfg = AnyImsConfigStore.load(context, slot)
            val activeKey = profilesSnap.activeSlotCardKeys[slot]
            val boundKey = SimProfileStore.getBoundCardKey(context, slot)
            val activeProfile = (activeKey ?: boundKey)?.let { profileByKey[it] }
            val cardDesc = if (activeProfile != null) {
                "${SimCardIdentity.formatForLog(activeProfile.cardKey, activeProfile.iccidTail)}[${activeProfile.effectiveLabel}]"
            } else {
                SimCardIdentity.formatForLog(activeKey ?: boundKey)
            }
            val ctx = AnyImsService.slots[slot]
            val feat = ctx?.mmTelFeature
            AnyImsLog.i(
                "Status",
                "Slot $slot (subId=${ctx?.subId ?: st.subId}, card=$cardDesc): " +
                    "enabled=${st.enabled} engine=${st.engineState} bound=${st.boundToImsService} " +
                    "reg=${ctx?.registration?.state} tech=${st.activeTech} " +
                    "ip=${st.imsLocalIp} pcscf=${st.pcscfIp} tel=${st.associatedNumber} " +
                    "caps=${feat?.lastCapabilitiesMask} calls=${st.activeCalls} pendingHO=${st.pendingHandoff} " +
                    "smsReady=${feat?.smsImpl?.isReady} audioHandler=${feat?.audioHandlerMode} " +
                    "crossSim=${cfg.allowCrossSim} vpnBypass=${cfg.vpnBypassBindUnderlying} mock=${cfg.mockLoopbackMode} " +
                    "cellBlock=${cellSt.state}/${cellSt.backend} " +
                    "err=${st.lastError.ifEmpty { "(none)" }}"
            )
        }
    }
}
