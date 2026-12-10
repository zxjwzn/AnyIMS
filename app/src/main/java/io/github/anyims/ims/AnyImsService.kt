package io.github.anyims.ims

import android.content.Intent
import android.os.IBinder
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsService
import android.telephony.ims.feature.ImsFeature
import android.telephony.ims.feature.MmTelFeature
import android.telephony.ims.stub.ImsConfigImplBase
import android.telephony.ims.stub.ImsFeatureConfiguration
import android.telephony.ims.stub.ImsRegistrationImplBase
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Standard Android ImsService implementation for AnyIMS.
 *
 * Concurrency & lifecycle invariants:
 * - Each service instance has a unique monotonically increasing [serviceGeneration] and its own
 *   single-threaded actor [imsExecutor] that is cleanly shut down in [onDestroy] (zero thread leaks).
 * - All per-slot state transitions (enable/disable/reset/register/deregister/capabilities) are
 *   serialized through [runSerialized] so IPC notifications cannot arrive out of order.
 * - Old [SoftMmTelFeature.onFeatureRemoved] or old [onDestroy] callbacks verify generation/identity
 *   before mutating [slots], preventing stale teardown from clobbering a freshly bound instance.
 * - Deliberately exposes only FEATURE_MMTEL (never FEATURE_EMERGENCY_MMTEL).
 */
class AnyImsService : ImsService() {

    class SlotContext(
        val slotId: Int,
        val serviceGeneration: Long,
        @Volatile var subId: Int,
        val registration: SoftImsRegistrationImpl,
        val config: SoftImsConfigImpl,
        @Volatile var mmTelFeature: SoftMmTelFeature? = null,
        @Volatile var imsEnabledByFramework: Boolean = false,
        @Volatile var frameworkDisabledExplicitly: Boolean = false
    )

    companion object {
        private const val TAG = "AnyImsService"
        private val generationSeq = AtomicLong(0L)

        @Volatile
        var instance: AnyImsService? = null
            private set

        val slots = ConcurrentHashMap<Int, SlotContext>()
    }

    private val serviceGeneration = generationSeq.incrementAndGet()
    private val executorThread = AtomicReference<Thread?>(null)
    private val imsExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            executorThread.set(Thread.currentThread())
            r.run()
        }, "AnyIMS-Exec-$serviceGeneration").apply { isDaemon = true }
    }

    @Volatile
    private var destroyed: Boolean = false

    fun runSerialized(action: () -> Unit) {
        if (destroyed) return
        if (Thread.currentThread() === executorThread.get()) {
            action()
        } else {
            try {
                imsExecutor.execute {
                    if (!destroyed) action()
                }
            } catch (_: Throwable) {
                // Executor already shutting down during onDestroy
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AnyImsLog.init(this)
        NetworkEnvironmentMonitor.ensureStarted(applicationContext)
        VoWiFiSessionManager.ensureInitialized(applicationContext)
        instance = this
        AnyImsLog.i(
            TAG,
            "onCreate(gen=$serviceGeneration) - AnyImsService started (pid=${android.os.Process.myPid()}, uid=${android.os.Process.myUid()})"
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        AnyImsLog.i(TAG, "onBind(gen=$serviceGeneration, action=${intent?.action})")
        return super.onBind(intent)
    }

    override fun onDestroy() {
        AnyImsLog.i(TAG, "onDestroy(gen=$serviceGeneration)")
        destroyed = true
        // Cleanly tear down only slots owned by THIS service generation (prevents clobbering a newer instance)
        for ((slotId, ctx) in slots.entries.toList()) {
            if (ctx.serviceGeneration == serviceGeneration) {
                ctx.imsEnabledByFramework = false
                ctx.frameworkDisabledExplicitly = true
                ctx.mmTelFeature?.terminateAllActiveCalls(
                    ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                    "AnyImsService destroyed"
                )
                ctx.registration.forceDeregisterImmediate(
                    ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                    "AnyImsService destroyed"
                )
                VoWiFiSessionManager.onImsSlotUnbound(slotId, serviceGeneration)
                slots.remove(slotId, ctx)
            }
        }
        if (instance === this) {
            instance = null
        }
        imsExecutor.shutdown()
        super.onDestroy()
    }

    override fun getExecutor(): Executor = imsExecutor

    override fun getImsServiceCapabilities(): Long = 0L

    override fun readyForFeatureCreation() {
        AnyImsLog.i(TAG, "readyForFeatureCreation(gen=$serviceGeneration)")
    }

    override fun querySupportedImsFeatures(): ImsFeatureConfiguration {
        // Advertise MMTEL for slot 0 and slot 1; ImsResolver only binds the slot(s) configured
        // via CarrierConfig / cmd phone ims set-ims-service. Never advertise EMERGENCY_MMTEL.
        AnyImsLog.i(TAG, "querySupportedImsFeatures(gen=$serviceGeneration) -> [{0,MMTEL}, {1,MMTEL}]")
        return ImsFeatureConfiguration.Builder()
            .addFeature(0, ImsFeature.FEATURE_MMTEL)
            .addFeature(1, ImsFeature.FEATURE_MMTEL)
            .build()
    }

    private fun getOrCreateSlot(slotId: Int, subId: Int): SlotContext {
        return slots.compute(slotId) { _, existing ->
            val subChanged = existing != null && subId >= 0 && existing.subId >= 0 && existing.subId != subId
            val genChanged = existing != null && existing.serviceGeneration != serviceGeneration
            if (existing != null && !subChanged && !genChanged) {
                if (subId >= 0 && existing.subId < 0) existing.subId = subId
                existing
            } else {
                if (existing != null) {
                    AnyImsLog.i(
                        TAG,
                        "Recreating SlotContext(slot=$slotId): oldGen=${existing.serviceGeneration}/sub=${existing.subId} -> newGen=$serviceGeneration/sub=$subId"
                    )
                    existing.imsEnabledByFramework = false
                    existing.mmTelFeature?.terminateAllActiveCalls(
                        ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                        "SIM or service recreated"
                    )
                }
                lateinit var ctxRef: SlotContext
                val reg = SoftImsRegistrationImpl(
                    slotId = slotId,
                    executor = imsExecutor,
                    runSerialized = ::runSerialized,
                    canRegisterProvider = {
                        !destroyed &&
                            ctxRef.mmTelFeature?.isRemoved == false &&
                            !ctxRef.frameworkDisabledExplicitly &&
                            (ctxRef.imsEnabledByFramework || ctxRef.mmTelFeature?.featureReady == true)
                    }
                )
                ctxRef = SlotContext(
                    slotId = slotId,
                    serviceGeneration = serviceGeneration,
                    subId = subId,
                    registration = reg,
                    config = SoftImsConfigImpl(slotId, imsExecutor)
                )
                ctxRef
            }
        }!!
    }

    override fun createMmTelFeatureForSubscription(slotId: Int, subscriptionId: Int): MmTelFeature {
        AnyImsLog.i(TAG, "createMmTelFeatureForSubscription(gen=$serviceGeneration, slotId=$slotId, subId=$subscriptionId)")
        val ctx = getOrCreateSlot(slotId, subscriptionId)
        val oldFeature = ctx.mmTelFeature
        if (oldFeature != null && !oldFeature.isRemoved) {
            AnyImsLog.w(TAG, "Replacing previous active MmTelFeature on slot $slotId")
            oldFeature.terminateAllActiveCalls(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "Feature replaced")
        }
        val feature = SoftMmTelFeature(
            appContext = applicationContext,
            slotId = slotId,
            subId = subscriptionId,
            registration = ctx.registration,
            executor = imsExecutor,
            runSerialized = ::runSerialized,
            onRemovedCallback = { removed ->
                // Identity check prevents a late onFeatureRemoved() from clobbering a newer feature
                if (ctx.mmTelFeature === removed) {
                    ctx.mmTelFeature = null
                    VoWiFiSessionManager.onImsSlotUnbound(slotId, serviceGeneration)
                    ctx.registration.reportDeregistered(
                        ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN,
                        "Feature removed"
                    )
                }
            },
            onReadyCallback = {
                VoWiFiSessionManager.onImsSlotReadyOrEnabled(applicationContext, ctx)
            },
            onActiveCallCountChanged = { count ->
                VoWiFiSessionManager.onActiveCallCountChanged(slotId, count)
            }
        )
        ctx.mmTelFeature = feature
        VoWiFiSessionManager.onImsSlotBound(applicationContext, ctx)
        return feature
    }

    override fun createMmTelFeature(slotId: Int): MmTelFeature {
        AnyImsLog.i(TAG, "createMmTelFeature(slotId=$slotId) [legacy API]")
        return createMmTelFeatureForSubscription(slotId, -1)
    }

    override fun getRegistrationForSubscription(slotId: Int, subscriptionId: Int): ImsRegistrationImplBase {
        AnyImsLog.i(TAG, "getRegistrationForSubscription(slotId=$slotId, subId=$subscriptionId)")
        return getOrCreateSlot(slotId, subscriptionId).registration
    }

    override fun getRegistration(slotId: Int): ImsRegistrationImplBase {
        AnyImsLog.i(TAG, "getRegistration(slotId=$slotId)")
        return getOrCreateSlot(slotId, -1).registration
    }

    override fun getConfigForSubscription(slotId: Int, subscriptionId: Int): ImsConfigImplBase {
        AnyImsLog.i(TAG, "getConfigForSubscription(slotId=$slotId, subId=$subscriptionId)")
        return getOrCreateSlot(slotId, subscriptionId).config
    }

    override fun getConfig(slotId: Int): ImsConfigImplBase {
        AnyImsLog.i(TAG, "getConfig(slotId=$slotId)")
        return getOrCreateSlot(slotId, -1).config
    }

    override fun enableImsForSubscription(slotId: Int, subscriptionId: Int) {
        AnyImsLog.i(TAG, "enableImsForSubscription(slotId=$slotId, subId=$subscriptionId)")
        val ctx = getOrCreateSlot(slotId, subscriptionId)
        ctx.imsEnabledByFramework = true
        ctx.frameworkDisabledExplicitly = false
        VoWiFiSessionManager.onImsSlotReadyOrEnabled(applicationContext, ctx)
    }

    override fun enableIms(slotId: Int) {
        AnyImsLog.i(TAG, "enableIms(slotId=$slotId)")
        enableImsForSubscription(slotId, -1)
    }

    override fun disableImsForSubscription(slotId: Int, subscriptionId: Int) {
        AnyImsLog.i(TAG, "disableImsForSubscription(slotId=$slotId, subId=$subscriptionId)")
        val ctx = slots[slotId] ?: return
        if (ctx.serviceGeneration != serviceGeneration) return
        ctx.imsEnabledByFramework = false
        ctx.frameworkDisabledExplicitly = true
        VoWiFiSessionManager.onImsSlotDisabledByFramework(slotId, serviceGeneration, "IMS disabled by framework")
        ctx.mmTelFeature?.terminateAllActiveCalls(ImsReasonInfo.CODE_LOCAL_POWER_OFF, "IMS disabled by framework")
        ctx.mmTelFeature?.reportCapabilities(voice = false, sms = false)
        ctx.registration.reportDeregistered(ImsReasonInfo.CODE_LOCAL_POWER_OFF, "IMS disabled by framework")
    }

    override fun disableIms(slotId: Int) {
        AnyImsLog.i(TAG, "disableIms(slotId=$slotId)")
        disableImsForSubscription(slotId, -1)
    }

    override fun resetIms(slotId: Int) {
        AnyImsLog.i(TAG, "resetIms(slotId=$slotId)")
        val ctx = slots[slotId] ?: return
        if (ctx.serviceGeneration != serviceGeneration) return
        VoWiFiSessionManager.onImsSlotDisabledByFramework(slotId, serviceGeneration, "IMS reset")
        ctx.mmTelFeature?.terminateAllActiveCalls(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "IMS reset")
        ctx.mmTelFeature?.reportCapabilities(voice = false, sms = false)
        ctx.registration.reportDeregistered(ImsReasonInfo.CODE_LOCAL_IMS_SERVICE_DOWN, "IMS reset")
    }
}
