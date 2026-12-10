package android.telephony;

import android.os.Parcel;
import android.os.Parcelable;
import java.util.List;

/**
 * Compile-only stub mirroring public android.telephony.NetworkRegistrationInfo alongside
 * @SystemApi registration state constants and Builder required by NetworkService implementations.
 * Never packaged into APK DEX (compileOnly dependency).
 */
public final class NetworkRegistrationInfo implements Parcelable {
    public static final int DOMAIN_UNKNOWN = 0;
    public static final int DOMAIN_CS = 1;
    public static final int DOMAIN_PS = 2;
    public static final int DOMAIN_CS_PS = 3;

    public static final int NR_STATE_NONE = 0;
    public static final int NR_STATE_RESTRICTED = 1;
    public static final int NR_STATE_NOT_RESTRICTED = 2;
    public static final int NR_STATE_CONNECTED = 3;

    public static final int SERVICE_TYPE_UNKNOWN = 0;
    public static final int SERVICE_TYPE_VOICE = 1;
    public static final int SERVICE_TYPE_DATA = 2;
    public static final int SERVICE_TYPE_SMS = 3;
    public static final int SERVICE_TYPE_VIDEO = 4;
    public static final int SERVICE_TYPE_EMERGENCY = 5;
    public static final int SERVICE_TYPE_MMS = 6;

    public static final int REGISTRATION_STATE_NOT_REGISTERED_OR_SEARCHING = 0;
    public static final int REGISTRATION_STATE_HOME = 1;
    public static final int REGISTRATION_STATE_NOT_REGISTERED_SEARCHING = 2;
    public static final int REGISTRATION_STATE_DENIED = 3;
    public static final int REGISTRATION_STATE_UNKNOWN = 4;
    public static final int REGISTRATION_STATE_ROAMING = 5;
    public static final int REGISTRATION_STATE_EMERGENCY = 6;

    public static final Creator<NetworkRegistrationInfo> CREATOR = null;

    NetworkRegistrationInfo() {
        throw new RuntimeException("Stub!");
    }

    public int getAccessNetworkTechnology() {
        throw new RuntimeException("Stub!");
    }

    public List<Integer> getAvailableServices() {
        throw new RuntimeException("Stub!");
    }

    public CellIdentity getCellIdentity() {
        throw new RuntimeException("Stub!");
    }

    public int getDomain() {
        throw new RuntimeException("Stub!");
    }

    public String getRegisteredPlmn() {
        throw new RuntimeException("Stub!");
    }

    public int getRejectCause() {
        throw new RuntimeException("Stub!");
    }

    public int getTransportType() {
        throw new RuntimeException("Stub!");
    }

    public boolean isNetworkRegistered() {
        throw new RuntimeException("Stub!");
    }

    public boolean isNetworkRoaming() {
        throw new RuntimeException("Stub!");
    }

    public boolean isNetworkSearching() {
        throw new RuntimeException("Stub!");
    }

    public boolean isNonTerrestrialNetwork() {
        throw new RuntimeException("Stub!");
    }

    public boolean isRegistered() {
        throw new RuntimeException("Stub!");
    }

    public boolean isRoaming() {
        throw new RuntimeException("Stub!");
    }

    public boolean isSearching() {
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

    public static final class Builder {
        public Builder() {
            throw new RuntimeException("Stub!");
        }

        public Builder setDomain(int domain) {
            throw new RuntimeException("Stub!");
        }

        public Builder setTransportType(int transportType) {
            throw new RuntimeException("Stub!");
        }

        public Builder setRegistrationState(int registrationState) {
            throw new RuntimeException("Stub!");
        }

        public Builder setAccessNetworkTechnology(int accessNetworkTechnology) {
            throw new RuntimeException("Stub!");
        }

        public Builder setRejectCause(int rejectCause) {
            throw new RuntimeException("Stub!");
        }

        public Builder setEmergencyOnly(boolean emergencyOnly) {
            throw new RuntimeException("Stub!");
        }

        public Builder setAvailableServices(List<Integer> availableServices) {
            throw new RuntimeException("Stub!");
        }

        public Builder setCellIdentity(CellIdentity cellIdentity) {
            throw new RuntimeException("Stub!");
        }

        public Builder setRegisteredPlmn(String rplmn) {
            throw new RuntimeException("Stub!");
        }

        public Builder setIsNonTerrestrialNetwork(boolean isNonTerrestrialNetwork) {
            throw new RuntimeException("Stub!");
        }

        public NetworkRegistrationInfo build() {
            throw new RuntimeException("Stub!");
        }
    }
}
