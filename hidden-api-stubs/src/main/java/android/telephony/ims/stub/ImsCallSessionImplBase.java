package android.telephony.ims.stub;

import android.os.Message;
import android.telephony.ims.ImsCallProfile;
import android.telephony.ims.ImsCallSessionListener;
import android.telephony.ims.ImsStreamMediaProfile;

public class ImsCallSessionImplBase implements AutoCloseable {
    public static class State {
        public static final int INVALID = -1;
        public static final int IDLE = 0;
        public static final int INITIATED = 1;
        public static final int NEGOTIATING = 2;
        public static final int ESTABLISHING = 3;
        public static final int ESTABLISHED = 4;
        public static final int RENEGOTIATING = 5;
        public static final int REESTABLISHING = 6;
        public static final int TERMINATING = 7;
        public static final int TERMINATED = 8;
    }

    public ImsCallSessionImplBase() {
        throw new RuntimeException("Stub!");
    }

    public void setListener(ImsCallSessionListener listener) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void close() {
        throw new RuntimeException("Stub!");
    }

    public String getCallId() {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile getCallProfile() {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile getLocalCallProfile() {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile getRemoteCallProfile() {
        throw new RuntimeException("Stub!");
    }

    public String getProperty(String name) {
        throw new RuntimeException("Stub!");
    }

    public int getState() {
        throw new RuntimeException("Stub!");
    }

    public boolean isInCall() {
        throw new RuntimeException("Stub!");
    }

    public void start(String callee, ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void accept(int callType, ImsStreamMediaProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void reject(int reason) {
        throw new RuntimeException("Stub!");
    }

    public void terminate(int reason) {
        throw new RuntimeException("Stub!");
    }

    public void hold(ImsStreamMediaProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void resume(ImsStreamMediaProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public void setMute(boolean muted) {
        throw new RuntimeException("Stub!");
    }

    public void sendDtmf(char c, Message result) {
        throw new RuntimeException("Stub!");
    }

    public void startDtmf(char c) {
        throw new RuntimeException("Stub!");
    }

    public void stopDtmf() {
        throw new RuntimeException("Stub!");
    }

    public boolean isMultiparty() {
        throw new RuntimeException("Stub!");
    }
}
