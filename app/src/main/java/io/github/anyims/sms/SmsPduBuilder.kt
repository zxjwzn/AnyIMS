package io.github.anyims.sms

import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Minimal 3GPP TS 23.040 SMS-DELIVER TPDU encoder (for PoC 1 loopback injection)
 * and hex formatting helpers for MO SMS-SUBMIT TPDU inspection.
 */
object SmsPduBuilder {

    fun toHex(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * Build a 3GPP TS 23.040 SMS-DELIVER PDU with 1-byte SMSC length prefix (0x00 = no SMSC),
     * which is the exact format Android's ImsSmsDispatcher -> SmsMessage.createFromPdu(pdu, "3gpp")
     * expects when called via ImsSmsImplBase.onSmsReceived(token, "3gpp", pdu).
     */
    fun buildSmsDeliverTpdu(sender: String, text: String): ByteArray {
        val out = ByteArrayOutputStream()

        // 0. SMSC length = 0 (required by Android gsm.SmsMessage.parsePdu)
        out.write(0x00)

        // 1. First octet: TP-MTI = 00 (SMS-DELIVER), TP-MMS = 1 (no more messages) -> 0x04
        out.write(0x04)

        // 2. TP-OA (Originating Address)
        val trimmed = sender.trim()
        val isIntl = trimmed.startsWith("+")
        val digitsOnly = trimmed.removePrefix("+")
        if (digitsOnly.isNotEmpty() && digitsOnly.all { it.isDigit() }) {
            out.write(digitsOnly.length) // Address-Length in semi-octets (digits)
            out.write(if (isIntl) 0x91 else 0x81) // TON/NPI: International or Unknown, ISDN/telephone
            out.write(encodeSwappedBcd(digitsOnly))
        } else {
            // Alphanumeric sender (e.g. "AnyIMS") encoded as GSM-7
            val septets = encodeGsm7Basic(trimmed.take(11))
            val packed = packGsm7(septets)
            val semiOctets = (septets.size * 7 + 3) / 4
            out.write(semiOctets)
            out.write(0xD0) // TON=Alphanumeric (101), NPI=0000
            out.write(packed)
        }

        // 3. TP-PID
        out.write(0x00)

        // 4. TP-DCS + TP-SCTS + TP-UDL + TP-UD
        val isBasicGsm7 = text.all { isBasicGsm7Char(it) }
        if (isBasicGsm7 && text.length <= 160) {
            out.write(0x00) // GSM 7-bit default alphabet
            out.write(encodeCurrentScts())
            val septets = encodeGsm7Basic(text)
            out.write(septets.size)
            out.write(packGsm7(septets))
        } else {
            val ucs2 = text.take(70).toByteArray(Charsets.UTF_16BE)
            out.write(0x08) // UCS-2
            out.write(encodeCurrentScts())
            out.write(ucs2.size)
            out.write(ucs2)
        }

        return out.toByteArray()
    }

    private fun encodeSwappedBcd(digits: String): ByteArray {
        val len = (digits.length + 1) / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val lo = digits[i * 2] - '0'
            val hi = if (i * 2 + 1 < digits.length) (digits[i * 2 + 1] - '0') else 0x0F
            out[i] = ((hi shl 4) or (lo and 0x0F)).toByte()
        }
        return out
    }

    private fun encodeCurrentScts(): ByteArray {
        val cal = Calendar.getInstance(TimeZone.getDefault())
        val year = cal.get(Calendar.YEAR) % 100
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        val tzQuarters = cal.timeZone.getOffset(cal.timeInMillis) / (15 * 60 * 1000)
        val tzAbs = kotlin.math.abs(tzQuarters)
        val tzByte = swapBcdPair(tzAbs) or (if (tzQuarters < 0) 0x08 else 0x00)
        return byteArrayOf(
            swapBcdPair(year).toByte(),
            swapBcdPair(month).toByte(),
            swapBcdPair(day).toByte(),
            swapBcdPair(hour).toByte(),
            swapBcdPair(minute).toByte(),
            swapBcdPair(second).toByte(),
            tzByte.toByte()
        )
    }

    private fun swapBcdPair(v: Int): Int {
        val tens = (v / 10) % 10
        val ones = v % 10
        return (ones shl 4) or tens
    }

    private fun isBasicGsm7Char(ch: Char): Boolean {
        // Excludes GSM-7 extension-table chars (^, {, }, \, [, ~, ], |) and backtick (`)
        // which are NOT single septets in the basic GSM 03.38 7-bit table.
        return when (ch) {
            '@', '$', '_', '\n', '\r' -> true
            '^', '{', '}', '\\', '[', '~', ']', '|', '`' -> false
            else -> ch.code in 0x20..0x7A
        }
    }

    private fun encodeGsm7Basic(text: String): IntArray {
        val out = IntArray(text.length)
        for (i in text.indices) {
            out[i] = when (val ch = text[i]) {
                '@' -> 0x00
                '$' -> 0x02
                '_' -> 0x11
                '\n' -> 0x0A
                '\r' -> 0x0D
                else -> ch.code and 0x7F
            }
        }
        return out
    }

    private fun packGsm7(septets: IntArray): ByteArray {
        val outLen = (septets.size * 7 + 7) / 8
        val out = ByteArray(outLen)
        for (i in septets.indices) {
            val bitPos = i * 7
            val byteIdx = bitPos / 8
            val bitOffset = bitPos % 8
            val v = septets[i] and 0x7F
            out[byteIdx] = (out[byteIdx].toInt() or ((v shl bitOffset) and 0xFF)).toByte()
            if (bitOffset > 1 && byteIdx + 1 < outLen) {
                out[byteIdx + 1] = (out[byteIdx + 1].toInt() or (v ushr (8 - bitOffset))).toByte()
            }
        }
        return out
    }
}
