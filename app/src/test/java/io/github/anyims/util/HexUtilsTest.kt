package io.github.anyims.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HexUtilsTest {

    @Test
    fun hexRoundTripHandlesSpacesAndColons() {
        val raw = HexUtils.hexToBytes("00 88:00 81:22 FF")
        assertArrayEquals(byteArrayOf(0x00, 0x88.toByte(), 0x00, 0x81.toByte(), 0x22, 0xFF.toByte()), raw)
        assertEquals("0088008122FF", HexUtils.bytesToHex(raw))
        assertEquals("", HexUtils.bytesToHex(ByteArray(0)))
        assertEquals("null", HexUtils.bytesToHex(null))
    }

    @Test(expected = IllegalArgumentException::class)
    fun hexToBytesRejectsOddLength() {
        HexUtils.hexToBytes("ABC")
    }

    @Test
    fun statusWordExtraction() {
        assertEquals("9000", HexUtils.getStatusWord(byteArrayOf(0x01, 0x90.toByte(), 0x00)))
        assertEquals("612E", HexUtils.getStatusWord(byteArrayOf(0x61, 0x2E)))
        assertEquals("N/A", HexUtils.getStatusWord(byteArrayOf(0x90.toByte())))
        assertEquals("N/A", HexUtils.getStatusWord(null))
    }

    @Test
    fun privacyMaskingHidesMiddleImsiDigits() {
        val imsi = "234159123456789"
        val masked = HexUtils.maskImsi(imsi)
        assertEquals("234159******789", masked)
        assertFalse(masked.contains("123456"))

        val nai = "0234159123456789@nai.epc.mnc015.mcc234.3gppnetwork.org"
        val maskedNai = HexUtils.maskNaiOrSip(nai)
        assertEquals("023415******789@nai.epc.mnc015.mcc234.3gppnetwork.org", maskedNai)
        assertFalse(maskedNai.contains("123456"))

        assertEquals("IMSI=234159******789 ok", HexUtils.maskImsiInText("IMSI=$imsi ok", imsi))
        assertEquals("(empty)", HexUtils.maskImsi(""))
        assertEquals("***", HexUtils.maskImsi("12345"))
    }
}
