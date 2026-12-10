package io.github.anyims.ims

import android.telephony.AccessNetworkConstants
import android.telephony.data.ApnSetting
import android.telephony.data.QualifiedNetworksService
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Standard Android [QualifiedNetworksService] bound per-slot via CarrierConfig
 * (`carrier_qualified_networks_service_package_override_string` / `..._class_override_string`).
 *
 * Works alongside [AnyImsNetworkService] so `AccessNetworksManager.isAnyApnOnIwlan()` returns
 * `true` while AnyIMS VoWiFi is registered on that slot (required by AOSP
 * `ServiceStateTracker.combinePsRegistrationStates()` to promote WLAN PS registration into
 * `ServiceState.getDataRegistrationState() == STATE_IN_SERVICE`).
 *
 * Why [IWLAN_SIGNAL_APN_TYPE] uses [ApnSetting.TYPE_CBS] instead of [ApnSetting.TYPE_IMS]:
 * - Verified verbatim across AOSP Android 14, 15, and 16 (`AccessNetworksManager.SUPPORTED_APN_TYPES`):
 *   `TYPE_CBS` is unconditionally supported without requiring a CBS entry in the carrier APN DB,
 *   satisfies `isAnyApnOnIwlan() == true`, and produces zero `AnomalyReporter` warnings.
 * - Because AnyIMS manages its own user-space IKEv2 tunnel and intentionally does NOT override
 *   `DataService`, reporting `TYPE_IMS` as IWLAN would cause `DataNetworkController` to attempt
 *   handover or `setupDataCall(IMS)` through the vendor/stock `IwlanDataService`, causing ePDG
 *   retry loops, anomaly reports, or cellular IMS PDN disruption.
 * - All user-facing APNs (`TYPE_DEFAULT`, `TYPE_MMS`, `TYPE_SUPL`, `TYPE_DUN`, `TYPE_EMERGENCY`,
 *   `TYPE_XCAP`, `TYPE_IMS`) remain untouched on `TRANSPORT_TYPE_WWAN`.
 */
class AnyImsQualifiedNetworksService : QualifiedNetworksService() {

    companion object {
        private const val TAG = "AnyImsQns"
        const val IWLAN_SIGNAL_APN_TYPE: Int = ApnSetting.TYPE_CBS
    }

    private val ownedProviders = CopyOnWriteArrayList<AnyImsQnsProvider>()

    override fun onCreate() {
        super.onCreate()
        AnyImsLog.init(this)
        AnyImsLog.i(TAG, "onCreate()")
    }

    override fun onCreateNetworkAvailabilityProvider(slotIndex: Int): NetworkAvailabilityProvider {
        AnyImsLog.i(TAG, "onCreateNetworkAvailabilityProvider(slot=$slotIndex)")
        val provider = AnyImsQnsProvider(slotIndex)
        ownedProviders.add(provider)
        IwlanServiceStateBridge.attachQnsProvider(slotIndex, provider.adapter)
        return provider
    }

    override fun onDestroy() {
        AnyImsLog.i(TAG, "onDestroy() - cleaning up ${ownedProviders.size} provider(s)")
        // Defensive cleanup: AOSP QualifiedNetworksService.onUnbind() indexes mProviders with
        // get(i) instead of valueAt(i), which can skip slot > 0 when slot 0 is absent.
        for (provider in ownedProviders.toList()) {
            provider.detachFromBridge()
        }
        ownedProviders.clear()
        super.onDestroy()
    }

    private inner class AnyImsQnsProvider(
        slotIndex: Int
    ) : NetworkAvailabilityProvider(slotIndex) {

        val adapter = object : IwlanQnsProviderAdapter {
            override fun updateIwlanPreferred(iwlanPreferred: Boolean) {
                val networks = if (iwlanPreferred) {
                    listOf(AccessNetworkConstants.AccessNetworkType.IWLAN)
                } else {
                    emptyList()
                }
                AnyImsLog.i(
                    TAG,
                    "updateQualifiedNetworkTypes(slot=$slotIndex, apn=CBS, networks=${if (iwlanPreferred) "[IWLAN]" else "[]"})"
                )
                updateQualifiedNetworkTypes(IWLAN_SIGNAL_APN_TYPE, networks)
            }
        }

        fun detachFromBridge() {
            IwlanServiceStateBridge.detachQnsProvider(slotIndex, adapter)
            ownedProviders.remove(this)
        }

        override fun close() {
            AnyImsLog.i(TAG, "close(slot=$slotIndex)")
            detachFromBridge()
        }
    }
}
