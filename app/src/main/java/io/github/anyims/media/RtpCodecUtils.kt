package io.github.anyims.media

import java.util.TreeMap

/**
 * Pure JVM RTP packetization, RFC 4867 AMR-WB/AMR-NB packer/unpacker (octet-align=1 & 0),
 * ITU-T G.711 PCMU/PCMA codec, wraparound-safe Jitter Buffer, and PLC attenuator (100% unit-testable).
 */
object RtpCodecUtils {

    val AMR_WB_BITS = intArrayOf(132, 177, 253, 285, 317, 365, 397, 461, 477, 40, 0, 0, 0, 0, 0, 0)
    val AMR_NB_BITS = intArrayOf(95, 103, 118, 134, 148, 159, 204, 244, 39, 0, 0, 0, 0, 0, 0, 0)

    const val JB_PRIME_PACKETS = 4
    const val JB_PRIME_MAX_WAIT_MS = 90L
    const val JB_MAX_PACKETS = 10
    const val JB_TARGET_AFTER_DROP = 4

    fun seqDiff(a: Int, b: Int): Int = ((a - b) shl 16) shr 16

    data class RtpPacket(
        val seq: Int,
        val ssrc: Int,
        val marker: Boolean,
        val payload: ByteArray,
        val arrivalMs: Long
    )

    class RtpJitterBuffer {
        private val lock = Object()
        private val map = TreeMap<Int, RtpPacket>()
        private var initialized = false
        private var primed = false
        private var currentSsrc = 0
        private var baseSeq = 0
        private var nextPlayExtSeq = 0
        private var firstArrivalMs = 0L

        var rxCount = 0
            private set
        var reorderedCount = 0
            private set
        var plcCount = 0
            private set
        var droppedOverflowCount = 0
            private set
        private var maxSeenExtSeq = Int.MIN_VALUE

        data class PollResult(
            val packet: RtpPacket?,
            val isPrimingOrIdle: Boolean,
            val isLoss: Boolean
        )

        fun clear() {
            synchronized(lock) {
                map.clear()
                initialized = false
                primed = false
                maxSeenExtSeq = Int.MIN_VALUE
                rxCount = 0
                reorderedCount = 0
                plcCount = 0
                droppedOverflowCount = 0
                lock.notifyAll()
            }
        }

        fun push(pkt: RtpPacket) {
            synchronized(lock) {
                rxCount++
                if (!initialized || pkt.ssrc != currentSsrc) {
                    resetLocked(pkt)
                    return
                }
                val extSeq = toExtendedSeqLocked(pkt.seq)
                if (kotlin.math.abs(extSeq - nextPlayExtSeq) > 500) {
                    resetLocked(pkt)
                    return
                }
                if (primed && extSeq < nextPlayExtSeq) return

                if (maxSeenExtSeq != Int.MIN_VALUE && extSeq < maxSeenExtSeq) {
                    reorderedCount++
                }
                if (extSeq > maxSeenExtSeq) {
                    maxSeenExtSeq = extSeq
                }
                if (!primed && map.isEmpty()) {
                    firstArrivalMs = pkt.arrivalMs
                }
                map[extSeq] = pkt

                while (map.size > JB_MAX_PACKETS) {
                    val firstKey = map.firstKey()
                    map.remove(firstKey)
                    droppedOverflowCount++
                    if (nextPlayExtSeq <= firstKey) nextPlayExtSeq = firstKey + 1
                }
                if (primed && map.size > JB_MAX_PACKETS - 2) {
                    while (map.size > JB_TARGET_AFTER_DROP) {
                        val firstKey = map.firstKey()
                        map.remove(firstKey)
                        droppedOverflowCount++
                        nextPlayExtSeq = firstKey + 1
                    }
                }
                lock.notifyAll()
            }
        }

        fun pollForPlayout(nowMs: Long): PollResult {
            synchronized(lock) {
                if (!initialized) return PollResult(null, isPrimingOrIdle = true, isLoss = false)
                if (!primed) {
                    val waitedMs = nowMs - firstArrivalMs
                    if (map.size >= JB_PRIME_PACKETS || (map.isNotEmpty() && waitedMs >= JB_PRIME_MAX_WAIT_MS)) {
                        primed = true
                        nextPlayExtSeq = map.firstKey()
                    } else {
                        return PollResult(null, isPrimingOrIdle = true, isLoss = false)
                    }
                }

                val exact = map.remove(nextPlayExtSeq)
                if (exact != null) {
                    nextPlayExtSeq++
                    return PollResult(exact, isPrimingOrIdle = false, isLoss = false)
                }
                if (map.isEmpty()) {
                    plcCount++
                    return PollResult(null, isPrimingOrIdle = false, isLoss = true)
                }
                val earliestKey = map.firstKey()
                if (earliestKey < nextPlayExtSeq) {
                    return PollResult(map.remove(earliestKey), isPrimingOrIdle = false, isLoss = false)
                }
                val earliestPkt = map[earliestKey]
                val gap = earliestKey - nextPlayExtSeq
                if (gap > 4 || earliestPkt?.marker == true) {
                    val pkt = map.remove(earliestKey)
                    nextPlayExtSeq = earliestKey + 1
                    return PollResult(pkt, isPrimingOrIdle = false, isLoss = false)
                }
                nextPlayExtSeq++
                plcCount++
                return PollResult(null, isPrimingOrIdle = false, isLoss = true)
            }
        }

        fun enterIdleForReprime() {
            synchronized(lock) {
                if (map.isEmpty()) {
                    primed = false
                    firstArrivalMs = 0L
                }
            }
        }

        fun wakeUp() {
            synchronized(lock) { lock.notifyAll() }
        }

        private fun resetLocked(firstPkt: RtpPacket) {
            map.clear()
            initialized = true
            primed = false
            currentSsrc = firstPkt.ssrc
            baseSeq = firstPkt.seq
            nextPlayExtSeq = 0
            maxSeenExtSeq = 0
            firstArrivalMs = firstPkt.arrivalMs
            map[0] = firstPkt
            lock.notifyAll()
        }

        private fun toExtendedSeqLocked(seq16: Int): Int {
            val ref16 = (baseSeq + nextPlayExtSeq) and 0xFFFF
            return nextPlayExtSeq + seqDiff(seq16, ref16)
        }
    }

    fun buildRtpPacket(pt: Int, seq: Int, ts: Long, ssrc: Int, marker: Boolean, payload: ByteArray): ByteArray {
        val pkt = ByteArray(12 + payload.size)
        pkt[0] = 0x80.toByte()
        pkt[1] = ((if (marker) 0x80 else 0x00) or (pt and 0x7F)).toByte()
        pkt[2] = ((seq ushr 8) and 0xFF).toByte()
        pkt[3] = (seq and 0xFF).toByte()
        pkt[4] = ((ts ushr 24) and 0xFF).toByte()
        pkt[5] = ((ts ushr 16) and 0xFF).toByte()
        pkt[6] = ((ts ushr 8) and 0xFF).toByte()
        pkt[7] = (ts and 0xFF).toByte()
        pkt[8] = ((ssrc ushr 24) and 0xFF).toByte()
        pkt[9] = ((ssrc ushr 16) and 0xFF).toByte()
        pkt[10] = ((ssrc ushr 8) and 0xFF).toByte()
        pkt[11] = (ssrc and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 12, payload.size)
        return pkt
    }

    fun parseRtpPacket(rtp: ByteArray, expectedPt: Int, nowMs: Long = System.currentTimeMillis()): RtpPacket? {
        if (rtp.size < 12) return null
        if ((rtp[0].toInt() and 0xC0) != 0x80) return null
        val pt = rtp[1].toInt() and 0x7F
        if (pt != expectedPt) return null
        val marker = (rtp[1].toInt() and 0x80) != 0
        val seq = ((rtp[2].toInt() and 0xFF) shl 8) or (rtp[3].toInt() and 0xFF)
        val ssrc = ((rtp[8].toInt() and 0xFF) shl 24) or
            ((rtp[9].toInt() and 0xFF) shl 16) or
            ((rtp[10].toInt() and 0xFF) shl 8) or
            (rtp[11].toInt() and 0xFF)

        val cc = rtp[0].toInt() and 0x0F
        val hasExt = (rtp[0].toInt() and 0x10) != 0
        val hasPad = (rtp[0].toInt() and 0x20) != 0
        var offset = 12 + cc * 4
        if (hasExt) {
            if (offset + 4 > rtp.size) return null
            val extWords = ((rtp[offset + 2].toInt() and 0xFF) shl 8) or (rtp[offset + 3].toInt() and 0xFF)
            offset += 4 + extWords * 4
        }
        var end = rtp.size
        if (hasPad && end > offset) {
            val padLen = rtp[end - 1].toInt() and 0xFF
            end -= padLen
        }
        if (offset >= end) return null
        return RtpPacket(seq, ssrc, marker, rtp.copyOfRange(offset, end), nowMs)
    }

    fun packAmrFrameToRtp(codecFrame: ByteArray, isWideband: Boolean, octetAlign: Boolean): ByteArray? {
        if (codecFrame.isEmpty()) return null
        val header = codecFrame[0].toInt() and 0xFF
        val ft = (header ushr 3) and 0x0F
        val q = (header ushr 2) and 0x01
        val bitsTable = if (isWideband) AMR_WB_BITS else AMR_NB_BITS
        val speechBits = bitsTable[ft]

        return if (octetAlign) {
            val out = ByteArray(1 + codecFrame.size)
            out[0] = 0xF0.toByte()
            System.arraycopy(codecFrame, 0, out, 1, codecFrame.size)
            out
        } else {
            val writer = BitWriter((10 + speechBits + 7) / 8)
            writer.writeBits(0x0F, 4)
            writer.writeBits(0, 1)
            writer.writeBits(ft, 4)
            writer.writeBits(q, 1)
            if (speechBits > 0) writer.writeBytesBits(codecFrame, 1, speechBits)
            writer.toByteArray()
        }
    }

    fun unpackRtpToAmrFrames(rtpPayload: ByteArray, isWideband: Boolean, octetAlign: Boolean): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        val bitsTable = if (isWideband) AMR_WB_BITS else AMR_NB_BITS
        if (rtpPayload.size < 2) return frames

        if (octetAlign) {
            val tocs = mutableListOf<Pair<Int, Int>>()
            var pos = 1
            while (pos < rtpPayload.size) {
                val b = rtpPayload[pos++].toInt() and 0xFF
                val f = (b ushr 7) and 0x01
                val ft = (b ushr 3) and 0x0F
                val q = (b ushr 2) and 0x01
                tocs.add(ft to q)
                if (f == 0) break
            }
            for ((ft, q) in tocs) {
                val byteLen = (bitsTable[ft] + 7) / 8
                if (ft == 15) continue
                if (pos + byteLen > rtpPayload.size) break
                val frame = ByteArray(1 + byteLen)
                frame[0] = ((ft shl 3) or (q shl 2)).toByte()
                if (byteLen > 0) System.arraycopy(rtpPayload, pos, frame, 1, byteLen)
                pos += byteLen
                frames.add(frame)
            }
        } else {
            val reader = BitReader(rtpPayload)
            if (reader.remainingBits() < 10) return frames
            reader.readBits(4)
            val tocs = mutableListOf<Pair<Int, Int>>()
            while (reader.remainingBits() >= 6) {
                val f = reader.readBits(1)
                val ft = reader.readBits(4)
                val q = reader.readBits(1)
                tocs.add(ft to q)
                if (f == 0) break
            }
            for ((ft, q) in tocs) {
                val speechBits = bitsTable[ft]
                if (ft == 15) continue
                if (reader.remainingBits() < speechBits) break
                val speechBytes = reader.readBytesBits(speechBits)
                val frame = ByteArray(1 + speechBytes.size)
                frame[0] = ((ft shl 3) or (q shl 2)).toByte()
                if (speechBytes.isNotEmpty()) System.arraycopy(speechBytes, 0, frame, 1, speechBytes.size)
                frames.add(frame)
            }
        }
        return frames
    }

    fun attenuatePcmInPlace(pcm16Le: ByteArray) {
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt() shl 8
            val sample = (lo or hi).toShort().toInt()
            val decayed = (sample * 5) / 8
            pcm16Le[i] = (decayed and 0xFF).toByte()
            pcm16Le[i + 1] = ((decayed ushr 8) and 0xFF).toByte()
            i += 2
        }
    }

    fun encodePcmu(pcm16Le: ByteArray): ByteArray {
        val out = ByteArray(pcm16Le.size / 2)
        for (i in out.indices) {
            val sample = (pcm16Le[i * 2].toInt() and 0xFF) or (pcm16Le[i * 2 + 1].toInt() shl 8)
            out[i] = linearToUlaw(sample.toShort().toInt())
        }
        return out
    }

    fun decodePcmu(ulaw: ByteArray): ByteArray {
        val out = ByteArray(ulaw.size * 2)
        for (i in ulaw.indices) {
            val s = ulawToLinear(ulaw[i])
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun encodePcma(pcm16Le: ByteArray): ByteArray {
        val out = ByteArray(pcm16Le.size / 2)
        for (i in out.indices) {
            val sample = (pcm16Le[i * 2].toInt() and 0xFF) or (pcm16Le[i * 2 + 1].toInt() shl 8)
            out[i] = linearToAlaw(sample.toShort().toInt())
        }
        return out
    }

    fun decodePcma(alaw: ByteArray): ByteArray {
        val out = ByteArray(alaw.size * 2)
        for (i in alaw.indices) {
            val s = alawToLinear(alaw[i])
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun linearToUlaw(sampleIn: Int): Byte {
        var sample = sampleIn
        val sign = if (sample < 0) { sample = -sample; 0x80 } else 0
        if (sample > 32635) sample = 32635
        sample += 0x84
        var exp = 7
        var mask = 0x4000
        while (exp > 0 && (sample and mask) == 0) { exp--; mask = mask ushr 1 }
        val mant = (sample ushr (exp + 3)) and 0x0F
        return (sign or (exp shl 4) or mant).inv().toByte()
    }

    private fun ulawToLinear(uByte: Byte): Int {
        val u = uByte.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exp = (u ushr 4) and 0x07
        val mant = u and 0x0F
        var s = ((mant shl 3) + 0x84) shl exp
        s -= 0x84
        return if (sign != 0) -s else s
    }

    private fun linearToAlaw(sampleIn: Int): Byte {
        var sample = sampleIn
        val sign = if (sample >= 0) 0x80 else { sample = -sample - 1; 0x00 }
        if (sample > 32767) sample = 32767
        val comp = if (sample >= 256) {
            var exp = 7
            var mask = 0x4000
            while (exp > 1 && (sample and mask) == 0) { exp--; mask = mask ushr 1 }
            val mant = (sample ushr (exp + 3)) and 0x0F
            (exp shl 4) or mant
        } else {
            sample ushr 4
        }
        return ((comp or sign) xor 0x55).toByte()
    }

    private fun alawToLinear(aByte: Byte): Int {
        val a = (aByte.toInt() xor 0x55) and 0xFF
        val exp = (a and 0x70) ushr 4
        var s = ((a and 0x0F) shl 4) + 8
        if (exp > 0) s = (s + 0x100) shl (exp - 1)
        return if ((a and 0x80) != 0) s else -s
    }

    private class BitWriter(capacityBytes: Int) {
        private val buf = ByteArray(capacityBytes)
        private var bitPos = 0

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if (((value ushr i) and 1) == 1) {
                    val byteIdx = bitPos / 8
                    val shift = 7 - (bitPos % 8)
                    if (byteIdx < buf.size) buf[byteIdx] = (buf[byteIdx].toInt() or (1 shl shift)).toByte()
                }
                bitPos++
            }
        }

        fun writeBytesBits(src: ByteArray, offset: Int, countBits: Int) {
            for (i in 0 until countBits) {
                val srcByteIdx = offset + (i / 8)
                val srcShift = 7 - (i % 8)
                val bit = if (srcByteIdx < src.size) ((src[srcByteIdx].toInt() ushr srcShift) and 1) else 0
                writeBits(bit, 1)
            }
        }

        fun toByteArray(): ByteArray = buf.copyOf((bitPos + 7) / 8)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0
        fun remainingBits(): Int = data.size * 8 - bitPos

        fun readBits(count: Int): Int {
            var v = 0
            for (i in 0 until count) {
                val byteIdx = bitPos / 8
                val shift = 7 - (bitPos % 8)
                val bit = (data[byteIdx].toInt() ushr shift) and 1
                v = (v shl 1) or bit
                bitPos++
            }
            return v
        }

        fun readBytesBits(countBits: Int): ByteArray {
            val out = ByteArray((countBits + 7) / 8)
            for (i in 0 until countBits) {
                if (readBits(1) == 1) {
                    val byteIdx = i / 8
                    val shift = 7 - (i % 8)
                    out[byteIdx] = (out[byteIdx].toInt() or (1 shl shift)).toByte()
                }
            }
            return out
        }
    }
}
