package io.github.anyims.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.github.anyims.net.DozeKeepaliveManager
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.Executors

/**
 * Doze-safe `AlarmManager` receiver for per-slot ESP NAT-T keepalives, SIP TCP CRLF keepalives,
 * and periodic SIP Re-REGISTER timers.
 *
 * Acquires a bounded 5-second partial WakeLock on a dedicated single background thread via
 * `goAsync()`, dispatches to [VoWiFiSessionManager.handleKeepaliveAlarm], and always releases
 * the WakeLock and `PendingResult` in `finally`.
 */
class VoWiFiAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AlarmRecv"
        private const val WAKELOCK_TIMEOUT_MS = 5_000L

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AnyIMS-AlarmRecv").apply { isDaemon = true }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DozeKeepaliveManager.ACTION_KEEPALIVE_ALARM) return
        val slotId = intent.getIntExtra(DozeKeepaliveManager.EXTRA_SLOT_ID, -1)
        val kindName = intent.getStringExtra(DozeKeepaliveManager.EXTRA_ALARM_KIND) ?: return
        val kind = DozeKeepaliveManager.AlarmKind.entries.firstOrNull { it.name == kindName } ?: return
        if (slotId < 0) return

        val appCtx = context.applicationContext
        val wakeLock = acquireShortWakeLock(appCtx, slotId, kind)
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
                    VoWiFiSessionManager.handleKeepaliveAlarm(appCtx, slotId, kind)
                } catch (t: Throwable) {
                    AnyImsLog.e(TAG, "Keepalive alarm dispatch failed (slot=$slotId, kind=$kind)", t)
                } finally {
                    releaseQuietly(wakeLock)
                    try {
                        pending.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "Failed queuing keepalive alarm (slot=$slotId, kind=$kind)", t)
            releaseQuietly(wakeLock)
            try {
                pending.finish()
            } catch (_: Throwable) {
            }
        }
    }

    private fun acquireShortWakeLock(
        appCtx: Context,
        slotId: Int,
        kind: DozeKeepaliveManager.AlarmKind
    ): PowerManager.WakeLock? {
        return try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyIMS:Alarm-s$slotId-${kind.name}")?.apply {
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
