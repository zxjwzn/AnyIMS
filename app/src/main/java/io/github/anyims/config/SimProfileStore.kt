package io.github.anyims.config

import android.content.Context
import android.content.SharedPreferences

/**
 * Device-Encrypted (Direct Boot aware) persistent store for per-SIM/eSIM card profiles,
 * per-slot bound card keys, dismissed historical card tombstones, and the global auto-switch flag.
 */
object SimProfileStore {
    private const val PREF_NAME = "anyims_sim_profiles"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_AUTO_SWITCH = "auto_switch_by_sim_profile"
    private const val KEY_BOUND_CARD_PREFIX = "bound_card_slot_"
    private const val KEY_DISMISSED_CARD_KEYS = "dismissed_card_keys"

    private val lock = Any()

    private fun prefs(context: Context): SharedPreferences {
        val deCtx = context.applicationContext.createDeviceProtectedStorageContext()
        return deCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun isAutoSwitchEnabled(context: Context): Boolean = synchronized(lock) {
        prefs(context).getBoolean(KEY_AUTO_SWITCH, true)
    }

    fun setAutoSwitchEnabled(context: Context, enabled: Boolean) {
        synchronized(lock) {
            prefs(context).edit()
                .putBoolean(KEY_AUTO_SWITCH, enabled)
                .apply()
        }
    }

    fun getBoundCardKey(context: Context, slotId: Int): String? = synchronized(lock) {
        prefs(context).getString("$KEY_BOUND_CARD_PREFIX$slotId", null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun getAllBoundCardKeys(context: Context): Map<Int, String> = synchronized(lock) {
        loadBoundCardKeysLocked(context)
    }

    fun setBoundCardKey(context: Context, slotId: Int, cardKey: String?) {
        synchronized(lock) {
            val editor = prefs(context).edit()
            val normalized = cardKey?.trim().orEmpty()
            if (normalized.isEmpty()) {
                editor.remove("$KEY_BOUND_CARD_PREFIX$slotId")
            } else {
                editor.putString("$KEY_BOUND_CARD_PREFIX$slotId", normalized)
            }
            editor.apply()
        }
    }

    fun getAllProfiles(context: Context): List<SimCardProfile> = synchronized(lock) {
        loadProfilesMapLocked(context).values.toList()
    }

    fun getProfile(context: Context, cardKey: String): SimCardProfile? = synchronized(lock) {
        val key = cardKey.trim()
        if (key.isEmpty()) return@synchronized null
        loadProfilesMapLocked(context)[key]
    }

    fun saveProfile(context: Context, profile: SimCardProfile) {
        val normalized = profile.normalized()
        if (normalized.cardKey.isEmpty()) return
        synchronized(lock) {
            val map = loadProfilesMapLocked(context)
            map[normalized.cardKey] = normalized
            val dismissed = loadDismissedLocked(context)
            val editor = prefs(context).edit()
                .putString(KEY_PROFILES_JSON, SimProfileCodec.encodeProfiles(map.values))
            if (dismissed.remove(normalized.cardKey)) {
                editor.putStringSet(KEY_DISMISSED_CARD_KEYS, HashSet(dismissed))
            }
            editor.apply()
        }
    }

    fun saveAllProfiles(context: Context, profiles: List<SimCardProfile>) {
        synchronized(lock) {
            val map = LinkedHashMap<String, SimCardProfile>(profiles.size)
            for (p in profiles) {
                val norm = p.normalized()
                if (norm.cardKey.isNotEmpty()) {
                    map[norm.cardKey] = norm
                }
            }
            prefs(context).edit()
                .putString(KEY_PROFILES_JSON, SimProfileCodec.encodeProfiles(map.values))
                .apply()
        }
    }

    fun deleteProfile(
        context: Context,
        cardKey: String,
        markDismissed: Boolean = true
    ): Boolean = synchronized(lock) {
        val key = cardKey.trim()
        if (key.isEmpty()) return@synchronized false
        val map = loadProfilesMapLocked(context)
        val removed = map.remove(key) != null
        if (!removed) return@synchronized false

        val editor = prefs(context).edit()
            .putString(KEY_PROFILES_JSON, SimProfileCodec.encodeProfiles(map.values))
        if (markDismissed) {
            val dismissed = loadDismissedLocked(context)
            dismissed.add(key)
            editor.putStringSet(KEY_DISMISSED_CARD_KEYS, HashSet(dismissed))
        }
        // Also clear any stale bound reference pointing at the deleted inactive card
        val all = prefs(context).all
        for ((k, v) in all) {
            if (k.startsWith(KEY_BOUND_CARD_PREFIX) && (v as? String)?.trim() == key) {
                editor.remove(k)
            }
        }
        editor.apply()
        true
    }

    fun getDismissedCardKeys(context: Context): Set<String> = synchronized(lock) {
        loadDismissedLocked(context).toSet()
    }

    fun clearDismissedCardKey(context: Context, cardKey: String) {
        val key = cardKey.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val dismissed = loadDismissedLocked(context)
            if (dismissed.remove(key)) {
                prefs(context).edit()
                    .putStringSet(KEY_DISMISSED_CARD_KEYS, HashSet(dismissed))
                    .apply()
            }
        }
    }

    internal data class StoreState(
        val profiles: Map<String, SimCardProfile>,
        val boundCardKeys: Map<Int, String>,
        val dismissedCardKeys: Set<String>,
        val autoSwitchEnabled: Boolean
    )

    internal data class StoreMutation(
        val profiles: Map<String, SimCardProfile>? = null,
        val boundSlotUpdates: Map<Int, String?> = emptyMap(),
        val dismissedKeys: Set<String>? = null
    )

    /**
     * Executes a fast, pure in-memory [block] against a fresh snapshot of [SimProfileStore]
     * strictly under [lock] and atomically commits any returned [StoreMutation] in a single
     * SharedPreferences edit. Eliminates lost-update races between background profile syncs
     * and concurrent config mutations or deletions.
     *
     * [block] MUST NOT invoke Binder/Telephony IPC or block on any external executor.
     */
    internal fun <T> withAtomicTransaction(
        context: Context,
        block: (StoreState) -> Pair<T, StoreMutation?>
    ): T = synchronized(lock) {
        val state = StoreState(
            profiles = loadProfilesMapLocked(context),
            boundCardKeys = loadBoundCardKeysLocked(context),
            dismissedCardKeys = loadDismissedLocked(context).toSet(),
            autoSwitchEnabled = prefs(context).getBoolean(KEY_AUTO_SWITCH, true)
        )
        val (result, mutation) = block(state)
        if (mutation != null) {
            applyMutationLocked(context, mutation)
        }
        result
    }

    /**
     * Atomically updates the stored profile map, optional per-slot bound card keys, and
     * optional dismissed-key tombstones in a single SharedPreferences edit.
     */
    internal fun commitTransaction(
        context: Context,
        profiles: Map<String, SimCardProfile>,
        boundSlotUpdates: Map<Int, String?> = emptyMap(),
        dismissedKeys: Set<String>? = null
    ) {
        synchronized(lock) {
            applyMutationLocked(
                context,
                StoreMutation(
                    profiles = profiles,
                    boundSlotUpdates = boundSlotUpdates,
                    dismissedKeys = dismissedKeys
                )
            )
        }
    }

    private fun applyMutationLocked(context: Context, mutation: StoreMutation) {
        val editor = prefs(context).edit()
        var touched = false
        if (mutation.profiles != null) {
            editor.putString(KEY_PROFILES_JSON, SimProfileCodec.encodeProfiles(mutation.profiles.values))
            touched = true
        }
        for ((slotId, key) in mutation.boundSlotUpdates) {
            val normalized = key?.trim().orEmpty()
            if (normalized.isEmpty()) {
                editor.remove("$KEY_BOUND_CARD_PREFIX$slotId")
            } else {
                editor.putString("$KEY_BOUND_CARD_PREFIX$slotId", normalized)
            }
            touched = true
        }
        if (mutation.dismissedKeys != null) {
            editor.putStringSet(KEY_DISMISSED_CARD_KEYS, HashSet(mutation.dismissedKeys))
            touched = true
        }
        if (touched) {
            editor.apply()
        }
    }

    private fun loadBoundCardKeysLocked(context: Context): Map<Int, String> {
        val all = prefs(context).all
        val result = LinkedHashMap<Int, String>()
        for ((k, v) in all) {
            if (!k.startsWith(KEY_BOUND_CARD_PREFIX)) continue
            val slotId = k.removePrefix(KEY_BOUND_CARD_PREFIX).toIntOrNull() ?: continue
            val cardKey = (v as? String)?.trim().orEmpty()
            if (slotId >= 0 && cardKey.isNotEmpty()) {
                result[slotId] = cardKey
            }
        }
        return result
    }

    /**
     * Atomically reads-modifies-writes a single profile's [SimCardConfig] if it exists.
     * Returns the updated profile, or `null` if [cardKey] is not stored.
     */
    internal fun updateProfileConfigIfPresent(
        context: Context,
        cardKey: String,
        newConfig: SimCardConfig
    ): SimCardProfile? = synchronized(lock) {
        val key = cardKey.trim()
        if (key.isEmpty()) return@synchronized null
        val map = loadProfilesMapLocked(context)
        val existing = map[key] ?: return@synchronized null
        val normalizedCfg = newConfig.normalized()
        if (existing.config == normalizedCfg) return@synchronized existing
        val updated = existing.copy(config = normalizedCfg)
        map[key] = updated
        prefs(context).edit()
            .putString(KEY_PROFILES_JSON, SimProfileCodec.encodeProfiles(map.values))
            .apply()
        updated
    }

    private fun loadProfilesMapLocked(context: Context): LinkedHashMap<String, SimCardProfile> {
        val raw = prefs(context).getString(KEY_PROFILES_JSON, null)
        val decoded = SimProfileCodec.decodeProfiles(raw)
        val map = LinkedHashMap<String, SimCardProfile>(decoded.size)
        for (p in decoded) {
            map[p.cardKey] = p
        }
        return map
    }

    private fun loadDismissedLocked(context: Context): MutableSet<String> {
        val set = prefs(context).getStringSet(KEY_DISMISSED_CARD_KEYS, null)
        return if (set == null) LinkedHashSet() else LinkedHashSet(set)
    }
}
