package io.github.anyims.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class CarrierEpdgSupportCheckerTest {

    @Test
    fun build3gppEpdgFqdnPadsTwoDigitMncAndRejectsInvalidPlmn() {
        assertEquals(
            "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            CarrierEpdgSupportChecker.build3gppEpdgFqdn("234", "15")
        )
        assertEquals(
            "epdg.epc.mnc002.mcc460.pub.3gppnetwork.org",
            CarrierEpdgSupportChecker.build3gppEpdgFqdn("460", "02")
        )
        assertEquals(
            "epdg.epc.mnc260.mcc310.pub.3gppnetwork.org",
            CarrierEpdgSupportChecker.build3gppEpdgFqdn("310", "260")
        )
        assertNull(CarrierEpdgSupportChecker.build3gppEpdgFqdn("", "15"))
        assertNull(CarrierEpdgSupportChecker.build3gppEpdgFqdn("46", "02"))
        assertNull(CarrierEpdgSupportChecker.build3gppEpdgFqdn("460", "2"))
        assertNull(CarrierEpdgSupportChecker.build3gppEpdgFqdn("abc", "02"))
    }

    @Test
    fun evaluateSupportDistinguishesSupportedCarrierFromConfirmedNxdomainAndDnsOutage() {
        // 1. Supported carrier (e.g., Vodafone UK) -> SUPPORTED
        val supported = CarrierEpdgSupportChecker.evaluateSupport(
            epdgFqdn = "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            hasValidatedNetwork = true
        ) { host ->
            if (host.contains("mcc234")) listOf("148.252.188.96") else emptyList()
        }
        assertEquals(CarrierEpdgSupportChecker.EpdgSupportVerdict.SUPPORTED, supported.verdict)
        assertTrue(supported.resolvedIps.contains("148.252.188.96"))

        // 2. Unsupported carrier (China Mobile NXDOMAIN) while control DNS resolves -> UNSUPPORTED_NO_EPDG
        val unsupported = CarrierEpdgSupportChecker.evaluateSupport(
            epdgFqdn = "epdg.epc.mnc002.mcc460.pub.3gppnetwork.org",
            hasValidatedNetwork = true
        ) { host ->
            when (host) {
                "epdg.epc.mnc002.mcc460.pub.3gppnetwork.org" -> throw UnknownHostException("NXDOMAIN")
                "dns.alidns.com" -> listOf("223.5.5.5")
                else -> throw UnknownHostException("unknown")
            }
        }
        assertEquals(CarrierEpdgSupportChecker.EpdgSupportVerdict.UNSUPPORTED_NO_EPDG, unsupported.verdict)

        // 3. Local DNS outage: BOTH carrier ePDG AND control domains fail -> UNKNOWN_TRANSIENT (zero false reject!)
        val dnsOutage = CarrierEpdgSupportChecker.evaluateSupport(
            epdgFqdn = "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            hasValidatedNetwork = true
        ) { _ ->
            throw UnknownHostException("DNS server unreachable")
        }
        assertEquals(CarrierEpdgSupportChecker.EpdgSupportVerdict.UNKNOWN_TRANSIENT, dnsOutage.verdict)

        // 4. Offline or unvalidated captive-portal network -> UNKNOWN_TRANSIENT (never reject while offline!)
        val offline = CarrierEpdgSupportChecker.evaluateSupport(
            epdgFqdn = "epdg.epc.mnc002.mcc460.pub.3gppnetwork.org",
            hasValidatedNetwork = false
        ) { _ ->
            throw AssertionError("Resolver should not even be invoked without validated network")
        }
        assertEquals(CarrierEpdgSupportChecker.EpdgSupportVerdict.UNKNOWN_TRANSIENT, offline.verdict)

        // 5. Non-NXDOMAIN transient exception (e.g. SecurityException/timeout) -> UNKNOWN_TRANSIENT
        val transientErr = CarrierEpdgSupportChecker.evaluateSupport(
            epdgFqdn = "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            hasValidatedNetwork = true
        ) { _ ->
            throw IllegalStateException("Transient socket failure")
        }
        assertEquals(CarrierEpdgSupportChecker.EpdgSupportVerdict.UNKNOWN_TRANSIENT, transientErr.verdict)
    }
}
