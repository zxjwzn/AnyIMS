package android.telephony.ims.stub;

import android.net.Uri;
import android.telephony.ims.ImsReasonInfo;
import android.telephony.ims.ImsRegistrationAttributes;
import java.util.concurrent.Executor;

public class ImsRegistrationImplBase {
    public static final int REGISTRATION_TECH_NONE = -1;
    public static final int REGISTRATION_TECH_LTE = 0;
    public static final int REGISTRATION_TECH_IWLAN = 1;
    public static final int REGISTRATION_TECH_CROSS_SIM = 2;
    public static final int REGISTRATION_TECH_NR = 3;
    public static final int REGISTRATION_TECH_3G = 4;

    public ImsRegistrationImplBase() {
        throw new RuntimeException("Stub!");
    }

    public ImsRegistrationImplBase(Executor executor) {
        throw new RuntimeException("Stub!");
    }

    public final void onRegistered(int imsRadioTech) {
        throw new RuntimeException("Stub!");
    }

    public final void onRegistered(ImsRegistrationAttributes attributes) {
        throw new RuntimeException("Stub!");
    }

    public final void onRegistering(int imsRadioTech) {
        throw new RuntimeException("Stub!");
    }

    public final void onRegistering(ImsRegistrationAttributes attributes) {
        throw new RuntimeException("Stub!");
    }

    public final void onDeregistered(ImsReasonInfo info) {
        throw new RuntimeException("Stub!");
    }

    public final void onSubscriberAssociatedUriChanged(Uri[] uris) {
        throw new RuntimeException("Stub!");
    }

    public final void onTechnologyChangeFailed(int imsRadioTech, ImsReasonInfo info) {
        throw new RuntimeException("Stub!");
    }
}
