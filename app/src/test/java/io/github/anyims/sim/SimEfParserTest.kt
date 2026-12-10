package io.github.anyims.sim

import io.github.anyims.util.HexUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimEfParserTest {

    @Test
    fun decodeImsiForVodafoneUkAndChinaMobile() {
        // Vodafone UK 234159012345678 -> len=08, first nibble=2 with parity bit (0x29), then 34->43, 15->51, 90->09, 12->21, 34->43, 56->65, 78->87
        val vfRaw = HexUtils.hexToBytes("08 29 43 51 09 21 43 65 87")
        assertEquals("234159012345678", SimEfParser.decodeImsi(vfRaw))

        // China Mobile 460021234567890
        val cmccRaw = HexUtils.hexToBytes("08 49 06 20 21 43 65 87 09")
        assertEquals("460021234567890", SimEfParser.decodeImsi(cmccRaw))
    }

    @Test
    fun inferMncLengthFromEfAdAndMccFallback() {
        // EF_AD byte[3] low nibble = 2 or 3
        assertEquals(2, SimEfParser.inferMncLength("234", byteArrayOf(0x00, 0x00, 0x00, 0x02)))
        assertEquals(3, SimEfParser.inferMncLength("310", byteArrayOf(0x00, 0x00, 0x00, 0x03)))
        // Missing EF_AD falls back to MCC table (310 US = 3 digits, 234 UK = 2 digits)
        assertEquals(3, SimEfParser.inferMncLength("310", null))
        assertEquals(2, SimEfParser.inferMncLength("234", null))
    }

    @Test
    fun decodeIsimTlvStrings() {
        val domain = "ims.mnc015.mcc234.3gppnetwork.org"
        val domainBytes = domain.toByteArray(Charsets.UTF_8)
        val raw = byteArrayOf(0x80.toByte(), domainBytes.size.toByte()) + domainBytes + byteArrayOf(0xFF.toByte(), 0xFF.toByte())
        assertEquals(domain, SimEfParser.decodeIsimTlvString(raw))
        assertNull(SimEfParser.decodeIsimTlvString(byteArrayOf(0x81.toByte(), 0x03, 0x41, 0x42, 0x43)))
        assertNull(SimEfParser.decodeIsimTlvString(byteArrayOf(0x80.toByte(), 0x10, 0x41))) // truncated
    }

    @Test
    fun decodeSmscFromEfSmspAndMsisdnFromEfMsisdn() {
        // 28-byte EF_SMSP record (alpha prefix = 0 bytes)
        val smsp = ByteArray(28) { 0xFF.toByte() }
        smsp[0] = 0xFD.toByte() // bit 1 == 0 -> SC-Address present
        // SC-Address at offset 13: len=7, TON/NPI=0x91 (+), digits 447785016005 -> 44 77 58 10 06 50
        val sc = HexUtils.hexToBytes("07 91 44 77 58 10 06 50")
        System.arraycopy(sc, 0, smsp, 13, sc.size)
        assertEquals("+447785016005", SimEfParser.decodeSmscFromEfSmsp(smsp))

        // Bit 1 == 1 means SC-Address absent
        smsp[0] = 0xFF.toByte()
        assertNull(SimEfParser.decodeSmscFromEfSmsp(smsp))

        // EF_MSISDN (10 alpha bytes + 14 trailing bytes)
        val msisdnRec = ByteArray(24) { 0xFF.toByte() }
        val msisdnData = HexUtils.hexToBytes("07 91 44 77 00 09 10 32")
        System.arraycopy(msisdnData, 0, msisdnRec, 10, msisdnData.size)
        assertEquals("+447700900123", SimEfParser.decodeMsisdnFromEfMsisdn(msisdnRec))
    }

    @Test
    fun parseAkaResponseDataSuccessSyncFailureAndErrors() {
        val res = ByteArray(8) { (it + 1).toByte() }
        val ck = ByteArray(16) { (it + 0x10).toByte() }
        val ik = ByteArray(16) { (it + 0x20).toByte() }
        val successPayload = byteArrayOf(0xDB.toByte(), 8) + res + byteArrayOf(16) + ck + byteArrayOf(16) + ik

        val parsed = SimEfParser.parseAkaResponseData(successPayload, "USIM")
        assertTrue(parsed is AkaAuthResult.Success)
        val ok = parsed as AkaAuthResult.Success
        assertArrayEquals(res, ok.res)
        assertArrayEquals(ck, ok.ck)
        assertArrayEquals(ik, ok.ik)

        val auts = ByteArray(14) { (0xA0 + it).toByte() }
        val syncPayload = byteArrayOf(0xDC.toByte(), 14) + auts
        val parsedSync = SimEfParser.parseAkaResponseData(syncPayload, "USIM")
        assertTrue(parsedSync is AkaAuthResult.SyncFailure)
        assertArrayEquals(auts, (parsedSync as AkaAuthResult.SyncFailure).auts)

        // Truncated 0xDB returns Error cleanly instead of crashing
        val truncated = byteArrayOf(0xDB.toByte(), 8, 1, 2, 3)
        assertTrue(SimEfParser.parseAkaResponseData(truncated, "USIM") is AkaAuthResult.Error)
        // Unknown tag
        assertTrue(SimEfParser.parseAkaResponseData(byteArrayOf(0x99.toByte(), 0x00), "USIM") is AkaAuthResult.Error)
    }

    @Test
    fun simProfileDerived3gppIdentities() {
        val profile = SimProfileInfo(
            slotId = 0,
            subId = 5,
            imsi = "234159012345678",
            mcc = "234",
            mnc = "15",
            mncLength = 2
        )
        assertEquals("015", profile.mnc3)
        assertEquals("epdg.epc.mnc015.mcc234.pub.3gppnetwork.org", profile.defaultEpdgFqdn)
        assertEquals("0234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org", profile.defaultEapAkaNai)
        assertEquals("6234159012345678@nai.epc.mnc015.mcc234.3gppnetwork.org", profile.defaultEapAkaPrimeNai)
        assertEquals("ims.mnc015.mcc234.3gppnetwork.org", profile.imsDomain)
        assertEquals("234159012345678@ims.mnc015.mcc234.3gppnetwork.org", profile.imsImpi)
        assertEquals("sip:234159012345678@ims.mnc015.mcc234.3gppnetwork.org", profile.imsImpu)

        // ISIM values override derived defaults
        val withIsim = profile.copy(
            hasIsim = true,
            isimDomain = "ims.vodafone.co.uk",
            isimImpi = "custom@ims.vodafone.co.uk",
            isimImpu = "sip:custom@ims.vodafone.co.uk"
        )
        assertEquals("ims.vodafone.co.uk", withIsim.imsDomain)
        assertEquals("custom@ims.vodafone.co.uk", withIsim.imsImpi)
        assertEquals("sip:custom@ims.vodafone.co.uk", withIsim.imsImpu)
    }
}
