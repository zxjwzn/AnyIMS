package io.github.anyims.tunnel

import io.github.anyims.ike.IkeCrypto
import io.github.anyims.ike.IkeV2EpdgClient
import java.io.Closeable
import java.net.DatagramPacket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure user-space ESP Tunnel Mode + IPv4/IPv6 + UDP + user-space TCP + ICMP
 * + optional inner SIP IPsec Transport Mode (RFC 3329 ipsec-3gpp).
 *
 * Includes liveness detection: notifies [onTunnelClosed] immediately if ePDG sends
 * IKEv2 DELETE or if the underlying socket suffers consecutive fatal errors.
 */
class EspTunnel(
    private val live: IkeV2EpdgClient.LiveEpdgTunnel,
    private val log: (String) -> Unit
) : Closeable {

    data class InnerSipIpsecSa(
        val alg: String,
        val ealg: String,
        val ik: ByteArray,
        val ck: ByteArray,
        val clientSpiC: Long,
        val clientSpiS: Long,
        val serverSpiC: Long,
        val serverSpiS: Long,
        val clientPortC: Int,
        val clientPortS: Int,
        val serverPortC: Int,
        val serverPortS: Int
    ) {
        val outSeqPortS = AtomicInteger(0)
        val outSeqPortC = AtomicInteger(0)
    }

    val isIpv6: Boolean
    val localIp: InetAddress
    val pcscfIps: List<InetAddress>
    @Volatile var pcscfIp: InetAddress
    val localIpText: String
    val pcscfIpText: String get() = pcscfIp.hostAddress ?: ""
    val boundNetworkHandle: Long? get() = live.boundNetworkHandle
    val usesNatTraversalPort: Boolean get() = live.useNonEspMarkerForIke

    @Volatile var innerSipSa: InnerSipIpsecSa? = null
    @Volatile var onUdpReceived: ((srcPort: Int, dstPort: Int, payload: ByteArray, viaInnerIpsec: Boolean) -> Unit)? = null
    @Volatile var onTcpStreamData: ((conn: TcpConn, data: ByteArray) -> Unit)? = null
    @Volatile var onTunnelClosed: ((reason: String) -> Unit)? = null
    @Volatile var onRekeyRequested: ((reason: String) -> Unit)? = null

    private val mediaUdpListeners = ConcurrentHashMap<Int, (srcIp: InetAddress, srcPort: Int, payload: ByteArray) -> Unit>()

    fun registerMediaUdpPort(localPort: Int, listener: (srcIp: InetAddress, srcPort: Int, payload: ByteArray) -> Unit) {
        mediaUdpListeners[localPort] = listener
    }

    fun unregisterMediaUdpPort(localPort: Int) {
        mediaUdpListeners.remove(localPort)
    }

    private val running = AtomicBoolean(false)
    private val tunnelLossReported = AtomicBoolean(false)
    private val consecutiveSendErrors = AtomicInteger(0)
    private val outerOutSeq = AtomicInteger(0)
    private val ip4IdCounter = AtomicInteger(1000)
    private val nextIkeMsgId = AtomicInteger(live.nextIkeMsgId)
    private var rxThread: Thread? = null
    private var keepaliveThread: Thread? = null
    private var tcpRtoThread: Thread? = null

    @Volatile private var externalNatKeepaliveActive: Boolean = false
    @Volatile private var pingLatch: CountDownLatch? = null
    @Volatile private var pingReplyInfo: String? = null

    private val tcpConns = ConcurrentHashMap<String, TcpConn>()
    private val liveness = IkeTunnelLiveness()
    private val dpdLock = Any()

    init {
        val v4Local = live.internalIpv4.firstOrNull()?.substringBefore("/")
        val v4Pcscfs = live.pcscfIpv4
        val v6Local = live.internalIpv6.firstOrNull()?.substringBefore("/")
        val v6Pcscfs = live.pcscfIpv6

        if (!v4Local.isNullOrBlank() && v4Pcscfs.isNotEmpty()) {
            isIpv6 = false
            localIp = InetAddress.getByName(v4Local)
            pcscfIps = v4Pcscfs.map { InetAddress.getByName(it) }
            pcscfIp = pcscfIps[0]
        } else if (!v6Local.isNullOrBlank() && v6Pcscfs.isNotEmpty()) {
            isIpv6 = true
            localIp = InetAddress.getByName(v6Local)
            pcscfIps = v6Pcscfs.map { InetAddress.getByName(it) }
            pcscfIp = pcscfIps[0]
        } else {
            throw IllegalStateException(
                "No matching IP family between internal IP and P-CSCF (v4=${live.internalIpv4}/${live.pcscfIpv4}, v6=${live.internalIpv6}/${live.pcscfIpv6})"
            )
        }
        localIpText = localIp.hostAddress ?: ""
    }

    fun isRunning(): Boolean = running.get()

    fun setExternalNatKeepaliveActive(active: Boolean) {
        externalNatKeepaliveActive = active
    }

    fun sendNatKeepaliveNow(): Boolean {
        if (!running.get() || !live.useNonEspMarkerForIke || live.socket.isClosed) return false
        sendRawWire(byteArrayOf(0xFF.toByte()))
        return true
    }

    fun performIkeDpdStep(): Boolean {
        if (!running.get() || live.socket.isClosed) return false
        var deadMisses: Int? = null
        var sentMsgId: Int? = null
        var probeWire: ByteArray? = null
        var buildError: Throwable? = null
        synchronized(dpdLock) {
            if (!running.get() || live.socket.isClosed) return false
            val nowMs = System.currentTimeMillis()
            when (liveness.evaluateBeforeSend(nowMs)) {
                IkeTunnelLiveness.DpdAction.WAIT_PENDING -> return true
                IkeTunnelLiveness.DpdAction.DECLARE_DEAD -> {
                    deadMisses = liveness.consecutiveMisses
                }
                IkeTunnelLiveness.DpdAction.SEND_PROBE -> {
                    val msgId = nextIkeMsgId.getAndIncrement()
                    try {
                        val probe = IkeCrypto.buildEncryptedIkeMessage(
                            keys = live.ikeKeys,
                            spiI = live.spiI,
                            spiR = live.spiR,
                            exchangeType = 37,
                            flags = 0x08,
                            messageId = msgId,
                            firstInnerPayloadType = 0,
                            innerPlaintext = ByteArray(0)
                        )
                        liveness.onProbeSent(msgId, nowMs)
                        probeWire = wrapIkeWire(probe)
                        sentMsgId = msgId
                    } catch (e: Throwable) {
                        buildError = e
                    }
                }
            }
        }
        val err = buildError
        if (err != null) {
            log("WARN: IKEv2 active DPD probe build failed: ${err.message}")
            return true
        }
        val misses = deadMisses
        if (misses != null) {
            log("WARN: IKEv2 active DPD timeout ($misses misses)")
            notifyTunnelLost("IKEv2 active DPD timeout ($misses misses)")
            return false
        }
        val wire = probeWire
        val msgId = sentMsgId
        if (wire != null && msgId != null) {
            if (!running.get() || live.socket.isClosed) return false
            sendRawWire(wire)
            log("IKEv2 active DPD probe sent (msgId=$msgId)")
        }
        return true
    }

    fun selectPcscf(index: Int) {
        if (index in pcscfIps.indices) pcscfIp = pcscfIps[index]
    }

    fun formatHostForSip(addrText: String): String =
        if (addrText.contains(":")) "[$addrText]" else addrText

    fun start() {
        if (!running.compareAndSet(false, true)) return
        live.socket.soTimeout = 1000
        log("ESP tunnel started: ePDG=${live.remoteAddr.hostAddress}:${live.remotePort}, nonEsp=${live.useNonEspMarkerForIke}, Child=${live.childKeys.suite}")

        rxThread = Thread({
            val buf = ByteArray(8192)
            var consecutiveRxErrors = 0
            while (running.get()) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    live.socket.receive(dp)
                    consecutiveRxErrors = 0
                    handleIncomingWirePacket(buf.copyOfRange(0, dp.length))
                } catch (_: SocketTimeoutException) {
                    consecutiveRxErrors = 0
                } catch (e: Throwable) {
                    if (!running.get()) break
                    consecutiveRxErrors++
                    log("WARN: ESP RX error #$consecutiveRxErrors: ${e.javaClass.simpleName}: ${e.message}")
                    if (consecutiveRxErrors >= 5 || live.socket.isClosed) {
                        notifyTunnelLost("ESP socket RX failure: ${e.message}")
                        break
                    }
                }
            }
        }, "AnyIMS-EspRX").apply { isDaemon = true; start() }

        if (live.useNonEspMarkerForIke) {
            keepaliveThread = Thread({
                while (running.get()) {
                    try {
                        Thread.sleep(20_000L)
                        if (!running.get()) break
                        if (!externalNatKeepaliveActive) {
                            sendRawWire(byteArrayOf(0xFF.toByte()))
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: Throwable) {
                    }
                }
            }, "AnyIMS-NatKA").apply { isDaemon = true; start() }
        }

        tcpRtoThread = Thread({
            while (running.get()) {
                try {
                    Thread.sleep(200L)
                    if (!running.get()) break
                    if (tcpConns.isEmpty()) continue
                    val nowMs = monotonicMs()
                    for ((key, conn) in tcpConns.entries) {
                        if (!running.get()) break
                        if (conn.retransmitDue(nowMs)) {
                            tcpConns.remove(key, conn)
                            log("WARN: ESP-TCP $key exceeded max RTO retries (${TcpStreamState.DEFAULT_MAX_RETRIES}); closing connection")
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Throwable) {
                    if (!running.get()) break
                    log("WARN: ESP-TCP RTO check error: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }, "AnyIMS-TcpRTO").apply { isDaemon = true; start() }
    }

    fun pingPcscf(timeoutMs: Long = 1500): String? {
        val latch = CountDownLatch(1)
        pingReplyInfo = null
        pingLatch = latch
        try {
            if (!isIpv6) {
                val icmp = ByteArray(16)
                icmp[0] = 8
                IpPacketCodec.writeUInt16(icmp, 4, 0x1234)
                IpPacketCodec.writeUInt16(icmp, 6, 1)
                IpPacketCodec.writeUInt16(icmp, 2, IpPacketCodec.internetChecksum(icmp, 0, icmp.size))
                sendInnerIpPayload(1, icmp)
            } else {
                val icmp6 = ByteArray(16)
                icmp6[0] = 128.toByte()
                IpPacketCodec.writeUInt16(icmp6, 4, 0x1234)
                IpPacketCodec.writeUInt16(icmp6, 6, 1)
                IpPacketCodec.writeUInt16(icmp6, 2, IpPacketCodec.transportChecksum(localIp, pcscfIp, 58, icmp6))
                sendInnerIpPayload(58, icmp6)
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return pingReplyInfo
        } finally {
            pingLatch = null
        }
    }

    fun sendUdp(srcPort: Int, dstPort: Int, payload: ByteArray, useInnerIpsec: Boolean) {
        val udpBytes = IpPacketCodec.buildUdpPacket(localIp, pcscfIp, srcPort, dstPort, payload)
        sendTransportPacket(17, dstPort, udpBytes, useInnerIpsec)
    }

    fun sendMediaUdp(dstIp: InetAddress, srcPort: Int, dstPort: Int, payload: ByteArray) {
        if (!running.get()) return
        val udpBytes = IpPacketCodec.buildUdpPacket(localIp, dstIp, srcPort, dstPort, payload)
        val innerIpBytes = IpPacketCodec.wrapIpHeader(localIp, dstIp, 17, udpBytes, ip4IdCounter.incrementAndGet())
        val outerEsp = IpPacketCodec.wrapOuterEsp(
            keys = live.childKeys,
            seq = outerOutSeq.incrementAndGet(),
            innerIp = innerIpBytes,
            nextHeader = if (dstIp is Inet6Address) 41 else 4
        )
        sendRawWire(outerEsp)
    }

    inner class TcpConn(
        val localPort: Int,
        val remotePort: Int,
        val useInnerIpsec: Boolean
    ) : Closeable {
        @Volatile var connected = false
        @Volatile var resetOrClosed = false
        var localSeq: Long = (IkeCrypto.random.nextInt(0x3FFFFFFF) + 0x10000).toLong()
        @Volatile var remoteSeq: Long = 0L
        val synLatch = CountDownLatch(1)
        internal val streamState = TcpStreamState()
        private val sendLock = Any()

        internal fun completeHandshake(newLocalSeq: Long, initialRemoteSeq: Long) {
            synchronized(sendLock) {
                localSeq = newLocalSeq
                remoteSeq = initialRemoteSeq
                streamState.reset(initialRemoteSeq)
                connected = true
            }
        }

        internal fun markClosed() {
            synchronized(sendLock) {
                connected = false
                resetOrClosed = true
                streamState.clear()
                synLatch.countDown()
            }
        }

        internal fun retransmitDue(nowMs: Long): Boolean {
            if (!connected || resetOrClosed || !running.get() || !streamState.hasPendingTx()) return false
            val retried: List<TcpStreamState.TxSegment>
            synchronized(sendLock) {
                if (!connected || resetOrClosed || !running.get()) return false
                val result = streamState.collectDueRetransmissions(nowMs)
                if (result.exceededMaxRetries) {
                    resetOrClosed = true
                    connected = false
                    streamState.clear()
                    synLatch.countDown()
                    return true
                }
                if (result.segments.isEmpty()) return false
                val ackNum = streamState.expectedRemoteSeq
                remoteSeq = ackNum
                for (seg in result.segments) {
                    val tcp = IpPacketCodec.buildTcpSegment(
                        localIp, pcscfIp, localPort, remotePort, seg.seq, ackNum, 0x18, seg.payload, false
                    )
                    sendTransportPacket(6, remotePort, tcp, useInnerIpsec)
                }
                retried = result.segments
            }
            for (seg in retried) {
                log("ESP-TCP $localPort:$remotePort RTO retransmit seq=${seg.seq} len=${seg.payload.size} retry=${seg.retryCount}")
            }
            return false
        }

        fun sendData(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(sendLock) {
                if (resetOrClosed || !running.get()) return
                val ackNum = streamState.expectedRemoteSeq
                remoteSeq = ackNum
                var offset = 0
                val mss = 1180
                val nowMs = monotonicMs()
                while (offset < data.size) {
                    val chunkLen = minOf(mss, data.size - offset)
                    val chunk = data.copyOfRange(offset, offset + chunkLen)
                    val segSeq = localSeq
                    streamState.onSegmentSent(segSeq, chunk, nowMs)
                    val tcp = IpPacketCodec.buildTcpSegment(
                        localIp, pcscfIp, localPort, remotePort, segSeq, ackNum, 0x18, chunk, false
                    )
                    sendTransportPacket(6, remotePort, tcp, useInnerIpsec)
                    localSeq = TcpStreamState.seqAdd(segSeq, chunkLen)
                    offset += chunkLen
                }
            }
        }

        fun sendAck() {
            synchronized(sendLock) {
                if (resetOrClosed || !running.get()) return
                val ackNum = streamState.expectedRemoteSeq
                remoteSeq = ackNum
                val tcp = IpPacketCodec.buildTcpSegment(
                    localIp, pcscfIp, localPort, remotePort, localSeq, ackNum, 0x10, ByteArray(0), false
                )
                sendTransportPacket(6, remotePort, tcp, useInnerIpsec)
            }
        }

        override fun close() {
            tcpConns.remove("$localPort:$remotePort", this)
            synchronized(sendLock) {
                if (connected && !resetOrClosed && running.get()) {
                    try {
                        val ackNum = streamState.expectedRemoteSeq
                        remoteSeq = ackNum
                        val tcp = IpPacketCodec.buildTcpSegment(
                            localIp, pcscfIp, localPort, remotePort, localSeq, ackNum, 0x11, ByteArray(0), false
                        )
                        sendTransportPacket(6, remotePort, tcp, useInnerIpsec)
                        localSeq = TcpStreamState.seqAdd(localSeq, 1)
                    } catch (_: Throwable) {
                    }
                }
                connected = false
                resetOrClosed = true
                streamState.clear()
                synLatch.countDown()
            }
        }
    }

    fun openTcp(localPort: Int, remotePort: Int, useInnerIpsec: Boolean, timeoutMs: Long = 4000): TcpConn? {
        if (!running.get()) return null
        val key = "$localPort:$remotePort"
        tcpConns.remove(key)?.close()
        val conn = TcpConn(localPort, remotePort, useInnerIpsec)
        val synSeq = conn.localSeq
        tcpConns[key] = conn

        for (attempt in 1..2) {
            if (!running.get() || conn.resetOrClosed) break
            if (conn.connected) return conn
            val syn = IpPacketCodec.buildTcpSegment(
                localIp, pcscfIp, localPort, remotePort, synSeq, 0, 0x02, ByteArray(0), true
            )
            sendTransportPacket(6, remotePort, syn, useInnerIpsec)
            if (conn.synLatch.await(timeoutMs / 2, TimeUnit.MILLISECONDS)) {
                return if (conn.connected) conn else {
                    tcpConns.remove(key, conn)
                    null
                }
            }
        }
        conn.markClosed()
        tcpConns.remove(key, conn)
        return null
    }

    private fun sendTransportPacket(nextHeader: Int, dstPort: Int, transportBytes: ByteArray, useInnerIpsec: Boolean) {
        val sa = innerSipSa
        if (useInnerIpsec && sa != null) {
            val isToServerPortS = (dstPort == sa.serverPortS)
            val spi = if (isToServerPortS) sa.serverSpiS else sa.serverSpiC
            val seq = if (isToServerPortS) sa.outSeqPortS.incrementAndGet() else sa.outSeqPortC.incrementAndGet()
            val innerEsp = IpPacketCodec.wrapInnerSipEsp(sa.alg, sa.ealg, sa.ik, sa.ck, spi, seq, transportBytes, nextHeader)
            sendInnerIpPayload(50, innerEsp)
        } else {
            sendInnerIpPayload(nextHeader, transportBytes)
        }
    }

    private fun sendInnerIpPayload(protocol: Int, payload: ByteArray) {
        val innerIpBytes = IpPacketCodec.wrapIpHeader(localIp, pcscfIp, protocol, payload, ip4IdCounter.incrementAndGet())
        val outerEsp = IpPacketCodec.wrapOuterEsp(
            keys = live.childKeys,
            seq = outerOutSeq.incrementAndGet(),
            innerIp = innerIpBytes,
            nextHeader = if (isIpv6) 41 else 4
        )
        sendRawWire(outerEsp)
    }

    @Synchronized
    private fun sendRawWire(bytes: ByteArray) {
        if (live.socket.isClosed) return
        try {
            live.socket.send(DatagramPacket(bytes, bytes.size, live.remoteAddr, live.remotePort))
            consecutiveSendErrors.set(0)
        } catch (e: Throwable) {
            if (running.get()) {
                val n = consecutiveSendErrors.incrementAndGet()
                if (n >= 5) {
                    notifyTunnelLost("ESP socket TX failure: ${e.message}")
                }
            }
        }
    }

    private fun wrapIkeWire(ikeBytes: ByteArray): ByteArray =
        if (live.useNonEspMarkerForIke) {
            ByteArray(4 + ikeBytes.size).also { System.arraycopy(ikeBytes, 0, it, 4, ikeBytes.size) }
        } else {
            ikeBytes
        }

    private fun handleIncomingWirePacket(pkt: ByteArray) {
        if (pkt.size <= 1) return

        val isNonEspMarked = pkt.size >= 32 &&
            pkt[0].toInt() == 0 && pkt[1].toInt() == 0 && pkt[2].toInt() == 0 && pkt[3].toInt() == 0
        if (live.useNonEspMarkerForIke && isNonEspMarked) {
            handleIncomingIkeControl(pkt.copyOfRange(4, pkt.size))
            return
        }

        if (!live.useNonEspMarkerForIke && pkt.size >= 28 &&
            pkt.copyOfRange(0, 8).contentEquals(live.spiI)
        ) {
            handleIncomingIkeControl(pkt)
            return
        }

        if (pkt.size < 12) return

        val spi = pkt.copyOfRange(0, 4)
        if (!spi.contentEquals(live.childKeys.spiI)) return

        val (nextHdr, innerIp) = try {
            IpPacketCodec.unwrapOuterEsp(live.childKeys, pkt, inbound = true)
        } catch (e: Throwable) {
            log("WARN: Outer ESP decrypt failed: ${e.javaClass.simpleName}: ${e.message}")
            return
        }

        if (nextHdr != 4 && nextHdr != 41) return
        handleInnerIpPacket(innerIp)
    }

    private fun handleIncomingIkeControl(ikePkt: ByteArray) {
        if (ikePkt.size < 28) return
        if (!ikePkt.copyOfRange(0, 8).contentEquals(live.spiI) ||
            !ikePkt.copyOfRange(8, 16).contentEquals(live.spiR)
        ) {
            return
        }
        val nextPl = ikePkt[16].toInt() and 0xFF
        val exchType = ikePkt[18].toInt() and 0xFF
        val flags = ikePkt[19].toInt() and 0xFF
        val msgId = IpPacketCodec.readInt32(ikePkt, 20)
        val isResponse = (flags and 0x20) != 0

        if (exchType == 37 && !isResponse) {
            var peerDeleted = false
            try {
                if (nextPl != 46 || ikePkt.size < 32) return
                val plain = IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 32)
                val firstInner = ikePkt[28].toInt() and 0xFF
                if (firstInner == 42) {
                    peerDeleted = true
                    log("WARN: Received IKEv2 DELETE from ePDG")
                } else if (plain.isEmpty() || firstInner == 0) {
                    log("IKEv2 DPD heartbeat received -> replying ACK")
                }
                val resp = IkeCrypto.buildEncryptedIkeMessage(
                    keys = live.ikeKeys,
                    spiI = live.spiI,
                    spiR = live.spiR,
                    exchangeType = 37,
                    flags = 0x28,
                    messageId = msgId,
                    firstInnerPayloadType = 0,
                    innerPlaintext = ByteArray(0)
                )
                sendRawWire(wrapIkeWire(resp))
            } catch (e: Throwable) {
                log("WARN: IKEv2 INFORMATIONAL handling failed: ${e.message}")
            }
            if (peerDeleted) {
                notifyTunnelLost("ePDG sent IKEv2 DELETE")
            }
            return
        }

        if (exchType == 37 && isResponse) {
            try {
                if (nextPl != 46 || ikePkt.size < 32) return
                IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 32)
                if (liveness.onReplyReceived(msgId)) {
                    log("IKEv2 active DPD ACK received (msgId=$msgId)")
                }
            } catch (e: Throwable) {
                log("WARN: IKEv2 DPD response verification failed (msgId=$msgId): ${e.message}")
            }
            return
        }

        if (exchType == 36 && !isResponse) {
            var rekeyReason: String? = null
            try {
                when (nextPl) {
                    46 -> {
                        if (ikePkt.size < 32) return
                        IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 32)
                    }
                    53 -> {
                        if (ikePkt.size < 36) return
                        val fragNum = IpPacketCodec.readUInt16(ikePkt, 32)
                        IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 36)
                        if (fragNum != 1) return
                    }
                    else -> return
                }
                val notifyBody = IkeTunnelLiveness.buildCreateChildSaTempFailNotify()
                val innerPlain = ByteArray(4 + notifyBody.size).apply {
                    this[0] = 0 // Next Payload = None
                    this[1] = 0 // Flags = 0
                    IpPacketCodec.writeUInt16(this, 2, 4 + notifyBody.size)
                    System.arraycopy(notifyBody, 0, this, 4, notifyBody.size)
                }
                val resp = IkeCrypto.buildEncryptedIkeMessage(
                    keys = live.ikeKeys,
                    spiI = live.spiI,
                    spiR = live.spiR,
                    exchangeType = 36,
                    flags = 0x28,
                    messageId = msgId,
                    firstInnerPayloadType = 41,
                    innerPlaintext = innerPlain
                )
                sendRawWire(wrapIkeWire(resp))
                log("IKEv2 CREATE_CHILD_SA request (msgId=$msgId) -> replied TEMPORARY_FAILURE(43)")
                rekeyReason = "ePDG requested CREATE_CHILD_SA (msgId=$msgId)"
            } catch (e: Throwable) {
                log("WARN: IKEv2 CREATE_CHILD_SA handling failed (msgId=$msgId): ${e.message}")
            }
            val reason = rekeyReason
            if (reason != null) {
                try {
                    onRekeyRequested?.invoke(reason)
                } catch (e: Throwable) {
                    log("WARN: onRekeyRequested callback failed: ${e.message}")
                }
            }
        }
    }

    private fun handleInnerIpPacket(ipPkt: ByteArray) {
        if (ipPkt.isEmpty()) return
        val version = (ipPkt[0].toInt() ushr 4) and 0x0F
        val proto: Int
        val payloadOffset: Int
        val payloadEnd: Int
        val srcAddr: InetAddress

        if (version == 4) {
            if (ipPkt.size < 20) return
            val ihl = (ipPkt[0].toInt() and 0x0F) * 4
            val totalLen = IpPacketCodec.readUInt16(ipPkt, 2)
            proto = ipPkt[9].toInt() and 0xFF
            srcAddr = InetAddress.getByAddress(ipPkt.copyOfRange(12, 16))
            payloadOffset = ihl
            payloadEnd = minOf(totalLen, ipPkt.size)
        } else if (version == 6) {
            if (ipPkt.size < 40) return
            val payloadLen = IpPacketCodec.readUInt16(ipPkt, 4)
            proto = ipPkt[6].toInt() and 0xFF
            srcAddr = InetAddress.getByAddress(ipPkt.copyOfRange(8, 24))
            payloadOffset = 40
            payloadEnd = minOf(40 + payloadLen, ipPkt.size)
        } else {
            return
        }

        if (payloadOffset >= payloadEnd) return
        val ipPayload = ipPkt.copyOfRange(payloadOffset, payloadEnd)

        when (proto) {
            1, 58 -> {
                val type = ipPayload[0].toInt() and 0xFF
                val code = if (ipPayload.size > 1) ipPayload[1].toInt() and 0xFF else 0
                if ((proto == 1 && type == 0) || (proto == 58 && type == 129)) {
                    pingReplyInfo = "ICMPv$version from ${srcAddr.hostAddress} type=$type code=$code"
                    pingLatch?.countDown()
                }
            }
            17 -> deliverUdp(srcAddr, ipPayload, viaInnerIpsec = false)
            6 -> deliverTcp(ipPayload, viaInnerIpsec = false)
            50 -> {
                val sa = innerSipSa ?: return
                try {
                    val (innerNext, innerData) = IpPacketCodec.unwrapInnerSipEsp(sa.alg, sa.ealg, sa.ik, sa.ck, ipPayload)
                    when (innerNext) {
                        17 -> deliverUdp(srcAddr, innerData, viaInnerIpsec = true)
                        6 -> deliverTcp(innerData, viaInnerIpsec = true)
                    }
                } catch (e: Throwable) {
                    log("WARN: Inner SIP IPsec decrypt failed: ${e.message}")
                }
            }
        }
    }

    private fun deliverUdp(srcAddr: InetAddress, udpPkt: ByteArray, viaInnerIpsec: Boolean) {
        if (udpPkt.size < 8) return
        val srcPort = IpPacketCodec.readUInt16(udpPkt, 0)
        val dstPort = IpPacketCodec.readUInt16(udpPkt, 2)
        val udpLen = IpPacketCodec.readUInt16(udpPkt, 4)
        val end = minOf(udpLen, udpPkt.size)
        if (end < 8) return
        val payload = udpPkt.copyOfRange(8, end)
        if (!viaInnerIpsec) {
            val mediaCb = mediaUdpListeners[dstPort]
            if (mediaCb != null) {
                mediaCb(srcAddr, srcPort, payload)
                return
            }
        }
        onUdpReceived?.invoke(srcPort, dstPort, payload, viaInnerIpsec)
    }

    private fun deliverTcp(tcpPkt: ByteArray, viaInnerIpsec: Boolean) {
        if (tcpPkt.size < 20) return
        val srcPort = IpPacketCodec.readUInt16(tcpPkt, 0)
        val dstPort = IpPacketCodec.readUInt16(tcpPkt, 2)
        val peerSeq = IpPacketCodec.readInt32(tcpPkt, 4).toLong() and 0xFFFFFFFFL
        val peerAck = IpPacketCodec.readInt32(tcpPkt, 8).toLong() and 0xFFFFFFFFL
        val dataOffset = ((tcpPkt[12].toInt() ushr 4) and 0x0F) * 4
        val flags = tcpPkt[13].toInt() and 0xFF
        val payload = if (dataOffset in 20..tcpPkt.size) tcpPkt.copyOfRange(dataOffset, tcpPkt.size) else ByteArray(0)

        val key = "$dstPort:$srcPort"
        val conn = tcpConns[key]
        if (conn == null) {
            if ((flags and 0x02) != 0 && (flags and 0x10) == 0) {
                log("ESP-TCP: Accepting incoming SYN ($srcPort -> $dstPort, innerIPsec=$viaInnerIpsec)")
                val initialRemoteSeq = TcpStreamState.seqAdd(peerSeq, 1)
                val inConn = TcpConn(dstPort, srcPort, viaInnerIpsec)
                val synAckSeq = inConn.localSeq
                inConn.completeHandshake(TcpStreamState.seqAdd(synAckSeq, 1), initialRemoteSeq)
                tcpConns[key] = inConn
                val synAck = IpPacketCodec.buildTcpSegment(
                    localIp, pcscfIp, dstPort, srcPort, synAckSeq, initialRemoteSeq, 0x12, ByteArray(0), true
                )
                sendTransportPacket(6, srcPort, synAck, viaInnerIpsec)
            }
            return
        }

        if ((flags and 0x04) != 0) {
            conn.markClosed()
            tcpConns.remove(key, conn)
            return
        }

        if ((flags and 0x12) == 0x12) {
            if (!conn.connected) {
                val expectedAck = TcpStreamState.seqAdd(conn.localSeq, 1)
                if (peerAck == expectedAck) {
                    conn.completeHandshake(expectedAck, TcpStreamState.seqAdd(peerSeq, 1))
                    conn.sendAck()
                    conn.synLatch.countDown()
                }
            } else {
                conn.sendAck()
            }
            return
        }

        if (!conn.connected || conn.resetOrClosed) return

        if ((flags and 0x10) != 0) {
            conn.streamState.onAckReceived(peerAck, monotonicMs())
        }

        val hasFin = (flags and 0x01) != 0
        if (payload.isNotEmpty() || hasFin) {
            val rx = conn.streamState.onDataReceived(peerSeq, payload, fin = hasFin)
            conn.remoteSeq = rx.expectedRemoteSeq
            if (rx.sendAck) {
                conn.sendAck()
            }
            if (rx.data.isNotEmpty()) {
                onTcpStreamData?.invoke(conn, rx.data)
            }
            if (rx.finConsumed) {
                conn.markClosed()
                tcpConns.remove(key, conn)
            }
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun joinThreadQuietly(thread: Thread?) {
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyTunnelLost(reason: String) {
        if (tunnelLossReported.compareAndSet(false, true)) {
            onTunnelClosed?.invoke(reason)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            try { live.socket.close() } catch (_: Throwable) {}
            return
        }
        tcpConns.values.toList().forEach { try { it.close() } catch (_: Throwable) {} }
        tcpConns.clear()
        mediaUdpListeners.clear()
        liveness.reset()
        try {
            val delPkt = IkeCrypto.buildEncryptedIkeMessage(
                keys = live.ikeKeys,
                spiI = live.spiI,
                spiR = live.spiR,
                exchangeType = 37,
                flags = 0x08,
                messageId = nextIkeMsgId.getAndIncrement(),
                firstInnerPayloadType = 42,
                // RFC 7296 DELETE payload: Generic Header (next=0, flags=0, len=8) + Proto=1 (IKE), SpiSize=0, NumSpis=0
                innerPlaintext = byteArrayOf(0, 0, 0, 8, 1, 0, 0, 0)
            )
            sendRawWire(wrapIkeWire(delPkt))
        } catch (_: Throwable) {
        }
        keepaliveThread?.interrupt()
        tcpRtoThread?.interrupt()
        try { live.socket.close() } catch (_: Throwable) {}
        joinThreadQuietly(rxThread)
        joinThreadQuietly(tcpRtoThread)
        joinThreadQuietly(keepaliveThread)
        rxThread = null
        tcpRtoThread = null
        keepaliveThread = null
    }
}
