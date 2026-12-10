package android.telephony;

/**
 * Compile-only stub for @SystemApi android.telephony.NetworkServiceCallback.
 * Never packaged into APK DEX (compileOnly dependency).
 */
public class NetworkServiceCallback {
    public static final int RESULT_SUCCESS = 0;
    public static final int RESULT_ERROR_UNSUPPORTED = 1;
    public static final int RESULT_ERROR_INVALID_ARG = 2;
    public static final int RESULT_ERROR_BUSY = 3;
    public static final int RESULT_ERROR_ILLEGAL_STATE = 4;
    public static final int RESULT_ERROR_FAILED = 5;

    public void onRequestNetworkRegistrationInfoComplete(
            int result, NetworkRegistrationInfo state) {
        throw new RuntimeException("Stub!");
    }
}
