package io.github.anyims.ims

import android.telephony.AccessNetworkConstants
import android.telephony.NetworkRegistrationInfo
import android.telephony.NetworkService
import android.telephony.NetworkServiceCallback
import android.telephony.TelephonyManager
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Standard Android WLAN [NetworkService] bound per-slot via CarrierConfig
 * (`carrier_network_service_wlan_package_override_string` / `..._class_override_string`).
 *
 * Reports `DOMAIN_PS` + `TRANSPORT_TYPE_WLAN` registration state (`REGISTRATION_STATE_HOME` +
 * `NETWORK_TYPE_IWLAN`) while AnyIMS VoWiFi (IWLAN or Cross-SIM) is registered on that slot,
 * so `ServiceStateTracker.combinePsRegistrationStates()` and `processIwlanRegistrationInfo()`
 * mark `ServiceState.getDataRegistrationState() == STATE_IN_SERVICE`.
 *
 * This allows `GsmCdmaPhone.mergeVoiceServiceStates()` to promote IMS voice service to
 * `STATE_IN_SERVICE` even when cellular WWAN is out-of-service or powered off (Cellular Search
 * Block, Airplane Mode + Wi-Fi, or genuine no-signal areas).
 */
class AnyImsNetworkService : NetworkService() {

    companion object {
        private const val TAG = "AnyImsNetSvc"
    }

    private val ownedProviders = CopyOnWriteArrayList<AnyImsNetworkServiceProvider>()

    override fun onCreate() {
        super.onCreate()
        AnyImsLog.init(this)
        AnyImsLog.i(TAG, "onCreate()")
    }

    override fun onCreateNetworkServiceProvider(slotIndex: Int): NetworkServiceProvider? {
        if (slotIndex < 0) {
            AnyImsLog.w(TAG, "Ignoring invalid slotIndex=$slotIndex")
            return null
        }
        AnyImsLog.i(TAG, "onCreateNetworkServiceProvider(slot=$slotIndex)")
        val provider = AnyImsNetworkServiceProvider(slotIndex)
        ownedProviders.add(provider)
        IwlanServiceStateBridge.attachNetworkProvider(slotIndex, provider.adapter)
        return provider
    }

    override fun onDestroy() {
        AnyImsLog.i(TAG, "onDestroy() - cleaning up ${ownedProviders.size} provider(s)")
        // Defensive cleanup: AOSP NetworkService.onUnbind() indexes mServiceMap with get(i)
        // instead of valueAt(i), which can skip slot > 0 when slot 0 is absent.
        for (provider in ownedProviders.toList()) {
            provider.detachFromBridge()
        }
        ownedProviders.clear()
        super.onDestroy()
    }

    private inner class AnyImsNetworkServiceProvider(
        slotIndex: Int
    ) : NetworkServiceProvider(slotIndex) {

        val adapter = object : IwlanNetworkProviderAdapter {
            override fun notifyNetworkRegistrationInfoChanged() {
                this@AnyImsNetworkServiceProvider.notifyNetworkRegistrationInfoChanged()
            }
        }

        override fun requestNetworkRegistrationInfo(
            domain: Int,
            callback: NetworkServiceCallback?
        ) {
            if (callback == null) return
            if (domain != NetworkRegistrationInfo.DOMAIN_PS) {
                callback.onRequestNetworkRegistrationInfoComplete(
                    NetworkServiceCallback.RESULT_ERROR_UNSUPPORTED,
                    null
                )
                return
            }

            val slot = slotIndex
            val registered = IwlanServiceStateBridge.isSlotRegistered(slot)
            val nri = NetworkRegistrationInfo.Builder()
                .setDomain(NetworkRegistrationInfo.DOMAIN_PS)
                .setTransportType(AccessNetworkConstants.TRANSPORT_TYPE_WLAN)
                .setAvailableServices(listOf(NetworkRegistrationInfo.SERVICE_TYPE_DATA))
                .setEmergencyOnly(false)
                .apply {
                    if (registered) {
                        setRegistrationState(NetworkRegistrationInfo.REGISTRATION_STATE_HOME)
                        setAccessNetworkTechnology(TelephonyManager.NETWORK_TYPE_IWLAN)
                    } else {
                        setRegistrationState(
                            NetworkRegistrationInfo.REGISTRATION_STATE_NOT_REGISTERED_OR_SEARCHING
                        )
                        setAccessNetworkTechnology(TelephonyManager.NETWORK_TYPE_UNKNOWN)
                    }
                }
                .build()

            AnyImsLog.i(
                TAG,
                "requestNetworkRegistrationInfo(slot=$slot, PS) -> ${if (registered) "HOME/IWLAN" else "NOT_REGISTERED"}"
            )
            callback.onRequestNetworkRegistrationInfoComplete(
                NetworkServiceCallback.RESULT_SUCCESS,
                nri
            )
        }

        fun detachFromBridge() {
            IwlanServiceStateBridge.detachNetworkProvider(slotIndex, adapter)
            ownedProviders.remove(this)
        }

        override fun close() {
            AnyImsLog.i(TAG, "close(slot=$slotIndex)")
            detachFromBridge()
        }
    }
}
