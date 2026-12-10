package io.github.anyims.ui

import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.ui.model.SlotConfigValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotConfigValidatorTest {

    @Test
    fun epdgHostAcceptsBlankValidFqdnIpv4AndBracketlessIpv6() {
        val validHosts = listOf(
            "",
            "   ",
            "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            "  epdg.example.com  ",
            "a.b.co",
            "my-epdg-01.carrier-ims.net",
            "${"a".repeat(63)}.example.com",
            "1.2.3.4",
            "192.168.0.1",
            "0.0.0.0",
            "255.255.255.255",
            "2001:db8::1",
            "::1",
            "::",
            "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "FE80::1",
            "1:2:3:4:5:6:7::",
            "::ffff:192.0.2.128",
            "2001:db8:0:0:0:0:192.0.2.1",
            "2001:db8::192.0.2.1"
        )
        for (host in validHosts) {
            assertNull("Expected valid ePDG host: '$host'", SlotConfigValidator.validateEpdgHost(host))
        }
    }

    @Test
    fun epdgHostRejectsSchemesPathsSpacesBracketsPortsAndMalformedValues() {
        val invalidHosts = listOf(
            // Schemes, paths, queries, fragments
            "https://epdg.example.com",
            "http://1.2.3.4",
            "epdg.example.com/path",
            "epdg.example.com?foo=1",
            "epdg.example.com#section",
            // Internal whitespace
            "epdg .example.com",
            "1.2.3.4 5",
            "epdg\t.example.com",
            // Bracketed IPv6 & ports
            "[2001:db8::1]",
            "epdg.example.com:500",
            "1.2.3.4:4500",
            // Malformed IPv4
            "256.1.1.1",
            "999.999.999.999",
            "01.2.3.4",
            "1.2.3",
            "1.2.3.4.5",
            "1.2.3.4.",
            // Malformed IPv6
            "2001::db8::1",
            "2001:::1",
            ":2001:db8::1",
            "2001:db8::1:",
            "2001:db8:gggg::1",
            "2001:db8:12345::1",
            "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7::8",
            "2001:db8:192.0.2.1::",
            "fe80::1%wlan0",
            // Malformed FQDN & illegal chars
            "localhost",
            ".epdg.example.com",
            "epdg.example.com.",
            "epdg..example.com",
            "-epdg.example.com",
            "epdg-.example.com",
            "epdg_1.example.com",
            "epdg!.example.com",
            "epdg.example.c",
            "${"a".repeat(64)}.example.com",
            "${"a".repeat(60)}.${"b".repeat(60)}.${"c".repeat(60)}.${"d".repeat(60)}.${"e".repeat(20)}.com"
        )
        for (host in invalidHosts) {
            assertNotNull("Expected invalid ePDG host: '$host'", SlotConfigValidator.validateEpdgHost(host))
        }
    }

    @Test
    fun apnValidationEnforcesNonBlankLengthAndAllowedCharset() {
        val validApns = listOf(
            "ims",
            "  ims  ",
            "IMS",
            "ims.mnc015.mcc234.gprs",
            "my-ims-apn1",
            "a",
            "a".repeat(64)
        )
        for (apn in validApns) {
            assertNull("Expected valid APN: '$apn'", SlotConfigValidator.validateApn(apn))
        }

        val invalidApns = listOf(
            "",
            "   ",
            "a".repeat(65),
            "ims net",
            "ims\tnet",
            "ims_apn",
            "ims/1",
            "ims@carrier",
            ".ims",
            "ims.",
            "-ims",
            "ims-",
            "ims..net"
        )
        for (apn in invalidApns) {
            assertNotNull("Expected invalid APN: '$apn'", SlotConfigValidator.validateApn(apn))
        }
    }

    @Test
    fun naiValidationAcceptsBlankAndValid3gppNaiAndRejectsMalformedValues() {
        val validNais = listOf(
            "",
            "   ",
            "0234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org",
            "6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org",
            "234159012345678@ims.mnc015.mcc234.3gppnetwork.org",
            "user_1+tag-2.a@ims.example.com",
            "  user@ims.example.com  "
        )
        for (nai in validNais) {
            assertNull("Expected valid NAI: '$nai'", SlotConfigValidator.validateNai(nai))
        }

        val invalidNais = listOf(
            "234159012345678",
            "a@b@example.com",
            "@ims.example.com",
            "user@",
            "user @ims.example.com",
            "user@ims .example.com",
            "user\$name@ims.example.com",
            "user@localhost",
            "user@bad_domain.com",
            "user@999.1.1.1",
            "${"u".repeat(129)}@ims.example.com",
            "${"u".repeat(120)}@${"a".repeat(60)}.${"b".repeat(60)}.${"c".repeat(20)}.com"
        )
        for (nai in invalidNais) {
            assertNotNull("Expected invalid NAI: '$nai'", SlotConfigValidator.validateNai(nai))
        }
    }

    @Test
    fun smscValidationAcceptsBlankE164And3gppHexAndRejectsInvalidInputs() {
        val validSmscs = listOf(
            "",
            "   ",
            "+447785016005",
            "  +447785016005  ",
            "447785016005",
            "+12345",
            "123456789012345678",
            "0791447758100650",
            "0891683108200505F0",
            "0891683108200505f0"
        )
        for (smsc in validSmscs) {
            assertNull("Expected valid SMSC: '$smsc'", SlotConfigValidator.validateSmsc(smsc))
        }

        val invalidSmscs = listOf(
            "abc",
            "+44abc016005",
            "+123",
            "1234",
            "+1",
            "+1234567890123456789",
            "1234567890123456789",
            "+44 7785 016005",
            "+44-7785-016005",
            "++447785016005",
            "07914477581006F",
            "0791F",
            "06914477581060F5",
            "07014477581060F5",
            "079144775810605F",
            "07914477F8106050",
            "0191",
            "0291F5"
        )
        for (smsc in invalidSmscs) {
            assertNotNull("Expected invalid SMSC: '$smsc'", SlotConfigValidator.validateSmsc(smsc))
        }

        // Direct internal hex-PDU verification
        assertTrue(SlotConfigValidator.isValidHexSmsc("0791447758100650"))
        assertTrue(SlotConfigValidator.isValidHexSmsc("0891683108200505F0"))
        assertFalse(SlotConfigValidator.isValidHexSmsc("0691447758100650")) // declared length mismatch
        assertFalse(SlotConfigValidator.isValidHexSmsc("+447785016005"))
    }

    @Test
    fun aggregateValidateAndSlotConfigOverloadReportPerFieldErrorsIndependently() {
        val defaultCfg = AnyImsConfigStore.SlotConfig(slotId = 0)
        val okRes = SlotConfigValidator.validate(defaultCfg)
        assertTrue(okRes.isValid)
        assertNull(okRes.epdgError)
        assertNull(okRes.apnError)
        assertNull(okRes.naiError)
        assertNull(okRes.smscError)

        val badRes = SlotConfigValidator.validate(
            epdgHost = "https://bad.host",
            apn = "",
            nai = "missing-at-sign",
            smsc = "not-a-smsc"
        )
        assertFalse(badRes.isValid)
        assertNotNull(badRes.epdgError)
        assertNotNull(badRes.apnError)
        assertNotNull(badRes.naiError)
        assertNotNull(badRes.smscError)

        val partialBadCfg = defaultCfg.copy(
            epdgHostOverride = "epdg.epc.mnc015.mcc234.pub.3gppnetwork.org",
            apn = "ims",
            naiOverride = "invalid nai",
            smscOverride = "+447785016005"
        )
        val partialRes = SlotConfigValidator.validate(partialBadCfg)
        assertFalse(partialRes.isValid)
        assertNull(partialRes.epdgError)
        assertNull(partialRes.apnError)
        assertNotNull(partialRes.naiError)
        assertNull(partialRes.smscError)
    }
}
