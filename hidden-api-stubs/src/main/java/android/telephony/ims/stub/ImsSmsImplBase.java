package android.telephony.ims.stub;

import java.util.concurrent.Executor;

public class ImsSmsImplBase {
    public static final int SEND_STATUS_OK = 1;
    public static final int SEND_STATUS_ERROR = 2;
    public static final int SEND_STATUS_ERROR_RETRY = 3;
    public static final int SEND_STATUS_ERROR_FALLBACK = 4;

    public static final int DELIVER_STATUS_OK = 1;
    public static final int DELIVER_STATUS_ERROR_GENERIC = 2;
    public static final int DELIVER_STATUS_ERROR_NO_MEMORY = 3;
    public static final int DELIVER_STATUS_ERROR_REQUEST_NOT_SUPPORTED = 4;

    public static final int STATUS_REPORT_STATUS_OK = 1;
    public static final int STATUS_REPORT_STATUS_ERROR = 2;

    public static final int RESULT_NO_NETWORK_ERROR = -1;

    public ImsSmsImplBase() {
        throw new RuntimeException("Stub!");
    }

    public ImsSmsImplBase(Executor executor) {
        throw new RuntimeException("Stub!");
    }

    public void sendSms(int token, int messageRef, String format, String smsc,
            boolean isRetry, byte[] pdu) {
        throw new RuntimeException("Stub!");
    }

    public void acknowledgeSms(int token, int messageRef, int result) {
        throw new RuntimeException("Stub!");
    }

    public void acknowledgeSms(int token, int messageRef, int result, byte[] pdu) {
        throw new RuntimeException("Stub!");
    }

    public void acknowledgeSmsReport(int token, int messageRef, int result) {
        throw new RuntimeException("Stub!");
    }

    public final void onSmsReceived(int token, String format, byte[] pdu) {
        throw new RuntimeException("Stub!");
    }

    public final void onSendSmsResultSuccess(int token, int messageRef) {
        throw new RuntimeException("Stub!");
    }

    public final void onSendSmsResultError(int token, int messageRef, int status,
            int reason, int networkErrorCode) {
        throw new RuntimeException("Stub!");
    }

    public final void onSmsStatusReportReceived(int token, String format, byte[] pdu) {
        throw new RuntimeException("Stub!");
    }

    public String getSmsFormat() {
        throw new RuntimeException("Stub!");
    }

    public void onReady() {
        throw new RuntimeException("Stub!");
    }

    public void onMemoryAvailable(int token) {
        throw new RuntimeException("Stub!");
    }
}
