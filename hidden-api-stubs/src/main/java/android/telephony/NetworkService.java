package android.telephony;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Compile-only stub for @SystemApi android.telephony.NetworkService.
 * Never packaged into APK DEX (compileOnly dependency).
 */
public abstract class NetworkService extends Service {
    public static final String SERVICE_INTERFACE = "android.telephony.NetworkService";

    public NetworkService() {
        throw new RuntimeException("Stub!");
    }

    public abstract class NetworkServiceProvider implements AutoCloseable {
        public NetworkServiceProvider(int slotIndex) {
            throw new RuntimeException("Stub!");
        }

        public final int getSlotIndex() {
            throw new RuntimeException("Stub!");
        }

        public void requestNetworkRegistrationInfo(int domain, NetworkServiceCallback callback) {
            throw new RuntimeException("Stub!");
        }

        public final void notifyNetworkRegistrationInfoChanged() {
            throw new RuntimeException("Stub!");
        }

        @Override
        public abstract void close();
    }

    public abstract NetworkServiceProvider onCreateNetworkServiceProvider(int slotIndex);

    @Override
    public IBinder onBind(Intent intent) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        throw new RuntimeException("Stub!");
    }

    @Override
    public void onDestroy() {
        throw new RuntimeException("Stub!");
    }
}
