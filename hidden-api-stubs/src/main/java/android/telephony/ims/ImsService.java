package android.telephony.ims;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.telephony.ims.feature.ImsFeature;
import android.telephony.ims.feature.MmTelFeature;
import android.telephony.ims.stub.ImsConfigImplBase;
import android.telephony.ims.stub.ImsFeatureConfiguration;
import android.telephony.ims.stub.ImsRegistrationImplBase;
import java.util.concurrent.Executor;

public class ImsService extends Service {
    public static final String SERVICE_INTERFACE = "android.telephony.ims.ImsService";
    public static final long CAPABILITY_EMERGENCY_OVER_MMTEL = 1L << 0;
    public static final long CAPABILITY_SIP_DELEGATE_CREATION = 1L << 1;
    public static final long CAPABILITY_TERMINAL_BASED_CALL_WAITING = 1L << 2;
    public static final long CAPABILITY_SUPPORTS_SIMULTANEOUS_CALLING = 1L << 3;

    public ImsService() {
        throw new RuntimeException("Stub!");
    }

    @Override
    public IBinder onBind(Intent intent) {
        throw new RuntimeException("Stub!");
    }

    public Executor getExecutor() {
        throw new RuntimeException("Stub!");
    }

    public long getImsServiceCapabilities() {
        throw new RuntimeException("Stub!");
    }

    public ImsFeatureConfiguration querySupportedImsFeatures() {
        throw new RuntimeException("Stub!");
    }

    public final void onUpdateSupportedImsFeatures(ImsFeatureConfiguration c) {
        throw new RuntimeException("Stub!");
    }

    public void readyForFeatureCreation() {
        throw new RuntimeException("Stub!");
    }

    public void enableIms(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public void enableImsForSubscription(int slotId, int subscriptionId) {
        throw new RuntimeException("Stub!");
    }

    public void disableIms(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public void disableImsForSubscription(int slotId, int subscriptionId) {
        throw new RuntimeException("Stub!");
    }

    public void resetIms(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public MmTelFeature createMmTelFeature(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public MmTelFeature createMmTelFeatureForSubscription(int slotId, int subscriptionId) {
        throw new RuntimeException("Stub!");
    }

    public MmTelFeature createEmergencyOnlyMmTelFeature(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public ImsConfigImplBase getConfig(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public ImsConfigImplBase getConfigForSubscription(int slotId, int subscriptionId) {
        throw new RuntimeException("Stub!");
    }

    public ImsRegistrationImplBase getRegistration(int slotId) {
        throw new RuntimeException("Stub!");
    }

    public ImsRegistrationImplBase getRegistrationForSubscription(int slotId, int subscriptionId) {
        throw new RuntimeException("Stub!");
    }

    public ImsFeature getImsFeature(int slotId, int featureType) {
        throw new RuntimeException("Stub!");
    }
}
