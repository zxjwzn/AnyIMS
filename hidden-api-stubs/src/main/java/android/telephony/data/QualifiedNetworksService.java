package android.telephony.data;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import java.util.List;

/**
 * Compile-only stub for @SystemApi android.telephony.data.QualifiedNetworksService.
 * Never packaged into APK DEX (compileOnly dependency).
 */
public abstract class QualifiedNetworksService extends Service {
    public static final String QUALIFIED_NETWORKS_SERVICE_INTERFACE =
            "android.telephony.data.QualifiedNetworksService";

    public QualifiedNetworksService() {
        throw new RuntimeException("Stub!");
    }

    public abstract class NetworkAvailabilityProvider implements AutoCloseable {
        public NetworkAvailabilityProvider(int slotIndex) {
            throw new RuntimeException("Stub!");
        }

        public final int getSlotIndex() {
            throw new RuntimeException("Stub!");
        }

        public final void updateQualifiedNetworkTypes(
                int apnTypes, List<Integer> qualifiedNetworkTypes) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public abstract void close();
    }

    public abstract NetworkAvailabilityProvider onCreateNetworkAvailabilityProvider(int slotIndex);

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
