package android.telephony.ims;

import android.os.Parcel;
import android.os.Parcelable;
import java.util.Set;

public final class ImsRegistrationAttributes implements Parcelable {
    public static final int ATTR_EPDG_OVER_CELL_INTERNET = 1 << 0;
    public static final int ATTR_REGISTRATION_TYPE_EMERGENCY = 1 << 1;

    public static final Creator<ImsRegistrationAttributes> CREATOR = null;

    public static final class Builder {
        public Builder(int registrationTech) {
            throw new RuntimeException("Stub!");
        }

        public Builder setFeatureTags(Set<String> tags) {
            throw new RuntimeException("Stub!");
        }

        public ImsRegistrationAttributes build() {
            throw new RuntimeException("Stub!");
        }
    }

    public int getRegistrationTechnology() {
        throw new RuntimeException("Stub!");
    }

    public int getTransportType() {
        throw new RuntimeException("Stub!");
    }

    public int getAttributeFlags() {
        throw new RuntimeException("Stub!");
    }

    public Set<String> getFeatureTags() {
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
