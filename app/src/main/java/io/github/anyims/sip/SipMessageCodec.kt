package io.github.anyims.sip

import io.github.anyims.tunnel.EspTunnel
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Pure JVM SIP message parser, TCP stream framer, AKAv1-MD5 Digest calculator,
 * RFC 3329 Security-Server parser, and URI helpers (100% unit-testable).
 */
object SipMessageCodec {

    data class SipMessage(
        val startLine: String,
        val isResponse: Boolean,
        val statusCode: Int,
        val method: String,
        val headers: LinkedHashMap<String, MutableList<String>>,
        val body: ByteArray
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        fun allHeaders(name: String): List<String> =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: emptyList()

        fun cseqNum(): Int = header("CSeq")?.trim()?.substringBefore(" ")?.toIntOrNull() ?: -1
        fun cseqMethod(): String = header("CSeq")?.trim()?.substringAfter(" ")?.trim()?.uppercase() ?: ""
    }

    /**
     * Stateful SIP/TCP message framer handling arbitrary TCP segmentation, leading RFC 5626
     * CRLF keepalives, compact `l:` Content-Length headers, and multi-message coalesced reads.
     */
    class SipTcpFramer {
        private val buf = ByteArrayOutputStream()

        @Synchronized
        fun append(chunk: ByteArray): List<ByteArray> {
            buf.write(chunk)
            val messages = mutableListOf<ByteArray>()
            while (true) {
                var bytes = buf.toByteArray()
                var skip = 0
                while (skip + 1 < bytes.size && bytes[skip] == 13.toByte() && bytes[skip + 1] == 10.toByte()) {
                    skip += 2
                }
                if (skip > 0) {
                    bytes = bytes.copyOfRange(skip, bytes.size)
                    buf.reset()
                    if (bytes.isNotEmpty()) buf.write(bytes)
                }
                if (bytes.isEmpty()) break

                val sep = findHeaderEnd(bytes)
                if (sep < 0) break

                val hdrText = String(bytes, 0, sep, Charsets.UTF_8)
                val cl = Regex("""(?im)^(?:Content-Length|l)\s*:\s*(\d+)""")
                    .find(hdrText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val totalLen = sep + 4 + cl
                if (bytes.size < totalLen) break

                messages.add(bytes.copyOfRange(0, totalLen))
                val rem = bytes.copyOfRange(totalLen, bytes.size)
                buf.reset()
                if (rem.isNotEmpty()) buf.write(rem)
            }
            return messages
        }

        @Synchronized
        fun clear() {
            buf.reset()
        }
    }

    fun parseSipMessage(raw: ByteArray): SipMessage? {
        val sepIdx = findHeaderEnd(raw)
        val headerBytes = if (sepIdx >= 0) raw.copyOfRange(0, sepIdx) else raw
        val bodyBytes = if (sepIdx >= 0 && sepIdx + 4 <= raw.size) raw.copyOfRange(sepIdx + 4, raw.size) else ByteArray(0)

        val headerText = String(headerBytes, Charsets.UTF_8)
        val lines = headerText.split("\r\n")
        if (lines.isEmpty() || lines[0].isBlank()) return null

        val startLine = lines[0].trim()
        val isResponse = startLine.startsWith("SIP/2.0 ", ignoreCase = true)
        val statusCode = if (isResponse) startLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0 else 0
        val method = if (!isResponse) startLine.substringBefore(" ") else ""

        val headers = LinkedHashMap<String, MutableList<String>>()
        var lastHeaderKey: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            // RFC 3261 Section 7.3.1: unfold multi-line continuation headers (SP / HTAB prefix)
            if ((line.startsWith(" ") || line.startsWith("\t")) && lastHeaderKey != null) {
                val list = headers[lastHeaderKey]
                if (!list.isNullOrEmpty()) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        list[list.lastIndex] = "${list[list.lastIndex]} $trimmed"
                    }
                }
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = expandCompactHeader(line.substring(0, colon).trim())
            val value = line.substring(colon + 1).trim()
            val existingKey = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
            headers.getOrPut(existingKey) { mutableListOf() }.add(value)
            lastHeaderKey = existingKey
        }

        val contentLen = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.firstOrNull()?.toIntOrNull()
        val finalBody = if (contentLen != null && contentLen in 0..bodyBytes.size) {
            bodyBytes.copyOfRange(0, contentLen)
        } else {
            bodyBytes
        }

        return SipMessage(startLine, isResponse, statusCode, method, headers, finalBody)
    }

    private fun expandCompactHeader(name: String): String = when (name) {
        "v", "V" -> "Via"
        "f", "F" -> "From"
        "t", "T" -> "To"
        "i", "I" -> "Call-ID"
        "m", "M" -> "Contact"
        "c", "C" -> "Content-Type"
        "l", "L" -> "Content-Length"
        else -> name
    }

    fun findHeaderEnd(raw: ByteArray): Int {
        for (i in 0..raw.size - 4) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                return i
            }
        }
        return -1
    }

    fun parseDigestParams(header: String): Map<String, String> {
        val cleaned = header.replaceFirst(Regex("^Digest\\s+", RegexOption.IGNORE_CASE), "").trim()
        val map = LinkedHashMap<String, String>()
        val regex = Regex("""(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""")
        for (m in regex.findAll(cleaned)) {
            val key = m.groupValues[1].lowercase()
            val value = m.groupValues[2].ifEmpty { m.groupValues[3] }
            map[key] = value
        }
        return map
    }

    fun computeAkav1Md5Response(
        username: String,
        realm: String,
        resBytes: ByteArray,
        method: String,
        uri: String,
        nonce: String,
        qop: String?,
        nc: String,
        cnonce: String
    ): String {
        val ha1Input = ByteArrayOutputStream().apply {
            write("$username:$realm:".toByteArray(Charsets.ISO_8859_1))
            write(resBytes)
        }.toByteArray()
        val ha1 = md5HexLower(ha1Input)
        val ha2 = md5HexLower("$method:$uri".toByteArray(Charsets.ISO_8859_1))
        return if (!qop.isNullOrBlank() && qop.contains("auth")) {
            md5HexLower("$ha1:$nonce:$nc:$cnonce:auth:$ha2".toByteArray(Charsets.ISO_8859_1))
        } else {
            md5HexLower("$ha1:$nonce:$ha2".toByteArray(Charsets.ISO_8859_1))
        }
    }

    fun parseSecurityServerAndCreateSa(
        secServer: String,
        ik: ByteArray,
        ck: ByteArray,
        clientSpiC: Long,
        clientSpiS: Long,
        clientPortC: Int,
        clientPortS: Int
    ): EspTunnel.InnerSipIpsecSa? {
        val entries = secServer.split(",").map { it.trim() }.filter { it.startsWith("ipsec-3gpp", ignoreCase = true) }
        if (entries.isEmpty()) return null

        data class Candidate(
            val q: Double,
            val alg: String,
            val ealg: String,
            val spiC: Long,
            val spiS: Long,
            val portC: Int,
            val portS: Int
        )

        val candidates = entries.mapNotNull { entry ->
            val params = entry.split(";").drop(1).associate { part ->
                val kv = part.split("=", limit = 2)
                kv[0].trim().lowercase() to (kv.getOrNull(1)?.trim()?.lowercase() ?: "")
            }
            val alg = params["alg"] ?: return@mapNotNull null
            val ealg = params["ealg"] ?: "null"
            if (alg !in setOf("hmac-sha-1-96", "hmac-md5-96")) return@mapNotNull null
            if (ealg !in setOf("aes-cbc", "null", "des-ede3-cbc")) return@mapNotNull null
            val spiC = params["spi-c"]?.toLongOrNull() ?: return@mapNotNull null
            val spiS = params["spi-s"]?.toLongOrNull() ?: return@mapNotNull null
            val portC = params["port-c"]?.toIntOrNull() ?: return@mapNotNull null
            val portS = params["port-s"]?.toIntOrNull() ?: return@mapNotNull null
            val q = params["q"]?.toDoubleOrNull() ?: 0.5
            Candidate(q, alg, ealg, spiC, spiS, portC, portS)
        }.sortedByDescending { it.q }

        val best = candidates.firstOrNull() ?: return null
        return EspTunnel.InnerSipIpsecSa(
            alg = best.alg,
            ealg = best.ealg,
            ik = ik,
            ck = ck,
            clientSpiC = clientSpiC,
            clientSpiS = clientSpiS,
            serverSpiC = best.spiC,
            serverSpiS = best.spiS,
            clientPortC = clientPortC,
            clientPortS = clientPortS,
            serverPortC = best.portC,
            serverPortS = best.portS
        )
    }

    fun buildDialTargetUri(cleanDest: String, imsDomain: String): String {
        return if (cleanDest.startsWith("+")) {
            "sip:$cleanDest@$imsDomain;user=phone"
        } else {
            // 3GPP TS 24.229 / RFC 3966: local/short numbers require phone-context
            "sip:$cleanDest;phone-context=$imsDomain@$imsDomain;user=phone"
        }
    }

    fun maskImsiInText(text: String, imsi: String): String {
        if (imsi.length < 9 || !text.contains(imsi)) return text
        val masked = "${imsi.take(6)}******${imsi.takeLast(3)}"
        return text.replace(imsi, masked)
    }

    fun extractUri(headerVal: String): String {
        val lt = headerVal.indexOf('<')
        val gt = headerVal.indexOf('>')
        if (lt in 0 until gt) return headerVal.substring(lt + 1, gt).trim()
        return headerVal.substringBefore(';').trim()
    }

    fun extractCallerDisplay(hdr: String): String {
        val uri = extractUri(hdr)
        val cleaned = uri
            .removePrefix("sip:")
            .removePrefix("sips:")
            .removePrefix("tel:")
            .substringBefore("@")
            .substringBefore(";")
            .trim()
        return cleaned.ifEmpty { hdr.take(24) }
    }

    fun extractTag(headerVal: String?): String {
        if (headerVal.isNullOrBlank()) return ""
        return Regex(""";\s*tag=([^;\s]+)""", RegexOption.IGNORE_CASE)
            .find(headerVal)?.groupValues?.get(1) ?: ""
    }

    private fun md5HexLower(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val sb = StringBuilder(32)
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }
}
