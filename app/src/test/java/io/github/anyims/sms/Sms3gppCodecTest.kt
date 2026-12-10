package io.github.anyims.sms

import io.github.anyims.ims.MoSmsSerializationGate
import io.github.anyims.ims.PendingMtTokenStore
import io.github.anyims.util.HexUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class Sms3gppCodecTest {

    @Test
    fun normalizeSmscHandlesBothAndroidHexAndHumanFormat() {
        val (numHex, bytesHex) = Sms3gppCodec.normalizeSmscToAddrBytes("0791447758100650")
        assertEquals("+447785016005", numHex)
        assertArrayEquals(HexUtils.hexToBytes("91447758100650"), bytesHex)

        val (numHuman, bytesHuman) = Sms3gppCodec.normalizeSmscToAddrBytes("+447785016005")
        assertEquals("+447785016005", numHuman)
        assertArrayEquals(bytesHex, bytesHuman)
    }

    @Test
    fun moRpDataWrappingPreservesRawAndroidSubmitTpduBitExactly() {
        val androidSubmitTpdu = HexUtils.hexToBytes("01000C91447700900123000004C8329BFD06")
        val (smscNum, rpData) = Sms3gppCodec.buildMoRpData(42, "0791447758100650", androidSubmitTpdu)

        assertEquals("+447785016005", smscNum)
        assertEquals(0x00, rpData[0].toInt() and 0xFF) // RP-DATA MS -> Network
        assertEquals(42, rpData[1].toInt() and 0xFF)   // RP-MR
        assertEquals(0x00, rpData[2].toInt() and 0xFF) // RP-OA len = 0
        assertEquals(7, rpData[3].toInt() and 0xFF)    // RP-DA len = 7
        val udLenPos = 4 + 7
        assertEquals(androidSubmitTpdu.size, rpData[udLenPos].toInt() and 0xFF)
        assertArrayEquals(androidSubmitTpdu, rpData.copyOfRange(udLenPos + 1, rpData.size))
    }

    @Test
    fun mtRpDataUnwrappingBuildsExactAndroidDeliverPduWithAndWithoutSmsc() {
        val rawDeliverTpdu = HexUtils.hexToBytes("040C9144770090099900006221902100000005C8329BFD06")
        val smscAddr = HexUtils.hexToBytes("91447758100650")
        val mtRp = byteArrayOf(0x01, 0x1B, smscAddr.size.toByte()) + smscAddr +
            byteArrayOf(0x00, rawDeliverTpdu.size.toByte()) + rawDeliverTpdu

        val decoded = Sms3gppCodec.decodeRpPacket(mtRp)
        assertTrue(decoded is Sms3gppCodec.DecodedRpPacket.MtRpData)
        val mt = decoded as Sms3gppCodec.DecodedRpPacket.MtRpData
        assertEquals(0x1B, mt.rpMsgRef)
        assertEquals("+447785016005", mt.smscNumber)
        assertArrayEquals(rawDeliverTpdu, mt.rawTpdu)
        // Android expects [smscLen][smscBytes][rawDeliverTpdu]
        assertEquals(smscAddr.size, mt.androidDeliverPdu[0].toInt() and 0xFF)
        assertArrayEquals(smscAddr, mt.androidDeliverPdu.copyOfRange(1, 1 + smscAddr.size))
        assertArrayEquals(rawDeliverTpdu, mt.androidDeliverPdu.copyOfRange(1 + smscAddr.size, mt.androidDeliverPdu.size))

        // Without SMSC (OA len = 0) -> leading 0x00 byte + rawDeliverTpdu
        val mtNoSmsc = byteArrayOf(0x01, 0x1C, 0x00, 0x00, rawDeliverTpdu.size.toByte()) + rawDeliverTpdu
        val decNoSmsc = Sms3gppCodec.decodeRpPacket(mtNoSmsc) as Sms3gppCodec.DecodedRpPacket.MtRpData
        assertEquals(0x00, decNoSmsc.androidDeliverPdu[0].toInt() and 0xFF)
        assertArrayEquals(rawDeliverTpdu, decNoSmsc.androidDeliverPdu.copyOfRange(1, decNoSmsc.androidDeliverPdu.size))
    }

    @Test
    fun rpAckAndRpErrorEncodeDecode() {
        val ack = Sms3gppCodec.buildMtRpAck(99)
        assertEquals(0x02, ack[0].toInt() and 0xFF)
        assertEquals(99, ack[1].toInt() and 0xFF)

        val err = Sms3gppCodec.buildMtRpError(99, 22)
        assertEquals(0x04, err[0].toInt() and 0xFF)
        assertEquals(99, err[1].toInt() and 0xFF)
        assertEquals(22, err[3].toInt() and 0xFF)

        val netAck = Sms3gppCodec.decodeRpPacket(byteArrayOf(0x03, 0x2A))
        assertEquals(Sms3gppCodec.DecodedRpPacket.RpAck(0x2A), netAck)

        val netErr = Sms3gppCodec.decodeRpPacket(byteArrayOf(0x05, 0x2B, 0x01, 41))
        assertEquals(Sms3gppCodec.DecodedRpPacket.RpError(0x2B, 41), netErr)
    }

    @Test
    fun smsPduBuilderUsesGsm7ForBasicAsciiAndUcs2ForBracketsAndUnicode() {
        val gsm7 = SmsPduBuilder.buildSmsDeliverTpdu("+447700900999", "Code is 123456.")
        // Byte 0 = SMSC len 0, Byte 1 = 0x04, Byte 2 = 12 digits, Byte 3 = 0x91, Bytes 4..9 = 6 BCD bytes, Byte 10 = PID 0x00, Byte 11 = DCS
        assertEquals(0x00, gsm7[0].toInt() and 0xFF)
        assertEquals(0x00, gsm7[11].toInt() and 0xFF) // GSM-7 DCS

        // Brackets [ ] are NOT in basic GSM-7 single-septet table -> must fall back to UCS-2 (0x08)
        val withBrackets = SmsPduBuilder.buildSmsDeliverTpdu("+447700900999", "[AnyIMS] Code 1234")
        assertEquals(0x08, withBrackets[11].toInt() and 0xFF) // UCS-2 DCS

        // Chinese characters -> UCS-2 (0x08)
        val chinese = SmsPduBuilder.buildSmsDeliverTpdu("+447700900999", "验证码 849201")
        assertEquals(0x08, chinese[11].toInt() and 0xFF)
    }

    @Test
    fun isSmsStatusReportTpduDetectsTpMti0x02AndRejectsOtherTypes() {
        // TP-MTI = 0x02 (SMS-STATUS-REPORT), with and without upper flags (TP-MMS, TP-SRQ, TP-UDHI)
        assertTrue(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x02, 0x01)))
        assertTrue(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x06, 0x2A)))
        assertTrue(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x22, 0x10)))
        assertTrue(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x46, 0x10)))

        // TP-MTI = 0x00 (SMS-DELIVER)
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x00, 0x0C)))
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x04, 0x0C)))
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x44, 0x0C)))

        // TP-MTI = 0x01 (SMS-SUBMIT)
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x01, 0x00)))
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x11, 0x00)))
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x51, 0x00)))

        // TP-MTI = 0x03 (reserved) and empty TPDU
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(byteArrayOf(0x03, 0x00)))
        assertFalse(Sms3gppCodec.isSmsStatusReportTpdu(ByteArray(0)))

        // End-to-end RP-DATA carrying an SMS-STATUS-REPORT TPDU
        val statusReportTpdu = HexUtils.hexToBytes("062A0C91447700900123622190210000006221902100050000")
        val smscAddr = HexUtils.hexToBytes("91447758100650")
        val mtRp = byteArrayOf(0x01, 0x33, smscAddr.size.toByte()) + smscAddr +
            byteArrayOf(0x00, statusReportTpdu.size.toByte()) + statusReportTpdu
        val decoded = Sms3gppCodec.decodeRpPacket(mtRp) as Sms3gppCodec.DecodedRpPacket.MtRpData
        assertTrue(Sms3gppCodec.isSmsStatusReportTpdu(decoded.rawTpdu))
        assertEquals(smscAddr.size, decoded.androidDeliverPdu[0].toInt() and 0xFF)
        assertArrayEquals(
            statusReportTpdu,
            decoded.androidDeliverPdu.copyOfRange(1 + smscAddr.size, decoded.androidDeliverPdu.size)
        )
    }

    @Test
    fun moSmsSerializationGatePacesSegmentsUntilRpAckOrFailAll() {
        val gate = MoSmsSerializationGate()
        val moExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "Test-SmsMo").apply { isDaemon = true }
        }
        try {
            val seg1Registered = CountDownLatch(1)
            val seg2Started = CountDownLatch(1)
            val seg2Registered = CountDownLatch(1)
            val bothDone = CountDownLatch(2)

            // Queue segment #1 followed immediately by segment #2 (multi-part MO SMS)
            moExecutor.execute {
                val reg = gate.registerAfterSipAccepted(rpMr = 10, token = 1, messageRef = 101)
                assertTrue(reg is MoSmsSerializationGate.RegisterResult.AwaitingReport)
                seg1Registered.countDown()
                val awaited = (reg as MoSmsSerializationGate.RegisterResult.AwaitingReport)
                    .pending.completionLatch.await(5, TimeUnit.SECONDS)
                assertTrue("Segment #1 should be released by RP-ACK", awaited)
                bothDone.countDown()
            }
            moExecutor.execute {
                seg2Started.countDown()
                val reg = gate.registerAfterSipAccepted(rpMr = 11, token = 2, messageRef = 102)
                assertTrue(reg is MoSmsSerializationGate.RegisterResult.AwaitingReport)
                seg2Registered.countDown()
                val awaited = (reg as MoSmsSerializationGate.RegisterResult.AwaitingReport)
                    .pending.completionLatch.await(5, TimeUnit.SECONDS)
                assertTrue("Segment #2 should be released by failAll drain", awaited)
                bothDone.countDown()
            }

            assertTrue(seg1Registered.await(2, TimeUnit.SECONDS))
            // Segment #2 MUST remain blocked behind segment #1 until RP-ACK arrives
            assertFalse(seg2Started.await(120, TimeUnit.MILLISECONDS))
            assertEquals(1, gate.pendingCount())

            // Deliver RP-ACK for segment #1 -> releases segment #1 immediately so segment #2 starts
            val seg1Pending = gate.takePendingOrBufferEarly(rpMr = 10, ok = true, rpCause = 0)
            assertNotNull(seg1Pending)
            seg1Pending!!.signalCompleted()

            assertTrue(seg2Started.await(2, TimeUnit.SECONDS))
            assertTrue(seg2Registered.await(2, TimeUnit.SECONDS))
            assertEquals(1, gate.pendingCount())

            // Teardown failAll (drainAllPending) releases waiting segment #2 immediately
            val drained = gate.drainAllPending()
            assertEquals(1, drained.size)
            assertEquals(11, drained[0].rpMr)
            drained.forEach { it.signalCompleted() }

            assertTrue(bothDone.await(2, TimeUnit.SECONDS))
            assertEquals(0, gate.pendingCount())

            // Early RP-ACK racing ahead of SIP 202 returns CompletedEarly without waiting
            assertNull(gate.takePendingOrBufferEarly(rpMr = 77, ok = true, rpCause = 0))
            val earlyRes = gate.registerAfterSipAccepted(rpMr = 77, token = 3, messageRef = 103)
            assertTrue(earlyRes is MoSmsSerializationGate.RegisterResult.CompletedEarly)
            assertTrue((earlyRes as MoSmsSerializationGate.RegisterResult.CompletedEarly).report.ok)

            // Identity-guarded removeIfStillPending ignores stale entry after same RP-MR is reused
            val first = (gate.registerAfterSipAccepted(rpMr = 5, token = 4, messageRef = 104)
                as MoSmsSerializationGate.RegisterResult.AwaitingReport).pending
            val second = (gate.registerAfterSipAccepted(rpMr = 5, token = 5, messageRef = 105)
                as MoSmsSerializationGate.RegisterResult.AwaitingReport).pending
            assertEquals("Evicted entry latch must be released", 0L, first.completionLatch.count)
            assertFalse(gate.removeIfStillPending(first))
            assertEquals(1, gate.pendingCount())
            assertTrue(gate.removeIfStillPending(second))
            assertEquals(0, gate.pendingCount())
        } finally {
            moExecutor.shutdownNow()
        }
    }

    @Test
    fun pendingMtTokenStorePrunesEntriesOlderThan60SecondsAndKeepsFreshEntries() {
        val nowMs = AtomicLong(1_000L)
        val store = PendingMtTokenStore<String>(ttlMs = 60_000L, clockMs = { nowMs.get() })

        store.put(token = 101, value = "mt-old")
        nowMs.set(30_000L)
        store.put(token = 102, value = "mt-fresh")
        assertEquals(2, store.size())

        // At exact 60_000ms boundary for token 101 -> still valid (not older than 60s)
        nowMs.set(61_000L)
        assertEquals(0, store.pruneExpired())
        assertTrue(store.contains(101))
        assertTrue(store.contains(102))

        // At 60_001ms age for token 101 -> evicted, while token 102 (age 31_001ms) stays
        nowMs.set(61_001L)
        assertEquals(1, store.pruneExpired())
        assertFalse(store.contains(101))
        assertTrue(store.contains(102))
        assertNull(store.remove(101))
        assertEquals("mt-fresh", store.remove(102))
        assertEquals(0, store.size())

        // Removing an already-expired token triggers automatic pruning and returns null
        nowMs.set(100_000L)
        store.put(token = 201, value = "mt-will-expire")
        nowMs.set(150_000L)
        store.put(token = 202, value = "mt-still-fresh")
        nowMs.set(160_001L)
        assertNull(store.remove(201))
        assertEquals(1, store.size())
        assertEquals("mt-still-fresh", store.remove(202))
        assertEquals(0, store.size())
    }
}
