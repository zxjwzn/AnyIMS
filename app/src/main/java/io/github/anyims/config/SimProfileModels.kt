package io.github.anyims.config

import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-JVM deterministic SIM/eSIM card identity helpers.
 *
 * All identifiers derived from ICCID/IMSI are one-way SHA-256 hash prefixes so raw subscriber
 * identifiers never appear in storage keys or logs.
 */
object SimCardIdentity {
    const val PREFIX_ICCID = "iccid:"
    const val PREFIX_IMSI = "imsi:"
    const val PREFIX_SUB = "sub:"

    private const val HASH_HEX_LEN = 16
    private const val MIN_ICCID_LEN = 8
    private const val MIN_IMSI_LEN = 6

    /**
     * Normalizes a raw ICCID string: trims whitespace, removes spaces/hyphens, uppercases, and
     * strips trailing BCD 'F' filler nibbles when the result still has at least 10 characters.
     * Returns empty string when blank, too short, or an all-zero placeholder.
     */
    fun normalizeIccid(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch.isWhitespace() || ch == '-') continue
                val upper = ch.uppercaseChar()
                if (upper in '0'..'9' || upper in 'A'..'F') {
                    append(upper)
                }
            }
        }
        if (cleaned.length < MIN_ICCID_LEN) return ""
        var end = cleaned.length
        while (end > 10 && cleaned[end - 1] == 'F') {
            end--
        }
        val normalized = cleaned.substring(0, end)
        if (normalized.length < MIN_ICCID_LEN) return ""
        if (normalized.all { it == '0' || it == 'F' }) return ""
        return normalized
    }

    /**
     * Normalizes a raw IMSI string (digits only, >= 6 digits, not all zeros).
     */
    fun normalizeImsi(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val digits = buildString(raw.length) {
            for (ch in raw) {
                if (ch in '0'..'9') append(ch)
            }
        }
        if (digits.length < MIN_IMSI_LEN) return ""
        if (digits.all { it == '0' }) return ""
        return digits
    }

    /**
     * Extracts the last 4 characters of a normalized ICCID for human-readable identification.
     */
    fun extractIccidTail(rawIccid: String?): String {
        val normalized = normalizeIccid(rawIccid)
        if (normalized.isEmpty()) return ""
        return normalized.takeLast(4)
    }

    /**
     * Computes a stable deterministic card key:
     * 1. `"iccid:<16hex>"` from SHA-256 of normalized ICCID (preferred)
     * 2. `"imsi:<16hex>"` from SHA-256 of normalized IMSI (fallback when ICCID unavailable)
     * 3. `"sub:<subId>"` ONLY as last resort when [allowSubIdFallback] is true and [subId] >= 0
     *
     * Returns `null` when no stable identity is available yet (e.g., transient loading/empty slot).
     */
    fun buildCardKey(
        iccId: String?,
        imsi: String?,
        subId: Int,
        allowSubIdFallback: Boolean = false
    ): String? {
        val normIccid = normalizeIccid(iccId)
        if (normIccid.isNotEmpty()) {
            return "$PREFIX_ICCID${sha256Prefix(normIccid)}"
        }
        val normImsi = normalizeImsi(imsi)
        if (normImsi.isNotEmpty()) {
            return "$PREFIX_IMSI${sha256Prefix(normImsi)}"
        }
        if (allowSubIdFallback && subId >= 0) {
            return "$PREFIX_SUB$subId"
        }
        return null
    }

    /**
     * Non-PII diagnostic formatting safe for [io.github.anyims.util.AnyImsLog].
     */
    fun formatForLog(cardKey: String?, iccidTail: String = ""): String {
        if (cardKey.isNullOrBlank()) return "(none)"
        val tail = iccidTail.trim().takeLast(4)
        return if (tail.isNotEmpty()) "$cardKey(****$tail)" else cardKey
    }

    internal fun sha256Prefix(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(HASH_HEX_LEN)
        for (i in 0 until HASH_HEX_LEN / 2) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )
}

/**
 * Per-SIM/eSIM persistent configuration fields mirroring [AnyImsConfigStore.SlotConfig]
 * without binding to any physical slot index.
 */
data class SimCardConfig(
    val enabled: Boolean = false,
    val disableCellularSearch: Boolean = false,
    val allowCrossSim: Boolean = true,
    val allowSameSimCellular: Boolean = false,
    val vpnBypassBindUnderlying: Boolean = true,
    val epdgHostOverride: String = "",
    val apn: String = "ims",
    val naiOverride: String = "",
    val smscOverride: String = "",
    val mockLoopbackMode: Boolean = false
) {
    fun normalized(): SimCardConfig = copy(
        epdgHostOverride = epdgHostOverride.trim(),
        apn = apn.trim().ifBlank { "ims" },
        naiOverride = naiOverride.trim(),
        smscOverride = smscOverride.trim()
    )

    fun toSlotConfig(slotId: Int): AnyImsConfigStore.SlotConfig {
        val norm = normalized()
        return AnyImsConfigStore.SlotConfig(
            slotId = slotId,
            enabled = norm.enabled,
            allowCrossSim = norm.allowCrossSim,
            allowSameSimCellular = norm.allowSameSimCellular,
            vpnBypassBindUnderlying = norm.vpnBypassBindUnderlying,
            epdgHostOverride = norm.epdgHostOverride,
            apn = norm.apn,
            naiOverride = norm.naiOverride,
            smscOverride = norm.smscOverride,
            mockLoopbackMode = norm.mockLoopbackMode,
            disableCellularSearch = norm.disableCellularSearch
        )
    }

    companion object {
        /**
         * Safe defaults for newly encountered or pre-discovered SIM/eSIM profiles:
         * VoWiFi OFF and cellular search ON so data-only eSIMs never get stuck.
         */
        val SAFE_DEFAULT = SimCardConfig(
            enabled = false,
            disableCellularSearch = false,
            allowCrossSim = true,
            allowSameSimCellular = false,
            vpnBypassBindUnderlying = true,
            epdgHostOverride = "",
            apn = "ims",
            naiOverride = "",
            smscOverride = "",
            mockLoopbackMode = false
        )

        fun fromSlotConfig(slotConfig: AnyImsConfigStore.SlotConfig): SimCardConfig = SimCardConfig(
            enabled = slotConfig.enabled,
            disableCellularSearch = slotConfig.disableCellularSearch,
            allowCrossSim = slotConfig.allowCrossSim,
            allowSameSimCellular = slotConfig.allowSameSimCellular,
            vpnBypassBindUnderlying = slotConfig.vpnBypassBindUnderlying,
            epdgHostOverride = slotConfig.epdgHostOverride.trim(),
            apn = slotConfig.apn.trim().ifBlank { "ims" },
            naiOverride = slotConfig.naiOverride.trim(),
            smscOverride = slotConfig.smscOverride.trim(),
            mockLoopbackMode = slotConfig.mockLoopbackMode
        )
    }
}

/**
 * Remembered SIM/eSIM card profile with non-PII metadata and per-card configuration.
 */
data class SimCardProfile(
    val cardKey: String,
    val customAlias: String = "",
    val displayName: String = "",
    val carrierName: String = "",
    val mcc: String = "",
    val mnc: String = "",
    val iccidTail: String = "",
    val isEmbedded: Boolean = false,
    val lastSlotId: Int = -1,
    val lastSubId: Int = -1,
    val lastSeenAtMs: Long = 0L,
    val config: SimCardConfig = SimCardConfig.SAFE_DEFAULT
) {
    /** Display label precedence: customAlias -> displayName -> carrierName -> ICCID tail fallback. */
    val effectiveLabel: String
        get() = customAlias.trim().ifBlank {
            displayName.trim().ifBlank {
                carrierName.trim().ifBlank {
                    val tail = iccidTail.trim().takeLast(4)
                    if (tail.isNotEmpty()) "SIM ****$tail" else "未知 SIM 卡"
                }
            }
        }

    /** Formatted MCC/MNC string (e.g. `"234/15"`), or empty if unavailable. */
    val plmn: String
        get() {
            val c = mcc.trim()
            val n = mnc.trim()
            return if (c.isNotEmpty() && n.isNotEmpty()) "$c/$n" else ""
        }

    fun normalized(): SimCardProfile = copy(
        cardKey = cardKey.trim(),
        customAlias = customAlias.trim(),
        displayName = displayName.trim(),
        carrierName = carrierName.trim(),
        mcc = mcc.trim(),
        mnc = mnc.trim(),
        iccidTail = iccidTail.trim().uppercase(Locale.ROOT).takeLast(4),
        config = config.normalized()
    )
}

/**
 * Snapshot emitted to profile listeners whenever profiles, active slot bindings, or
 * auto-switch settings change.
 */
data class SimProfilesSnapshot(
    val profiles: List<SimCardProfile>,
    val activeSlotCardKeys: Map<Int, String>,
    val autoSwitchEnabled: Boolean
) {
    /** Returns the currently active physical slotId for [cardKey], or `null` if inactive. */
    fun activeSlotFor(cardKey: String): Int? =
        activeSlotCardKeys.entries.firstOrNull { it.value == cardKey }?.key
}

enum class SaveProfileStatus {
    /** Saved to store only (inactive card or `applyIfActive = false`). */
    SAVED_ONLY,
    /** Saved to store and cleanly applied to the active slot. */
    SAVED_AND_APPLIED,
    /** Saved to store, but live VoWiFi or cellular-block apply returned a warning/rejection. */
    SAVED_PARTIAL_WARNING,
    /** Rejected because the profile cardKey was blank/invalid. */
    FAILED_INVALID_KEY
}

data class SaveProfileOutcome(
    val status: SaveProfileStatus,
    val profile: SimCardProfile,
    val appliedSlotId: Int? = null,
    val voWifiMessage: String = "",
    val cellularMessage: String = ""
) {
    val isSaved: Boolean
        get() = status != SaveProfileStatus.FAILED_INVALID_KEY
}

enum class DeleteProfileStatus {
    DELETED,
    REFUSED_ACTIVE_CARD,
    NOT_FOUND
}

data class DeleteProfileOutcome(
    val status: DeleteProfileStatus,
    val cardKey: String,
    val activeSlotId: Int? = null
) {
    val isDeleted: Boolean
        get() = status == DeleteProfileStatus.DELETED
}

/**
 * Pure-JVM, zero-dependency, R8-safe JSON codec for [SimCardProfile] collections.
 *
 * Avoids `org.json.JSONObject` (stubbed in Android local JVM unit tests) and reflection-based
 * serializers so serialization works identically on pure JVM and R8-minified release APKs.
 */
object SimProfileCodec {
    const val SCHEMA_VERSION = 1

    fun encodeProfiles(profiles: Collection<SimCardProfile>): String {
        val sb = StringBuilder(256 + profiles.size * 220)
        sb.append("{\"version\":").append(SCHEMA_VERSION).append(",\"profiles\":[")
        var first = true
        for (raw in profiles) {
            val p = raw.normalized()
            if (p.cardKey.isEmpty()) continue
            if (!first) sb.append(',')
            first = false
            appendProfileJson(sb, p)
        }
        sb.append("]}")
        return sb.toString()
    }

    fun decodeProfiles(json: String?): List<SimCardProfile> {
        if (json.isNullOrBlank()) return emptyList()
        val parsed = try {
            MiniJsonParser(json).parseValue()
        } catch (_: Throwable) {
            return emptyList()
        }
        val rawArray: List<*> = when (parsed) {
            is Map<*, *> -> parsed["profiles"] as? List<*> ?: return emptyList()
            is List<*> -> parsed
            else -> return emptyList()
        }
        val dedup = LinkedHashMap<String, SimCardProfile>(rawArray.size)
        for (elem in rawArray) {
            val map = elem as? Map<*, *> ?: continue
            val profile = decodeProfileMap(map) ?: continue
            dedup[profile.cardKey] = profile
        }
        return dedup.values.toList()
    }

    fun encodeProfile(profile: SimCardProfile): String {
        val sb = StringBuilder(240)
        appendProfileJson(sb, profile.normalized())
        return sb.toString()
    }

    fun decodeProfile(json: String?): SimCardProfile? {
        if (json.isNullOrBlank()) return null
        val parsed = try {
            MiniJsonParser(json).parseValue()
        } catch (_: Throwable) {
            return null
        }
        val map = parsed as? Map<*, *> ?: return null
        return decodeProfileMap(map)
    }

    private fun appendProfileJson(sb: StringBuilder, p: SimCardProfile) {
        val c = p.config.normalized()
        sb.append('{')
        appendKeyString(sb, "cardKey", p.cardKey, first = true)
        appendKeyString(sb, "customAlias", p.customAlias)
        appendKeyString(sb, "displayName", p.displayName)
        appendKeyString(sb, "carrierName", p.carrierName)
        appendKeyString(sb, "mcc", p.mcc)
        appendKeyString(sb, "mnc", p.mnc)
        appendKeyString(sb, "iccidTail", p.iccidTail)
        appendKeyBoolean(sb, "isEmbedded", p.isEmbedded)
        appendKeyNumber(sb, "lastSlotId", p.lastSlotId.toLong())
        appendKeyNumber(sb, "lastSubId", p.lastSubId.toLong())
        appendKeyNumber(sb, "lastSeenAtMs", p.lastSeenAtMs)
        sb.append(",\"config\":{")
        appendKeyBoolean(sb, "enabled", c.enabled, first = true)
        appendKeyBoolean(sb, "disableCellularSearch", c.disableCellularSearch)
        appendKeyBoolean(sb, "allowCrossSim", c.allowCrossSim)
        appendKeyBoolean(sb, "allowSameSimCellular", c.allowSameSimCellular)
        appendKeyBoolean(sb, "vpnBypassBindUnderlying", c.vpnBypassBindUnderlying)
        appendKeyString(sb, "epdgHostOverride", c.epdgHostOverride)
        appendKeyString(sb, "apn", c.apn)
        appendKeyString(sb, "naiOverride", c.naiOverride)
        appendKeyString(sb, "smscOverride", c.smscOverride)
        appendKeyBoolean(sb, "mockLoopbackMode", c.mockLoopbackMode)
        sb.append("}}")
    }

    private fun decodeProfileMap(map: Map<*, *>): SimCardProfile? {
        val cardKey = (map["cardKey"] as? String)?.trim().orEmpty()
        if (cardKey.isEmpty()) return null
        val cfgMap = map["config"] as? Map<*, *>
        val config = if (cfgMap != null) {
            SimCardConfig(
                enabled = cfgMap.boolOr("enabled", false),
                disableCellularSearch = cfgMap.boolOr("disableCellularSearch", false),
                allowCrossSim = cfgMap.boolOr("allowCrossSim", true),
                allowSameSimCellular = cfgMap.boolOr("allowSameSimCellular", false),
                vpnBypassBindUnderlying = cfgMap.boolOr("vpnBypassBindUnderlying", true),
                epdgHostOverride = cfgMap.strOr("epdgHostOverride", ""),
                apn = cfgMap.strOr("apn", "ims").ifBlank { "ims" },
                naiOverride = cfgMap.strOr("naiOverride", ""),
                smscOverride = cfgMap.strOr("smscOverride", ""),
                mockLoopbackMode = cfgMap.boolOr("mockLoopbackMode", false)
            )
        } else {
            SimCardConfig.SAFE_DEFAULT
        }
        return SimCardProfile(
            cardKey = cardKey,
            customAlias = map.strOr("customAlias", ""),
            displayName = map.strOr("displayName", ""),
            carrierName = map.strOr("carrierName", ""),
            mcc = map.strOr("mcc", ""),
            mnc = map.strOr("mnc", ""),
            iccidTail = map.strOr("iccidTail", ""),
            isEmbedded = map.boolOr("isEmbedded", false),
            lastSlotId = map.intOr("lastSlotId", -1),
            lastSubId = map.intOr("lastSubId", -1),
            lastSeenAtMs = map.longOr("lastSeenAtMs", 0L),
            config = config
        ).normalized()
    }

    private fun Map<*, *>.strOr(key: String, default: String): String =
        (this[key] as? String) ?: default

    private fun Map<*, *>.boolOr(key: String, default: Boolean): Boolean =
        (this[key] as? Boolean) ?: default

    private fun Map<*, *>.intOr(key: String, default: Int): Int =
        (this[key] as? Number)?.toInt() ?: default

    private fun Map<*, *>.longOr(key: String, default: Long): Long =
        (this[key] as? Number)?.toLong() ?: default

    private fun appendKeyString(sb: StringBuilder, key: String, value: String, first: Boolean = false) {
        if (!first) sb.append(',')
        appendJsonString(sb, key)
        sb.append(':')
        appendJsonString(sb, value)
    }

    private fun appendKeyBoolean(sb: StringBuilder, key: String, value: Boolean, first: Boolean = false) {
        if (!first) sb.append(',')
        appendJsonString(sb, key)
        sb.append(':').append(value)
    }

    private fun appendKeyNumber(sb: StringBuilder, key: String, value: Long, first: Boolean = false) {
        if (!first) sb.append(',')
        appendJsonString(sb, key)
        sb.append(':').append(value)
    }

    private fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    val hex = ch.code.toString(16).padStart(4, '0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    /**
     * Minimal strict RFC 8259 JSON parser (pure Kotlin, zero external deps).
     */
    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            val result = when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at $pos")
            }
            return result
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Invalid unicode escape")
                                val code = src.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) throw IllegalArgumentException("Unescaped control char")
                        sb.append(ch)
                    }
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseBoolean(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4
                true
            } else if (src.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                throw IllegalArgumentException("Invalid boolean at $pos")
            }
        }

        private fun parseNull(): Any? {
            if (src.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid null at $pos")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            var isFloat = false
            while (pos < src.length) {
                val ch = src[pos]
                if (ch in '0'..'9') {
                    pos++
                } else if (ch == '.' || ch == 'e' || ch == 'E' || ch == '+' || ch == '-') {
                    isFloat = true
                    pos++
                } else {
                    break
                }
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos] in charArrayOf(' ', '\t', '\r', '\n')) {
                pos++
            }
        }

        private fun peek(): Char {
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return src[pos]
        }

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos++
        }
    }
}
