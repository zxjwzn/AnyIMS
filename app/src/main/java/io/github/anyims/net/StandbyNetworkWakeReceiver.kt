package io.github.anyims.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executors

/**
 * Persistent `ConnectivityManager` PendingIntent receiver that wakes the AnyIMS process when an
 * internet-capable network arrives while enabled slot(s) are standing by on stock IMS.
 *
 * Uses `goAsync()` + a bounded 8-second partial WakeLock on a dedicated single background thread
 * so `NetworkEnvironmentMonitor.refreshNow()` and enabled-slot takeover evaluation finish cleanly
 * before CPU sleep resumes.
 */
class StandbyNetworkWakeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "StandbyWakeRecv"
        private const val WAKELOCK_TIMEOUT_MS = 8_000L

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AnyIMS-StandbyWake").apply { isDaemon = true }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != null && action != DozeKeepaliveManager.ACTION_STANDBY_NETWORK_WAKE) return

        val appCtx = context.applicationContext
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
                    AnyImsLog.init(appCtx)
                    VoWiFiSessionManager.ensureInitialized(appCtx)
                    VoWiFiSessionManager.onStandbyNetworkWake(appCtx)
                } catch (t: Throwable) {
                    AnyImsLog.e(TAG, "Standby network wake dispatch failed", t)
                } finally {
                    releaseQuietly(wakeLock)
                    try {
                        pending.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "Failed queuing standby network wake", t)
            releaseQuietly(wakeLock)
            try {
                pending.finish()
            } catch (_: Throwable) {
            }
        }
    }

    private fun acquireShortWakeLock(appCtx: Context): PowerManager.WakeLock? {
        return try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyIMS:StandbyNetWake")?.apply {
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
