package io.github.anyims.ike

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EapAkaCryptoTest {

    private val identity = "0234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org"
    private val ck = ByteArray(16) { (0x10 + it).toByte() }
    private val ik = ByteArray(16) { (0x20 + it).toByte() }
    private val autn = ByteArray(16) { (0x30 + it).toByte() }
    private val res = ByteArray(8) { (0x40 + it).toByte() }

    @Test
    fun eapAkaAndAkaPrimeDeriveExpectedLengthsAndDistinctKeys() {
        val akaKeys = EapAkaCrypto.deriveEapAkaKeys(identity, ck, ik)
        assertEquals(16, akaKeys.kEncr.size)
        assertEquals(16, akaKeys.kAut.size)
        assertEquals(64, akaKeys.msk.size)
        assertEquals(64, akaKeys.emsk.size)
        assertFalse(akaKeys.isPrime)

        val primeKeys = EapAkaCrypto.deriveEapAkaPrimeKeys(
            "6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org",
            ck,
            ik,
            autn,
            "WLAN".toByteArray(Charsets.US_ASCII)
        )
        assertEquals(16, primeKeys.kEncr.size)
        assertEquals(32, primeKeys.kAut.size)
        assertEquals(64, primeKeys.msk.size)
        assertEquals(64, primeKeys.emsk.size)
        assertTrue(primeKeys.isPrime)
        assertFalse(akaKeys.msk.contentEquals(primeKeys.msk))
    }

    @Test
    fun fips1862PrfIsDeterministicAndProducesUniqueBlocks() {
        val mk = ByteArray(20) { (it * 7 + 3).toByte() }
        val out1 = EapAkaCrypto.fips1862Prf(mk, 160)
        val out2 = EapAkaCrypto.fips1862Prf(mk, 160)
        assertArrayEquals(out1, out2)
        // First 20-byte block != second 20-byte block
        assertFalse(out1.copyOfRange(0, 20).contentEquals(out1.copyOfRange(20, 40)))
    }

    @Test
    fun challengeResponseMacVerifiesAndDetectsTamperingForBothAkaAndAkaPrime() {
        val akaKeys = EapAkaCrypto.deriveEapAkaKeys(identity, ck, ik)
        val akaResp = EapAkaCrypto.buildAkaChallengeResponse(7, EapAkaCrypto.EAP_TYPE_AKA, res, akaKeys)
        val parsedAka = EapAkaCrypto.parseEap(akaResp)
        assertEquals(EapAkaCrypto.EAP_CODE_RESPONSE, parsedAka.code)
        assertEquals(7, parsedAka.identifier)
        assertEquals(EapAkaCrypto.EAP_TYPE_AKA, parsedAka.type)
        assertEquals(EapAkaCrypto.SUBTYPE_AKA_CHALLENGE, parsedAka.subtype)
        assertTrue(EapAkaCrypto.verifyAtMac(parsedAka, akaKeys))

        // Flip 1 bit in AT_RES -> MAC verification must fail
        val tamperedAka = akaResp.copyOf()
        tamperedAka[12] = (tamperedAka[12].toInt() xor 0x01).toByte()
        assertFalse(EapAkaCrypto.verifyAtMac(EapAkaCrypto.parseEap(tamperedAka), akaKeys))

        // Same check for EAP-AKA' (HMAC-SHA256-128)
        val primeKeys = EapAkaCrypto.deriveEapAkaPrimeKeys(
            "6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org",
            ck, ik, autn, "WLAN".toByteArray(Charsets.US_ASCII)
        )
        val primeResp = EapAkaCrypto.buildAkaChallengeResponse(9, EapAkaCrypto.EAP_TYPE_AKA_PRIME, res, primeKeys)
        val parsedPrime = EapAkaCrypto.parseEap(primeResp)
        assertTrue(EapAkaCrypto.verifyAtMac(parsedPrime, primeKeys))
        assertFalse(EapAkaCrypto.verifyAtMac(parsedPrime, akaKeys))
    }

    @Test
    fun identitySyncFailureAndNotificationPacketsRoundTrip() {
        val idPkt = EapAkaCrypto.parseEap(EapAkaCrypto.buildAkaIdentityResponse(3, EapAkaCrypto.EAP_TYPE_AKA, identity))
        assertEquals(EapAkaCrypto.SUBTYPE_AKA_IDENTITY, idPkt.subtype)
        assertNotNull(idPkt.attributes[EapAkaCrypto.AT_IDENTITY])

        val auts = ByteArray(14) { (0x55 + it).toByte() }
        val syncPkt = EapAkaCrypto.parseEap(EapAkaCrypto.buildAkaSyncFailureResponse(4, EapAkaCrypto.EAP_TYPE_AKA, auts))
        assertEquals(EapAkaCrypto.SUBTYPE_AKA_SYNC_FAILURE, syncPkt.subtype)
        assertArrayEquals(auts, syncPkt.attributes[EapAkaCrypto.AT_AUTS])

        val notifPkt = EapAkaCrypto.parseEap(EapAkaCrypto.buildAkaNotificationResponse(5, EapAkaCrypto.EAP_TYPE_AKA))
        assertEquals(EapAkaCrypto.SUBTYPE_AKA_NOTIFICATION, notifPkt.subtype)
    }
}
