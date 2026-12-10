package android.telephony.ims;

import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;

public final class ImsCallProfile implements Parcelable {
    public static final int SERVICE_TYPE_NONE = 0;
    public static final int SERVICE_TYPE_NORMAL = 1;
    public static final int SERVICE_TYPE_EMERGENCY = 2;

    public static final int CALL_TYPE_VOICE_N_VIDEO = 1;
    public static final int CALL_TYPE_VOICE = 2;
    public static final int CALL_TYPE_VIDEO_N_VOICE = 3;

    public static final int OIR_DEFAULT = 0;
    public static final int OIR_PRESENTATION_RESTRICTED = 1;
    public static final int OIR_PRESENTATION_NOT_RESTRICTED = 2;
    public static final int OIR_PRESENTATION_UNKNOWN = 3;
    public static final int OIR_PRESENTATION_PAYPHONE = 4;
    public static final int OIR_PRESENTATION_UNAVAILABLE = 5;

    public static final String EXTRA_OI = "oi";
    public static final String EXTRA_CNA = "cna";
    public static final String EXTRA_OIR = "oir";
    public static final String EXTRA_CNAP = "cnap";
    public static final String EXTRA_CALL_RAT_TYPE = "CallRadioTech";
    public static final String EXTRA_CALL_NETWORK_TYPE = "android.telephony.ims.extra.CALL_NETWORK_TYPE";
    public static final String EXTRA_IS_CROSS_SIM_CALL = "android.telephony.ims.extra.IS_CROSS_SIM_CALL";
    public static final String EXTRA_EMERGENCY_CALL = "e_call";

    public static final Creator<ImsCallProfile> CREATOR = null;

    public ImsCallProfile() {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile(int serviceType, int callType) {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile(int serviceType, int callType, Bundle callExtras,
            ImsStreamMediaProfile mediaProfile) {
        throw new RuntimeException("Stub!");
    }

    public int getServiceType() {
        throw new RuntimeException("Stub!");
    }

    public int getCallType() {
        throw new RuntimeException("Stub!");
    }

    public Bundle getCallExtras() {
        throw new RuntimeException("Stub!");
    }

    public ImsStreamMediaProfile getMediaProfile() {
        throw new RuntimeException("Stub!");
    }

    public void setCallExtra(String name, String value) {
        throw new RuntimeException("Stub!");
    }

    public void setCallExtraBoolean(String name, boolean value) {
        throw new RuntimeException("Stub!");
    }

    public void setCallExtraInt(String name, int value) {
        throw new RuntimeException("Stub!");
    }

    public String getCallExtra(String name) {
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
