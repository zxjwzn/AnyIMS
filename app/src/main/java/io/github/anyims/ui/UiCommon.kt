package io.github.anyims.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.chip.Chip
import io.github.anyims.BuildConfig
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.engine.AutoDataSimController
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ims.AnyImsService
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.EnvironmentHealth
import io.github.anyims.ui.model.SimCardDisplayInfo
import io.github.anyims.ui.model.UiActionGuard
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Implemented by top-level tab fragments so re-selecting the active tab scrolls to top.
 */
internal interface ScrollableTab {
    fun scrollToTop()
}

/**
 * Shared daemon executors for UI-initiated background work so Binder/SIM/CarrierConfig calls
 * never block the main thread and SIM logical channels are never concurrently exhausted.
 */
internal object UiExecutors {
    val actionExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-UiAction").apply { isDaemon = true }
    }

    val probeExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-SimProbe").apply { isDaemon = true }
    }

    val cellularBlockExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-CellBlockUi").apply { isDaemon = true }
    }
}

/**
 * Probes live priv-app status, Hidden API access, and privileged/runtime permissions
 * without ever crashing on non-privileged installs.
 */
internal object UiEnvironmentChecker {
    private const val PERM_MODIFY_PHONE_STATE = "android.permission.MODIFY_PHONE_STATE"
    private const val PERM_READ_PRIVILEGED_PHONE_STATE = "android.permission.READ_PRIVILEGED_PHONE_STATE"
    private const val PRIVATE_FLAG_PRIVILEGED = 1 shl 3

    fun inspect(context: Context): EnvironmentHealth {
        val appCtx = context.applicationContext
        val hasModifyPhone = hasPerm(appCtx, PERM_MODIFY_PHONE_STATE)
        val hasReadPrivPhone = hasPerm(appCtx, PERM_READ_PRIVILEGED_PHONE_STATE)
        val hasReadPhone = hasPerm(appCtx, Manifest.permission.READ_PHONE_STATE)
        val hasRecordAudio = hasPerm(appCtx, Manifest.permission.RECORD_AUDIO)
        val isPrivileged = checkIsPrivilegedApp(appCtx, hasModifyPhone)
        val hiddenApiExempt = checkHiddenApiAccessible()

        return UiActionGuard.evaluateEnvironmentHealth(
            isPrivilegedApp = isPrivileged,
            hiddenApiExempt = hiddenApiExempt,
            hasModifyPhoneState = hasModifyPhone,
            hasReadPrivilegedPhoneState = hasReadPrivPhone,
            hasReadPhoneState = hasReadPhone,
            hasRecordAudio = hasRecordAudio
        )
    }

    private fun hasPerm(context: Context, permission: String): Boolean {
        return try {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun checkIsPrivilegedApp(context: Context, hasModifyPhone: Boolean): Boolean {
        val info = context.applicationInfo
        // 1. Prefer official hidden ApplicationInfo.isPrivilegedApp() when accessible
        try {
            val method = ApplicationInfo::class.java.getMethod("isPrivilegedApp")
            val result = method.invoke(info) as? Boolean
            if (result != null) return result
        } catch (_: Throwable) {
        }
        // 2. Fallback to privateFlags PRIVATE_FLAG_PRIVILEGED (0x8)
        try {
            val field = ApplicationInfo::class.java.getField("privateFlags")
            val flags = field.getInt(info)
            return (flags and PRIVATE_FLAG_PRIVILEGED) != 0
        } catch (_: Throwable) {
        }
        // 3. Conservative fallback when Hidden API reflection is blocked
        val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val inPrivDir = info.sourceDir?.contains("/priv-app/") == true
        return isSystem && (inPrivDir || hasModifyPhone)
    }

    private fun checkHiddenApiAccessible(): Boolean {
        return try {
            CarrierConfigManager::class.java.getMethod(
                "overrideConfig",
                Int::class.javaPrimitiveType,
                PersistableBundle::class.java,
                Boolean::class.javaPrimitiveType
            )
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Safe SubscriptionManager reader that gracefully degrades when READ_PHONE_STATE is missing
 * or a SIM card is absent/hot-removed.
 */
internal object UiSimHelper {

    @SuppressLint("MissingPermission")
    fun loadActiveSimInfoMap(context: Context): Map<Int, SimCardDisplayInfo> {
        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return emptyMap()
        val subs = try {
            sm.activeSubscriptionInfoList.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        val map = HashMap<Int, SimCardDisplayInfo>(subs.size)
        for (sub in subs) {
            val slotId = sub.simSlotIndex
            if (slotId < 0) continue
            val carrier = sub.displayName?.toString()?.trim().orEmpty()
                .ifBlank { sub.carrierName?.toString()?.trim().orEmpty() }
            val number = readNumberSafely(sm, sub)
            map[slotId] = SimCardDisplayInfo(
                slotId = slotId,
                isPresent = true,
                subId = sub.subscriptionId,
                carrierName = carrier,
                mcc = sub.mccString.orEmpty(),
                mnc = sub.mncString.orEmpty(),
                number = number
            )
        }
        return map
    }

    fun forSlot(context: Context, slotId: Int, preloaded: Map<Int, SimCardDisplayInfo>? = null): SimCardDisplayInfo {
        val map = preloaded ?: loadActiveSimInfoMap(context)
        return map[slotId] ?: SimCardDisplayInfo(slotId = slotId, isPresent = false)
    }

    @SuppressLint("MissingPermission")
    private fun readNumberSafely(sm: SubscriptionManager, sub: SubscriptionInfo): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sm.getPhoneNumber(sub.subscriptionId).trim()
            } else {
                @Suppress("DEPRECATION")
                sub.number?.trim().orEmpty()
            }
        } catch (_: Throwable) {
            ""
        }
    }
}

/**
 * Maps semantic [BadgeTone] tokens to Material 3 light/dark colors.
 */
internal object UiBadgeStyle {

    data class ToneColors(
        val containerBg: Int,
        val onContainerFg: Int,
        val accentFg: Int
    )

    fun colors(context: Context, tone: BadgeTone): ToneColors {
        val (bgRes, onBgRes, accentRes) = when (tone) {
            BadgeTone.SUCCESS -> Triple(
                R.color.status_success_container,
                R.color.status_on_success_container,
                R.color.status_success
            )
            BadgeTone.INFO -> Triple(
                R.color.status_info_container,
                R.color.status_on_info_container,
                R.color.status_info
            )
            BadgeTone.WARNING -> Triple(
                R.color.status_warning_container,
                R.color.status_on_warning_container,
                R.color.status_warning
            )
            BadgeTone.ERROR -> Triple(
                R.color.status_error_container,
                R.color.status_on_error_container,
                R.color.status_error
            )
            BadgeTone.NEUTRAL -> Triple(
                R.color.status_neutral_container,
                R.color.status_on_neutral_container,
                R.color.status_neutral
            )
        }
        return ToneColors(
            containerBg = ContextCompat.getColor(context, bgRes),
            onContainerFg = ContextCompat.getColor(context, onBgRes),
            accentFg = ContextCompat.getColor(context, accentRes)
        )
    }

    fun applyChip(chip: Chip, text: CharSequence, tone: BadgeTone) {
        val c = colors(chip.context, tone)
        chip.text = text
        chip.chipBackgroundColor = ColorStateList.valueOf(c.containerBg)
        chip.setTextColor(c.onContainerFg)
        chip.chipIconTint = ColorStateList.valueOf(c.onContainerFg)
    }
}

/**
 * Tracks whether runtime permissions have been requested before in DE storage so permanent
 * denial ("Don't ask again") can be reliably distinguished from first-time launch.
 */
internal object PermissionPromptPrefs {
    private const val PREF_NAME = "anyims_ui_perm_prefs"

    private fun prefs(context: Context) =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun markRequested(context: Context, permissions: Iterable<String>) {
        try {
            val editor = prefs(context).edit()
            for (p in permissions) {
                editor.putBoolean("req_$p", true)
            }
            editor.apply()
        } catch (_: Throwable) {
        }
    }

    fun wasRequested(context: Context, permission: String): Boolean {
        return try {
            prefs(context).getBoolean("req_$permission", false)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * In-process status snapshot dumper (works even without privileged broadcast permission).
 */
internal object UiDiagnosticsHelper {
    fun dumpStatusToLog(context: Context) {
        val appCtx = context.applicationContext
        val svc = AnyImsService.instance
        val netSnap = NetworkEnvironmentMonitor.refreshNow()
        AnyImsLog.i("Status", "=== AnyIMS Status ===")
        AnyImsLog.i("Status", "AnyImsService bound/alive: ${svc != null}")
        AnyImsLog.i("Status", "Network: ${netSnap.summary()}")
        val autoDataSnap = AutoDataSimController.getSnapshot(appCtx)
        val prioritySummary = autoDataSnap.config.priorityCardKeys.mapIndexed { idx, key ->
            "#${idx + 1}=${SimCardIdentity.formatForLog(key)}"
        }.joinToString(", ").ifEmpty { "(empty)" }
        AnyImsLog.i(
            "Status",
            "AutoDataSim: mode=${autoDataSnap.config.mode} skipBlocked=${autoDataSnap.config.skipCellularBlockedCards} " +
                "state=${autoDataSnap.state} curDds=${autoDataSnap.currentDefaultDataSubId} " +
                "target=${autoDataSnap.resolvedTargetSubId} priority=[$prioritySummary]"
        )
        for (slot in 0..1) {
            val st = VoWiFiSessionManager.getSlotStatus(appCtx, slot)
            val cfg = AnyImsConfigStore.load(appCtx, slot)
            val cellSt = VoWiFiSessionManager.getCellularBlockSnapshot(appCtx, slot)
            val ctx = AnyImsService.slots[slot]
            val feat = ctx?.mmTelFeature
            AnyImsLog.i(
                "Status",
                "Slot $slot (subId=${ctx?.subId ?: st.subId}): " +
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

internal object UiPackageInfo {
    data class VersionInfo(val versionName: String, val versionCode: Long)

    fun read(context: Context): VersionInfo {
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            VersionInfo(
                versionName = info.versionName ?: BuildConfig.VERSION_NAME,
                versionCode = info.longVersionCode
            )
        } catch (_: Throwable) {
            VersionInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong())
        }
    }
}

internal fun FragmentManager.showUnique(tag: String, factory: () -> DialogFragment): Boolean {
    if (isStateSaved || findFragmentByTag(tag) != null) return false
    factory().show(this, tag)
    return true
}

internal fun copyToClipboard(context: Context, label: String, text: String): Boolean {
    return try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: Throwable) {
        false
    }
}

internal fun openAppDetailsSettings(context: Context): Boolean {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: Throwable) {
        false
    }
}

internal fun View.applyBottomNavInsetsPadding() {
    val initialBottom = paddingBottom
    val initialLeft = paddingLeft
    val initialRight = paddingRight
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        v.updatePadding(
            left = initialLeft + bars.left,
            right = initialRight + bars.right,
            bottom = initialBottom + bars.bottom
        )
        insets
    }
    ViewCompat.requestApplyInsets(this)
}
