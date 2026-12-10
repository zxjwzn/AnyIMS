package android.telephony.ims.feature;

import android.content.Context;

public abstract class ImsFeature {
    public static final int FEATURE_INVALID = -1;
    public static final int FEATURE_EMERGENCY_MMTEL = 0;
    public static final int FEATURE_MMTEL = 1;
    public static final int FEATURE_RCS = 2;

    public static final int STATE_UNAVAILABLE = 0;
    public static final int STATE_INITIALIZING = 1;
    public static final int STATE_READY = 2;

    public static final int CAPABILITY_ERROR_GENERIC = -1;
    public static final int CAPABILITY_SUCCESS = 0;

    public static class Capabilities {
        public Capabilities() {
            throw new RuntimeException("Stub!");
        }

        public Capabilities(int capabilities) {
            throw new RuntimeException("Stub!");
        }

        public void addCapabilities(int capabilities) {
            throw new RuntimeException("Stub!");
        }

        public void removeCapabilities(int capabilities) {
            throw new RuntimeException("Stub!");
        }

        public boolean isCapable(int capabilities) {
            throw new RuntimeException("Stub!");
        }

        public int getMask() {
            throw new RuntimeException("Stub!");
        }
    }

    public static class CapabilityCallbackProxy {
        public void onChangeCapabilityConfigurationError(int capability, int radioTech, int reason) {
            throw new RuntimeException("Stub!");
        }
    }

    public ImsFeature() {
        throw new RuntimeException("Stub!");
    }

    public final int getSlotIndex() {
        throw new RuntimeException("Stub!");
    }

    public int getFeatureState() {
        throw new RuntimeException("Stub!");
    }

    public final void setFeatureState(int state) {
        throw new RuntimeException("Stub!");
    }

    public void initialize(Context context, int slotId) {
        throw new RuntimeException("Stub!");
    }

    public abstract void changeEnabledCapabilities(
            CapabilityChangeRequest request, CapabilityCallbackProxy c);

    public abstract void onFeatureRemoved();

    public abstract void onFeatureReady();
}
