package io.github.anyims.config

/**
 * Trigger mode for automatic default mobile-data SIM (DDS) switching.
 */
enum class AutoDataSimMode {
    /** Disabled: AnyIMS never modifies the system default data subscription. */
    OFF,

    /**
     * Switch only when the active SIM/eSIM set changes (physical SIM insert/remove,
     * eSIM enable/disable/switch, or offline swap across reboot). Manual user switches
     * made afterwards in system Settings / Control Center are respected.
     */
    ON_SIM_CHANGE,

    /**
     * Continuously enforce priority order: whenever the system default data subscription
     * drifts away from the highest-priority eligible active card, switch it back.
     */
    ALWAYS_ENFORCE;

    companion object {
        fun fromStoredName(raw: String?): AutoDataSimMode {
            if (raw.isNullOrBlank()) return OFF
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: OFF
        }
    }
}

/**
 * Persistent user configuration for priority-based automatic default data SIM switching.
 *
 * Only cards explicitly present in [priorityCardKeys] (ordered highest priority first, index 0 = #1)
 * are eligible for auto-selection so roaming/expensive SIMs are never picked accidentally.
 */
data class AutoDataSimConfig(
    val mode: AutoDataSimMode = AutoDataSimMode.OFF,
    val priorityCardKeys: List<String> = emptyList(),
    val skipCellularBlockedCards: Boolean = true,
    val lastActiveMode: AutoDataSimMode = AutoDataSimMode.ON_SIM_CHANGE
) {
    val isEnabled: Boolean
        get() = mode != AutoDataSimMode.OFF

    val effectiveActiveMode: AutoDataSimMode
        get() = when {
            mode != AutoDataSimMode.OFF -> mode
            lastActiveMode != AutoDataSimMode.OFF -> lastActiveMode
            else -> AutoDataSimMode.ON_SIM_CHANGE
        }

    fun normalized(): AutoDataSimConfig {
        val seen = LinkedHashSet<String>(priorityCardKeys.size)
        for (raw in priorityCardKeys) {
            val key = raw.trim()
            if (key.isNotEmpty()) {
                seen.add(key)
            }
        }
        val normalizedActiveMode = when {
            mode != AutoDataSimMode.OFF -> mode
            lastActiveMode != AutoDataSimMode.OFF -> lastActiveMode
            else -> AutoDataSimMode.ON_SIM_CHANGE
        }
        return copy(
            priorityCardKeys = seen.toList(),
            lastActiveMode = normalizedActiveMode
        )
    }

    companion object {
        val DEFAULT = AutoDataSimConfig()
    }
}

/**
 * Live runtime status of [io.github.anyims.engine.AutoDataSimController].
 */
enum class AutoDataSimState {
    /** Feature mode is [AutoDataSimMode.OFF]. */
    DISABLED,

    /** Current system default data SIM already matches the highest-priority eligible active card. */
    IDLE_MATCHED,

    /** No currently active eligible card appears in the user's priority list. */
    IDLE_NO_PRIORITY_MATCH,

    /**
     * In [AutoDataSimMode.ON_SIM_CHANGE], system DDS currently differs from the highest-priority
     * card (e.g. user manually switched in system Settings) and AnyIMS is waiting for the next
     * SIM/eSIM change without overriding the user.
     */
    IDLE_AWAITING_SIM_CHANGE,

    /** Currently invoking privileged `setDefaultDataSubId(...)` and verifying the switch. */
    APPLYING,

    /** Switch deferred because an active voice call (VoWiFi or cellular) is in progress. */
    DEFERRED_ACTIVE_CALL,

    /** Active SIM slot identity is transiently loading (e.g. mid eSIM switch); holding state. */
    TRANSIENT_SIM_LOADING,

    /** Repeated switch attempts failed to stick; entered anti-thrash cooldown. */
    COOLDOWN_ERROR
}

/**
 * Immutable telemetry snapshot published by [io.github.anyims.engine.AutoDataSimController]
 * for UI rendering and diagnostics.
 */
data class AutoDataSimSnapshot(
    val config: AutoDataSimConfig = AutoDataSimConfig.DEFAULT,
    val state: AutoDataSimState = AutoDataSimState.DISABLED,
    val currentDefaultDataSubId: Int = -1,
    val currentDefaultDataSlotId: Int? = null,
    val currentDefaultDataCardKey: String? = null,
    val resolvedTargetCardKey: String? = null,
    val resolvedTargetSlotId: Int? = null,
    val resolvedTargetSubId: Int? = null,
    val skippedBlockedCardKeys: Set<String> = emptySet(),
    val lastSwitchedCardKey: String? = null,
    val lastSwitchedAtMs: Long = 0L,
    val lastReason: String = "",
    val lastError: String = ""
)

/**
 * Pure-JVM, zero-dependency, R8-safe JSON codec for [AutoDataSimConfig] and card-key sets.
 *
 * Avoids `org.json.*` (stubbed on local JVM tests) and reflection serializers so behavior is
 * identical on pure JVM unit tests and R8-minified release APKs.
 */
object AutoDataSimCodec {
    const val SCHEMA_VERSION = 1

    fun encodeConfig(config: AutoDataSimConfig): String {
        val norm = config.normalized()
        val sb = StringBuilder(128 + norm.priorityCardKeys.size * 28)
        sb.append("{\"version\":").append(SCHEMA_VERSION)
        sb.append(",\"mode\":")
        appendJsonString(sb, norm.mode.name)
        sb.append(",\"lastActiveMode\":")
        appendJsonString(sb, norm.lastActiveMode.name)
        sb.append(",\"skipCellularBlockedCards\":").append(norm.skipCellularBlockedCards)
        sb.append(",\"priorityCardKeys\":[")
        norm.priorityCardKeys.forEachIndexed { idx, key ->
            if (idx > 0) sb.append(',')
            appendJsonString(sb, key)
        }
        sb.append("]}")
        return sb.toString()
    }

    fun decodeConfig(json: String?): AutoDataSimConfig {
        if (json.isNullOrBlank()) return AutoDataSimConfig.DEFAULT
        val parsed = try {
            MiniJsonParser(json).parseValue()
        } catch (_: Throwable) {
            return AutoDataSimConfig.DEFAULT
        }
        val map = parsed as? Map<*, *> ?: return AutoDataSimConfig.DEFAULT
        val mode = AutoDataSimMode.fromStoredName(map["mode"] as? String)
        val rawLastActive = AutoDataSimMode.fromStoredName(map["lastActiveMode"] as? String)
        val lastActiveMode = when {
            mode != AutoDataSimMode.OFF -> mode
            rawLastActive != AutoDataSimMode.OFF -> rawLastActive
            else -> AutoDataSimMode.ON_SIM_CHANGE
        }
        val skipBlocked = (map["skipCellularBlockedCards"] as? Boolean) ?: true
        val rawKeys = map["priorityCardKeys"] as? List<*> ?: emptyList<Any?>()
        val keys = rawKeys.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }
        return AutoDataSimConfig(
            mode = mode,
            priorityCardKeys = keys,
            skipCellularBlockedCards = skipBlocked,
            lastActiveMode = lastActiveMode
        ).normalized()
    }

    fun encodeCardKeySet(keys: Set<String>): String {
        val sorted = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val sb = StringBuilder(32 + sorted.size * 28)
        sb.append('[')
        sorted.forEachIndexed { idx, key ->
            if (idx > 0) sb.append(',')
            appendJsonString(sb, key)
        }
        sb.append(']')
        return sb.toString()
    }

    fun decodeCardKeySet(json: String?): Set<String>? {
        if (json == null) return null
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return null
        val parsed = try {
            MiniJsonParser(trimmed).parseValue()
        } catch (_: Throwable) {
            return null
        }
        val list = parsed as? List<*> ?: return null
        val out = LinkedHashSet<String>(list.size)
        for (elem in list) {
            val s = (elem as? String)?.trim().orEmpty()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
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
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at $pos")
            }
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
                map[key] = parseValue()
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
                                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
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
