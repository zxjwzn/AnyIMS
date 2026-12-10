package io.github.anyims.net

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM + Android-16-SELinux-safe transparent proxy (TPROXY) and Root TUN detector.
 *
 * Why Android's ConnectivityManager misses Root proxies:
 * - Android only marks TRANSPORT_VPN for apps using Android's VpnService API.
 * - Root proxy modules (Box4Magisk / Box4KSU / Surfboard / Mihomo / Clash Meta / sing-box / V2Ray)
 *   run either:
 *   1) Kernel TPROXY via iptables/nftables mangle + policy routing (`ip rule` fwmark -> table
 *      containing `local default dev lo` / `local 0.0.0.0/0 dev lo` / `local ::/0 dev lo`), OR
 *   2) Root TUN interfaces (e.g. `Meta`, `singbox`, `Clash`, `tun0`) bypassing VpnService.
 *
 * Android 11–16 SELinux reality:
 * - App processes (`priv_app` / `untrusted_app`) are denied `NETLINK_ROUTE` bind (`ip rule`) and
 *   `/proc/net` reads by SELinux, and invoking `su` from an app triggers intrusive root popups.
 * - AnyIMS's Root module (`service.sh`) therefore runs a zero-CPU-at-rest `ip monitor rule link`
 *   observer that atomically writes `tproxy_probe.txt` into AnyIMS's DE `files/` directory with
 *   matching owner & SELinux MCS context.
 * - `detectRuntime()` prefers that Root-module probe file (which also reveals whether AnyIMS's UID
 *   or UDP 500/4500 IKEv2/ESP traffic is already exempted!), and falls back to direct `ip rule` +
 *   `NetworkInterface` inspection when the probe file is absent.
 */
object TproxyDetector {

    const val PROBE_FILE_NAME = "tproxy_probe.txt"

    enum class ProxyKind {
        NONE,
        TPROXY_POLICY_ROUTE,
        TPROXY_NETFILTER,
        ROOT_TUN
    }

    data class DetectionResult(
        val detected: Boolean,
        val kind: ProxyKind = ProxyKind.NONE,
        val summary: String = "",
        val matchedRule: String = "",
        val matchedTable: String = "",
        val appUidBypassed: Boolean? = null,
        val ikeUdpBypassed: Boolean? = null
    ) {
        val isTproxy: Boolean
            get() = detected && (kind == ProxyKind.TPROXY_POLICY_ROUTE || kind == ProxyKind.TPROXY_NETFILTER)

        val isVoWiFiBypassed: Boolean
            get() = appUidBypassed == true || ikeUdpBypassed == true
    }

    private val FWMARK_LOOKUP_REGEX = Regex(
        """fwmark\s+(0x[0-9a-fA-F]+|\d+)(?:/(0x[0-9a-fA-F]+|\d+))?.*\blookup\s+([A-Za-z0-9_.-]+)""",
        RegexOption.IGNORE_CASE
    )
    private val LOCAL_LO_ROUTE_REGEX = Regex(
        """(?m)^\s*local\s+(?:default|0\.0\.0\.0/0|::/0)\s+dev\s+lo\b""",
        RegexOption.IGNORE_CASE
    )
    private val RESERVED_SYSTEM_TABLES = setOf(
        "local", "main", "default", "unspec", "255", "254", "253", "0", "97", "98", "99",
        "legacy_system", "legacy_network", "local_network"
    )
    private val ROOT_TUN_IFACE_REGEX = Regex(
        """^(?:tun\d*|utun\d*|Meta|Clash|Mihomo|sing[-_]?box|xray|v2ray|nekobox|box\d*)$""",
        RegexOption.IGNORE_CASE
    )
    private val IPTABLES_TPROXY_REGEX = Regex("""-j\s+TPROXY\b|--tproxy-mark\b""", RegexOption.IGNORE_CASE)
    private val NFT_TPROXY_REGEX = Regex("""\btproxy\b.*\bto\b""", RegexOption.IGNORE_CASE)
    private val IPTABLES_BYPASS_TARGET_REGEX = Regex("""-j\s+(?:RETURN|ACCEPT)\b""", RegexOption.IGNORE_CASE)
    private val IPTABLES_MARK_TARGET_REGEX = Regex("""-j\s+MARK\b""", RegexOption.IGNORE_CASE)
    private val IPTABLES_UDP_PROTO_REGEX = Regex("""(?:(!)\s+)?-p\s+udp\b""", RegexOption.IGNORE_CASE)
    private val IPTABLES_UID_OWNER_REGEX = Regex("""(?:(!)\s+)?--uid-owner\s+(\d+)(?:-(\d+))?\b""", RegexOption.IGNORE_CASE)
    private val IPTABLES_DPORT_REGEX = Regex("""(?:(!)\s+)?--dports?\s+([^\s]+)""", RegexOption.IGNORE_CASE)
    private val NFT_BYPASS_VERDICT_REGEX = Regex("""\b(?:return|accept)\b""", RegexOption.IGNORE_CASE)
    private val NFT_PROXY_ACTION_REGEX = Regex("""\b(?:tproxy\b|mark\s+set\b)""", RegexOption.IGNORE_CASE)
    private val NFT_SKUID_EXPR_REGEX = Regex(
        """\bmeta\s+skuid\s+(!=)?\s*(?:\{([^}]*)\}|(\d+)(?:\s*-\s*(\d+))?)""",
        RegexOption.IGNORE_CASE
    )
    private val NFT_UDP_DPORT_EXPR_REGEX = Regex(
        """\b(?:udp|meta\s+l4proto\s+udp\s+th)\s+dport\s+(!=)?\s*(?:\{([^}]*)\}|(\d+)(?:\s*-\s*(\d+))?)""",
        RegexOption.IGNORE_CASE
    )
    private const val MAX_PROBE_FILE_BYTES = 512 * 1024L

    /**
     * Runs non-invasive runtime detection without invoking `su` (never triggers root prompts).
     */
    fun detectRuntime(
        androidVpnActive: Boolean,
        probeFile: File? = null,
        appUid: Int? = null
    ): DetectionResult {
        // 1. Prefer Root module's event-driven probe snapshot (SELinux-safe on Android 11-16)
        if (probeFile != null) {
            val content = try {
                if (probeFile.isFile && probeFile.canRead() && probeFile.length() in 1..MAX_PROBE_FILE_BYTES) {
                    probeFile.readText(Charsets.UTF_8)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (!content.isNullOrBlank()) {
                val parsed = parseRootProbeFile(content, appUidOverride = appUid)
                if (parsed.detected) return parsed
                // Probe file exists and reported no TPROXY -> still check Root TUN if VpnService is off
                if (!androidVpnActive) {
                    val tunHit = detectRootTunInterface(listUpInterfaceNames(), androidVpnActive = false)
                    if (tunHit.detected) return tunHit
                }
                return parsed
            }
        }

        // 2. Fallback: direct IPv4 & IPv6 policy routing inspection (works on permissive / older builds)
        val v4Rules = runCommandQuick(listOf("ip", "-4", "rule", "show"))
        val v4Hit = detectFromPolicyRules(v4Rules) { table ->
            runCommandQuick(listOf("ip", "-4", "route", "show", "table", table))
        }
        if (v4Hit.detected) return v4Hit

        val v6Rules = runCommandQuick(listOf("ip", "-6", "rule", "show"))
        val v6Hit = detectFromPolicyRules(v6Rules) { table ->
            runCommandQuick(listOf("ip", "-6", "route", "show", "table", table))
        }
        if (v6Hit.detected) return v6Hit

        // 3. Fallback: detect Root TUN interfaces when Android VpnService reports inactive
        if (!androidVpnActive) {
            val activeIfaces = listUpInterfaceNames()
            val tunHit = detectRootTunInterface(activeIfaces, androidVpnActive = false)
            if (tunHit.detected) return tunHit
        }

        return DetectionResult(detected = false)
    }

    /**
     * Pure-JVM parser for the Root module's `tproxy_probe.txt` snapshot produced by `service.sh`.
     * Combines `ip rule` / `ip route table` detection with `iptables`/`nft` bypass inspection.
     */
    fun parseRootProbeFile(
        content: String,
        appUidOverride: Int? = null
    ): DetectionResult {
        if (content.isBlank()) return DetectionResult(detected = false)

        val sections = HashMap<String, StringBuilder>()
        var currentSection = ""
        for (rawLine in content.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
                currentSection = trimmed.substring(1, trimmed.length - 1).uppercase()
                sections.getOrPut(currentSection) { StringBuilder() }
                continue
            }
            if (currentSection.isNotEmpty()) {
                sections.getOrPut(currentSection) { StringBuilder() }.appendLine(rawLine)
            }
        }

        // Parse app_uid from [META] if not provided by caller
        val metaText = sections["META"]?.toString().orEmpty()
        val metaUid = Regex("""(?m)^\s*app_uid=(\d+)\s*$""").find(metaText)?.groupValues?.get(1)?.toIntOrNull()
        val effectiveUid = appUidOverride ?: metaUid

        // Parse [LO_TABLES] blocks formatted as:
        // TABLE <name>
        // local default dev lo scope host
        val loTables = HashMap<String, StringBuilder>()
        val loSection = sections["LO_TABLES"]?.toString().orEmpty()
        var curTable: String? = null
        for (line in loSection.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("TABLE ", ignoreCase = true)) {
                curTable = t.substring(6).trim()
                if (curTable.isNotEmpty()) {
                    loTables.getOrPut(curTable) { StringBuilder() }
                }
            } else if (!curTable.isNullOrEmpty() && t.isNotEmpty()) {
                loTables.getOrPut(curTable) { StringBuilder() }.appendLine(t)
            }
        }

        val ip4Rules = sections["IP4_RULE"]?.toString().orEmpty()
        val ip6Rules = sections["IP6_RULE"]?.toString().orEmpty()
        val policyHit = detectFromPolicyRules(ip4Rules) { table -> loTables[table]?.toString().orEmpty() }
            .takeIf { it.detected }
            ?: detectFromPolicyRules(ip6Rules) { table -> loTables[table]?.toString().orEmpty() }

        val iptMangle = sections["IPTABLES_MANGLE"]?.toString().orEmpty()
        val nftRules = sections["NFT_RULESET"]?.toString().orEmpty()
        val nfHit = parseNetfilterRules(iptMangle, nftRules, appUid = effectiveUid)

        if (policyHit.detected) {
            val uidBypass = nfHit.appUidBypassed
            val ikeBypass = nfHit.ikeUdpBypassed
            val summary = formatTproxySummary(
                base = "TPROXY (表 ${policyHit.matchedTable})",
                uidBypass = uidBypass,
                ikeBypass = ikeBypass
            )
            return policyHit.copy(
                summary = summary,
                appUidBypassed = uidBypass,
                ikeUdpBypassed = ikeBypass
            )
        }

        if (nfHit.detected) {
            return nfHit
        }

        return DetectionResult(detected = false)
    }

    /**
     * Pure-JVM policy routing analyzer: identifies standard Linux TPROXY routing tables
     * (`fwmark <non-zero> lookup <customTable>` pointing to `local default dev lo`).
     */
    fun detectFromPolicyRules(
        ipRuleOutput: String,
        tableLookup: (table: String) -> String
    ): DetectionResult {
        if (ipRuleOutput.isBlank()) return DetectionResult(detected = false)

        val seenTables = LinkedHashSet<String>()
        for (rawLine in ipRuleOutput.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val match = FWMARK_LOOKUP_REGEX.find(line) ?: continue
            val markStr = match.groupValues[1]
            val table = match.groupValues[3]

            val markVal = parseHexOrDec(markStr)
            if (markVal == 0L) continue
            if (table.lowercase() in RESERVED_SYSTEM_TABLES) continue
            if (!seenTables.add(table)) continue

            val routeTableOut = tableLookup(table)
            if (LOCAL_LO_ROUTE_REGEX.containsMatchIn(routeTableOut)) {
                return DetectionResult(
                    detected = true,
                    kind = ProxyKind.TPROXY_POLICY_ROUTE,
                    summary = "TPROXY (表 $table)",
                    matchedRule = line,
                    matchedTable = table
                )
            }
        }
        return DetectionResult(detected = false)
    }

    /**
     * Pure-JVM Netfilter analyzer for `iptables -t mangle -S` / `nft list ruleset` output.
     * Detects TPROXY rules AND checks whether [appUid] OR IKEv2/ESP UDP 500+4500 are exempted.
     */
    fun parseNetfilterRules(
        iptablesMangle: String,
        nftRuleset: String = "",
        appUid: Int? = null
    ): DetectionResult {
        val hasIptablesTproxy = IPTABLES_TPROXY_REGEX.containsMatchIn(iptablesMangle)
        val hasNftTproxy = NFT_TPROXY_REGEX.containsMatchIn(nftRuleset)

        if (!hasIptablesTproxy && !hasNftTproxy) {
            return DetectionResult(detected = false)
        }

        var iptUidReturn = false
        var iptBypass500 = false
        var iptBypass4500 = false
        for (rawLine in iptablesMangle.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (!IPTABLES_BYPASS_TARGET_REGEX.containsMatchIn(line)) continue
            if (IPTABLES_TPROXY_REGEX.containsMatchIn(line) || IPTABLES_MARK_TARGET_REGEX.containsMatchIn(line)) continue

            if (appUid != null && appUid >= 0 && !iptUidReturn) {
                for (m in IPTABLES_UID_OWNER_REGEX.findAll(line)) {
                    if (m.groupValues[1].isNotEmpty()) continue
                    if (matchesIntOrRange(appUid, m.groupValues[2], m.groupValues[3])) {
                        iptUidReturn = true
                        break
                    }
                }
            }

            val udpMatch = IPTABLES_UDP_PROTO_REGEX.find(line)
            if (udpMatch != null && udpMatch.groupValues[1].isEmpty()) {
                for (m in IPTABLES_DPORT_REGEX.findAll(line)) {
                    if (m.groupValues[1].isNotEmpty()) continue
                    val portSpec = m.groupValues[2]
                    if (!iptBypass500 && matchesPortSpec(500, portSpec, ':')) iptBypass500 = true
                    if (!iptBypass4500 && matchesPortSpec(4500, portSpec, ':')) iptBypass4500 = true
                }
            }
        }

        var nftUidReturn = false
        var nftBypass500 = false
        var nftBypass4500 = false
        for (rawLine in nftRuleset.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (!NFT_BYPASS_VERDICT_REGEX.containsMatchIn(line)) continue
            if (NFT_PROXY_ACTION_REGEX.containsMatchIn(line)) continue

            if (appUid != null && appUid >= 0 && !nftUidReturn) {
                for (m in NFT_SKUID_EXPR_REGEX.findAll(line)) {
                    if (m.groupValues[1].isNotEmpty()) continue
                    val setBody = m.groupValues[2]
                    val matched = if (setBody.isNotEmpty()) {
                        matchesPortSpec(appUid, setBody, '-')
                    } else {
                        matchesIntOrRange(appUid, m.groupValues[3], m.groupValues[4])
                    }
                    if (matched) {
                        nftUidReturn = true
                        break
                    }
                }
            }

            for (m in NFT_UDP_DPORT_EXPR_REGEX.findAll(line)) {
                if (m.groupValues[1].isNotEmpty()) continue
                val setBody = m.groupValues[2]
                if (setBody.isNotEmpty()) {
                    if (!nftBypass500 && matchesPortSpec(500, setBody, '-')) nftBypass500 = true
                    if (!nftBypass4500 && matchesPortSpec(4500, setBody, '-')) nftBypass4500 = true
                } else {
                    if (!nftBypass500 && matchesIntOrRange(500, m.groupValues[3], m.groupValues[4])) nftBypass500 = true
                    if (!nftBypass4500 && matchesIntOrRange(4500, m.groupValues[3], m.groupValues[4])) nftBypass4500 = true
                }
            }
        }

        val uidBypassed = if (appUid != null && appUid >= 0) {
            iptUidReturn || nftUidReturn
        } else {
            null
        }
        val ikeUdpBypassed = (iptBypass500 && iptBypass4500) || (nftBypass500 && nftBypass4500)

        val backend = if (hasNftTproxy && !hasIptablesTproxy) "nftables" else "iptables"
        return DetectionResult(
            detected = true,
            kind = ProxyKind.TPROXY_NETFILTER,
            summary = formatTproxySummary("TPROXY ($backend)", uidBypassed, ikeUdpBypassed),
            matchedRule = backend,
            appUidBypassed = uidBypassed,
            ikeUdpBypassed = ikeUdpBypassed
        )
    }

    private fun matchesIntOrRange(target: Int, startStr: String, endStr: String): Boolean {
        val lo = startStr.trim().toIntOrNull() ?: return false
        if (endStr.isBlank()) return target == lo
        val hi = endStr.trim().toIntOrNull() ?: return false
        return target in minOf(lo, hi)..maxOf(lo, hi)
    }

    private fun matchesPortSpec(target: Int, spec: String, rangeSep: Char): Boolean {
        for (rawToken in spec.split(',')) {
            val token = rawToken.trim()
            if (token.isEmpty()) continue
            val sepIdx = token.indexOf(rangeSep)
            if (sepIdx > 0) {
                val lo = token.substring(0, sepIdx)
                val hi = token.substring(sepIdx + 1)
                if (matchesIntOrRange(target, lo, hi)) return true
            } else if (token.toIntOrNull() == target) {
                return true
            }
        }
        return false
    }

    /**
     * Pure-JVM detector for Root-managed TUN adapters (e.g. Box4Magisk/Mihomo TUN mode)
     * that do not register via Android VpnService.
     */
    fun detectRootTunInterface(
        upInterfaceNames: Collection<String>,
        androidVpnActive: Boolean
    ): DetectionResult {
        if (androidVpnActive) return DetectionResult(detected = false)
        val hit = upInterfaceNames.firstOrNull { name ->
            ROOT_TUN_IFACE_REGEX.matches(name.trim())
        }
        return if (hit != null) {
            DetectionResult(
                detected = true,
                kind = ProxyKind.ROOT_TUN,
                summary = "Root TUN ($hit)",
                matchedRule = hit
            )
        } else {
            DetectionResult(detected = false)
        }
    }

    private fun formatTproxySummary(base: String, uidBypass: Boolean?, ikeBypass: Boolean?): String = when {
        uidBypass == true -> "$base · 已放行本应用"
        ikeBypass == true -> "$base · UDP 500/4500 已放行"
        else -> base
    }

    private fun parseHexOrDec(token: String): Long {
        val clean = token.trim().lowercase()
        return try {
            if (clean.startsWith("0x")) {
                clean.removePrefix("0x").toLong(16)
            } else {
                clean.toLong(10)
            }
        } catch (_: Throwable) {
            0L
        }
    }

    private fun listUpInterfaceNames(): List<String> {
        return try {
            val out = mutableListOf<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (try { nif.isUp && !nif.isLoopback } catch (_: Throwable) { false }) {
                    nif.name?.let { out.add(it) }
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun runCommandQuick(cmd: List<String>, timeoutMs: Long = 1200L): String {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ""
            }
            if (proc.exitValue() != 0) return ""
            var lines = 0
            while (lines < 256) {
                val line = reader.readLine() ?: break
                sb.appendLine(line)
                lines++
            }
            sb.toString()
        } catch (_: Throwable) {
            ""
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }
}
