package android.telephony.ims.stub;

import java.util.Set;

public final class ImsFeatureConfiguration {
    public static class Builder {
        public Builder() {
            throw new RuntimeException("Stub!");
        }

        public Builder addFeature(int slotId, int featureType) {
            throw new RuntimeException("Stub!");
        }

        public ImsFeatureConfiguration build() {
            throw new RuntimeException("Stub!");
        }
    }

    public Set<FeatureSlotPair> getServiceFeatures() {
        throw new RuntimeException("Stub!");
    }

    public static final class FeatureSlotPair {
        public final int slotId = 0;
        public final int featureType = 0;
    }
}
