package io.github.anyims.poc

import android.annotation.SuppressLint
import android.content.Context
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import io.github.anyims.util.AnyImsLog

/**
 * Applies/clears per-slot CarrierConfig overrides using Android's privileged
 * CarrierConfigManager.overrideConfig(subId, bundle, persistent).
 */
object CarrierConfigHelper {
    private const val TAG = "CarrierCfg"

    @SuppressLint("MissingPermission")
    fun applyForSlot(context: Context, slotId: Int, enableOverride: Boolean): Boolean {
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

        val overrides: PersistableBundle? = if (enableOverride) {
            PersistableBundle().apply {
                putString(
                    CarrierConfigManager.KEY_CONFIG_IMS_MMTEL_PACKAGE_OVERRIDE_STRING,
                    context.packageName
                )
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
