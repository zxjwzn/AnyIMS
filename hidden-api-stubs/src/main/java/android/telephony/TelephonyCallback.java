package android.telephony;

import android.telephony.emergency.EmergencyNumber;
import java.util.List;
import java.util.Map;

/**
 * Compile-only stub exposing @SystemApi TelephonyCallback.OutgoingEmergencyCallListener alongside
 * public TelephonyCallback listener interfaces needed by AnyIMS.
 * Never packaged into APK DEX (compileOnly dependency).
 */
public class TelephonyCallback {

    public TelephonyCallback() {
        throw new RuntimeException("Stub!");
    }

    public interface CallStateListener {
        void onCallStateChanged(int state);
    }

    public interface ServiceStateListener {
        void onServiceStateChanged(ServiceState serviceState);
    }

    public interface ActiveDataSubscriptionIdListener {
        void onActiveDataSubscriptionIdChanged(int subId);
    }

    public interface EmergencyNumberListListener {
        void onEmergencyNumberListChanged(
                Map<Integer, List<EmergencyNumber>> emergencyNumberList);
    }

    public interface DisplayInfoListener {
        void onDisplayInfoChanged(TelephonyDisplayInfo telephonyDisplayInfo);
    }

    public interface SignalStrengthsListener {
        void onSignalStrengthsChanged(SignalStrength signalStrength);
    }

    public interface OutgoingEmergencyCallListener {
        void onOutgoingEmergencyCall(EmergencyNumber placedEmergencyNumber, int subscriptionId);
    }
}
