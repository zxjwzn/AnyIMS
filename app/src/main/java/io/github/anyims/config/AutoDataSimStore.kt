package io.github.anyims.config

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Device-Encrypted (Direct Boot aware) persistent store for priority-based automatic mobile-data
 * SIM switching ([AutoDataSimConfig]) and the last observed active card-key baseline used to
 * detect SIM/eSIM changes across process restarts and offline swaps.
 */
object AutoDataSimStore {
    private const val PREF_NAME = "anyims_auto_data_sim"
    private const val KEY_CONFIG_JSON = "auto_data_sim_config_json"
    private const val KEY_LAST_ACTIVE_CARD_KEYS_JSON = "last_observed_active_card_keys_json"

    private val lock = Any()

    private fun prefs(context: Context): SharedPreferences {
        val deCtx = context.applicationContext.createDeviceProtectedStorageContext()
        return deCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun loadConfig(context: Context): AutoDataSimConfig = synchronized(lock) {
        val raw = prefs(context).getString(KEY_CONFIG_JSON, null)
        AutoDataSimCodec.decodeConfig(raw)
    }

    fun saveConfig(context: Context, config: AutoDataSimConfig): AutoDataSimConfig = synchronized(lock) {
        val norm = config.normalized()
        prefs(context).edit {
            putString(KEY_CONFIG_JSON, AutoDataSimCodec.encodeConfig(norm))
        }
        norm
    }

    fun updateConfig(
        context: Context,
        transform: (AutoDataSimConfig) -> AutoDataSimConfig
    ): AutoDataSimConfig = synchronized(lock) {
        val current = AutoDataSimCodec.decodeConfig(prefs(context).getString(KEY_CONFIG_JSON, null))
        val updated = transform(current).normalized()
        if (updated != current) {
            prefs(context).edit {
                putString(KEY_CONFIG_JSON, AutoDataSimCodec.encodeConfig(updated))
            }
        }
        updated
    }

    /**
     * Removes [cardKey] from the saved priority list if present. Returns `true` when modified.
     */
    fun removeCardKeyFromPriority(context: Context, cardKey: String): Boolean = synchronized(lock) {
        val key = cardKey.trim()
        if (key.isEmpty()) return@synchronized false
        val current = AutoDataSimCodec.decodeConfig(prefs(context).getString(KEY_CONFIG_JSON, null))
        if (key !in current.priorityCardKeys) return@synchronized false
        val updated = current.copy(priorityCardKeys = current.priorityCardKeys.filterNot { it == key })
        prefs(context).edit {
            putString(KEY_CONFIG_JSON, AutoDataSimCodec.encodeConfig(updated))
        }
        true
    }

    /**
     * Returns the last settled active card-key set, or `null` if no baseline has been recorded yet.
     */
    fun getLastObservedActiveCardKeys(context: Context): Set<String>? = synchronized(lock) {
        val raw = prefs(context).getString(KEY_LAST_ACTIVE_CARD_KEYS_JSON, null)
        AutoDataSimCodec.decodeCardKeySet(raw)
    }

    fun setLastObservedActiveCardKeys(context: Context, keys: Set<String>) {
        synchronized(lock) {
            prefs(context).edit {
                putString(KEY_LAST_ACTIVE_CARD_KEYS_JSON, AutoDataSimCodec.encodeCardKeySet(keys))
            }
        }
    }

    fun clearLastObservedActiveCardKeys(context: Context) {
        synchronized(lock) {
            prefs(context).edit {
                remove(KEY_LAST_ACTIVE_CARD_KEYS_JSON)
            }
        }
    }
}
