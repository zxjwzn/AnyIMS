package io.github.anyims.net

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import io.github.anyims.engine.VoWiFiAlarmReceiver
import io.github.anyims.util.AnyImsLog

/**
 * Doze-safe keepalive & re-REGISTER alarm scheduler and persistent standby network-wake
 * coordinator for AnyIMS.
 *
 * Why AlarmManager instead of Thread.sleep() or IpSecManager.openUdpEncapsulationSocket():
 * - `Thread.sleep()` freezes during Android CPU Suspend / Doze, causing carrier NAT-T UDP 4500
 *   mappings to expire and SIP Re-REGISTER windows to be missed.
 * - `IpSecManager.openUdpEncapsulationSocket()` enables `UDP_ENCAP_ESPINUDP` on the socket,
 *   causing Linux XFRM to intercept ESP packets before our user-space ESP engine can read them.
 * - Because AnyIMS is whitelisted in `allow-in-power-save` (`anyims-sysconfig.xml`),
 *   `AlarmManager.setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, ...)` wakes the CPU reliably
 *   through Doze without throttling, while falling back cleanly to `setAndAllowWhileIdle(...)`
 *   on SecurityException so unprivileged devices never crash.
 */
object DozeKeepaliveManager {
    private const val TAG = "DozeKA"

    const val ACTION_KEEPALIVE_ALARM = "io.github.anyims.ACTION_KEEPALIVE_ALARM"
    const val EXTRA_SLOT_ID = "slot_id"
    const val EXTRA_ALARM_KIND = "alarm_kind"

    const val ACTION_STANDBY_NETWORK_WAKE = "io.github.anyims.ACTION_STANDBY_NETWORK_WAKE"
    const val EXTRA_WAKE_TRANSPORT = "wake_transport"

    const val NAT_KEEPALIVE_INTERVAL_MS = 25_000L
    const val SIP_TCP_KEEPALIVE_INTERVAL_MS = 45_000L
    const val IKE_DPD_INTERVAL_MS = 120_000L
    const val MIN_REREGISTER_INTERVAL_SEC = 60
    const val MAX_REREGISTER_INTERVAL_SEC = 3_600
    const val MIN_ALARM_DELAY_MS = 1_000L

    private const val STANDBY_WIFI_WAKE_REQUEST_CODE = 1001
    private const val STANDBY_CELL_WAKE_REQUEST_CODE = 1002

    enum class AlarmKind {
        NAT_KEEPALIVE,
        SIP_TCP_KEEPALIVE,
        SIP_REREGISTER,
        IKE_DPD
    }

    data class StandbySlotState(
        val enabled: Boolean,
        val carrierOverrideActive: Boolean,
        val allowCellularFallback: Boolean
    )

    data class StandbyWakePlan(
        val registerWifiWake: Boolean,
        val registerCellularWake: Boolean
    ) {
        val anyRegistered: Boolean get() = registerWifiWake || registerCellularWake
    }

    private val standbyLock = Any()

    // Null means unknown (fresh process or post-wakeup 5s ConnectivityService auto-release).
    private var standbyWifiWakeRegistered: Boolean? = null
    private var standbyCellWakeRegistered: Boolean? = null

    // =========================================================================
    // Pure-JVM Policy Helpers (unit-testable without Android runtime)
    // =========================================================================

    fun computeAlarmRequestCode(slotId: Int, kind: AlarmKind): Int {
        return slotId.coerceAtLeast(0) * 10 + kind.ordinal
    }

    fun computeNextTriggerElapsedMs(nowElapsedMs: Long, delayMs: Long): Long {
        val safeDelay = delayMs.coerceAtLeast(MIN_ALARM_DELAY_MS)
        return if (nowElapsedMs > Long.MAX_VALUE - safeDelay) {
            Long.MAX_VALUE
        } else {
            nowElapsedMs + safeDelay
        }
    }

    fun computeReRegisterIntervalMs(regExpiresSec: Int): Long {
        val halfSec = regExpiresSec / 2
        val clampedSec = halfSec.coerceIn(MIN_REREGISTER_INTERVAL_SEC, MAX_REREGISTER_INTERVAL_SEC)
        return clampedSec.toLong() * 1_000L
    }

    fun shouldRegisterStandbyNetworkWake(slotEnabledFlags: Iterable<Boolean>): Boolean {
        return slotEnabledFlags.any { it }
    }

    /**
     * Computes which transport-specific standby `PendingIntent` callbacks should be armed.
     *
     * Android `ConnectivityService` auto-releases a `PendingIntent` network callback 5 seconds
     * after it matches an available network (`releasePendingNetworkRequestWithDelay`), so we arm
     * callbacks ONLY for currently missing transports while at least one slot is standing by on
     * stock IMS (`enabled && !carrierOverrideActive`).
     */
    fun computeStandbyWakePlan(
        slots: Iterable<StandbySlotState>,
        hasValidatedWifiNow: Boolean,
        hasValidatedCellularNow: Boolean
    ): StandbyWakePlan {
        val standbySlots = slots.filter { it.enabled && !it.carrierOverrideActive }
        if (standbySlots.isEmpty()) {
            return StandbyWakePlan(registerWifiWake = false, registerCellularWake = false)
        }
        val registerWifiWake = !hasValidatedWifiNow
        val registerCellularWake = standbySlots.any { it.allowCellularFallback } && !hasValidatedCellularNow
        return StandbyWakePlan(
            registerWifiWake = registerWifiWake,
            registerCellularWake = registerCellularWake
        )
    }

    // =========================================================================
    // Doze-Safe Per-Slot Keepalive & Re-REGISTER Alarms
    // =========================================================================

    fun scheduleNatKeepalive(context: Context, slotId: Int) {
        scheduleAlarm(context, slotId, AlarmKind.NAT_KEEPALIVE, NAT_KEEPALIVE_INTERVAL_MS)
    }

    fun scheduleSipTcpKeepalive(context: Context, slotId: Int) {
        scheduleAlarm(context, slotId, AlarmKind.SIP_TCP_KEEPALIVE, SIP_TCP_KEEPALIVE_INTERVAL_MS)
    }

    fun scheduleSipReRegister(context: Context, slotId: Int, regExpiresSec: Int) {
        scheduleAlarm(context, slotId, AlarmKind.SIP_REREGISTER, computeReRegisterIntervalMs(regExpiresSec))
    }

    fun scheduleIkeDpd(context: Context, slotId: Int) {
        scheduleAlarm(context, slotId, AlarmKind.IKE_DPD, IKE_DPD_INTERVAL_MS)
    }

    fun scheduleAlarm(context: Context, slotId: Int, kind: AlarmKind, delayMs: Long) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am == null) {
            AnyImsLog.w(TAG, "AlarmManager unavailable; cannot schedule $kind for slot=$slotId")
            return
        }
        val pi = buildAlarmPendingIntent(appCtx, slotId, kind, createIfMissing = true) ?: return
        val triggerAtMs = computeNextTriggerElapsedMs(SystemClock.elapsedRealtime(), delayMs)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pi)
        } catch (se: SecurityException) {
            AnyImsLog.w(
                TAG,
                "setExactAndAllowWhileIdle denied for slot=$slotId/$kind (${se.message}); falling back to setAndAllowWhileIdle"
            )
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pi)
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "setAndAllowWhileIdle failed for slot=$slotId/$kind: ${t.message}")
            }
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Failed scheduling alarm for slot=$slotId/$kind: ${t.message}")
        }
    }

    fun cancelAlarm(context: Context, slotId: Int, kind: AlarmKind) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = buildAlarmPendingIntent(appCtx, slotId, kind, createIfMissing = false) ?: return
        try {
            am.cancel(pi)
        } catch (_: Throwable) {
        }
        try {
            pi.cancel()
        } catch (_: Throwable) {
        }
    }

    fun cancelAllForSlot(context: Context, slotId: Int) {
        for (kind in AlarmKind.entries) {
            cancelAlarm(context, slotId, kind)
        }
    }

    private fun buildAlarmPendingIntent(
        appCtx: Context,
        slotId: Int,
        kind: AlarmKind,
        createIfMissing: Boolean
    ): PendingIntent? {
        val intent = Intent(appCtx, VoWiFiAlarmReceiver::class.java).apply {
            action = ACTION_KEEPALIVE_ALARM
            putExtra(EXTRA_SLOT_ID, slotId)
            putExtra(EXTRA_ALARM_KIND, kind.name)
        }
        val baseFlag = if (createIfMissing) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        val flags = baseFlag or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(
            appCtx,
            computeAlarmRequestCode(slotId, kind),
            intent,
            flags
        )
    }

    // =========================================================================
    // Persistent Standby Network Auto-Wakeup (ConnectivityManager PendingIntent)
    // =========================================================================

    /**
     * Marks in-process standby callback registration state as unknown after a wakeup fires,
     * because Android `ConnectivityService` releases a matched `PendingIntent` request 5s later.
     */
    fun onStandbyWakeTriggered() {
        synchronized(standbyLock) {
            standbyWifiWakeRegistered = null
            standbyCellWakeRegistered = null
        }
    }

    /**
     * Synchronizes transport-specific persistent `ConnectivityManager` `PendingIntent` callbacks
     * (Wi-Fi req=1001, Cellular req=1002) with [plan].
     */
    fun syncStandbyNetworkWake(context: Context, plan: StandbyWakePlan) {
        val appCtx = context.applicationContext
        synchronized(standbyLock) {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm == null) {
                AnyImsLog.w(TAG, "ConnectivityManager unavailable; cannot sync standby network wake")
                return
            }
            standbyWifiWakeRegistered = syncSingleStandbyWakeLocked(
                appCtx = appCtx,
                cm = cm,
                wantRegistered = plan.registerWifiWake,
                currentlyRegistered = standbyWifiWakeRegistered,
                requestCode = STANDBY_WIFI_WAKE_REQUEST_CODE,
                transportType = NetworkCapabilities.TRANSPORT_WIFI,
                transportTag = "wifi"
            )
            standbyCellWakeRegistered = syncSingleStandbyWakeLocked(
                appCtx = appCtx,
                cm = cm,
                wantRegistered = plan.registerCellularWake,
                currentlyRegistered = standbyCellWakeRegistered,
                requestCode = STANDBY_CELL_WAKE_REQUEST_CODE,
                transportType = NetworkCapabilities.TRANSPORT_CELLULAR,
                transportTag = "cellular"
            )
        }
    }

    private fun syncSingleStandbyWakeLocked(
        appCtx: Context,
        cm: ConnectivityManager,
        wantRegistered: Boolean,
        currentlyRegistered: Boolean?,
        requestCode: Int,
        transportType: Int,
        transportTag: String
    ): Boolean? {
        if (currentlyRegistered == wantRegistered) return currentlyRegistered
        if (wantRegistered) {
            val pi = buildStandbyWakePendingIntent(
                appCtx = appCtx,
                requestCode = requestCode,
                transportTag = transportTag,
                createIfMissing = true
            ) ?: return currentlyRegistered
            val request = NetworkRequest.Builder()
                .addTransportType(transportType)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            return try {
                cm.registerNetworkCallback(request, pi)
                AnyImsLog.i(TAG, "Registered persistent standby $transportTag wake callback (req=$requestCode)")
                true
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "Failed registering standby $transportTag wake callback: ${t.message}")
                currentlyRegistered
            }
        } else {
            val existingPi = buildStandbyWakePendingIntent(
                appCtx = appCtx,
                requestCode = requestCode,
                transportTag = transportTag,
                createIfMissing = false
            )
            if (existingPi != null) {
                try {
                    cm.unregisterNetworkCallback(existingPi)
                } catch (_: Throwable) {
                }
                try {
                    existingPi.cancel()
                } catch (_: Throwable) {
                }
                AnyImsLog.i(TAG, "Unregistered persistent standby $transportTag wake callback (req=$requestCode)")
            }
            return false
        }
    }

    private fun buildStandbyWakePendingIntent(
        appCtx: Context,
        requestCode: Int,
        transportTag: String,
        createIfMissing: Boolean
    ): PendingIntent? {
        // Explicit Intent + FLAG_MUTABLE (API 31+) is required so ConnectivityManager can attach EXTRA_NETWORK
        // while staying compliant with Android 14+ mutable-PendingIntent security checks.
        val intent = Intent(appCtx, StandbyNetworkWakeReceiver::class.java).apply {
            action = ACTION_STANDBY_NETWORK_WAKE
            putExtra(EXTRA_WAKE_TRANSPORT, transportTag)
        }
        val baseFlag = if (createIfMissing) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        val mutabilityFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        return PendingIntent.getBroadcast(
            appCtx,
            requestCode,
            intent,
            baseFlag or mutabilityFlag
        )
    }
}
