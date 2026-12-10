package io.github.anyims.tunnel

import io.github.anyims.ike.IkeCrypto
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM IPv4/IPv6, UDP, TCP, ICMP, and ESP packet codec & checksum engine (100% unit-testable).
 */
object IpPacketCodec {

    fun wrapIpHeader(
        src: InetAddress,
        dst: InetAddress,
        protocol: Int,
        payload: ByteArray,
        ip4Id: Int = 1000
    ): ByteArray {
        return if (src is Inet4Address && dst is Inet4Address) {
            val totalLen = 20 + payload.size
            val ip = ByteArray(totalLen)
            ip[0] = 0x45.toByte()
            writeUInt16(ip, 2, totalLen)
            writeUInt16(ip, 4, ip4Id and 0xFFFF)
            ip[8] = 64.toByte()
            ip[9] = protocol.toByte()
            System.arraycopy(src.address, 0, ip, 12, 4)
            System.arraycopy(dst.address, 0, ip, 16, 4)
            writeUInt16(ip, 10, internetChecksum(ip, 0, 20))
            System.arraycopy(payload, 0, ip, 20, payload.size)
            ip
        } else if (src is Inet6Address && dst is Inet6Address) {
            val ip = ByteArray(40 + payload.size)
            ip[0] = 0x60.toByte()
            writeUInt16(ip, 4, payload.size)
            ip[6] = protocol.toByte()
            ip[7] = 64.toByte()
            System.arraycopy(src.address, 0, ip, 8, 16)
            System.arraycopy(dst.address, 0, ip, 24, 16)
            System.arraycopy(payload, 0, ip, 40, payload.size)
            ip
        } else {
            throw IllegalArgumentException("Source/destination IP address family mismatch")
        }
    }

    fun buildUdpPacket(
        src: InetAddress,
        dst: InetAddress,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val udp = ByteArray(udpLen)
        writeUInt16(udp, 0, srcPort)
        writeUInt16(udp, 2, dstPort)
        writeUInt16(udp, 4, udpLen)
        System.arraycopy(payload, 0, udp, 8, payload.size)
        var csum = transportChecksum(src, dst, 17, udp)
        if (csum == 0) csum = 0xFFFF
        writeUInt16(udp, 6, csum)
        return udp
    }

    fun buildTcpSegment(
        src: InetAddress,
        dst: InetAddress,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray,
        withMssOption: Boolean
    ): ByteArray {
        val hdrLen = if (withMssOption) 24 else 20
        val seg = ByteArray(hdrLen + payload.size)
        writeUInt16(seg, 0, srcPort)
        writeUInt16(seg, 2, dstPort)
        writeInt32(seg, 4, seq.toInt())
        writeInt32(seg, 8, ack.toInt())
        seg[12] = ((hdrLen / 4) shl 4).toByte()
        seg[13] = flags.toByte()
        writeUInt16(seg, 14, 32768)
        if (withMssOption) {
            seg[20] = 0x02
            seg[21] = 0x04
            writeUInt16(seg, 22, 1220)
        }
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, seg, hdrLen, payload.size)
        }
        val csum = transportChecksum(src, dst, 6, seg)
        writeUInt16(seg, 16, csum)
        return seg
    }

    fun transportChecksum(src: InetAddress, dst: InetAddress, proto: Int, segment: ByteArray): Int {
        val pseudoLen = if (src is Inet6Address) 40 else 12
        val buf = ByteArray(pseudoLen + segment.size)
        if (src is Inet6Address) {
            System.arraycopy(src.address, 0, buf, 0, 16)
            System.arraycopy(dst.address, 0, buf, 16, 16)
            writeInt32(buf, 32, segment.size)
            buf[39] = proto.toByte()
        } else {
            System.arraycopy(src.address, 0, buf, 0, 4)
            System.arraycopy(dst.address, 0, buf, 4, 4)
            buf[9] = proto.toByte()
            writeUInt16(buf, 10, segment.size)
        }
        System.arraycopy(segment, 0, buf, pseudoLen, segment.size)
        return internetChecksum(buf, 0, buf.size)
    }

    fun internetChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFF).toInt()
    }

    fun padEspPayload(data: ByteArray, nextHeader: Int, align: Int): ByteArray {
        val rem = (data.size + 2) % align
        val padLen = if (rem == 0) 0 else (align - rem)
        val out = ByteArray(data.size + padLen + 2)
        System.arraycopy(data, 0, out, 0, data.size)
        for (i in 0 until padLen) out[data.size + i] = (i + 1).toByte()
        out[out.size - 2] = padLen.toByte()
        out[out.size - 1] = nextHeader.toByte()
        return out
    }

    fun unpadEspPayload(plain: ByteArray): Pair<Int, ByteArray> {
        if (plain.size < 2) throw IllegalArgumentException("ESP plaintext too short")
        val nextHdr = plain[plain.size - 1].toInt() and 0xFF
        val padLen = plain[plain.size - 2].toInt() and 0xFF
        val dataLen = plain.size - 2 - padLen
        if (dataLen < 0) throw IllegalArgumentException("Invalid ESP pad length: $padLen")
        return nextHdr to plain.copyOfRange(0, dataLen)
    }

    fun wrapOuterEsp(
        keys: IkeCrypto.ChildSaKeys,
        seq: Int,
        innerIp: ByteArray,
        nextHeader: Int,
        outbound: Boolean = true
    ): ByteArray {
        val suite = keys.suite
        val spi = if (outbound) keys.spiR else keys.spiI
        val encrKey = if (outbound) keys.encrI else keys.encrR
        val integKey = if (outbound) keys.integI else keys.integR

        val header = ByteArray(8)
        System.arraycopy(spi, 0, header, 0, 4)
        writeInt32(header, 4, seq)

        return if (suite.isAead) {
            val plain = padEspPayload(innerIp, nextHeader, 4)
            val key = encrKey.copyOfRange(0, suite.encrKeyBytes)
            val salt = encrKey.copyOfRange(suite.encrKeyBytes, suite.encrKeyBytes + 4)
            val iv = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
            val nonce = ByteArray(12)
            System.arraycopy(salt, 0, nonce, 0, 4)
            System.arraycopy(iv, 0, nonce, 4, 8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            val ctAndTag = cipher.doFinal(plain)

            ByteArray(8 + 8 + ctAndTag.size).also { out ->
                System.arraycopy(header, 0, out, 0, 8)
                System.arraycopy(iv, 0, out, 8, 8)
                System.arraycopy(ctAndTag, 0, out, 16, ctAndTag.size)
            }
        } else {
            val plain = padEspPayload(innerIp, nextHeader, 16)
            val iv = ByteArray(16).also { IkeCrypto.random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encrKey, "AES"), IvParameterSpec(iv))
            val ct = cipher.doFinal(plain)

            val icvLen = if (suite.integId == 0) 0 else IkeCrypto.integIcvLength(suite.integId)
            val bodyLen = 8 + 16 + ct.size
            val out = ByteArray(bodyLen + icvLen)
            System.arraycopy(header, 0, out, 0, 8)
            System.arraycopy(iv, 0, out, 8, 16)
            System.arraycopy(ct, 0, out, 24, ct.size)

            if (icvLen > 0) {
                val icv = IkeCrypto.computeIntegrityIcv(suite.integId, integKey, out.copyOfRange(0, bodyLen))
                System.arraycopy(icv, 0, out, bodyLen, icvLen)
            }
            out
        }
    }

    fun unwrapOuterEsp(
        keys: IkeCrypto.ChildSaKeys,
        esp: ByteArray,
        inbound: Boolean = true
    ): Pair<Int, ByteArray> {
        val suite = keys.suite
        val encrKey = if (inbound) keys.encrR else keys.encrI
        val integKey = if (inbound) keys.integR else keys.integI

        val plain = if (suite.isAead) {
            if (esp.size < 8 + 8 + 16 + 2) throw IllegalArgumentException("ESP GCM packet too short")
            val header = esp.copyOfRange(0, 8)
            val key = encrKey.copyOfRange(0, suite.encrKeyBytes)
            val salt = encrKey.copyOfRange(suite.encrKeyBytes, suite.encrKeyBytes + 4)
            val iv = esp.copyOfRange(8, 16)
            val nonce = ByteArray(12)
            System.arraycopy(salt, 0, nonce, 0, 4)
            System.arraycopy(iv, 0, nonce, 4, 8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(esp.copyOfRange(16, esp.size))
        } else {
            val icvLen = if (suite.integId == 0) 0 else IkeCrypto.integIcvLength(suite.integId)
            val bodyLen = esp.size - icvLen
            if (bodyLen <= 24) throw IllegalArgumentException("ESP CBC packet too short")
            if (icvLen > 0) {
                val expectedIcv = esp.copyOfRange(bodyLen, esp.size)
                val computedIcv = IkeCrypto.computeIntegrityIcv(suite.integId, integKey, esp.copyOfRange(0, bodyLen))
                if (!MessageDigest.isEqual(computedIcv, expectedIcv)) {
                    throw SecurityException("Outer ESP ICV verification failed")
                }
            }
            val iv = esp.copyOfRange(8, 24)
            val ct = esp.copyOfRange(24, bodyLen)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encrKey, "AES"), IvParameterSpec(iv))
            cipher.doFinal(ct)
        }
        return unpadEspPayload(plain)
    }

    fun wrapInnerSipEsp(
        alg: String,
        ealg: String,
        ik: ByteArray,
        ck: ByteArray,
        spi: Long,
        seq: Int,
        transportBytes: ByteArray,
        nextHeader: Int
    ): ByteArray {
        val header = ByteArray(8)
        writeInt32(header, 0, spi.toInt())
        writeInt32(header, 4, seq)

        val encryptedBody = when (ealg.lowercase()) {
            "null" -> padEspPayload(transportBytes, nextHeader, 4)
            "aes-cbc" -> {
                val plain = padEspPayload(transportBytes, nextHeader, 16)
                val iv = ByteArray(16).also { IkeCrypto.random.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ck, "AES"), IvParameterSpec(iv))
                val ct = cipher.doFinal(plain)
                ByteArray(16 + ct.size).also {
                    System.arraycopy(iv, 0, it, 0, 16)
                    System.arraycopy(ct, 0, it, 16, ct.size)
                }
            }
            "des-ede3-cbc" -> {
                val plain = padEspPayload(transportBytes, nextHeader, 8)
                val key24 = ByteArray(24)
                System.arraycopy(ck, 0, key24, 0, 16)
                System.arraycopy(ck, 0, key24, 16, 8)
                val iv = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
                val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key24, "DESede"), IvParameterSpec(iv))
                val ct = cipher.doFinal(plain)
                ByteArray(8 + ct.size).also {
                    System.arraycopy(iv, 0, it, 0, 8)
                    System.arraycopy(ct, 0, it, 8, ct.size)
                }
            }
            else -> throw UnsupportedOperationException("Unsupported inner SIP ealg: $ealg")
        }

        val macInput = ByteArray(8 + encryptedBody.size)
        System.arraycopy(header, 0, macInput, 0, 8)
        System.arraycopy(encryptedBody, 0, macInput, 8, encryptedBody.size)
        val icv = computeInnerSipIcv(alg, ik, macInput)

        return ByteArray(macInput.size + icv.size).also {
            System.arraycopy(macInput, 0, it, 0, macInput.size)
            System.arraycopy(icv, 0, it, macInput.size, icv.size)
        }
    }

    fun unwrapInnerSipEsp(
        alg: String,
        ealg: String,
        ik: ByteArray,
        ck: ByteArray,
        esp: ByteArray
    ): Pair<Int, ByteArray> {
        val icvLen = 12
        if (esp.size <= 8 + icvLen) throw IllegalArgumentException("Inner SIP ESP packet too short")
        val bodyLen = esp.size - icvLen
        val expectedIcv = esp.copyOfRange(bodyLen, esp.size)
        val computedIcv = computeInnerSipIcv(alg, ik, esp.copyOfRange(0, bodyLen))
        if (!MessageDigest.isEqual(computedIcv, expectedIcv)) {
            throw SecurityException("Inner SIP ESP ICV verification failed")
        }

        val plain = when (ealg.lowercase()) {
            "null" -> esp.copyOfRange(8, bodyLen)
            "aes-cbc" -> {
                val iv = esp.copyOfRange(8, 24)
                val ct = esp.copyOfRange(24, bodyLen)
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(ck, "AES"), IvParameterSpec(iv))
                cipher.doFinal(ct)
            }
            "des-ede3-cbc" -> {
                val key24 = ByteArray(24)
                System.arraycopy(ck, 0, key24, 0, 16)
                System.arraycopy(ck, 0, key24, 16, 8)
                val iv = esp.copyOfRange(8, 16)
                val ct = esp.copyOfRange(16, bodyLen)
                val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key24, "DESede"), IvParameterSpec(iv))
                cipher.doFinal(ct)
            }
            else -> throw UnsupportedOperationException("Unsupported inner SIP ealg: $ealg")
        }
        return unpadEspPayload(plain)
    }

    private fun computeInnerSipIcv(alg: String, ik: ByteArray, data: ByteArray): ByteArray {
        return when (alg.lowercase()) {
            "hmac-md5-96" -> {
                val mac = Mac.getInstance("HmacMD5")
                mac.init(SecretKeySpec(ik, "HmacMD5"))
                mac.doFinal(data).copyOfRange(0, 12)
            }
            else -> {
                val key20 = ByteArray(20)
                System.arraycopy(ik, 0, key20, 0, minOf(ik.size, 16))
                val mac = Mac.getInstance("HmacSHA1")
                mac.init(SecretKeySpec(key20, "HmacSHA1"))
                mac.doFinal(data).copyOfRange(0, 12)
            }
        }
    }

    fun readUInt16(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

    fun writeUInt16(d: ByteArray, o: Int, v: Int) {
        d[o] = ((v ushr 8) and 0xFF).toByte()
        d[o + 1] = (v and 0xFF).toByte()
    }

    fun readInt32(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 24) or
            ((d[o + 1].toInt() and 0xFF) shl 16) or
            ((d[o + 2].toInt() and 0xFF) shl 8) or
            (d[o + 3].toInt() and 0xFF)

    fun writeInt32(d: ByteArray, o: Int, v: Int) {
        d[o] = ((v ushr 24) and 0xFF).toByte()
        d[o + 1] = ((v ushr 16) and 0xFF).toByte()
        d[o + 2] = ((v ushr 8) and 0xFF).toByte()
        d[o + 3] = (v and 0xFF).toByte()
    }
}
