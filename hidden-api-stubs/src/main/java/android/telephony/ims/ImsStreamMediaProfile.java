package android.telephony.ims;

import android.os.Parcel;
import android.os.Parcelable;

public final class ImsStreamMediaProfile implements Parcelable {
    public static final int AUDIO_QUALITY_NONE = 0;
    public static final int AUDIO_QUALITY_AMR = 1;
    public static final int AUDIO_QUALITY_AMR_WB = 2;
    public static final int AUDIO_QUALITY_G711U = 11;
    public static final int AUDIO_QUALITY_G711A = 13;

    public static final int DIRECTION_INVALID = -1;
    public static final int DIRECTION_INACTIVE = 0;
    public static final int DIRECTION_RECEIVE = 1;
    public static final int DIRECTION_SEND = 2;
    public static final int DIRECTION_SEND_RECEIVE = 3;

    public static final int VIDEO_QUALITY_NONE = 0;
    public static final int RTT_MODE_DISABLED = 0;

    public static final Creator<ImsStreamMediaProfile> CREATOR = null;

    public ImsStreamMediaProfile() {
        throw new RuntimeException("Stub!");
    }

    public ImsStreamMediaProfile(int audioQuality, int audioDirection,
            int videoQuality, int videoDirection) {
        throw new RuntimeException("Stub!");
    }

    public ImsStreamMediaProfile(int audioQuality, int audioDirection,
            int videoQuality, int videoDirection, int rttMode) {
        throw new RuntimeException("Stub!");
    }

    public int getAudioQuality() {
        throw new RuntimeException("Stub!");
    }

    public int getAudioDirection() {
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
