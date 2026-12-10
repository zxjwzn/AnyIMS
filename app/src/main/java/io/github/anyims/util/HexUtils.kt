package io.github.anyims.util

/**
 * Byte array, hex string, APDU status word, and privacy-safe log masking helpers.
 */
object HexUtils {

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace(":", "").trim()
        require(clean.length % 2 == 0) { "Odd hex length: ${clean.length}" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray?): String {
        if (bytes == null) return "null"
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun getStatusWord(resp: ByteArray?): String {
        if (resp == null || resp.size < 2) return "N/A"
        return String.format(
            "%02X%02X",
            resp[resp.size - 2].toInt() and 0xFF,
            resp[resp.size - 1].toInt() and 0xFF
        )
    }

    fun maskImsi(imsi: String?): String {
        if (imsi.isNullOrEmpty()) return "(empty)"
        if (imsi.length < 9) return "***"
        return "${imsi.take(6)}******${imsi.takeLast(3)}"
    }

    fun maskNaiOrSip(id: String?): String {
        if (id.isNullOrEmpty()) return "(empty)"
        val at = id.indexOf('@')
        if (at <= 8) return id
        return "${id.take(6)}******${id.substring(at - 3, at)}${id.substring(at)}"
    }

    fun maskImsiInText(text: String, imsi: String): String {
        if (imsi.length < 9) return text
        return text.replace(imsi, maskImsi(imsi))
    }
}
