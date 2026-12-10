package io.github.anyims.ui

import android.app.Application
import com.google.android.material.color.DynamicColors
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.util.AnyImsLog

/**
 * Direct-Boot-aware Application entry point for AnyIMS.
 * Applies Material You dynamic color theming when available and ensures
 * core logging/session infrastructure is initialized early.
 */
class AnyImsApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        AnyImsLog.init(this)
        VoWiFiSessionManager.ensureInitialized(this)
    }
}
