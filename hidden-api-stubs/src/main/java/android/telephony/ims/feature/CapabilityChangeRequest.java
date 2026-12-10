package android.telephony.ims.feature;

import android.content.Context;
import android.os.Parcel;
import android.os.Parcelable;
import java.util.List;

public class CapabilityChangeRequest implements Parcelable {
    public static final Creator<CapabilityChangeRequest> CREATOR = null;

    public static class CapabilityPair {
        public CapabilityPair(int capability, int radioTech) {
            throw new RuntimeException("Stub!");
        }

        public int getCapability() {
            throw new RuntimeException("Stub!");
        }

        public int getRadioTech() {
            throw new RuntimeException("Stub!");
        }
    }

    public CapabilityChangeRequest() {
        throw new RuntimeException("Stub!");
    }

    public List<CapabilityPair> getCapabilitiesToEnable() {
        throw new RuntimeException("Stub!");
    }

    public List<CapabilityPair> getCapabilitiesToDisable() {
        throw new RuntimeException("Stub!");
    }

    @Override
    public int describeContents() {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        throw new RuntimeException("Stub!");
    }
}
