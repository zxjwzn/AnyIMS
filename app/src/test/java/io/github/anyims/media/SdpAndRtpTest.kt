package io.github.anyims.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpAndRtpTest {

    @Test
    fun sdpOfferParseAndAnswerSelectionRespectsPriorityAndPreconditions() {
        val remoteOfferSdp = """
            v=0
            o=- 1000 1 IN IP4 10.1.2.3
            s=-
            c=IN IP4 10.1.2.3
            t=0 0
            m=audio 24000 RTP/AVP 0 99 98 97 101
            a=rtpmap:97 AMR-WB/16000
            a=fmtp:97 octet-align=1
            a=rtpmap:98 AMR-WB/16000
            a=fmtp:98 octet-align=0
            a=rtpmap:99 AMR/8000
            a=rtpmap:101 telephone-event/16000
            a=des:qos mandatory local sendrecv
            a=sendrecv
        """.trimIndent().replace("\n", "\r\n")

        val parsed = SdpCodec.parseRemoteSdp(remoteOfferSdp)
        assertNotNull(parsed)
        assertEquals("10.1.2.3", parsed!!.remoteIp)
        assertEquals(24000, parsed.remotePort)
        assertTrue(parsed.hasPreconditions)
        assertEquals("sendrecv", parsed.direction)
        assertEquals(SdpCodec.AudioCodecType.AMR_WB, parsed.chosenCodec?.type)
        assertEquals(97, parsed.chosenCodec?.payloadType)
        assertEquals(true, parsed.chosenCodec?.octetAlign)
        assertEquals(101, parsed.chosenCodec?.dtmfPayloadType)

        val answerHold = SdpCodec.buildAnswer("10.2.3.4", 41000, false, parsed, direction = "sendonly", sessionId = 55, sessionVersion = 56)
        assertTrue(answerHold.contains("a=curr:qos local sendrecv"))
        assertTrue(answerHold.contains("a=sendonly"))
        assertTrue(answerHold.contains("m=audio 41000 RTP/AVP 97 101"))

        val parsedHold = SdpCodec.parseRemoteSdp(answerHold)
        assertEquals("sendonly", parsedHold?.direction)
    }

    @Test
    fun sdpBuildOfferPreconditionsFlagAndBuildAnswerQosLines() {
        // Default buildOffer omits QoS preconditions
        val defaultOffer = SdpCodec.buildOffer("10.0.0.2", 40000, isIpv6 = false, sessionId = 100, sessionVersion = 100)
        assertFalse(defaultOffer.contains("a=curr:qos"))
        assertFalse(defaultOffer.contains("a=des:qos"))
        val parsedDefaultOffer = SdpCodec.parseRemoteSdp(defaultOffer)
        assertNotNull(parsedDefaultOffer)
        assertFalse(parsedDefaultOffer!!.hasPreconditions)

        // buildOffer(includePreconditions = true) appends all 4 3GPP QoS lines before a=ptime:20
        val precondOffer = SdpCodec.buildOffer(
            localIp = "10.0.0.2",
            localRtpPort = 40000,
            isIpv6 = false,
            direction = "sendrecv",
            sessionId = 100,
            sessionVersion = 101,
            includePreconditions = true
        )
        val expectedQosLines = listOf(
            "a=curr:qos local sendrecv",
            "a=curr:qos remote sendrecv",
            "a=des:qos mandatory local sendrecv",
            "a=des:qos optional remote sendrecv"
        )
        val ptimeIdx = precondOffer.indexOf("a=ptime:20")
        assertTrue("Expected a=ptime:20 in offer", ptimeIdx > 0)
        for (qosLine in expectedQosLines) {
            val idx = precondOffer.indexOf(qosLine)
            assertTrue("Missing $qosLine in offer", idx in 0 until ptimeIdx)
        }
        val parsedPrecondOffer = SdpCodec.parseRemoteSdp(precondOffer)
        assertNotNull(parsedPrecondOffer)
        assertTrue(parsedPrecondOffer!!.hasPreconditions)

        // buildAnswer echoes QoS precondition lines before a=ptime:20 when remote offer has preconditions
        val precondAnswer = SdpCodec.buildAnswer(
            localIp = "10.0.0.3",
            localRtpPort = 42000,
            isIpv6 = false,
            remoteOffer = parsedPrecondOffer,
            direction = "sendrecv",
            sessionId = 200,
            sessionVersion = 201
        )
        val answerPtimeIdx = precondAnswer.indexOf("a=ptime:20")
        assertTrue("Expected a=ptime:20 in answer", answerPtimeIdx > 0)
        for (qosLine in expectedQosLines) {
            val idx = precondAnswer.indexOf(qosLine)
            assertTrue("Missing $qosLine in answer", idx in 0 until answerPtimeIdx)
        }
        assertTrue(SdpCodec.parseRemoteSdp(precondAnswer)!!.hasPreconditions)

        // buildAnswer omits QoS precondition lines when remote offer has no preconditions
        val plainAnswer = SdpCodec.buildAnswer(
            localIp = "10.0.0.3",
            localRtpPort = 42000,
            isIpv6 = false,
            remoteOffer = parsedDefaultOffer,
            direction = "sendrecv",
            sessionId = 200,
            sessionVersion = 202
        )
        assertFalse(plainAnswer.contains("a=curr:qos"))
        assertFalse(plainAnswer.contains("a=des:qos"))
    }

    @Test
    fun rtpPacketBuildAndParseWithCsrcExtensionAndPadding() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val rtp = RtpCodecUtils.buildRtpPacket(pt = 97, seq = 65535, ts = 123456L, ssrc = 0x11223344, marker = true, payload = payload)
        val parsed = RtpCodecUtils.parseRtpPacket(rtp, expectedPt = 97)
        assertNotNull(parsed)
        assertEquals(65535, parsed!!.seq)
        assertEquals(0x11223344, parsed.ssrc)
        assertTrue(parsed.marker)
        assertArrayEquals(payload, parsed.payload)
        assertNull(RtpCodecUtils.parseRtpPacket(rtp, expectedPt = 98))

        // RTP with 1 CSRC (4B), 1 extension word (8B), and 3 bytes padding
        val complex = ByteArray(12 + 4 + 8 + payload.size + 3)
        complex[0] = (0x80 or 0x20 or 0x10 or 0x01).toByte() // V=2, P=1, X=1, CC=1
        complex[1] = 97.toByte()
        complex[2] = 0x00; complex[3] = 0x05 // seq=5
        complex[16] = 0xBE.toByte(); complex[17] = 0xDE.toByte(); complex[18] = 0x00; complex[19] = 0x01 // ext len = 1 word
        System.arraycopy(payload, 0, complex, 24, payload.size)
        complex[complex.size - 1] = 3.toByte()
        val parsedComplex = RtpCodecUtils.parseRtpPacket(complex, expectedPt = 97)
        assertNotNull(parsedComplex)
        assertEquals(5, parsedComplex!!.seq)
        assertArrayEquals(payload, parsedComplex.payload)
    }

    @Test
    fun rfc4867AmrWbAndNbPackUnpackBothOctetAlignedAndBandwidthEfficient() {
        // AMR-WB mode 2 (12.65 kbps) -> 253 bits -> 32 speech bytes (last 3 bits of last byte are zero)
        val wbFrame = ByteArray(1 + 32)
        wbFrame[0] = ((2 shl 3) or (1 shl 2)).toByte() // FT=2, Q=1
        for (i in 1..31) wbFrame[i] = (i * 11).toByte()
        wbFrame[32] = 0xE0.toByte() // top 5 bits valid, bottom 3 bits 0

        for (octetAlign in listOf(true, false)) {
            val packed = RtpCodecUtils.packAmrFrameToRtp(wbFrame, isWideband = true, octetAlign = octetAlign)
            assertNotNull(packed)
            val unpacked = RtpCodecUtils.unpackRtpToAmrFrames(packed!!, isWideband = true, octetAlign = octetAlign)
            assertEquals(1, unpacked.size)
            assertArrayEquals("AMR-WB round-trip failed (octetAlign=$octetAlign)", wbFrame, unpacked[0])
        }

        // AMR-NB mode 7 (12.2 kbps) -> 244 bits -> 31 speech bytes (bottom 4 bits zero)
        val nbFrame = ByteArray(1 + 31)
        nbFrame[0] = ((7 shl 3) or (1 shl 2)).toByte()
        for (i in 1..30) nbFrame[i] = (i * 5).toByte()
        nbFrame[31] = 0xF0.toByte()

        for (octetAlign in listOf(true, false)) {
            val packed = RtpCodecUtils.packAmrFrameToRtp(nbFrame, isWideband = false, octetAlign = octetAlign)
            val unpacked = RtpCodecUtils.unpackRtpToAmrFrames(packed!!, isWideband = false, octetAlign = octetAlign)
            assertEquals(1, unpacked.size)
            assertArrayEquals("AMR-NB round-trip failed (octetAlign=$octetAlign)", nbFrame, unpacked[0])
        }
    }

    @Test
    fun g711PcmuAndPcmaRoundTripAndPlcAttenuation() {
        val pcm = ByteArray(320) // 160 samples
        for (i in 0 until 160) {
            val sample = (kotlin.math.sin(i * 0.25) * 16000.0).toInt().toShort()
            pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
        }
        val decU = RtpCodecUtils.decodePcmu(RtpCodecUtils.encodePcmu(pcm))
        val decA = RtpCodecUtils.decodePcma(RtpCodecUtils.encodePcma(pcm))
        assertEquals(pcm.size, decU.size)
        assertEquals(pcm.size, decA.size)
        for (i in 0 until 160) {
            val orig = ((pcm[i * 2].toInt() and 0xFF) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            val uVal = ((decU[i * 2].toInt() and 0xFF) or (decU[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            val aVal = ((decA[i * 2].toInt() and 0xFF) or (decA[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            assertTrue("PCMU error too high: orig=$orig dec=$uVal", kotlin.math.abs(orig - uVal) < 600)
            assertTrue("PCMA error too high: orig=$orig dec=$aVal", kotlin.math.abs(orig - aVal) < 600)
        }

        // PLC attenuates PCM amplitude to 5/8
        val sampleBuf = byteArrayOf(0x00, 0x40) // +16384
        RtpCodecUtils.attenuatePcmInPlace(sampleBuf)
        val after = ((sampleBuf[0].toInt() and 0xFF) or (sampleBuf[1].toInt() shl 8)).toShort().toInt()
        assertEquals(10240, after)
    }

    @Test
    fun jitterBufferReordersOutOfOrderAndHandles16BitSeqWraparoundAndSsrcSwitch() {
        val jb = RtpCodecUtils.RtpJitterBuffer()
        val ssrc1 = 0x1001

        // Push packets across 16-bit wraparound out of order: 65534, 0, 65535, 1
        jb.push(RtpCodecUtils.RtpPacket(65534, ssrc1, false, byteArrayOf(1), 1000))
        jb.push(RtpCodecUtils.RtpPacket(0, ssrc1, false, byteArrayOf(3), 1020))
        jb.push(RtpCodecUtils.RtpPacket(65535, ssrc1, false, byteArrayOf(2), 1040))
        jb.push(RtpCodecUtils.RtpPacket(1, ssrc1, false, byteArrayOf(4), 1060))

        assertEquals(1, jb.reorderedCount)
        val playOrder = mutableListOf<Int>()
        for (i in 0 until 4) {
            val r = jb.pollForPlayout(1080 + i * 20L)
            assertFalse(r.isPrimingOrIdle)
            assertFalse(r.isLoss)
            playOrder.add(r.packet!!.seq)
        }
        assertEquals(listOf(65534, 65535, 0, 1), playOrder)

        // Next poll on empty buffer triggers PLC loss
        val loss = jb.pollForPlayout(1200)
        assertTrue(loss.isLoss)
        assertEquals(1, jb.plcCount)

        // SSRC switch resets jitter buffer cleanly
        val ssrc2 = 0x2002
        jb.push(RtpCodecUtils.RtpPacket(10, ssrc2, true, byteArrayOf(9), 2000))
        // Before prime threshold & before 90ms max wait -> priming
        assertTrue(jb.pollForPlayout(2020).isPrimingOrIdle)
        // After 90ms max wait -> plays out packet 10
        val afterWait = jb.pollForPlayout(2100)
        assertEquals(10, afterWait.packet?.seq)
    }
}
