package android.telephony.ims.stub;

import android.os.PersistableBundle;
import java.util.concurrent.Executor;

public class ImsConfigImplBase {
    public static final int CONFIG_RESULT_UNKNOWN = -1;
    public static final int CONFIG_RESULT_SUCCESS = 0;
    public static final int CONFIG_RESULT_FAILED = 1;

    public ImsConfigImplBase() {
        throw new RuntimeException("Stub!");
    }

    public ImsConfigImplBase(Executor executor) {
        throw new RuntimeException("Stub!");
    }

    public int setConfig(int item, int value) {
        throw new RuntimeException("Stub!");
    }

    public int setConfig(int item, String value) {
        throw new RuntimeException("Stub!");
    }

    public int getConfigInt(int item) {
        throw new RuntimeException("Stub!");
    }

    public String getConfigString(int item) {
        throw new RuntimeException("Stub!");
    }

    public void updateImsCarrierConfigs(PersistableBundle bundle) {
        throw new RuntimeException("Stub!");
    }
}
