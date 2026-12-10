package io.github.anyims.sms

import io.github.anyims.util.HexUtils
import java.io.ByteArrayOutputStream

/**
 * 3GPP TS 24.011 (RP-DATA / RP-ACK / RP-ERROR) & TS 23.040 raw TPDU bridge for Android ImsSmsImplBase.
 *
 * Unlike standalone VoWiFi apps, AnyIMS passes 3GPP TPDUs bit-exactly between Android Telephony
 * (ImsSmsDispatcher / GsmInboundSmsHandler) and IMS SIP MESSAGE (application/vnd.3gpp.sms),
 * preserving multipart UDH, UCS-2, GSM-7, flash SMS, and delivery reports natively.
 */
object Sms3gppCodec {

    sealed class DecodedRpPacket {
        /**
         * Incoming Network -> MS RP-DATA (mti = 1).
         * [androidDeliverPdu] already includes the leading 1-byte SMSC length + SMSC address (or 0x00)
         * followed by the exact raw 3GPP SMS-DELIVER or SMS-STATUS-REPORT TPDU expected by
         * ImsSmsImplBase.onSmsReceived() / onSmsStatusReportReceived().
         */
        data class MtRpData(
            val rpMsgRef: Int,
            val smscNumber: String,
            val rawTpdu: ByteArray,
            val androidDeliverPdu: ByteArray
        ) : DecodedRpPacket()

        /** Network -> MS RP-ACK (mti = 3) confirming our MO SMS was accepted by SMSC. */
        data class RpAck(val rpMsgRef: Int) : DecodedRpPacket()

        /** Network -> MS RP-ERROR (mti = 5) rejecting our MO SMS. */
        data class RpError(val rpMsgRef: Int, val cause: Int) : DecodedRpPacket()

        data class Unknown(val mti: Int, val rpMsgRef: Int, val rawHex: String) : DecodedRpPacket()
    }

    /**
     * Returns `true` when [rawTpdu] is a 3GPP TS 23.040 `SMS-STATUS-REPORT` (SC -> MS,
     * `TP-MTI = 0x02` in bits 1..0 of the first octet) rather than `SMS-DELIVER` (`0x00`).
     */
    fun isSmsStatusReportTpdu(rawTpdu: ByteArray): Boolean {
        return rawTpdu.isNotEmpty() && (rawTpdu[0].toInt() and 0x03) == 0x02
    }

    /**
     * Decodes a 3GPP TS 24.011 RPDU received in an incoming SIP MESSAGE (application/vnd.3gpp.sms).
     */
    fun decodeRpPacket(data: ByteArray): DecodedRpPacket {
        if (data.size < 2) {
            return DecodedRpPacket.Unknown(-1, -1, HexUtils.bytesToHex(data))
        }
        val mti = data[0].toInt() and 0x07
        val rpMr = data[1].toInt() and 0xFF
        return when (mti) {
            1 -> decodeMtRpData(data, rpMr)
            3 -> DecodedRpPacket.RpAck(rpMr)
            5 -> {
                val causeLen = if (data.size > 2) data[2].toInt() and 0xFF else 0
                val cause = if (causeLen >= 1 && data.size > 3) data[3].toInt() and 0x7F else -1
                DecodedRpPacket.RpError(rpMr, cause)
            }
            else -> DecodedRpPacket.Unknown(mti, rpMr, HexUtils.bytesToHex(data))
        }
    }

    private fun decodeMtRpData(data: ByteArray, rpMr: Int): DecodedRpPacket {
        return try {
            var pos = 2
            val oaLen = data[pos++].toInt() and 0xFF
            require(pos + oaLen <= data.size) { "Truncated RP-OA" }
            val oaBytes = data.copyOfRange(pos, pos + oaLen)
            val smscNumber = decodeSmscAddressBytes(oaBytes)
            pos += oaLen

            val daLen = data[pos++].toInt() and 0xFF
            require(pos + daLen <= data.size) { "Truncated RP-DA" }
            pos += daLen

            val udLen = data[pos++].toInt() and 0xFF
            val tpduEnd = minOf(pos + udLen, data.size)
            val tpdu = data.copyOfRange(pos, tpduEnd)

            // Android's SmsMessage.createFromPdu(pdu, "3gpp") expects:
            // [1-byte SMSC length][SMSC TON/NPI + swapped BCD][SMS-DELIVER TPDU]
            // (or [0x00][SMS-DELIVER TPDU] when no SMSC address is present)
            val androidPdu = ByteArrayOutputStream(1 + oaBytes.size + tpdu.size).apply {
                if (oaBytes.size >= 2) {
                    write(oaBytes.size)
                    write(oaBytes)
                } else {
                    write(0x00)
                }
                write(tpdu)
            }.toByteArray()

            DecodedRpPacket.MtRpData(
                rpMsgRef = rpMr,
                smscNumber = smscNumber,
                rawTpdu = tpdu,
                androidDeliverPdu = androidPdu
            )
        } catch (e: Throwable) {
            DecodedRpPacket.Unknown(1, rpMr, HexUtils.bytesToHex(data))
        }
    }

    /**
     * Wraps a raw 3GPP SMS-SUBMIT TPDU (supplied directly by Android's ImsSmsImplBase.sendSms)
     * into a 3GPP TS 24.011 RP-DATA (MS -> Network, MTI = 0x00) packet.
     *
     * [smscInput] accepts EITHER:
     * - Android's hex-encoded SMSC address from sendSms() (e.g. "0791447758100650": leading length byte + TON/NPI + BCD), OR
     * - A human-readable phone number (e.g. "+447785016005").
     */
    fun buildMoRpData(rpMsgRef: Int, smscInput: String, rawSubmitTpdu: ByteArray): Pair<String, ByteArray> {
        val (smscNumber, smscAddrBytes) = normalizeSmscToAddrBytes(smscInput)
        require(smscAddrBytes.isNotEmpty()) { "Missing valid SMSC address for MO SMS" }
        require(rawSubmitTpdu.isNotEmpty() && rawSubmitTpdu.size <= 232) {
            "Invalid SMS-SUBMIT TPDU length: ${rawSubmitTpdu.size}"
        }

        val out = ByteArrayOutputStream(5 + smscAddrBytes.size + rawSubmitTpdu.size)
        out.write(0x00) // RP-DATA (MS -> Network)
        out.write(rpMsgRef and 0xFF)
        out.write(0x00) // RP-Originator-Address length = 0
        out.write(smscAddrBytes.size)
        out.write(smscAddrBytes)
        out.write(rawSubmitTpdu.size)
        out.write(rawSubmitTpdu)
        return smscNumber to out.toByteArray()
    }

    /**
     * Builds 3GPP TS 24.011 RP-ACK (MS -> Network, MTI = 0x02) with SMS-DELIVER-REPORT TPDU.
     */
    fun buildMtRpAck(rpMsgRef: Int): ByteArray = byteArrayOf(
        0x02,
        (rpMsgRef and 0xFF).toByte(),
        0x41, // RP-User-Data IEI
        0x02, // Length = 2
        0x00, // SMS-DELIVER-REPORT (ACK)
        0x00  // TP-PI = 0
    )

    /**
     * Builds 3GPP TS 24.011 RP-ERROR (MS -> Network, MTI = 0x04).
     */
    fun buildMtRpError(rpMsgRef: Int, rpCause: Int = 41): ByteArray = byteArrayOf(
        0x04,
        (rpMsgRef and 0xFF).toByte(),
        0x01, // RP-Cause length = 1
        (rpCause and 0x7F).toByte()
    )

    /**
     * Normalizes either an Android hex SMSC ("0791447758100650") or a dial string ("+447785016005")
     * into (humanNumber, [TON/NPI + swapped BCD bytes]).
     */
    fun normalizeSmscToAddrBytes(smscInput: String): Pair<String, ByteArray> {
        val trimmed = smscInput.trim()
        if (trimmed.isEmpty()) return "" to ByteArray(0)

        // Check if input is Android's hex-encoded SMSC (starts with byte length matching remaining bytes)
        val isHexCandidate = trimmed.length >= 6 &&
            trimmed.length % 2 == 0 &&
            !trimmed.startsWith("+") &&
            trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        if (isHexCandidate) {
            val raw = HexUtils.hexToBytes(trimmed)
            val declaredLen = raw[0].toInt() and 0xFF
            if (declaredLen >= 2 && declaredLen == raw.size - 1) {
                val tonNpi = raw[1].toInt() and 0xFF
                if ((tonNpi and 0x80) != 0) {
                    val addrBytes = raw.copyOfRange(1, raw.size)
                    val number = decodeSmscAddressBytes(addrBytes)
                    if (number.isNotEmpty()) return number to addrBytes
                }
            }
        }

        // Otherwise treat as human-readable phone number (e.g. "+447785016005")
        val isIntl = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return "" to ByteArray(0)
        val bcd = encodeSwappedBcd(digits)
        val addrBytes = ByteArray(1 + bcd.size)
        addrBytes[0] = (if (isIntl) 0x91 else 0x81).toByte()
        System.arraycopy(bcd, 0, addrBytes, 1, bcd.size)
        val human = if (isIntl) "+$digits" else digits
        return human to addrBytes
    }

    fun decodeSmscAddressBytes(addrBytes: ByteArray): String {
        if (addrBytes.size < 2) return ""
        val tonNpi = addrBytes[0].toInt() and 0xFF
        val digits = decodeSwappedBcd(addrBytes, 1, addrBytes.size - 1)
        if (digits.isEmpty()) return ""
        return if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
    }

    private fun encodeSwappedBcd(digits: String): ByteArray {
        val len = (digits.length + 1) / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val d1 = digits[i * 2] - '0'
            val d2 = if (i * 2 + 1 < digits.length) digits[i * 2 + 1] - '0' else 0x0F
            out[i] = ((d2 shl 4) or (d1 and 0x0F)).toByte()
        }
        return out
    }

    private fun decodeSwappedBcd(data: ByteArray, offset: Int, byteLen: Int): String {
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
