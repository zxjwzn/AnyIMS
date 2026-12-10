package io.github.anyims.net

import android.net.Network
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM + Android-safe carrier VoWiFi ePDG availability oracle.
 *
 * Distinguishes carriers that genuinely do NOT publish a public 3GPP ePDG FQDN
 * (e.g. China Mobile 460/02 -> `epdg.epc.mnc002.mcc460.pub.3gppnetwork.org` NXDOMAIN)
 * from transient local DNS outages or offline/captive-portal states by verifying at least
 * one globally reachable control domain resolves cleanly on the same validated network.
 */
object CarrierEpdgSupportChecker {

    enum class EpdgSupportVerdict {
        SUPPORTED,
        UNSUPPORTED_NO_EPDG,
        UNKNOWN_TRANSIENT
    }

    data class SupportCheckResult(
        val verdict: EpdgSupportVerdict,
        val fqdn: String,
        val resolvedIps: List<String> = emptyList(),
        val detail: String = ""
    )

    internal val CONTROL_DOMAINS = listOf("dns.alidns.com", "one.one.one.one")

    private val probeExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "AnyIMS-EpdgDnsProbe").apply { isDaemon = true }
    }

    /**
     * Derives the standard 3GPP TS 23.003 ePDG FQDN for a given SIM MCC/MNC.
     * Returns null if MCC/MNC are missing or invalid.
     */
    fun build3gppEpdgFqdn(mcc: String, mnc: String): String? {
        val cleanMcc = mcc.trim()
        val cleanMnc = mnc.trim()
        if (cleanMcc.length != 3 || !cleanMcc.all { it in '0'..'9' }) return null
        if (cleanMnc.length !in 2..3 || !cleanMnc.all { it in '0'..'9' }) return null
        val mnc3 = cleanMnc.padStart(3, '0')
        return "epdg.epc.mnc$mnc3.mcc$cleanMcc.pub.3gppnetwork.org"
    }

    /**
     * Pure-JVM decision logic: safe to call with fake resolvers in unit tests.
     */
    fun evaluateSupport(
        epdgFqdn: String,
        hasValidatedNetwork: Boolean,
        resolver: (String) -> List<String>
    ): SupportCheckResult {
        val fqdn = epdgFqdn.trim()
        if (fqdn.isEmpty() || !hasValidatedNetwork) {
            return SupportCheckResult(
                verdict = EpdgSupportVerdict.UNKNOWN_TRANSIENT,
                fqdn = fqdn,
                detail = if (fqdn.isEmpty()) "missing fqdn" else "no validated network"
            )
        }

        val epdgFailure: Throwable? = try {
            val ips = resolver(fqdn).filter { it.isNotBlank() }
            if (ips.isNotEmpty()) {
                return SupportCheckResult(
                    verdict = EpdgSupportVerdict.SUPPORTED,
                    fqdn = fqdn,
                    resolvedIps = ips,
                    detail = "resolved ${ips.size} addr(s)"
                )
            }
            UnknownHostException("Empty DNS response for $fqdn")
        } catch (uhe: UnknownHostException) {
            uhe
        } catch (t: Throwable) {
            // Non-NXDOMAIN error (timeout, security, interruption) -> treat as transient!
            return SupportCheckResult(
                verdict = EpdgSupportVerdict.UNKNOWN_TRANSIENT,
                fqdn = fqdn,
                detail = "${t.javaClass.simpleName}: ${t.message}"
            )
        }

        // ePDG lookup returned NXDOMAIN / NODATA -> confirm DNS itself is healthy using control domains
        val controlResolved = CONTROL_DOMAINS.any { ctrl ->
            try {
                resolver(ctrl).any { it.isNotBlank() }
            } catch (_: Throwable) {
                false
            }
        }

        return if (controlResolved) {
            SupportCheckResult(
                verdict = EpdgSupportVerdict.UNSUPPORTED_NO_EPDG,
                fqdn = fqdn,
                detail = epdgFailure?.message ?: "NXDOMAIN"
            )
        } else {
            SupportCheckResult(
                verdict = EpdgSupportVerdict.UNKNOWN_TRANSIENT,
                fqdn = fqdn,
                detail = "control DNS also failed"
            )
        }
    }

    /**
     * Runtime Android probe bounded by [timeoutMs] so slow DNS never stalls UI or actor threads.
     */
    fun checkRuntime(
        epdgFqdn: String,
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot,
        bypassVpn: Boolean = true,
        timeoutMs: Long = 2_500L
    ): SupportCheckResult {
        val validatedNet = listOfNotNull(snapshot.bestWifi, snapshot.bestEthernet, snapshot.bestCellular)
            .firstOrNull { it.hasInternet && !it.isCaptivePortal && it.isValidated }
        if (validatedNet == null) {
            return SupportCheckResult(
                verdict = EpdgSupportVerdict.UNKNOWN_TRANSIENT,
                fqdn = epdgFqdn,
                detail = "no validated network"
            )
        }

        val boundNet: Network? = if (bypassVpn) validatedNet.network else null
        val future = probeExecutor.submit(Callable {
            evaluateSupport(
                epdgFqdn = epdgFqdn,
                hasValidatedNetwork = true,
                resolver = { host -> resolveHost(host, boundNet) }
            )
        })

        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            future.cancel(true)
            SupportCheckResult(
                verdict = EpdgSupportVerdict.UNKNOWN_TRANSIENT,
                fqdn = epdgFqdn,
                detail = "probe timeout/aborted: ${t.javaClass.simpleName}"
            )
        }
    }

    private fun resolveHost(host: String, boundNetwork: Network?): List<String> {
        val addrs = if (boundNetwork != null) {
            try {
                boundNetwork.getAllByName(host)
            } catch (uhe: UnknownHostException) {
                // Re-verify via system DNS only if bound network isn't the sole path;
                // if both throw UnknownHostException, propagate it cleanly.
                InetAddress.getAllByName(host)
            }
        } else {
            InetAddress.getAllByName(host)
        }
        return addrs.mapNotNull { it.hostAddress }
    }
}
