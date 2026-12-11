package io.github.anyims.poc

import android.annotation.SuppressLint
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import io.github.anyims.ims.IwlanServiceStateBridge
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Applies/clears per-slot CarrierConfig overrides using Android's privileged
 * CarrierConfigManager.overrideConfig(subId, bundle, persistent).
 */
object CarrierConfigHelper {
    private const val TAG = "CarrierCfg"

    // @SystemApi CarrierConfigManager keys (exact AOSP string values verified across A14–A16).
    const val KEY_CARRIER_NETWORK_SERVICE_WLAN_PACKAGE_OVERRIDE =
        "carrier_network_service_wlan_package_override_string"
    const val KEY_CARRIER_NETWORK_SERVICE_WLAN_CLASS_OVERRIDE =
        "carrier_network_service_wlan_class_override_string"
    const val KEY_CARRIER_QUALIFIED_NETWORKS_SERVICE_PACKAGE_OVERRIDE =
        "carrier_qualified_networks_service_package_override_string"
    const val KEY_CARRIER_QUALIFIED_NETWORKS_SERVICE_CLASS_OVERRIDE =
        "carrier_qualified_networks_service_class_override_string"

    const val ANYIMS_NETWORK_SERVICE_CLASS: String = "io.github.anyims.ims.AnyImsNetworkService"
    const val ANYIMS_QUALIFIED_NETWORKS_SERVICE_CLASS: String =
        "io.github.anyims.ims.AnyImsQualifiedNetworksService"

    private const val SELF_OVERRIDE_SUPPRESS_WINDOW_MS = 2_000L
    private val lastSelfOverrideElapsedMs = ConcurrentHashMap<Int, Long>()

    internal fun isRecentSelfOverride(
        slotId: Int,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        val last = lastSelfOverrideElapsedMs[slotId] ?: return false
        val elapsed = nowElapsedMs - last
        return elapsed in 0L until SELF_OVERRIDE_SUPPRESS_WINDOW_MS
    }

    /**
     * Pure helper returning the package/class service override entries applied when VoWiFi is
     * enabled for a slot. Exposed for JVM unit tests without requiring Android framework classes.
     */
    internal fun buildServiceOverrideEntries(
        packageName: String,
        enableOverride: Boolean
    ): Map<String, String>? {
        if (!enableOverride) return null
        return linkedMapOf(
            CarrierConfigManager.KEY_CONFIG_IMS_MMTEL_PACKAGE_OVERRIDE_STRING to packageName,
            // Override BOTH package and class for WLAN NetworkService & QualifiedNetworksService:
            // OEM framework-res overlays may populate config_*_class, which would otherwise fail
            // ComponentName(packageName, stockClassName) binding if only package were overridden.
            KEY_CARRIER_NETWORK_SERVICE_WLAN_PACKAGE_OVERRIDE to packageName,
            KEY_CARRIER_NETWORK_SERVICE_WLAN_CLASS_OVERRIDE to ANYIMS_NETWORK_SERVICE_CLASS,
            KEY_CARRIER_QUALIFIED_NETWORKS_SERVICE_PACKAGE_OVERRIDE to packageName,
            KEY_CARRIER_QUALIFIED_NETWORKS_SERVICE_CLASS_OVERRIDE to ANYIMS_QUALIFIED_NETWORKS_SERVICE_CLASS
        )
    }

    @SuppressLint("MissingPermission")
    fun applyForSlot(context: Context, slotId: Int, enableOverride: Boolean): Boolean {
        if (!enableOverride) {
            // Proactively clear IWLAN registration state before releasing CarrierConfig so
            // ServiceState reverts immediately even prior to async service unbind.
            IwlanServiceStateBridge.setSlotRegistered(slotId, false)
        }

        val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        val ccm = context.getSystemService(Context.CARRIER_CONFIG_SERVICE) as? CarrierConfigManager
        if (subMgr == null || ccm == null) {
            AnyImsLog.e(TAG, "SubscriptionManager or CarrierConfigManager unavailable")
            return false
        }

        val subInfo = subMgr.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slotId }
        if (subInfo == null) {
            AnyImsLog.e(TAG, "No active subscription found on slot $slotId")
            return false
        }
        val subId = subInfo.subscriptionId

        val serviceOverrides = buildServiceOverrideEntries(context.packageName, enableOverride)
        val overrides: PersistableBundle? = if (serviceOverrides != null) {
            PersistableBundle().apply {
                for ((key, value) in serviceOverrides) {
                    putString(key, value)
                }
                putBoolean(CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL, true)
                putBoolean(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL, true)
                putBoolean("carrier_default_wfc_ims_roaming_enabled_bool", true)
                putInt(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_MODE_INT, 2) // WIFI_PREFERRED
                putInt(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_MODE_INT, 2)
                putBoolean(CarrierConfigManager.KEY_EDITABLE_WFC_MODE_BOOL, true)
                putBoolean(CarrierConfigManager.KEY_EDITABLE_WFC_ROAMING_MODE_BOOL, true)
                putBoolean("carrier_cross_sim_ims_available_bool", true)
                putBoolean("imssms.sms_over_ims_supported_bool", true)
                // Also disable MIUI weak-Wi-Fi call drop & carrier SMS-over-IMS block if present
                putBoolean("config_wifi_signal_weak_disconnect_vowifi_call", false)
                putBoolean("config_disable_send_sms_over_ims", false)
            }
        } else {
            null
        }

        return try {
            val method = CarrierConfigManager::class.java.getMethod(
                "overrideConfig",
                Int::class.javaPrimitiveType,
                PersistableBundle::class.java,
                Boolean::class.javaPrimitiveType
            )
            // persistent = false during PoC 1 so a reboot automatically restores clean stock state!
            lastSelfOverrideElapsedMs[slotId] = SystemClock.elapsedRealtime()
            method.invoke(ccm, subId, overrides, false)
            AnyImsLog.i(
                TAG,
                "overrideConfig(slot=$slotId, subId=$subId, enable=$enableOverride, persistent=false) -> SUCCESS"
            )
            true
        } catch (t: Throwable) {
            AnyImsLog.e(TAG, "overrideConfig(slot=$slotId, subId=$subId) failed", t)
            false
        }
    }
}
