package io.github.anyims.sim

import io.github.anyims.util.HexUtils
import java.io.Closeable

/**
 * Pure JVM SIM profile models, AKA result types, client interface, and 3GPP EF parsers.
 */
data class SimProfileInfo(
    val slotId: Int,
    val subId: Int,
    val imsi: String,
    val mcc: String,
    val mnc: String,
    val mncLength: Int,
    val hasIsim: Boolean = false,
    val isimImpi: String? = null,
    val isimDomain: String? = null,
    val isimImpu: String? = null,
    val smscNumber: String? = null,
    val msisdn: String? = null
) {
    val mnc3: String get() = mnc.padStart(3, '0')
    val defaultEpdgFqdn: String get() = "epdg.epc.mnc$mnc3.mcc$mcc.pub.3gppnetwork.org"
    val defaultEapAkaNai: String get() = "0$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val defaultEapAkaPrimeNai: String get() = "6$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"

    // 3GPP TS 23.003 IMS identities (prefer ISIM values; fall back to IMSI-derived identities)
    val imsDomain: String get() = isimDomain?.takeIf { it.isNotBlank() } ?: "ims.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val imsImpi: String get() = isimImpi?.takeIf { it.isNotBlank() } ?: "$imsi@$imsDomain"
    val imsImpu: String get() = isimImpu?.takeIf { it.isNotBlank() } ?: "sip:$imsi@$imsDomain"
}

sealed class AkaAuthResult {
    data class Success(val res: ByteArray, val ck: ByteArray, val ik: ByteArray) : AkaAuthResult()
    data class SyncFailure(val auts: ByteArray) : AkaAuthResult()
    data class Error(val sw: String, val rawHex: String, val message: String) : AkaAuthResult()
}

interface SimAkaClient : Closeable {
    fun readProfileInfo(log: (String) -> Unit): SimProfileInfo?
    fun authenticateEpdgAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult
    fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult
    override fun close() {}
}

/**
 * Pure JVM 3GPP TS 31.102 / TS 31.103 SIM EF & AKA response parsers (100% unit-testable).
 */
object SimEfParser {

    val THREE_DIGIT_MNC_MCCS = setOf(
        "302", "310", "311", "312", "313", "316", "334", "338", "342", "344",
        "346", "348", "350", "352", "354", "356", "358", "360", "365", "366",
        "376", "708", "722", "732"
    )

    fun decodeImsi(raw: ByteArray): String {
        if (raw.size < 2) return ""
        val byteLen = raw[0].toInt() and 0xFF
        val maxIdx = minOf(byteLen, raw.size - 1)
        val sb = StringBuilder()
        val firstDigit = (raw[1].toInt() ushr 4) and 0x0F
        if (firstDigit in 0..9) sb.append(firstDigit)
        for (i in 2..maxIdx) {
            val b = raw[i].toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo)
            if (hi in 0..9) sb.append(hi)
        }
        return sb.toString()
    }

    fun inferMncLength(mcc: String, efAdRaw: ByteArray?): Int {
        if (efAdRaw != null && efAdRaw.size >= 4) {
            val v = efAdRaw[3].toInt() and 0x0F
            if (v == 2 || v == 3) return v
        }
        return if (mcc in THREE_DIGIT_MNC_MCCS) 3 else 2
    }

    /**
     * Parses 3GPP TS 31.103 ISIM TLV string (Tag 0x80 + length + UTF-8 text).
     */
    fun decodeIsimTlvString(raw: ByteArray?): String? {
        if (raw == null || raw.size < 3) return null
        if ((raw[0].toInt() and 0xFF) != 0x80) return null
        val len = raw[1].toInt() and 0xFF
        if (len == 0 || 2 + len > raw.size) return null
        return String(raw.copyOfRange(2, 2 + len), Charsets.UTF_8).trim().ifEmpty { null }
    }

    /**
     * Parses SC-Address (SMSC) from USIM EF_SMSP (6F42) record.
     */
    fun decodeSmscFromEfSmsp(rec: ByteArray?): String? {
        if (rec == null || rec.size < 28) return null
        val base = rec.size - 28
        val paramInd = rec[base].toInt() and 0xFF
        // Bit 1 == 0 means SC-Address present
        if ((paramInd and 0x02) != 0) return null
        val scStart = base + 13
        val scLen = rec[scStart].toInt() and 0xFF
        if (scLen < 2 || scLen > 11 || scStart + 1 + scLen > rec.size) return null
        val tonNpi = rec[scStart + 1].toInt() and 0xFF
        val digits = decodeSwappedBcd(rec, scStart + 2, scLen - 1)
        if (digits.isEmpty()) return null
        return if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
    }

    /**
     * Parses MSISDN from USIM EF_MSISDN (6F40) record.
     */
    fun decodeMsisdnFromEfMsisdn(rec: ByteArray?): String? {
        if (rec == null || rec.size < 14) return null
        val base = rec.size - 14
        val bcdLen = rec[base].toInt() and 0xFF
        if (bcdLen < 2 || bcdLen > 11 || base + 1 + bcdLen > rec.size) return null
        val tonNpi = rec[base + 1].toInt() and 0xFF
        val digits = decodeSwappedBcd(rec, base + 2, bcdLen - 1)
        if (digits.isEmpty()) return null
        return if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
    }

    /**
     * Parses 3GPP TS 31.102 AUTHENTICATE data payload (without trailing SW):
     * - 0xDB [resLen][RES][ckLen][CK][ikLen][IK] -> Success
     * - 0xDC [autsLen][AUTS] -> SyncFailure
     */
    fun parseAkaResponseData(data: ByteArray, label: String, sw: String = "9000"): AkaAuthResult {
        if (data.size < 2) {
            return AkaAuthResult.Error(sw, HexUtils.bytesToHex(data), "$label AKA data too short (${data.size}B)")
        }
        return when (val tag = data[0].toInt() and 0xFF) {
            0xDB -> {
                try {
                    var pos = 1
                    val resLen = data[pos++].toInt() and 0xFF
                    require(pos + resLen <= data.size) { "Truncated RES" }
                    val res = data.copyOfRange(pos, pos + resLen)
                    pos += resLen

                    val ckLen = data[pos++].toInt() and 0xFF
                    require(pos + ckLen <= data.size) { "Truncated CK" }
                    val ck = data.copyOfRange(pos, pos + ckLen)
                    pos += ckLen

                    val ikLen = data[pos++].toInt() and 0xFF
                    require(pos + ikLen <= data.size) { "Truncated IK" }
                    val ik = data.copyOfRange(pos, pos + ikLen)

                    AkaAuthResult.Success(res, ck, ik)
                } catch (e: Throwable) {
                    AkaAuthResult.Error(sw, HexUtils.bytesToHex(data), "$label 0xDB parse error: ${e.message}")
                }
            }
            0xDC -> {
                try {
                    val autsLen = data[1].toInt() and 0xFF
                    require(2 + autsLen <= data.size) { "Truncated AUTS" }
                    val auts = data.copyOfRange(2, 2 + autsLen)
                    AkaAuthResult.SyncFailure(auts)
                } catch (e: Throwable) {
                    AkaAuthResult.Error(sw, HexUtils.bytesToHex(data), "$label 0xDC parse error: ${e.message}")
                }
            }
            else -> AkaAuthResult.Error(
                sw,
                HexUtils.bytesToHex(data),
                "$label unknown AKA tag: 0x${String.format("%02X", tag)}"
            )
        }
    }

    fun buildAkaChallengeData(rand: ByteArray, autn: ByteArray): ByteArray {
        require(rand.size == 16 && autn.size == 16) { "RAND/AUTN must be 16 bytes each" }
        val payload = ByteArray(34)
        payload[0] = 0x10
        System.arraycopy(rand, 0, payload, 1, 16)
        payload[17] = 0x10
        System.arraycopy(autn, 0, payload, 18, 16)
        return payload
    }

    fun decodeSwappedBcd(data: ByteArray, offset: Int, byteLen: Int): String {
        val sb = StringBuilder()
        val end = minOf(offset + byteLen, data.size)
        for (i in offset until end) {
            val b = data[i].toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo) else if (lo == 0x0F) break
            if (hi in 0..9) sb.append(hi) else if (hi == 0x0F) break
        }
        return sb.toString()
    }
}
