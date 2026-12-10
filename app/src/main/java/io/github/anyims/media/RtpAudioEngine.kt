package io.github.anyims.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import io.github.anyims.ike.IkeCrypto
import io.github.anyims.tunnel.EspTunnel
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin real-time RTP audio engine for Android ImsService VoWiFi calls.
 *
 * Crucial integration difference vs standalone VoIP apps:
 * - Does NOT touch AudioManager.mode or AudioManager.isSpeakerphoneOn, because Android Telecom
 *   already manages MODE_IN_COMMUNICATION + Earpiece/Speaker/Bluetooth SCO routing natively via
 *   MmTelFeature.setCallAudioHandler(AUDIO_HANDLER_ANDROID).
 * - Uses AudioSource.VOICE_COMMUNICATION and USAGE_VOICE_COMMUNICATION for hardware AEC/NS and
 *   seamless Telecom audio routing.
 */
class RtpAudioEngine(
    private val tunnel: EspTunnel,
    private val localRtpPort: Int,
    private val log: (String) -> Unit
) : Closeable {

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val held = AtomicBoolean(false)

    @Volatile private var remoteIp: InetAddress? = null
    @Volatile private var remotePort: Int = -1
    @Volatile private var codec: SdpCodec.CodecChoice? = null
    @Volatile private var onFirstRtpReceived: (() -> Unit)? = null
    private val firstRtpNotified = AtomicBoolean(false)

    private val jitterBuffer = RtpCodecUtils.RtpJitterBuffer()
    private val rtpSeq = AtomicInteger(IkeCrypto.random.nextInt(30000))
    private val rtpSsrc = IkeCrypto.random.nextInt()
    @Volatile private var rtpTimestamp: Long = IkeCrypto.random.nextInt(0x1FFFFFFF).toLong()
    private val sendLock = Any()

    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    fun setMuted(mute: Boolean) {
        muted.set(mute)
    }

    fun isMuted(): Boolean = muted.get()

    fun setHeld(onHold: Boolean) {
        held.set(onHold)
        if (onHold) jitterBuffer.clear()
    }

    @Synchronized
    fun startOrUpdate(
        remoteMediaIp: InetAddress,
        remoteMediaPort: Int,
        chosenCodec: SdpCodec.CodecChoice,
        onFirstIncomingRtp: (() -> Unit)? = null
    ) {
        remoteIp = remoteMediaIp
        remotePort = remoteMediaPort
        if (onFirstIncomingRtp != null) onFirstRtpReceived = onFirstIncomingRtp

        if (running.get()) {
            if (codec == chosenCodec) {
                log("RTP updated target -> ${remoteMediaIp.hostAddress}:$remoteMediaPort (${chosenCodec.type.displayName})")
                return
            }
            close()
        }

        codec = chosenCodec
        firstRtpNotified.set(false)
        jitterBuffer.clear()
        running.set(true)

        tunnel.registerMediaUdpPort(localRtpPort) { _, _, raw ->
            if (!running.get() || held.get()) return@registerMediaUdpPort
            val parsed = RtpCodecUtils.parseRtpPacket(raw, chosenCodec.payloadType) ?: return@registerMediaUdpPort
            if (firstRtpNotified.compareAndSet(false, true)) {
                onFirstRtpReceived?.invoke()
            }
            jitterBuffer.push(parsed)
        }

        log("RTP engine started: local:$localRtpPort <-> ${remoteMediaIp.hostAddress}:$remoteMediaPort (${chosenCodec.type.displayName}, PT=${chosenCodec.payloadType}, octetAlign=${chosenCodec.octetAlign}, DTMF=${chosenCodec.dtmfPayloadType})")

        rxThread = Thread({ runRxLoop(chosenCodec) }, "AnyIMS-RtpRX").apply { isDaemon = true; start() }
        txThread = Thread({ runTxLoop(chosenCodec) }, "AnyIMS-RtpTX").apply { isDaemon = true; start() }
    }

    fun sendDtmf(digit: Char) {
        val c = codec ?: return
        val dtmfPt = c.dtmfPayloadType ?: return
        val eventCode = when (digit) {
            in '0'..'9' -> digit - '0'
            '*' -> 10
            '#' -> 11
            else -> return
        }
        val dstIp = remoteIp ?: return
        val dstPort = remotePort
        if (dstPort <= 0 || !running.get()) return

        Thread({
            try {
                val step = c.type.sampleRate / 50
                val ts = rtpTimestamp
                for (i in 1..6) {
                    if (!running.get()) break
                    val isEnd = i >= 4
                    val duration = minOf(i, 4) * step
                    val payload = byteArrayOf(
                        eventCode.toByte(),
                        ((if (isEnd) 0x80 else 0x00) or 10).toByte(),
                        ((duration ushr 8) and 0xFF).toByte(),
                        (duration and 0xFF).toByte()
                    )
                    sendRtpPacket(dstIp, dstPort, dtmfPt, marker = (i == 1), ts = ts, payload = payload)
                    Thread.sleep(20)
                }
            } catch (_: Throwable) {
            }
        }, "AnyIMS-DTMF").apply { isDaemon = true; start() }
    }

    @SuppressLint("MissingPermission")
    private fun runTxLoop(c: SdpCodec.CodecChoice) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50
        val frameBytes = frameSamples * 2

        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var encoder: MediaCodec? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, frameBytes * 8)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                log("ERROR: AudioRecord failed to initialize (check RECORD_AUDIO permission)")
                return
            }

            val sessionId = recorder.audioSessionId
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    val created = AcousticEchoCanceler.create(sessionId)
                    aec = created
                    created?.setEnabled(true)
                }
            } catch (_: Throwable) {
            }
            try {
                if (NoiseSuppressor.isAvailable()) {
                    val created = NoiseSuppressor.create(sessionId)
                    ns = created
                    created?.setEnabled(true)
                }
            } catch (_: Throwable) {
            }
            val aecEnabled = try { aec?.enabled == true } catch (_: Throwable) { false }
            val nsEnabled = try { ns?.enabled == true } catch (_: Throwable) { false }
            log("RTP TX AudioFX (session=$sessionId): aec=$aecEnabled, ns=$nsEnabled")

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val bitrate = if (c.type == SdpCodec.AudioCodecType.AMR_WB) 12650 else 12200
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                encoder = MediaCodec.createEncoderByType(mime).apply {
                    configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            recorder.startRecording()
            val pcmBuf = ByteArray(frameBytes)
            val silenceBuf = ByteArray(frameBytes)
            val info = MediaCodec.BufferInfo()
            var isFirstPacket = true
            var ptsUs = 0L

            while (running.get()) {
                val read = readFully(recorder, pcmBuf)
                if (read < frameBytes) continue
                if (held.get()) continue
                val inputPcm = if (muted.get()) silenceBuf else pcmBuf

                val dstIp = remoteIp ?: continue
                val dstPort = remotePort
                if (dstPort <= 0) continue

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU -> {
                        val encoded = RtpCodecUtils.encodePcmu(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.PCMA -> {
                        val encoded = RtpCodecUtils.encodePcma(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val enc = encoder ?: continue
                        val inIdx = enc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = enc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(inputPcm)
                            enc.queueInputBuffer(inIdx, 0, inputPcm.size, ptsUs, 0)
                            ptsUs += 20_000L
                        }
                        var outIdx = enc.dequeueOutputBuffer(info, 10_000)
                        while (outIdx >= 0) {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                val frame = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.get(frame)
                                val rtpPayload = RtpCodecUtils.packAmrFrameToRtp(
                                    frame,
                                    isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                                    octetAlign = c.octetAlign
                                )
                                if (rtpPayload != null) {
                                    val ts = rtpTimestamp
                                    rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                                    sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, rtpPayload)
                                    isFirstPacket = false
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            outIdx = enc.dequeueOutputBuffer(info, 0)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (running.get()) log("WARN: RTP TX loop error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { recorder?.stop() } catch (_: Throwable) {}
            try { aec?.release() } catch (_: Throwable) {}
            try { ns?.release() } catch (_: Throwable) {}
            try { recorder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
        }
    }

    private fun runRxLoop(c: SdpCodec.CodecChoice) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50
        val frameBytes = frameSamples * 2
        val silencePcm = ByteArray(frameBytes)
        var lastGoodPcm = ByteArray(frameBytes)

        var track: AudioTrack? = null
        var decoder: MediaCodec? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, frameBytes * 6))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                decoder = MediaCodec.createDecoderByType(mime).apply {
                    configure(fmt, null, null, 0)
                    start()
                }
            }

            track.play()
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            var consecutiveMisses = 0
            val frameNs = 20_000_000L
            var nextTickNs = System.nanoTime()

            while (running.get()) {
                val nowNs = System.nanoTime()
                val sleepNs = nextTickNs - nowNs
                if (sleepNs > 1_000_000L) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepNs < -100_000_000L) {
                    nextTickNs = nowNs
                }

                if (held.get()) {
                    nextTickNs = System.nanoTime() + 20_000_000L
                    continue
                }

                val poll = jitterBuffer.pollForPlayout(System.currentTimeMillis())
                if (poll.isPrimingOrIdle) {
                    nextTickNs = System.nanoTime() + 10_000_000L
                    continue
                }

                val pkt = poll.packet
                if (pkt == null) {
                    consecutiveMisses++
                    if (consecutiveMisses <= 3) {
                        RtpCodecUtils.attenuatePcmInPlace(lastGoodPcm)
                        track.write(lastGoodPcm, 0, lastGoodPcm.size)
                    } else {
                        track.write(silencePcm, 0, silencePcm.size)
                        if (consecutiveMisses == 8) jitterBuffer.enterIdleForReprime()
                    }
                    nextTickNs += frameNs
                    continue
                }

                consecutiveMisses = 0
                var playedFrames = 0

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU -> {
                        val pcm = RtpCodecUtils.decodePcmu(pkt.payload)
                        track.write(pcm, 0, pcm.size)
                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                        playedFrames = maxOf(1, pcm.size / frameBytes)
                    }
                    SdpCodec.AudioCodecType.PCMA -> {
                        val pcm = RtpCodecUtils.decodePcma(pkt.payload)
                        track.write(pcm, 0, pcm.size)
                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                        playedFrames = maxOf(1, pcm.size / frameBytes)
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val dec = decoder ?: continue
                        val frames = RtpCodecUtils.unpackRtpToAmrFrames(
                            pkt.payload,
                            isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                            octetAlign = c.octetAlign
                        )
                        if (frames.isEmpty()) {
                            track.write(silencePcm, 0, silencePcm.size)
                            playedFrames = 1
                        } else {
                            for (frame in frames) {
                                val inIdx = dec.dequeueInputBuffer(5_000)
                                if (inIdx >= 0) {
                                    val inBuf = dec.getInputBuffer(inIdx)
                                    inBuf?.clear()
                                    inBuf?.put(frame)
                                    dec.queueInputBuffer(inIdx, 0, frame.size, ptsUs, 0)
                                    ptsUs += 20_000L
                                }
                                var outIdx = dec.dequeueOutputBuffer(info, 5_000)
                                while (outIdx >= 0) {
                                    val outBuf = dec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
                                        val pcm = ByteArray(info.size)
                                        outBuf.position(info.offset)
                                        outBuf.get(pcm)
                                        track.write(pcm, 0, pcm.size)
                                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                                        playedFrames += maxOf(1, pcm.size / frameBytes)
                                    }
                                    dec.releaseOutputBuffer(outIdx, false)
                                    outIdx = dec.dequeueOutputBuffer(info, 0)
                                }
                            }
                            if (playedFrames == 0) playedFrames = 1
                        }
                    }
                }
                nextTickNs += frameNs * playedFrames
            }
        } catch (e: Throwable) {
            if (running.get()) log("WARN: RTP RX loop error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { track?.stop() } catch (_: Throwable) {}
            try { track?.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
        }
    }

    private fun sendRtpPacket(dstIp: InetAddress, dstPort: Int, pt: Int, marker: Boolean, ts: Long, payload: ByteArray) {
        val seq = rtpSeq.incrementAndGet() and 0xFFFF
        val pkt = RtpCodecUtils.buildRtpPacket(pt, seq, ts, rtpSsrc, marker, payload)
        synchronized(sendLock) {
            tunnel.sendMediaUdp(dstIp, localRtpPort, dstPort, pkt)
        }
    }

    private fun readFully(recorder: AudioRecord, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size && running.get()) {
            val n = recorder.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        tunnel.unregisterMediaUdpPort(localRtpPort)
        log("RTP engine stopped (rx=${jitterBuffer.rxCount}, reordered=${jitterBuffer.reorderedCount}, plc=${jitterBuffer.plcCount}, overflow=${jitterBuffer.droppedOverflowCount})")
        jitterBuffer.wakeUp()
        jitterBuffer.clear()
        txThread?.interrupt()
        rxThread?.interrupt()
        try { txThread?.join(300) } catch (_: Throwable) {}
        try { rxThread?.join(300) } catch (_: Throwable) {}
    }
}
