package io.github.anyims.ike

import io.github.anyims.sim.SimProfileInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress

class IkeCryptoTest {

    @Test
    fun dhKeyAgreementSymmetryAcrossModpAndEcpGroups() {
        for (group in listOf(IkeCrypto.DH_GROUP_2, IkeCrypto.DH_GROUP_14, IkeCrypto.DH_GROUP_19, IkeCrypto.DH_GROUP_20)) {
            val alice = IkeCrypto.generateDhKeyPair(group)
            val bob = IkeCrypto.generateDhKeyPair(group)
            val secretA = alice.computeSharedSecret(bob.publicKeyBytes)
            val secretB = bob.computeSharedSecret(alice.publicKeyBytes)
            assertArrayEquals("DH symmetry failed for group $group", secretA, secretB)
            assertTrue("DH secret should not be all zeroes", secretA.any { it.toInt() != 0 })
        }
    }

    @Test
    fun prfPlusProducesRequestedLengthForAllSupportedPrfs() {
        val key = ByteArray(32) { it.toByte() }
        val seed = "ikev2-test-seed".toByteArray()
        for (prfId in listOf(
            IkeCrypto.PRF_HMAC_SHA1,
            IkeCrypto.PRF_HMAC_SHA2_256,
            IkeCrypto.PRF_HMAC_SHA2_384,
            IkeCrypto.PRF_HMAC_SHA2_512
        )) {
            val out = IkeCrypto.prfPlus(prfId, key, seed, 197)
            assertEquals(197, out.size)
        }
    }

    @Test
    fun ikeSkPayloadEncryptDecryptRoundTripCbcAndGcmAndRejectsTamper() {
        val ni = ByteArray(32) { (it + 1).toByte() }
        val nr = ByteArray(32) { (it + 33).toByte() }
        val shared = ByteArray(32) { (it + 65).toByte() }
        val spiI = ByteArray(8) { (it + 10).toByte() }
        val spiR = ByteArray(8) { (it + 20).toByte() }
        val plaintext = "IKEv2-Inner-Payload-Test-1234567890".toByteArray()

        val suites = listOf(
            IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_CBC, 256, IkeCrypto.PRF_HMAC_SHA2_256, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128, IkeCrypto.DH_GROUP_14),
            IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_CBC, 128, IkeCrypto.PRF_HMAC_SHA1, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96, IkeCrypto.DH_GROUP_14),
            IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_GCM_16, 256, IkeCrypto.PRF_HMAC_SHA2_256, 0, IkeCrypto.DH_GROUP_19),
            IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_GCM_16, 128, IkeCrypto.PRF_HMAC_SHA2_384, 0, IkeCrypto.DH_GROUP_20)
        )

        for (suite in suites) {
            val keys = IkeCrypto.deriveIkeSaKeys(suite, ni, nr, shared, spiI, spiR)

            // Initiator -> Responder
            val pktFromInit = IkeCrypto.buildEncryptedIkeMessage(
                keys = keys, spiI = spiI, spiR = spiR, exchangeType = 35, flags = 0x08,
                messageId = 1, firstInnerPayloadType = 35, innerPlaintext = plaintext, asResponder = false
            )
            val decInit = IkeCrypto.decryptSkOrSkfPayload(keys, pktFromInit, 32, fromInitiator = true)
            assertArrayEquals("Round-trip failed for $suite (I->R)", plaintext, decInit)

            // Responder -> Initiator
            val pktFromResp = IkeCrypto.buildEncryptedIkeMessage(
                keys = keys, spiI = spiI, spiR = spiR, exchangeType = 35, flags = 0x20,
                messageId = 1, firstInnerPayloadType = 36, innerPlaintext = plaintext, asResponder = true
            )
            val decResp = IkeCrypto.decryptSkOrSkfPayload(keys, pktFromResp, 32, fromInitiator = false)
            assertArrayEquals("Round-trip failed for $suite (R->I)", plaintext, decResp)

            // Tampering 1 byte in header (AAD / ICV scope) MUST fail
            val tampered = pktFromResp.copyOf()
            tampered[23] = (tampered[23].toInt() xor 0xFF).toByte()
            try {
                IkeCrypto.decryptSkOrSkfPayload(keys, tampered, 32, fromInitiator = false)
                fail("Expected integrity/AEAD failure for tampered packet on $suite")
            } catch (_: Throwable) {
                // Expected SecurityException or AEADBadTagException
            }
        }
    }

    @Test
    fun selectPreferredRemoteAddrMatchesNetworkIpFamily() {
        val v4 = InetAddress.getByName("198.51.100.10")
        val v6 = InetAddress.getByName("2001:db8::10")
        val both = arrayOf(v6, v4)

        assertEquals(v4, IkeV2EpdgClient.selectPreferredRemoteAddr(both, networkHasIpv4 = true, networkHasIpv6 = false))
        assertEquals(v6, IkeV2EpdgClient.selectPreferredRemoteAddr(both, networkHasIpv4 = false, networkHasIpv6 = true))
        assertEquals(v4, IkeV2EpdgClient.selectPreferredRemoteAddr(both, networkHasIpv4 = true, networkHasIpv6 = true))
    }

    @Test
    fun suiteToStringDistinguishesAeadFromNoneWhenIntegIsZero() {
        val cbcNoneIke = IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_CBC, 256, IkeCrypto.PRF_HMAC_SHA2_256, 0, IkeCrypto.DH_GROUP_14)
        val gcmAeadIke = IkeCrypto.NegotiatedIkeSuite(IkeCrypto.ENCR_AES_GCM_16, 256, IkeCrypto.PRF_HMAC_SHA2_256, 0, IkeCrypto.DH_GROUP_14)
        assertTrue(cbcNoneIke.toString().contains("/ NONE /"))
        assertTrue(gcmAeadIke.toString().contains("/ AEAD /"))

        val cbcNoneChild = IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_CBC, 128, 0)
        val gcmAeadChild = IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_GCM_16, 128, 0)
        assertEquals("ESP-AES-CBC-128 / NONE", cbcNoneChild.toString())
        assertEquals("ESP-AES-GCM-16-128 / AEAD", gcmAeadChild.toString())
    }

    @Test
    fun buildAuthCandidatesCoversDefaultMultiCarrierFallbackMatrix() {
        val profile = SimProfileInfo(
            slotId = 0,
            subId = 5,
            imsi = "234159012345678",
            mcc = "234",
            mnc = "15",
            mncLength = 2
        )
        val defaults = IkeV2EpdgClient.buildAuthCandidates(profile, apnClean = "ims", customNai = "")
        assertEquals(7, defaults.size)
        assertEquals("0234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org", defaults[0].nai)
        assertEquals("ims", defaults[0].idr)
        assertFalse(defaults[0].eapOnlyNotify)

        assertTrue(defaults[1].eapOnlyNotify)
        assertEquals("0234159012345678@wlan.mnc015.mcc234.3gppnetwork.org", defaults[2].nai)
        assertFalse(defaults[2].eapOnlyNotify)
        assertEquals("0234159012345678@wlan.mnc015.mcc234.3gppnetwork.org", defaults[3].nai)
        assertTrue(defaults[3].eapOnlyNotify)
        assertEquals("6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org", defaults[4].nai)
        assertEquals("6234159012345678@wlan.mnc015.mcc234.3gppnetwork.org", defaults[5].nai)
        assertEquals("ims.mnc015.mcc234.gprs", defaults[6].idr)

        // When APN already contains '.', skip appending duplicate OI
        val fqdnApn = IkeV2EpdgClient.buildAuthCandidates(profile, apnClean = "ims.custom.apn", customNai = "")
        assertEquals(6, fqdnApn.size)

        // Custom NAI only tries plain + EAP_ONLY
        val custom = IkeV2EpdgClient.buildAuthCandidates(profile, apnClean = "ims", customNai = "0123@custom.org")
        assertEquals(2, custom.size)
        assertEquals("0123@custom.org", custom[0].nai)
        assertFalse(custom[0].eapOnlyNotify)
        assertEquals("0123@custom.org", custom[1].nai)
        assertTrue(custom[1].eapOnlyNotify)
    }

    @Test
    fun upgradeIdentityForAkaPrimePreservesDomainAndRespectsCustomNai() {
        val wlan0 = "0234159012345678@wlan.mnc015.mcc234.3gppnetwork.org"
        assertEquals(
            "6234159012345678@wlan.mnc015.mcc234.3gppnetwork.org",
            IkeV2EpdgClient.upgradeIdentityForAkaPrime(wlan0, allowPrimePrefixUpgrade = true)
        )
        assertEquals(
            wlan0,
            IkeV2EpdgClient.upgradeIdentityForAkaPrime(wlan0, allowPrimePrefixUpgrade = false)
        )
        val alreadyPrime = "6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org"
        assertEquals(
            alreadyPrime,
            IkeV2EpdgClient.upgradeIdentityForAkaPrime(alreadyPrime, allowPrimePrefixUpgrade = true)
        )
    }
}
