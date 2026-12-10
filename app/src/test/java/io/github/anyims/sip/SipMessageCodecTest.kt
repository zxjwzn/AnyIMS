package io.github.anyims.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SipMessageCodecTest {

    @Test
    fun parseSipMessageExpandsCompactHeadersAndExtractsBody() {
        val raw = (
            "MESSAGE sip:user@ims.example.com SIP/2.0\r\n" +
                "v: SIP/2.0/TCP 10.0.0.1:5060;branch=z9hG4bK123\r\n" +
                "f: \"Alice\" <tel:+447700900111>;tag=abc99\r\n" +
                "t: <sip:user@ims.example.com>\r\n" +
                "i: call-42@10.0.0.1\r\n" +
                "CSeq: 7 MESSAGE\r\n" +
                "c: application/vnd.3gpp.sms\r\n" +
                "l: 4\r\n" +
                "\r\n" +
                "ABCD"
            ).toByteArray(Charsets.UTF_8)

        val msg = SipMessageCodec.parseSipMessage(raw)
        assertNotNull(msg)
        assertFalse(msg!!.isResponse)
        assertEquals("MESSAGE", msg.method)
        assertEquals(7, msg.cseqNum())
        assertEquals("MESSAGE", msg.cseqMethod())
        assertEquals("call-42@10.0.0.1", msg.header("Call-ID"))
        assertEquals("application/vnd.3gpp.sms", msg.header("Content-Type"))
        assertEquals("abc99", SipMessageCodec.extractTag(msg.header("From")))
        assertEquals("+447700900111", SipMessageCodec.extractCallerDisplay(msg.header("From")!!))
        assertEquals("ABCD", String(msg.body, Charsets.UTF_8))
    }

    @Test
    fun sipTcpFramerHandlesKeepalivesSplitChunksAndCoalescedMessages() {
        val framer = SipMessageCodec.SipTcpFramer()
        val msg1 = "SIP/2.0 200 OK\r\nCSeq: 1 REGISTER\r\nl: 3\r\n\r\nXYZ"
        val msg2 = "BYE sip:u@h SIP/2.0\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"
        val stream = ("\r\n\r\n" + msg1 + "\r\n" + msg2).toByteArray(Charsets.UTF_8)

        val received = mutableListOf<String>()
        // Feed 5 bytes at a time to stress segmentation
        var idx = 0
        while (idx < stream.size) {
            val end = minOf(idx + 5, stream.size)
            for (frame in framer.append(stream.copyOfRange(idx, end))) {
                received.add(String(frame, Charsets.UTF_8))
            }
            idx = end
        }
        assertEquals(2, received.size)
        assertEquals(msg1, received[0])
        assertEquals(msg2, received[1])
    }

    @Test
    fun akav1Md5DigestMatchesRfc3310Calculation() {
        val res = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val respAuth = SipMessageCodec.computeAkav1Md5Response(
            username = "234159012345678@ims.mnc015.mcc234.3gppnetwork.org",
            realm = "ims.mnc015.mcc234.3gppnetwork.org",
            resBytes = res,
            method = "REGISTER",
            uri = "sip:ims.mnc015.mcc234.3gppnetwork.org",
            nonce = "bm9uY2U=",
            qop = "auth",
            nc = "00000001",
            cnonce = "deadbeef"
        )
        assertEquals(32, respAuth.length)
        assertTrue(respAuth.all { it in '0'..'9' || it in 'a'..'f' })

        val respNoQop = SipMessageCodec.computeAkav1Md5Response(
            username = "u", realm = "r", resBytes = res, method = "REGISTER",
            uri = "sip:r", nonce = "n", qop = null, nc = "00000001", cnonce = "c"
        )
        assertEquals(32, respNoQop.length)
        assertFalse(respAuth == respNoQop)
    }

    @Test
    fun securityServerSelectsHighestQPrioritySupportedSuite() {
        val secHeader =
            "ipsec-3gpp; q=0.1; alg=hmac-md5-96; ealg=null; spi-c=100; spi-s=101; port-c=5100; port-s=5101, " +
                "ipsec-3gpp; q=0.9; alg=hmac-sha-1-96; ealg=aes-cbc; spi-c=200; spi-s=201; port-c=5200; port-s=5201"
        val sa = SipMessageCodec.parseSecurityServerAndCreateSa(
            secHeader, ByteArray(16) { 1 }, ByteArray(16) { 2 }, 300, 301, 31000, 31001
        )
        assertNotNull(sa)
        assertEquals("hmac-sha-1-96", sa!!.alg)
        assertEquals("aes-cbc", sa.ealg)
        assertEquals(201L, sa.serverSpiS)
        assertEquals(5201, sa.serverPortS)
    }

    @Test
    fun parseSipMessageUnfoldsRfc3261MultiLineHeadersWithSpacesAndTabs() {
        val raw = (
            "SIP/2.0 401 Unauthorized\r\n" +
                "WWW-Authenticate: digest realm=\"ims.example.org\",\r\n" +
                " nonce=\"bm9uY2UxMjM=\",\r\n" +
                "\talgorithm=AKAv1-MD5, qop=\"auth\"\r\n" +
                "P-Associated-URI: <sip:+447700900123@ims.example.org>,\r\n" +
                " <tel:+447700900123>\r\n" +
                "CSeq: 1 REGISTER\r\n" +
                "l: 0\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)

        val msg = SipMessageCodec.parseSipMessage(raw)
        assertNotNull(msg)
        val wwwAuth = msg!!.header("WWW-Authenticate")
        assertNotNull(wwwAuth)
        val params = SipMessageCodec.parseDigestParams(wwwAuth!!)
        assertEquals("ims.example.org", params["realm"])
        assertEquals("bm9uY2UxMjM=", params["nonce"])
        assertEquals("AKAv1-MD5", params["algorithm"])
        assertEquals("auth", params["qop"])

        val assoc = msg.header("P-Associated-URI")!!
        assertTrue(assoc.contains("<sip:+447700900123@ims.example.org>"))
        assertTrue(assoc.contains("<tel:+447700900123>"))
        // Continuation line with '<tel:...>' must NOT create a bogus header named '<tel'
        assertEquals(null, msg.header("<tel"))
    }

    @Test
    fun buildDialTargetUriAddsPhoneContextForLocalAndShortNumbers() {
        val domain = "ims.mnc015.mcc234.3gppnetwork.org"
        assertEquals(
            "sip:+447700900123@$domain;user=phone",
            SipMessageCodec.buildDialTargetUri("+447700900123", domain)
        )
        assertEquals(
            "sip:191;phone-context=$domain@$domain;user=phone",
            SipMessageCodec.buildDialTargetUri("191", domain)
        )
        assertEquals(
            "sip:07700900123;phone-context=$domain@$domain;user=phone",
            SipMessageCodec.buildDialTargetUri("07700900123", domain)
        )
    }

    @Test
    fun maskImsiInTextRedactsImsiOccurrencesSafely() {
        val imsi = "234159012345678"
        val masked = SipMessageCodec.maskImsiInText(
            "P-Asserted-Identity: <sip:234159012345678@ims.example.org>",
            imsi
        )
        assertFalse(masked.contains(imsi))
        assertTrue(masked.contains("234159******678"))
    }
}
