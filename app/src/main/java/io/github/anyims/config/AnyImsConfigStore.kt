package io.github.anyims.config

import android.content.Context
import android.content.SharedPreferences

/**
 * Device-Encrypted (Direct Boot aware) persistent per-slot configuration store.
 */
object AnyImsConfigStore {

    private const val PREF_NAME = "anyims_slot_config"
    private const val KEY_AUTO_RESTORE_ON_BOOT = "global_auto_restore_on_boot"

    private val updateLock = Any()

    /**
     * Lightweight hook wired by `SimProfileManager` so every user or engine mutation to
     * `AnyImsConfigStore` is immediately mirrored into the active SIM card's remembered profile.
     * Invoked strictly outside [updateLock] and never blocks on background switch executors.
     */
    @Volatile
    internal var onSlotConfigSavedListener: ((Context, SlotConfig) -> Unit)? = null

    data class SlotConfig(
        val slotId: Int,
        val enabled: Boolean = false,
        val allowCrossSim: Boolean = true,
        val allowSameSimCellular: Boolean = false,
        val vpnBypassBindUnderlying: Boolean = true,
        val epdgHostOverride: String = "",
        val apn: String = "ims",
        val naiOverride: String = "",
        val smscOverride: String = "",
        val mockLoopbackMode: Boolean = false,
        val disableCellularSearch: Boolean = false
    )

    private fun prefs(context: Context): SharedPreferences {
        val deCtx = context.applicationContext.createDeviceProtectedStorageContext()
        return deCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun isAutoRestoreOnBoot(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AUTO_RESTORE_ON_BOOT, true)
    }

    fun setAutoRestoreOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_RESTORE_ON_BOOT, enabled)
            .apply()
    }

    fun load(context: Context, slotId: Int): SlotConfig {
        val p = prefs(context)
        val k = "s${slotId}_"
        return SlotConfig(
            slotId = slotId,
            enabled = p.getBoolean("${k}enabled", false),
            allowCrossSim = p.getBoolean("${k}allow_cross_sim", true),
            allowSameSimCellular = p.getBoolean("${k}allow_same_sim_cell", false),
            vpnBypassBindUnderlying = p.getBoolean("${k}vpn_bypass", true),
            epdgHostOverride = p.getString("${k}epdg_host", "") ?: "",
            apn = (p.getString("${k}apn", "ims") ?: "ims").ifBlank { "ims" },
            naiOverride = p.getString("${k}nai_override", "") ?: "",
            smscOverride = p.getString("${k}smsc_override", "") ?: "",
            mockLoopbackMode = p.getBoolean("${k}mock_loopback", false),
            disableCellularSearch = p.getBoolean("${k}disable_cellular_search", false)
        )
    }

    fun save(context: Context, config: SlotConfig) {
        saveInternal(context, config, notifyProfileSync = true)
    }

    internal fun saveWithoutProfileSync(context: Context, config: SlotConfig) {
        saveInternal(context, config, notifyProfileSync = false)
    }

    fun update(context: Context, slotId: Int, transform: (SlotConfig) -> SlotConfig): SlotConfig {
        return updateInternal(context, slotId, notifyProfileSync = true, transform = transform)
    }

    internal fun updateWithoutProfileSync(
        context: Context,
        slotId: Int,
        transform: (SlotConfig) -> SlotConfig
    ): SlotConfig {
        return updateInternal(context, slotId, notifyProfileSync = false, transform = transform)
    }

    private fun saveInternal(context: Context, config: SlotConfig, notifyProfileSync: Boolean) {
        val normalized = normalize(config)
        synchronized(updateLock) {
            writeLocked(context, normalized)
        }
        if (notifyProfileSync) {
            dispatchSavedListener(context, normalized)
        }
    }

    private fun updateInternal(
        context: Context,
        slotId: Int,
        notifyProfileSync: Boolean,
        transform: (SlotConfig) -> SlotConfig
    ): SlotConfig {
        val normalized = synchronized(updateLock) {
            val next = normalize(transform(load(context, slotId)))
            writeLocked(context, next)
            next
        }
        if (notifyProfileSync) {
            dispatchSavedListener(context, normalized)
        }
        return normalized
    }

    private fun normalize(config: SlotConfig): SlotConfig = config.copy(
        epdgHostOverride = config.epdgHostOverride.trim(),
        apn = config.apn.trim().ifBlank { "ims" },
        naiOverride = config.naiOverride.trim(),
        smscOverride = config.smscOverride.trim()
    )

    private fun writeLocked(context: Context, config: SlotConfig) {
        val k = "s${config.slotId}_"
        prefs(context).edit()
            .putBoolean("${k}enabled", config.enabled)
            .putBoolean("${k}allow_cross_sim", config.allowCrossSim)
            .putBoolean("${k}allow_same_sim_cell", config.allowSameSimCellular)
            .putBoolean("${k}vpn_bypass", config.vpnBypassBindUnderlying)
            .putString("${k}epdg_host", config.epdgHostOverride)
            .putString("${k}apn", config.apn)
            .putString("${k}nai_override", config.naiOverride)
            .putString("${k}smsc_override", config.smscOverride)
            .putBoolean("${k}mock_loopback", config.mockLoopbackMode)
            .putBoolean("${k}disable_cellular_search", config.disableCellularSearch)
            .apply()
    }

    private fun dispatchSavedListener(context: Context, config: SlotConfig) {
        val listener = onSlotConfigSavedListener ?: return
        try {
            listener(context.applicationContext, config)
        } catch (_: Throwable) {
        }
    }
}
