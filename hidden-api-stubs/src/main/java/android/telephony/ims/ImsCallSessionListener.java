package android.telephony.ims;

public class ImsCallSessionListener {
    public void callSessionInitiating(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionInitiatingFailed(ImsReasonInfo reasonInfo) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionProgressing(ImsStreamMediaProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionInitiated(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionInitiatedFailed(ImsReasonInfo reasonInfo) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionTerminated(ImsReasonInfo reasonInfo) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionHeld(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionHoldFailed(ImsReasonInfo reasonInfo) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionResumed(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionResumeFailed(ImsReasonInfo reasonInfo) {
        throw new RuntimeException("Stub!");
    }

    public void callSessionUpdated(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }
}
