# Preserve source file names and line numbers for diagnostics and crash logs
-keepattributes SourceFile,LineNumberTable

# Keep all manifest-declared Android components
-keep class io.github.anyims.ui.AnyImsApp { *; }
-keep class io.github.anyims.ui.MainActivity { *; }
-keep class io.github.anyims.ui.SlotDetailActivity { *; }
-keep class io.github.anyims.ui.SimProfilesActivity { *; }
-keep class io.github.anyims.engine.BootReceiver { *; }
-keep class io.github.anyims.engine.SimEventWakeReceiver { *; }
-keep class io.github.anyims.engine.VoWiFiAlarmReceiver { *; }
-keep class io.github.anyims.net.StandbyNetworkWakeReceiver { *; }
-keep class io.github.anyims.poc.PocControlReceiver { *; }

# Keep all UI Fragments, DialogFragments, BottomSheetDialogFragments, and Adapters
-keep class io.github.anyims.ui.** { *; }

# Keep generated ViewBinding classes
-keep class io.github.anyims.databinding.** { *; }

# Keep Android ImsService and all @SystemApi IMS subclasses & overridden callbacks intact.
# Public android.jar strips @SystemApi declarations from android.telephony.ims.*;
# keeping io.github.anyims.ims.** prevents R8 from stripping or renaming framework overrides.
-keep class io.github.anyims.ims.** { *; }

# Keep CellularSearchController TelephonyCallback subclasses and @SystemApi / framework listener methods
-keep class io.github.anyims.engine.CellularSearchController$* extends android.telephony.TelephonyCallback {
    *;
}
-keepclassmembers class io.github.anyims.engine.CellularSearchController$* {
    public void onOutgoingEmergencyCall(...);
    public void onCallStateChanged(int);
}

# Suppress R8 warnings for compileOnly @SystemApi stubs & reflection-invoked framework APIs
-dontwarn android.telephony.ims.**
-dontwarn android.telephony.TelephonyCallback**
-dontwarn android.telephony.NetworkService
-dontwarn android.telephony.NetworkService$**
-dontwarn android.telephony.NetworkServiceCallback
-dontwarn android.telephony.NetworkRegistrationInfo$Builder
-dontwarn android.telephony.data.QualifiedNetworksService
-dontwarn android.telephony.data.QualifiedNetworksService$**
-dontwarn android.telephony.CarrierConfigManager
-dontwarn android.content.pm.ApplicationInfo

# Keep enum values()/valueOf() used in config persistence and alarm scheduling
-keepclassmembers enum io.github.anyims.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
