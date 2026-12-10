package android.telephony.ims.feature;

import android.os.Bundle;
import android.os.Message;
import android.telephony.ims.ImsCallProfile;
import android.telephony.ims.ImsCallSessionListener;
import android.telephony.ims.ImsReasonInfo;
import android.telephony.ims.stub.ImsCallSessionImplBase;
import android.telephony.ims.stub.ImsSmsImplBase;
import java.util.concurrent.Executor;

public class MmTelFeature extends ImsFeature {
    public static final int PROCESS_CALL_IMS = 0;
    public static final int PROCESS_CALL_CSFB = 1;

    public static final int AUDIO_HANDLER_ANDROID = 0;
    public static final int AUDIO_HANDLER_BASEBAND = 1;

    public static final String EXTRA_IS_UNKNOWN_CALL =
            "android.telephony.ims.feature.extra.IS_UNKNOWN_CALL";
    public static final String EXTRA_IS_USSD =
            "android.telephony.ims.feature.extra.IS_USSD";

    public static class MmTelCapabilities extends Capabilities {
        public static final int CAPABILITY_TYPE_NONE = 0;
        public static final int CAPABILITY_TYPE_VOICE = 1 << 0;
        public static final int CAPABILITY_TYPE_VIDEO = 1 << 1;
        public static final int CAPABILITY_TYPE_UT = 1 << 2;
        public static final int CAPABILITY_TYPE_SMS = 1 << 3;
        public static final int CAPABILITY_TYPE_CALL_COMPOSER = 1 << 4;

        public MmTelCapabilities() {
            throw new RuntimeException("Stub!");
        }

        public MmTelCapabilities(int capabilities) {
            throw new RuntimeException("Stub!");
        }

        public MmTelCapabilities(Capabilities c) {
            throw new RuntimeException("Stub!");
        }
    }

    public MmTelFeature() {
        throw new RuntimeException("Stub!");
    }

    public MmTelFeature(Executor executor) {
        throw new RuntimeException("Stub!");
    }

    public final void notifyCapabilitiesStatusChanged(MmTelCapabilities c) {
        throw new RuntimeException("Stub!");
    }

    public final void notifyIncomingCall(ImsCallSessionImplBase c, Bundle extras) {
        throw new RuntimeException("Stub!");
    }

    public final ImsCallSessionListener notifyIncomingCall(
            ImsCallSessionImplBase c, String callId, Bundle extras) {
        throw new RuntimeException("Stub!");
    }

    public final void notifyRejectedCall(ImsCallProfile callProfile, ImsReasonInfo reason) {
        throw new RuntimeException("Stub!");
    }

    public final void setCallAudioHandler(int imsAudioHandler) {
        throw new RuntimeException("Stub!");
    }

    public boolean queryCapabilityConfiguration(int capability, int radioTech) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void changeEnabledCapabilities(
            CapabilityChangeRequest request, CapabilityCallbackProxy c) {
        throw new RuntimeException("Stub!");
    }

    public ImsCallProfile createCallProfile(int callSessionType, int callType) {
        throw new RuntimeException("Stub!");
    }

    public ImsCallSessionImplBase createCallSession(ImsCallProfile profile) {
        throw new RuntimeException("Stub!");
    }

    public int shouldProcessCall(String[] numbers) {
        throw new RuntimeException("Stub!");
    }

    public ImsSmsImplBase getSmsImplementation() {
        throw new RuntimeException("Stub!");
    }

    public void setUiTtyMode(int mode, Message onCompleteMessage) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void onFeatureRemoved() {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void onFeatureReady() {
        throw new RuntimeException("Stub!");
    }
}
