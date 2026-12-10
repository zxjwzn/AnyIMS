package io.github.anyims.ui.model

import io.github.anyims.config.AnyImsConfigStore

/**
 * Pure-JVM validator for per-slot advanced VoWiFi configuration fields.
 * Zero Android framework runtime dependencies so every rule is exhaustively unit-testable.
 */
object SlotConfigValidator {

    data class ValidationResult(
        val isValid: Boolean,
        val epdgError: String? = null,
        val apnError: String? = null,
        val naiError: String? = null,
        val smscError: String? = null
    )

    private val FQDN_LABEL_REGEX = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
    private val SMSC_PHONE_REGEX = Regex("^\\+?[0-9]{5,18}$")

    fun validate(
        epdgHost: String,
        apn: String,
        nai: String,
        smsc: String
    ): ValidationResult {
        val epdgErr = validateEpdgHost(epdgHost)
        val apnErr = validateApn(apn)
        val naiErr = validateNai(nai)
        val smscErr = validateSmsc(smsc)
        return ValidationResult(
            isValid = epdgErr == null && apnErr == null && naiErr == null && smscErr == null,
            epdgError = epdgErr,
            apnError = apnErr,
            naiError = naiErr,
            smscError = smscErr
        )
    }

    fun validate(config: AnyImsConfigStore.SlotConfig): ValidationResult =
        validate(
            epdgHost = config.epdgHostOverride,
            apn = config.apn,
            nai = config.naiOverride,
            smsc = config.smscOverride
        )

    /**
     * Validates ePDG Host Override.
     * Blank is allowed (automatic 3GPP FQDN discovery from SIM MCC/MNC).
     * Otherwise accepts a valid FQDN, IPv4 address, or bracketless IPv6 address.
     */
    fun validateEpdgHost(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.any { it.isWhitespace() }) {
            return "不能包含空格"
        }
        if (s.contains("://") || s.contains('/') || s.contains('?') || s.contains('#')) {
            return "不要填协议头或路径"
        }
        if (s.contains('[') || s.contains(']')) {
            return "IPv6 不要带中括号"
        }
        if (isValidIpv4(s)) return null
        if (s.contains(':')) {
            return if (isValidIpv6(s)) null else "IPv6 格式错误"
        }
        if (isValidFqdn(s)) return null
        return "请输入合法域名或 IP"
    }

    /**
     * Validates IMS APN.
     * Must be non-blank, 1..64 characters, only [A-Za-z0-9.-], no leading/trailing dot or hyphen.
     */
    fun validateApn(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return "APN 不能为空"
        if (s.length > 64) return "最多 64 个字符"
        if (s.any { it.isWhitespace() }) return "不能包含空格"
        if (!s.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) {
            return "只能包含字母、数字、. 和 -"
        }
        if (s.startsWith('.') || s.endsWith('.') || s.startsWith('-') || s.endsWith('-') || s.contains("..")) {
            return "不能以 . 或 - 开头/结尾"
        }
        return null
    }

    /**
     * Validates NAI Override (RFC 7542 / 3GPP TS 23.003).
     * Blank is allowed (auto-derived from SIM IMSI).
     * Otherwise requires non-whitespace `user@domain` with a valid FQDN realm.
     */
    fun validateNai(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.length > 255) return "最多 255 个字符"
        if (s.any { it.isWhitespace() }) return "不能包含空格"
        val parts = s.split('@')
        if (parts.size != 2) return "格式应为 user@domain"
        val user = parts[0]
        val realm = parts[1]
        if (user.isEmpty() || user.length > 128) return "用户名不能为空"
        if (!user.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '+' || it == '-' }) {
            return "用户名含非法字符"
        }
        if (!isValidFqdn(realm)) return "@ 后需为合法域名"
        return null
    }

    /**
     * Validates SMSC Override.
     * Blank is allowed (auto-read from SIM EF_SMSP).
     * Otherwise accepts an E.164 / numeric address (`^+?[0-9]{5,18}$`) or a valid
     * even-length Android/3GPP hex SMSC address (e.g. `0791447758100650`).
     */
    fun validateSmsc(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.any { it.isWhitespace() }) return "不能包含空格"
        if (SMSC_PHONE_REGEX.matches(s)) return null
        if (isValidHexSmsc(s)) return null
        return "请输入号码（如 +447785016005）或十六进制 SMSC"
    }

    internal fun isValidIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (!part.all { it in '0'..'9' }) return false
            if (part.length > 1 && part[0] == '0') return false
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
        }
        return true
    }

    internal fun isValidIpv6(host: String): Boolean {
        if (host.isEmpty() || host.length > 45) return false
        if (!host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return false
        }
        if (host.contains(":::")) return false

        val halves = host.split("::")
        if (halves.size > 2) return false
        val hasCompression = halves.size == 2

        if (!hasCompression) {
            if (host.startsWith(':') || host.endsWith(':')) return false
        } else {
            val left = halves[0]
            val right = halves[1]
            if (left.startsWith(':') || left.endsWith(':') || right.startsWith(':') || right.endsWith(':')) {
                return false
            }
        }

        val leftGroups = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val rightGroups = if (hasCompression && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()

        // IPv4-embedded suffix is only legal as the final element of the address
        if (leftGroups.dropLast(if (hasCompression) 0 else 1).any { it.contains('.') }) return false
        if (hasCompression && rightGroups.dropLast(1).any { it.contains('.') }) return false

        var totalGroups = 0
        fun validateGroups(groups: List<String>, allowTrailingIpv4: Boolean): Boolean {
            for ((idx, g) in groups.withIndex()) {
                if (g.isEmpty()) return false
                if (g.contains('.')) {
                    if (!allowTrailingIpv4 || idx != groups.lastIndex) return false
                    if (!isValidIpv4(g)) return false
                    totalGroups += 2
                } else {
                    if (g.length !in 1..4) return false
                    if (!g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
                    totalGroups += 1
                }
            }
            return true
        }

        if (!validateGroups(leftGroups, allowTrailingIpv4 = !hasCompression)) return false
        if (!validateGroups(rightGroups, allowTrailingIpv4 = hasCompression)) return false

        return if (hasCompression) {
            totalGroups < 8
        } else {
            totalGroups == 8
        }
    }

    internal fun isValidFqdn(host: String): Boolean {
        if (host.length !in 1..253) return false
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        for (label in labels) {
            if (label.length !in 1..63) return false
            if (!FQDN_LABEL_REGEX.matches(label)) return false
        }
        val tld = labels.last()
        if (tld.length < 2) return false
        // TLD cannot be purely numeric (prevents malformed IPv4 like 999.1.1.1 from matching)
        if (!tld.any { it in 'A'..'Z' || it in 'a'..'z' }) return false
        return true
    }

    internal fun isValidHexSmsc(input: String): Boolean {
        if (input.startsWith('+')) return false
        if (input.length !in 6..36 || input.length % 2 != 0) return false
        if (!input.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) return false

        val byteCount = input.length / 2
        val declaredLen = input.substring(0, 2).toInt(16)
        if (declaredLen < 2 || declaredLen != byteCount - 1) return false

        val tonNpi = input.substring(2, 4).toInt(16)
        if ((tonNpi and 0x80) == 0) return false

        var digitCount = 0
        var seenFiller = false
        for (byteIdx in 2 until byteCount) {
            val b = input.substring(byteIdx * 2, byteIdx * 2 + 2).toInt(16)
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F

            if (lo in 0..9) {
                if (seenFiller) return false
                digitCount++
            } else {
                return false
            }

            if (hi in 0..9) {
                if (seenFiller) return false
                digitCount++
            } else if (hi == 0x0F && byteIdx == byteCount - 1) {
                seenFiller = true
            } else {
                return false
            }
        }
        return digitCount >= 2
    }
}
