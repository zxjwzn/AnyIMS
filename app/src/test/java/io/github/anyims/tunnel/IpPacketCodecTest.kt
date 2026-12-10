package io.github.anyims.tunnel

import io.github.anyims.ike.IkeCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress

class IpPacketCodecTest {

    @Test
    fun ipv4AndIpv6HeaderWrappingAndChecksums() {
        val src4 = InetAddress.getByName("10.20.30.40")
        val dst4 = InetAddress.getByName("10.20.30.1")
        val udp4 = IpPacketCodec.buildUdpPacket(src4, dst4, 31000, 5060, "OPTIONS".toByteArray())
        // Recomputing transportChecksum over UDP packet including its checksum field must yield 0
        assertEquals(0, IpPacketCodec.transportChecksum(src4, dst4, 17, udp4))

        val ip4 = IpPacketCodec.wrapIpHeader(src4, dst4, 17, udp4, ip4Id = 42)
        assertEquals(0x45, ip4[0].toInt() and 0xFF)
        assertEquals(20 + udp4.size, IpPacketCodec.readUInt16(ip4, 2))
        assertEquals(0, IpPacketCodec.internetChecksum(ip4, 0, 20))

        val src6 = InetAddress.getByName("2001:db8::100")
        val dst6 = InetAddress.getByName("2001:db8::1")
        val tcp6 = IpPacketCodec.buildTcpSegment(src6, dst6, 31000, 5060, 1000L, 0L, 0x02, ByteArray(0), withMssOption = true)
        assertEquals(24, tcp6.size)
        assertEquals(0, IpPacketCodec.transportChecksum(src6, dst6, 6, tcp6))

        val ip6 = IpPacketCodec.wrapIpHeader(src6, dst6, 6, tcp6)
        assertEquals(0x60, ip6[0].toInt() and 0xFF)
        assertEquals(tcp6.size, IpPacketCodec.readUInt16(ip6, 4))
    }

    @Test
    fun outerEspTunnelRoundTripCbcAndGcmAndTamperDetection() {
        val ikeSuite = IkeCrypto.NegotiatedIkeSuite(
            IkeCrypto.ENCR_AES_CBC, 256, IkeCrypto.PRF_HMAC_SHA2_256, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128, IkeCrypto.DH_GROUP_14
        )
        val ikeKeys = IkeCrypto.deriveIkeSaKeys(
            ikeSuite, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 3 }, ByteArray(8) { 4 }, ByteArray(8) { 5 }
        )
        val innerPayload = "Inner-IP-SIP-Datagram-Payload-0123456789".toByteArray()

        val childSuites = listOf(
            IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_CBC, 256, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128),
            IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_CBC, 128, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96),
            IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_GCM_16, 256, 0),
            IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_GCM_16, 128, 0)
        )

        for (cs in childSuites) {
            val childKeys = IkeCrypto.deriveChildSaKeys(
                ikeKeys, cs, ByteArray(32) { 7 }, ByteArray(32) { 8 }, byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6, 7, 8)
            )
            // Outbound wrap (encrI/integI) -> unwrap with inbound=false (uses encrI/integI)
            val esp = IpPacketCodec.wrapOuterEsp(childKeys, seq = 17, innerIp = innerPayload, nextHeader = 4, outbound = true)
            val (nextHdr, recovered) = IpPacketCodec.unwrapOuterEsp(childKeys, esp, inbound = false)
            assertEquals(4, nextHdr)
            assertArrayEquals("Outer ESP failed for $cs", innerPayload, recovered)

            // Flip 1 bit -> must reject
            val bad = esp.copyOf()
            bad[bad.size - 1] = (bad[bad.size - 1].toInt() xor 0x80).toByte()
            try {
                IpPacketCodec.unwrapOuterEsp(childKeys, bad, inbound = false)
                fail("Expected tampered outer ESP to fail for $cs")
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun outerEspTunnelSupportsNonAeadCbcWithIntegNone() {
        val ikeSuite = IkeCrypto.NegotiatedIkeSuite(
            IkeCrypto.ENCR_AES_CBC, 256, IkeCrypto.PRF_HMAC_SHA2_256, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128, IkeCrypto.DH_GROUP_14
        )
        val ikeKeys = IkeCrypto.deriveIkeSaKeys(
            ikeSuite, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 3 }, ByteArray(8) { 4 }, ByteArray(8) { 5 }
        )
        val innerPayload = "Carrier-ESP-CBC-NoInteg-Packet".toByteArray()

        for (bits in listOf(128, 256)) {
            val cs = IkeCrypto.NegotiatedChildSuite(IkeCrypto.ENCR_AES_CBC, bits, integId = 0)
            val childKeys = IkeCrypto.deriveChildSaKeys(
                ikeKeys, cs, ByteArray(32) { 9 }, ByteArray(32) { 10 }, byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6, 7, 8)
            )
            assertEquals(0, childKeys.integI.size)
            assertEquals(0, childKeys.integR.size)

            val esp = IpPacketCodec.wrapOuterEsp(childKeys, seq = 3, innerIp = innerPayload, nextHeader = 41, outbound = true)
            // Expected size: 8B ESP header + 16B IV + 16B-aligned ciphertext + 0B ICV
            assertEquals(0, (esp.size - 24) % 16)
            val (nextHdr, recovered) = IpPacketCodec.unwrapOuterEsp(childKeys, esp, inbound = false)
            assertEquals(41, nextHdr)
            assertArrayEquals("Outer ESP INTEG=NONE failed for AES-CBC-$bits", innerPayload, recovered)
        }
    }

    @Test
    fun innerSipTransportModeIpsecRoundTripAllAlgorithms() {
        val ik = ByteArray(16) { (0x11 + it).toByte() }
        val ck = ByteArray(16) { (0x22 + it).toByte() }
        val sipUdp = "REGISTER sip:ims.mnc015.mcc234.3gppnetwork.org SIP/2.0\r\n\r\n".toByteArray()

        for (alg in listOf("hmac-sha-1-96", "hmac-md5-96")) {
            for (ealg in listOf("null", "aes-cbc", "des-ede3-cbc")) {
                val wrapped = IpPacketCodec.wrapInnerSipEsp(alg, ealg, ik, ck, spi = 0x12345678L, seq = 1, transportBytes = sipUdp, nextHeader = 17)
                val (nh, plain) = IpPacketCodec.unwrapInnerSipEsp(alg, ealg, ik, ck, wrapped)
                assertEquals(17, nh)
                assertArrayEquals("Inner SIP IPsec failed for $alg/$ealg", sipUdp, plain)

                val bad = wrapped.copyOf()
                bad[9] = (bad[9].toInt() xor 0x01).toByte()
                try {
                    IpPacketCodec.unwrapInnerSipEsp(alg, ealg, ik, ck, bad)
                    fail("Expected ICV rejection for $alg/$ealg")
                } catch (_: SecurityException) {
                }
            }
        }
    }
}
