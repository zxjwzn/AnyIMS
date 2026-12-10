package io.github.anyims.sip

import android.content.Context
import io.github.anyims.ike.IkeCrypto
import io.github.anyims.media.RtpAudioEngine
import io.github.anyims.media.SdpCodec
import io.github.anyims.sim.AkaAuthResult
import io.github.anyims.sim.SimAkaClient
import io.github.anyims.sim.SimProfileInfo
import io.github.anyims.sms.Sms3gppCodec
import io.github.anyims.tunnel.EspTunnel
import io.github.anyims.util.HexUtils
import java.io.Closeable
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full 3GPP IMS SIP client bridging directly to Android's Software ImsService:
 * - Multi-P-CSCF probe + TCP/UDP auto-selection + inner SIP IPsec (RFC 3329 sec-agree)
 * - IMS-AKA (ISIM with USIM fallback), periodic re-REGISTER, TCP CRLF keepalive, graceful deregister
 * - Raw 3GPP TS 24.011 RP-DATA pass-through for native Android ImsSmsImplBase (MT & MO SMS)
 * - Full INVITE/183+PRACK/180/200/ACK/re-INVITE(Hold/Resume)/CANCEL/BYE wired to SoftImsCallSessionImpl
 */
class ImsSipClient(
    private val tunnel: EspTunnel,
    private val simClient: SimAkaClient,
    private val profile: SimProfileInfo,
    private val log: (String) -> Unit,
    private val onIncomingMtRpData: (mt: Sms3gppCodec.DecodedRpPacket.MtRpData, incomingSipMsg: SipMessageCodec.SipMessage) -> Unit,
    private val onMoRpReport: (rpMr: Int, ok: Boolean, rpCause: Int) -> Unit,
    private val callListener: CallBridgeListener,
    private val onRegistrationLost: (reason: String) -> Unit,
    private val useExternalKeepaliveScheduling: Boolean = false,
    private val appContext: Context? = null
) : Closeable {

    enum class CallState { IDLE, OUTGOING_DIALING, OUTGOING_RINGING, INCOMING_RINGING, ACTIVE }

    interface CallBridgeListener {
        fun onIncomingInvite(callId: String, callerNumber: String, callerName: String)
        fun onOutgoingProgressing(callId: String, codecName: String)
        fun onCallConnected(callId: String, codecName: String)
        fun onCallHeld(callId: String)
        fun onCallResumed(callId: String)
        fun onCallEnded(callId: String, sipStatusCode: Int, reason: String)
    }

    private data class CallDialog(
        val callId: String,
        val peerDisplay: String,
        val isOutgoing: Boolean,
        val localTag: String,
        var remoteTag: String = "",
        val localUri: String,
        val remoteUri: String,
        var remoteTarget: String,
        var routeSet: List<String>,
        val inviteCseq: Int,
        val inviteBranch: String,
        val localRtpPort: Int,
        val sdpSessionId: Long = System.currentTimeMillis() / 1000L,
        var sdpSessionVer: Long = sdpSessionId,
        var state: CallState,
        var isHeld: Boolean = false,
        var codecName: String = "",
        var startedAtMs: Long = 0L,
        var rtpEngine: RtpAudioEngine? = null,
        var incomingInviteMsg: SipMessageCodec.SipMessage? = null,
        var incomingTcpConn: EspTunnel.TcpConn? = null,
        var incomingUdpSrcPort: Int = 5060,
        var incomingUdpDstPort: Int = 5060,
        var incomingViaInnerIpsec: Boolean = false,
        var parsedRemoteOffer: SdpCodec.ParsedSdp? = null,
        var lastAnswerSdp: String? = null,
        var preconditionsConfirmed: Boolean = false
    )

    private data class PendingWaiter(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var response: SipMessageCodec.SipMessage? = null
    )

    data class RawMoSmsSubmitResult(
        val sipAccepted: Boolean,
        val rpMr: Int = -1,
        val sipStatusCode: Int = 0,
        val error: String = ""
    )

    private val localHost = tunnel.formatHostForSip(tunnel.localIpText)
    private val pcscfHost: String get() = tunnel.formatHostForSip(tunnel.pcscfIpText)
    private val imsDomain = profile.imsDomain
    private val impi = profile.imsImpi
    private val impu = profile.imsImpu
    private val sipUser = impu.removePrefix("sip:").substringBefore("@")

    private val clientPortC: Int
    private val clientPortS: Int
    @Volatile private var clientSpiC: Long = 0L
    @Volatile private var clientSpiS: Long = 0L

    private val regCallId = "${UUID.randomUUID().toString().replace("-", "").take(16)}@${tunnel.localIpText}"
    private val regFromTag = UUID.randomUUID().toString().replace("-", "").take(10)
    private val sipInstanceUuid = UUID.randomUUID().toString()
    private val cseqCounter = AtomicInteger(0)
    private val rpMrCounter = AtomicInteger(1)

    @Volatile private var useTcp: Boolean = false
    @Volatile private var activeTcpConn: EspTunnel.TcpConn? = null
    @Volatile private var targetPort: Int = 5060
    @Volatile private var useInnerIpsec: Boolean = false
    @Volatile private var securityVerifyHeader: String? = null
    @Volatile private var lastAuthHeader: String? = null
    @Volatile private var useSecAgree: Boolean = true

    @Volatile var isRegistered: Boolean = false
        private set
    @Volatile var associatedSipUri: String? = null
        private set
    @Volatile var associatedTelUri: String? = null
        private set
    @Volatile var learnedSmsc: String? = profile.smscNumber
        private set
    @Volatile private var serviceRoutes: List<String> = emptyList()
    @Volatile private var regExpiresSec: Int = 3600

    val currentRegExpiresSec: Int get() = regExpiresSec
    val isUsingTcp: Boolean get() = useTcp
    val hasPendingReRegRetry: Boolean get() = consecutiveReRegFailures.get() > 0

    private val pendingResponses = ConcurrentHashMap<Int, PendingWaiter>()
    private val tcpFramers = ConcurrentHashMap<EspTunnel.TcpConn, SipMessageCodec.SipTcpFramer>()
    private val closed = AtomicBoolean(false)
    private val regLostReported = AtomicBoolean(false)
    private val consecutiveReRegFailures = AtomicInteger(0)
    private val tcpKeepaliveLock = Any()
    private val reRegLock = Any()
    private val deferredReRegLock = Any()
    @Volatile private var deferredReRegisterPending: Boolean = false
    @Volatile private var reRegThread: Thread? = null
    @Volatile private var tcpKeepaliveThread: Thread? = null

    private val callLock = Any()
    @Volatile private var activeDialog: CallDialog? = null

    fun hasActiveCall(): Boolean = synchronized(callLock) { activeDialog != null }

    init {
        val basePort = 31000 + (IkeCrypto.random.nextInt(4000) * 2)
        clientPortC = basePort
        clientPortS = basePort + 1
        val baseSpi = (IkeCrypto.random.nextInt(0x3FFFFFFF) + 0x10000).toLong()
        clientSpiC = baseSpi
        clientSpiS = baseSpi + 1

        tunnel.onUdpReceived = { srcPort, dstPort, payload, viaInnerIpsec ->
            handleSipPacket(payload, fromTcpConn = null, udpSrcPort = srcPort, udpDstPort = dstPort, viaInnerIpsec = viaInnerIpsec)
        }
        tunnel.onTcpStreamData = { conn, chunk ->
            val framer = tcpFramers.getOrPut(conn) { SipMessageCodec.SipTcpFramer() }
            for (msgBytes in framer.append(chunk)) {
                handleSipPacket(msgBytes, conn, conn.remotePort, conn.localPort, conn.useInnerIpsec)
            }
        }
    }

    fun register(): Boolean {
        log("IMS SIP REGISTER starting (${if (tunnel.isIpv6) "IPv6" else "IPv4"} $localHost -> P-CSCF=${tunnel.pcscfIps.map { it.hostAddress }}, domain=$imsDomain, IMPI=${HexUtils.maskNaiOrSip(impi)})")

        var chosenPcscfIdx = 0
        var tcp5060Conn: EspTunnel.TcpConn? = null
        for (idx in tunnel.pcscfIps.indices) {
            if (closed.get() || !tunnel.isRunning()) return false
            tunnel.selectPcscf(idx)
            val pingRes = tunnel.pingPcscf(1200)
            if (pingRes != null) log("P-CSCF#${idx + 1} ICMP OK: $pingRes")
            val conn = tunnel.openTcp(clientPortC, 5060, useInnerIpsec = false, timeoutMs = 3000)
            if (conn != null && conn.connected) {
                log("P-CSCF#${idx + 1} ($pcscfHost:5060) TCP SYN-ACK OK")
                chosenPcscfIdx = idx
                tcp5060Conn = conn
                break
            }
        }

        tunnel.selectPcscf(chosenPcscfIdx)
        if (tcp5060Conn != null) {
            useTcp = true
            activeTcpConn = tcp5060Conn
        } else {
            useTcp = false
        }
        return runRegisterLoop()
    }

    private fun rotateClientSpis() {
        val oldSpiC = clientSpiC
        val oldSpiS = clientSpiS
        var candidate: Long
        do {
            candidate = (IkeCrypto.random.nextInt(0x3FFFFFFF) + 0x10000).toLong()
        } while (candidate == oldSpiC || candidate == oldSpiS || candidate + 1 == oldSpiC || candidate + 1 == oldSpiS)
        clientSpiC = candidate
        clientSpiS = candidate + 1
        log("Rotated inner SIP IPsec client SPIs: ($oldSpiC,$oldSpiS) -> ($clientSpiC,$clientSpiS)")
    }

    private fun runRegisterLoop(): Boolean {
        if (useInnerIpsec) {
            rotateClientSpis()
        }
        var authHeader = "Digest username=\"$impi\", realm=\"$imsDomain\", nonce=\"\", uri=\"sip:$imsDomain\", response=\"\""

        for (attempt in 1..6) {
            if (closed.get() || !tunnel.isRunning()) return false
            val cseq = cseqCounter.incrementAndGet()
            val req = buildRegisterRequest(cseq, authHeader, regExpiresSec)
            log(">>> SIP REGISTER #$attempt (${if (useTcp) "TCP" else "UDP"}, CSeq=$cseq, dst=$pcscfHost:$targetPort, innerIPsec=$useInnerIpsec)")

            val resp = sendSipAndWait(cseq, req)
            if (resp == null) {
                if (useTcp && !useInnerIpsec) {
                    log("TCP 5060 REGISTER timed out, falling back to UDP 5060...")
                    closeActiveTcp()
                    useTcp = false
                    continue
                }
                log("ERROR: REGISTER (CSeq=$cseq) timed out")
                return false
            }

            log("<<< SIP ${resp.startLine}")
            when (resp.statusCode) {
                200 -> {
                    onRegisterSuccess(resp)
                    return true
                }
                420 -> {
                    if (useSecAgree) {
                        log("WARN: 420 Bad Extension, retrying without sec-agree")
                        useSecAgree = false
                        useInnerIpsec = false
                        targetPort = 5060
                        securityVerifyHeader = null
                        tunnel.innerSipSa = null
                        continue
                    }
                    return false
                }
                401 -> {
                    val wwwAuth = resp.header("WWW-Authenticate") ?: return false
                    val params = SipMessageCodec.parseDigestParams(wwwAuth)
                    val realm = params["realm"] ?: imsDomain
                    val nonceB64 = params["nonce"] ?: return false
                    val qop = params["qop"]
                    val opaque = params["opaque"]
                    val alg = params["algorithm"] ?: "AKAv1-MD5"

                    val nonceBytes = try { Base64.getDecoder().decode(nonceB64) } catch (_: Throwable) { return false }
                    if (nonceBytes.size < 32) return false
                    val rand = nonceBytes.copyOfRange(0, 16)
                    val autn = nonceBytes.copyOfRange(16, 32)

                    when (val aka = simClient.authenticateImsAka(rand, autn, log)) {
                        is AkaAuthResult.SyncFailure -> {
                            val autsB64 = Base64.getEncoder().encodeToString(aka.auts)
                            log("IMS-AKA SQN SyncFailure -> resyncing with auts")
                            authHeader = buildString {
                                append("Digest username=\"$impi\", realm=\"$realm\", nonce=\"$nonceB64\", ")
                                append("uri=\"sip:$imsDomain\", response=\"\", algorithm=$alg, auts=\"$autsB64\"")
                                if (!opaque.isNullOrBlank()) append(", opaque=\"$opaque\"")
                            }
                            continue
                        }
                        is AkaAuthResult.Error -> {
                            log("ERROR: IMS-AKA failed: ${aka.message}")
                            return false
                        }
                        is AkaAuthResult.Success -> {
                            val secServerHeaders = resp.allHeaders("Security-Server")
                            if (secServerHeaders.isNotEmpty() && useSecAgree) {
                                val combined = secServerHeaders.joinToString(", ")
                                val sa = SipMessageCodec.parseSecurityServerAndCreateSa(
                                    combined, aka.ik, aka.ck, clientSpiC, clientSpiS, clientPortC, clientPortS
                                )
                                if (sa != null) {
                                    tunnel.innerSipSa = sa
                                    targetPort = sa.serverPortS
                                    useInnerIpsec = true
                                    securityVerifyHeader = combined
                                    log("Installed inner SIP IPsec SA (alg=${sa.alg}, ealg=${sa.ealg}, port-s=${sa.serverPortS})")
                                    if (useTcp) {
                                        closeActiveTcp()
                                        val protConn = tunnel.openTcp(clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = 4000)
                                        if (protConn != null && protConn.connected) {
                                            activeTcpConn = protConn
                                            log("Inner SIP IPsec TCP connected")
                                        } else {
                                            log("Inner SIP IPsec TCP failed, switching to inner SIP IPsec UDP")
                                            useTcp = false
                                        }
                                    }
                                }
                            }

                            val nc = "00000001"
                            val cnonce = UUID.randomUUID().toString().replace("-", "").take(16)
                            val digestResp = SipMessageCodec.computeAkav1Md5Response(
                                impi, realm, aka.res, "REGISTER", "sip:$imsDomain", nonceB64, qop, nc, cnonce
                            )
                            authHeader = buildString {
                                append("Digest username=\"$impi\", realm=\"$realm\", nonce=\"$nonceB64\", ")
                                append("uri=\"sip:$imsDomain\", response=\"$digestResp\", algorithm=$alg")
                                if (!qop.isNullOrBlank() && qop.contains("auth")) {
                                    append(", qop=auth, nc=$nc, cnonce=\"$cnonce\"")
                                }
                                if (!opaque.isNullOrBlank()) append(", opaque=\"$opaque\"")
                            }
                            lastAuthHeader = authHeader
                            continue
                        }
                    }
                }
                423 -> {
                    val minExp = resp.header("Min-Expires")?.trim()?.toIntOrNull()
                    if (minExp != null && minExp > regExpiresSec) {
                        regExpiresSec = minExp
                        continue
                    }
                    return false
                }
                else -> {
                    log("ERROR: REGISTER rejected: ${resp.startLine}")
                    for ((k, vals) in resp.headers) {
                        for (v in vals) {
                            log("    $k: ${SipMessageCodec.maskImsiInText(v, profile.imsi)}")
                        }
                    }
                    if (resp.body.isNotEmpty()) {
                        val bodyText = String(resp.body, Charsets.UTF_8).trim()
                        log("    body(${resp.body.size}B): ${SipMessageCodec.maskImsiInText(bodyText, profile.imsi)}")
                    }
                    return false
                }
            }
        }
        return false
    }

    private fun onRegisterSuccess(resp: SipMessageCodec.SipMessage) {
        isRegistered = true
        consecutiveReRegFailures.set(0)
        val assocAll = resp.allHeaders("P-Associated-URI")
            .flatMap { it.split(",") }
            .map { it.trim().removePrefix("<").removeSuffix(">") }
            .filter { it.isNotBlank() }

        associatedSipUri = assocAll.firstOrNull { it.startsWith("sip:", ignoreCase = true) } ?: impu
        associatedTelUri = assocAll.firstOrNull { it.startsWith("tel:", ignoreCase = true) }
        serviceRoutes = resp.allHeaders("Service-Route")
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotBlank() }

        regExpiresSec = (parseExpiresSec(resp) ?: 3600).coerceIn(120, 7200)

        log("IMS REGISTER 200 OK! transport=${if (useTcp) "TCP" else "UDP"} innerIPsec=$useInnerIpsec expires=${regExpiresSec}s tel=${associatedTelUri ?: "(none)"}")
        if (!useExternalKeepaliveScheduling) {
            startPeriodicReRegister()
            startTcpKeepalive()
        }
    }

    private fun parseExpiresSec(resp: SipMessageCodec.SipMessage): Int? {
        val contactExp = resp.header("Contact")?.let { c ->
            Regex("expires=(\\d+)", RegexOption.IGNORE_CASE).find(c)?.groupValues?.get(1)?.toIntOrNull()
        }
        val hdrExp = resp.header("Expires")?.trim()?.toIntOrNull()
        return contactExp ?: hdrExp
    }

    // =========================================================================
    // Direct 3GPP TS 24.011 RP-DATA Pass-Through for Native Android SMS
    // =========================================================================

    /**
     * Sends a raw Android 3GPP SMS-SUBMIT TPDU wrapped in RP-DATA over SIP MESSAGE.
     */
    fun sendRawMoSms(smscInput: String, rawSubmitTpdu: ByteArray, smscFallback: String = ""): RawMoSmsSubmitResult {
        if (!isRegistered || closed.get()) {
            return RawMoSmsSubmitResult(false, error = "IMS not registered")
        }
        val effectiveSmsc = smscInput.trim()
            .ifEmpty { smscFallback.trim() }
            .ifEmpty { learnedSmsc?.trim() ?: "" }
        if (effectiveSmsc.isEmpty()) {
            return RawMoSmsSubmitResult(false, error = "No SMSC available")
        }

        val rpMr = rpMrCounter.getAndIncrement() and 0xFF
        val (smscNumber, rpData) = try {
            Sms3gppCodec.buildMoRpData(rpMr, effectiveSmsc, rawSubmitTpdu)
        } catch (e: Throwable) {
            return RawMoSmsSubmitResult(false, error = "RP-DATA build failed: ${e.message}")
        }

        val reqUri = SipMessageCodec.buildDialTargetUri(smscNumber, imsDomain)
        val myUri = associatedSipUri ?: impu
        val cseq = cseqCounter.incrementAndGet()
        val sipBytes = buildSipMessageRequest(reqUri, myUri, reqUri, cseq, rpData)

        log(">>> MO SMS SIP MESSAGE (SMSC=$smscNumber, RP-MR=$rpMr, rpData=${rpData.size}B)")
        val resp = sendSipAndWait(cseq, sipBytes)
            ?: return RawMoSmsSubmitResult(false, rpMr = rpMr, error = "SIP MESSAGE timeout")

        log("<<< MO SMS SIP resp: ${resp.startLine}")
        return if (resp.statusCode in 200..299) {
            RawMoSmsSubmitResult(true, rpMr = rpMr, sipStatusCode = resp.statusCode)
        } else {
            RawMoSmsSubmitResult(false, rpMr = rpMr, sipStatusCode = resp.statusCode, error = resp.startLine)
        }
    }

    fun sendMtRpAck(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int) {
        sendMtRpReport(incomingMsg, Sms3gppCodec.buildMtRpAck(rpMsgRef), "RP-ACK(mr=$rpMsgRef)")
    }

    fun sendMtRpError(incomingMsg: SipMessageCodec.SipMessage, rpMsgRef: Int, rpCause: Int = 41) {
        sendMtRpReport(incomingMsg, Sms3gppCodec.buildMtRpError(rpMsgRef, rpCause), "RP-ERROR(mr=$rpMsgRef,cause=$rpCause)")
    }

    private fun sendMtRpReport(incomingMsg: SipMessageCodec.SipMessage, rpBody: ByteArray, label: String) {
        if (closed.get() || !tunnel.isRunning()) return
        val pai = incomingMsg.header("P-Asserted-Identity")
        val targetUri = SipMessageCodec.extractUri(pai ?: incomingMsg.header("From") ?: "sip:$imsDomain")
        val myUri = associatedSipUri ?: impu
        val cseq = cseqCounter.incrementAndGet()
        val req = buildSipMessageRequest(
            requestUri = targetUri,
            fromUri = myUri,
            toUri = targetUri,
            cseq = cseq,
            body = rpBody,
            extraHeaders = listOf("In-Reply-To: ${incomingMsg.header("Call-ID") ?: ""}")
        )
        log(">>> Sending $label...")
        val resp = sendSipAndWait(cseq, req)
        log("<<< $label SIP resp: ${resp?.startLine ?: "timeout"}")
    }

    // =========================================================================
    // Native VoWiFi Voice Call Control (wired to SoftImsCallSessionImpl)
    // =========================================================================

    fun placeCall(destNumber: String): String? {
        if (!isRegistered || closed.get()) return null
        val cleanDest = destNumber.trim().replace(" ", "").replace("-", "")
        if (cleanDest.isEmpty()) return null

        synchronized(callLock) {
            if (activeDialog != null) {
                log("WARN: Cannot place MO call while another call is active")
                return null
            }
            val localRtpPort = 40000 + (IkeCrypto.random.nextInt(4000) * 2)
            val callId = "anyims-${UUID.randomUUID().toString().replace("-", "").take(14)}@${tunnel.localIpText}"
            val localTag = UUID.randomUUID().toString().replace("-", "").take(10)
            val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val invCseq = cseqCounter.incrementAndGet()
            val myUri = associatedSipUri ?: impu
            val targetUri = SipMessageCodec.buildDialTargetUri(cleanDest, imsDomain)
            val transportParam = if (useTcp) ";transport=tcp" else ""
            val initialRoutes = mutableListOf("<sip:$pcscfHost:$targetPort$transportParam;lr>").apply {
                addAll(serviceRoutes)
            }

            val dlg = CallDialog(
                callId = callId,
                peerDisplay = cleanDest,
                isOutgoing = true,
                localTag = localTag,
                localUri = myUri,
                remoteUri = targetUri,
                remoteTarget = targetUri,
                routeSet = initialRoutes,
                inviteCseq = invCseq,
                inviteBranch = branch,
                localRtpPort = localRtpPort,
                state = CallState.OUTGOING_DIALING,
                rtpEngine = RtpAudioEngine(tunnel, localRtpPort, log, appContext)
            )
            activeDialog = dlg

            val offerSdp = SdpCodec.buildOffer(tunnel.localIpText, localRtpPort, tunnel.isIpv6, "sendrecv", dlg.sdpSessionId, dlg.sdpSessionVer)
            log(">>> MO INVITE -> $cleanDest (callId=$callId, rtp=$localRtpPort)")
            sendSipOneWay(buildInviteRequest(dlg, offerSdp))
            return callId
        }
    }

    fun answerIncomingCall(callId: String): Boolean {
        synchronized(callLock) {
            val dlg = activeDialog ?: return false
            if (dlg.callId != callId || dlg.isOutgoing || dlg.state != CallState.INCOMING_RINGING) return false
            val invMsg = dlg.incomingInviteMsg ?: return false
            val remoteOffer = dlg.parsedRemoteOffer

            val engine = RtpAudioEngine(tunnel, dlg.localRtpPort, log, appContext)
            dlg.rtpEngine = engine

            val answerSdp = if (remoteOffer?.chosenCodec != null) {
                val chosen = remoteOffer.chosenCodec
                dlg.codecName = chosen.type.displayName
                try {
                    engine.startOrUpdate(SdpCodec.resolveMediaAddress(remoteOffer.remoteIp), remoteOffer.remotePort, chosen)
                } catch (e: Throwable) {
                    log("WARN: Failed starting MT RTP: ${e.message}")
                }
                SdpCodec.buildAnswer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6, remoteOffer, "sendrecv", dlg.sdpSessionId, dlg.sdpSessionVer)
            } else {
                SdpCodec.buildOffer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6, "sendrecv", dlg.sdpSessionId, dlg.sdpSessionVer)
            }

            dlg.lastAnswerSdp = answerSdp
            dlg.state = CallState.ACTIVE
            dlg.startedAtMs = System.currentTimeMillis()
            log(">>> MT 200 OK (callId=$callId, rtp=${dlg.localRtpPort}, codec=${dlg.codecName})")
            sendInviteResponse(
                invMsg, 200, "OK", dlg.localTag, answerSdp, emptyList(),
                dlg.incomingTcpConn, dlg.incomingUdpSrcPort, dlg.incomingUdpDstPort, dlg.incomingViaInnerIpsec
            )
            return true
        }
    }

    fun hangupOrRejectCall(callId: String? = null) {
        val dlgToClose: CallDialog?
        synchronized(callLock) {
            val cur = activeDialog
            if (cur == null || (callId != null && cur.callId != callId)) return
            dlgToClose = cur
            activeDialog = null
        }
        val dlg = dlgToClose ?: return

        try {
            when {
                !dlg.isOutgoing && dlg.state == CallState.INCOMING_RINGING -> {
                    dlg.incomingInviteMsg?.let { inv ->
                        log(">>> MT 603 Decline (callId=${dlg.callId})")
                        sendInviteResponse(
                            inv, 603, "Decline", dlg.localTag, null, emptyList(),
                            dlg.incomingTcpConn, dlg.incomingUdpSrcPort, dlg.incomingUdpDstPort, dlg.incomingViaInnerIpsec
                        )
                    }
                }
                dlg.isOutgoing && (dlg.state == CallState.OUTGOING_DIALING || dlg.state == CallState.OUTGOING_RINGING) -> {
                    log(">>> MO CANCEL (callId=${dlg.callId})")
                    sendSipOneWay(buildCancelRequest(dlg))
                }
                else -> {
                    log(">>> BYE (callId=${dlg.callId})")
                    sendSipOneWay(buildInDialogRequest(dlg, "BYE", cseqCounter.incrementAndGet()))
                }
            }
        } catch (e: Throwable) {
            log("WARN: Hangup signaling error: ${e.message}")
        } finally {
            try { dlg.rtpEngine?.close() } catch (_: Throwable) {}
            triggerDeferredReRegisterIfNeeded()
        }
    }

    fun setCallHold(callId: String, hold: Boolean) {
        synchronized(callLock) {
            val dlg = activeDialog ?: return
            if (dlg.callId != callId || dlg.state != CallState.ACTIVE || dlg.isHeld == hold) return
            dlg.isHeld = hold
            dlg.sdpSessionVer++
            dlg.rtpEngine?.setHeld(hold)
            val dir = if (hold) "sendonly" else "sendrecv"
            val sdp = dlg.parsedRemoteOffer?.let {
                SdpCodec.buildAnswer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6, it, dir, dlg.sdpSessionId, dlg.sdpSessionVer)
            } ?: SdpCodec.buildOffer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6, dir, dlg.sdpSessionId, dlg.sdpSessionVer)
            val cseq = cseqCounter.incrementAndGet()
            log(">>> Re-INVITE ($dir, callId=$callId, CSeq=$cseq)")
            sendSipOneWay(buildInDialogRequest(dlg, "INVITE", cseq, sdpBody = sdp))
        }
        if (hold) callListener.onCallHeld(callId) else callListener.onCallResumed(callId)
    }

    fun setCallMuted(callId: String, muted: Boolean) {
        synchronized(callLock) {
            val dlg = activeDialog
            if (dlg != null && dlg.callId == callId) dlg.rtpEngine?.setMuted(muted)
        }
    }

    fun sendDtmf(callId: String, digit: Char) {
        synchronized(callLock) {
            val dlg = activeDialog
            if (dlg != null && dlg.callId == callId) dlg.rtpEngine?.sendDtmf(digit)
        }
    }

    // =========================================================================
    // Inbound SIP Packet Dispatch
    // =========================================================================

    private fun handleSipPacket(
        payload: ByteArray,
        fromTcpConn: EspTunnel.TcpConn?,
        udpSrcPort: Int,
        udpDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        val msg = SipMessageCodec.parseSipMessage(payload) ?: return
        if (msg.isResponse) {
            val dlg = activeDialog
            if (dlg != null && msg.header("Call-ID") == dlg.callId) {
                handleCallResponse(msg)
                return
            }
            val cseq = msg.cseqNum()
            if (msg.statusCode in 100..199) return
            pendingResponses[cseq]?.let { waiter ->
                waiter.response = msg
                waiter.latch.countDown()
            }
            return
        }

        when (msg.method.uppercase()) {
            "MESSAGE" -> handleIncomingSipMessage(msg, fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
            "INVITE" -> handleIncomingInvite(msg, fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
            "ACK", "PRACK", "UPDATE", "CANCEL", "BYE" -> handleIncomingCallControl(msg, fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
            else -> sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
        }
    }

    private fun handleIncomingSipMessage(
        msg: SipMessageCodec.SipMessage,
        fromTcpConn: EspTunnel.TcpConn?,
        udpSrcPort: Int,
        udpDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
        val contentType = msg.header("Content-Type") ?: ""
        if (!contentType.contains("vnd.3gpp.sms", ignoreCase = true)) return

        when (val decoded = Sms3gppCodec.decodeRpPacket(msg.body)) {
            is Sms3gppCodec.DecodedRpPacket.MtRpData -> {
                if (decoded.smscNumber.isNotBlank() && learnedSmsc.isNullOrBlank()) {
                    learnedSmsc = decoded.smscNumber
                    log("Learned SMSC from MT SMS: ${decoded.smscNumber}")
                }
                log("<<< MT SMS RP-DATA (RP-MR=${decoded.rpMsgRef}, tpdu=${decoded.rawTpdu.size}B)")
                onIncomingMtRpData(decoded, msg)
            }
            is Sms3gppCodec.DecodedRpPacket.RpAck -> {
                log("<<< MO SMS RP-ACK (RP-MR=${decoded.rpMsgRef})")
                onMoRpReport(decoded.rpMsgRef, true, 0)
            }
            is Sms3gppCodec.DecodedRpPacket.RpError -> {
                log("<<< MO SMS RP-ERROR (RP-MR=${decoded.rpMsgRef}, cause=${decoded.cause})")
                onMoRpReport(decoded.rpMsgRef, false, decoded.cause)
            }
            is Sms3gppCodec.DecodedRpPacket.Unknown -> {
                log("INFO: Unknown 3GPP RP packet mti=${decoded.mti} mr=${decoded.rpMsgRef}")
            }
        }
    }

    private fun handleCallResponse(msg: SipMessageCodec.SipMessage) {
        val dlg = activeDialog ?: return
        val method = msg.cseqMethod()
        val code = msg.statusCode
        if (method != "INVITE") return

        val isInitialInvite = msg.cseqNum() == dlg.inviteCseq
        if (!isInitialInvite) {
            if (code == 200) {
                // ACK for re-INVITE (Hold / Resume)
                sendSipOneWay(buildAckRequest(dlg, msg.cseqNum(), sameBranchAsInvite = false))
            }
            return
        }

        val rTag = SipMessageCodec.extractTag(msg.header("To"))
        if (rTag.isNotEmpty()) dlg.remoteTag = rTag
        msg.header("Contact")?.let { c ->
            val uri = SipMessageCodec.extractUri(c)
            if (uri.startsWith("sip:", ignoreCase = true) || uri.startsWith("sips:", ignoreCase = true)) {
                dlg.remoteTarget = uri
            }
        }
        val rrs = msg.allHeaders("Record-Route").flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotBlank() }
        if (rrs.isNotEmpty()) dlg.routeSet = rrs.reversed()

        val sdpText = if (msg.body.isNotEmpty() && (msg.header("Content-Type") ?: "").contains("sdp", ignoreCase = true)) {
            String(msg.body, Charsets.UTF_8)
        } else null

        if (code == 100) return

        if (code in 180..189) {
            val rseq = msg.header("RSeq")?.trim()
            if (!rseq.isNullOrBlank()) {
                val prackCseq = cseqCounter.incrementAndGet()
                sendSipOneWay(buildInDialogRequest(dlg, "PRACK", prackCseq, extraHeaders = listOf("RAck: $rseq ${dlg.inviteCseq} INVITE")))
            }
            val parsed = if (sdpText != null) prepareRemoteSdp(dlg, sdpText) else null
            if (code == 180 || (code == 183 && dlg.state == CallState.OUTGOING_DIALING)) {
                dlg.state = CallState.OUTGOING_RINGING
                callListener.onOutgoingProgressing(dlg.callId, dlg.codecName)
            }
            if (parsed != null) {
                startRtpWithParsedSdp(dlg, parsed)
                val requireHdrs = msg.allHeaders("Require").joinToString(",")
                if (requireHdrs.contains("precondition", ignoreCase = true) && !dlg.preconditionsConfirmed && parsed.hasPreconditions) {
                    val updateSdp = synchronized(callLock) {
                        if (dlg.preconditionsConfirmed) {
                            null
                        } else {
                            dlg.preconditionsConfirmed = true
                            dlg.sdpSessionVer++
                            if (parsed.chosenCodec != null) {
                                SdpCodec.buildAnswer(
                                    tunnel.localIpText,
                                    dlg.localRtpPort,
                                    tunnel.isIpv6,
                                    parsed,
                                    "sendrecv",
                                    dlg.sdpSessionId,
                                    dlg.sdpSessionVer
                                )
                            } else {
                                SdpCodec.buildOffer(
                                    tunnel.localIpText,
                                    dlg.localRtpPort,
                                    tunnel.isIpv6,
                                    "sendrecv",
                                    dlg.sdpSessionId,
                                    dlg.sdpSessionVer,
                                    includePreconditions = true
                                )
                            }
                        }
                    }
                    if (updateSdp != null) {
                        val updateCseq = cseqCounter.incrementAndGet()
                        log(">>> Sending QoS precondition UPDATE (callId=${dlg.callId}, CSeq=$updateCseq)")
                        sendSipOneWay(buildInDialogRequest(dlg, "UPDATE", updateCseq, sdpBody = updateSdp))
                    }
                }
            }
            return
        }

        if (code == 200) {
            sendSipOneWay(buildAckRequest(dlg, dlg.inviteCseq, sameBranchAsInvite = false))
            val newlyConnected = synchronized(callLock) {
                val first = dlg.state != CallState.ACTIVE
                dlg.state = CallState.ACTIVE
                if (dlg.startedAtMs == 0L) dlg.startedAtMs = System.currentTimeMillis()
                first
            }
            val parsed = if (sdpText != null) prepareRemoteSdp(dlg, sdpText) else null
            if (newlyConnected) {
                callListener.onCallConnected(dlg.callId, dlg.codecName)
            }
            if (parsed != null) {
                startRtpWithParsedSdp(dlg, parsed)
            } else if (newlyConnected) {
                dlg.rtpEngine?.refreshAudioRoute("call-connected")
            }
            return
        }

        if (code >= 300) {
            sendSipOneWay(buildAckRequest(dlg, dlg.inviteCseq, sameBranchAsInvite = true))
            val reason = msg.startLine.removePrefix("SIP/2.0 ").trim()
            val allReasons = msg.allHeaders("Reason").joinToString(" | ").ifEmpty { "(none)" }
            val warning = msg.header("Warning")
            log("ERROR: Call failed: $reason (Reason=$allReasons${if (warning != null) ", Warning=$warning" else ""})")
            if (msg.body.isNotEmpty()) {
                val bodyText = String(msg.body, Charsets.UTF_8).trim()
                log("    Response body: ${SipMessageCodec.maskImsiInText(bodyText, profile.imsi)}")
            }
            synchronized(callLock) {
                if (activeDialog?.callId == dlg.callId) activeDialog = null
            }
            try { dlg.rtpEngine?.close() } catch (_: Throwable) {}
            callListener.onCallEnded(dlg.callId, code, reason)
            triggerDeferredReRegisterIfNeeded()
        }
    }

    private fun prepareRemoteSdp(dlg: CallDialog, sdpText: String): SdpCodec.ParsedSdp? {
        val parsed = SdpCodec.parseRemoteSdp(sdpText) ?: return null
        parsed.chosenCodec?.let { chosen ->
            dlg.parsedRemoteOffer = parsed
            dlg.codecName = chosen.type.displayName
        }
        return parsed
    }

    private fun startRtpWithParsedSdp(dlg: CallDialog, parsed: SdpCodec.ParsedSdp) {
        val chosen = parsed.chosenCodec ?: return
        try {
            dlg.rtpEngine?.startOrUpdate(SdpCodec.resolveMediaAddress(parsed.remoteIp), parsed.remotePort, chosen)
        } catch (e: Throwable) {
            log("WARN: Failed starting MO RTP: ${e.message}")
        }
    }

    private fun handleIncomingInvite(
        msg: SipMessageCodec.SipMessage,
        fromTcpConn: EspTunnel.TcpConn?,
        udpSrcPort: Int,
        udpDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        val notifyCallId: String
        val callerNum: String
        synchronized(callLock) {
            val cur = activeDialog
            val callId = msg.header("Call-ID") ?: UUID.randomUUID().toString()
            // Handle in-dialog re-INVITE cleanly
            if (cur != null && cur.callId == callId) {
                val answerSdp = cur.lastAnswerSdp
                if (msg.body.isNotEmpty() && answerSdp != null) {
                    sendInviteResponse(msg, 200, "OK", cur.localTag, answerSdp, emptyList(), fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                } else {
                    sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                }
                return
            }
            if (cur != null) {
                sendSipResponse(msg, 486, "Busy Here", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                return
            }

            val fromHdr = msg.header("From") ?: ""
            val paiHdr = msg.header("P-Asserted-Identity")
            callerNum = SipMessageCodec.extractCallerDisplay(paiHdr ?: fromHdr)
            val remoteTag = SipMessageCodec.extractTag(fromHdr)
            val remoteUri = SipMessageCodec.extractUri(fromHdr)
            val remoteTarget = msg.header("Contact")?.let { SipMessageCodec.extractUri(it) }?.ifBlank { remoteUri } ?: remoteUri
            val rrs = msg.allHeaders("Record-Route").flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotBlank() }
            val transportParam = if (useTcp) ";transport=tcp" else ""
            val effectiveRoutes = rrs.ifEmpty { listOf("<sip:$pcscfHost:$targetPort$transportParam;lr>") }
            val localTag = UUID.randomUUID().toString().replace("-", "").take(10)
            val localRtpPort = 40000 + (IkeCrypto.random.nextInt(4000) * 2)
            val parsedOffer = if (msg.body.isNotEmpty()) SdpCodec.parseRemoteSdp(String(msg.body, Charsets.UTF_8)) else null

            val dlg = CallDialog(
                callId = callId,
                peerDisplay = callerNum,
                isOutgoing = false,
                localTag = localTag,
                remoteTag = remoteTag,
                localUri = associatedSipUri ?: impu,
                remoteUri = remoteUri,
                remoteTarget = remoteTarget,
                routeSet = effectiveRoutes,
                inviteCseq = msg.cseqNum(),
                inviteBranch = "",
                localRtpPort = localRtpPort,
                state = CallState.INCOMING_RINGING,
                codecName = parsedOffer?.chosenCodec?.type?.displayName ?: "",
                incomingInviteMsg = msg,
                incomingTcpConn = fromTcpConn,
                incomingUdpSrcPort = udpSrcPort,
                incomingUdpDstPort = udpDstPort,
                incomingViaInnerIpsec = viaInnerIpsec,
                parsedRemoteOffer = parsedOffer
            )
            activeDialog = dlg
            notifyCallId = callId

            log("<<< Incoming INVITE from=$callerNum (callId=$callId)")
            sendSipResponse(msg, 100, "Trying", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
            val reqHdr = msg.header("Require") ?: ""
            val extra180 = if (reqHdr.contains("100rel", ignoreCase = true)) listOf("Require: 100rel", "RSeq: 1") else emptyList()
            sendInviteResponse(msg, 180, "Ringing", localTag, null, extra180, fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
        }
        callListener.onIncomingInvite(notifyCallId, callerNum, callerNum)
    }

    private fun handleIncomingCallControl(
        msg: SipMessageCodec.SipMessage,
        fromTcpConn: EspTunnel.TcpConn?,
        udpSrcPort: Int,
        udpDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        val method = msg.method.uppercase()
        val callId = msg.header("Call-ID")
        val dlg = activeDialog
        when (method) {
            "ACK" -> log("<<< Received ACK (callId=$callId)")
            "PRACK" -> sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
            "UPDATE" -> {
                if (dlg != null && dlg.callId == callId && msg.body.isNotEmpty()) {
                    val incomingSdp = String(msg.body, Charsets.UTF_8)
                    val parsed = SdpCodec.parseRemoteSdp(incomingSdp)
                    if (parsed != null) {
                        val freshAnswer = synchronized(callLock) {
                            dlg.parsedRemoteOffer = parsed
                            if (parsed.chosenCodec != null) {
                                dlg.codecName = parsed.chosenCodec.type.displayName
                            }
                            if (dlg.state == CallState.ACTIVE && !dlg.isHeld && parsed.chosenCodec != null) {
                                try {
                                    dlg.rtpEngine?.startOrUpdate(
                                        SdpCodec.resolveMediaAddress(parsed.remoteIp),
                                        parsed.remotePort,
                                        parsed.chosenCodec
                                    )
                                } catch (e: Throwable) {
                                    log("WARN: Failed updating RTP from incoming UPDATE: ${e.message}")
                                }
                            }
                            dlg.sdpSessionVer++
                            val dir = if (dlg.isHeld) "sendonly" else "sendrecv"
                            val ans = SdpCodec.buildAnswer(
                                tunnel.localIpText,
                                dlg.localRtpPort,
                                tunnel.isIpv6,
                                parsed,
                                dir,
                                dlg.sdpSessionId,
                                dlg.sdpSessionVer
                            )
                            dlg.lastAnswerSdp = ans
                            ans
                        }
                        log("<<< Incoming UPDATE with SDP (callId=$callId, remote=${parsed.remoteIp}:${parsed.remotePort}, codec=${parsed.chosenCodec?.type?.displayName ?: "none"}) -> 200 OK")
                        sendInviteResponse(msg, 200, "OK", dlg.localTag, freshAnswer, emptyList(), fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                    } else {
                        val answerSdp = dlg.lastAnswerSdp
                        if (answerSdp != null) {
                            sendInviteResponse(msg, 200, "OK", dlg.localTag, answerSdp, emptyList(), fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                        } else {
                            sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                        }
                    }
                } else {
                    sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                }
            }
            "CANCEL" -> {
                sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                if (dlg != null && dlg.callId == callId) {
                    dlg.incomingInviteMsg?.let { inv ->
                        sendInviteResponse(inv, 487, "Request Terminated", dlg.localTag, null, emptyList(), fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                    }
                    synchronized(callLock) { if (activeDialog?.callId == callId) activeDialog = null }
                    try { dlg.rtpEngine?.close() } catch (_: Throwable) {}
                    callListener.onCallEnded(dlg.callId, 487, "Remote CANCEL")
                    triggerDeferredReRegisterIfNeeded()
                }
            }
            "BYE" -> {
                sendSipResponse(msg, 200, "OK", fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
                if (dlg != null && dlg.callId == callId) {
                    synchronized(callLock) { if (activeDialog?.callId == callId) activeDialog = null }
                    try { dlg.rtpEngine?.close() } catch (_: Throwable) {}
                    callListener.onCallEnded(dlg.callId, 200, "Remote BYE")
                    triggerDeferredReRegisterIfNeeded()
                }
            }
        }
    }

    // =========================================================================
    // Keepalive & Periodic Re-REGISTER
    // =========================================================================

    /**
     * Executes one SIP TCP CRLF keepalive (`\r\n\r\n`) or reconnects SIP TCP if the socket dropped.
     * Safe to invoke from external Doze-safe AlarmManager schedulers.
     *
     * @return `true` if SIP remains registered and using TCP on a running tunnel; `false` otherwise.
     */
    fun performTcpKeepaliveStep(): Boolean {
        synchronized(tcpKeepaliveLock) {
            if (closed.get() || !isRegistered || !useTcp || !tunnel.isRunning()) return false
            return try {
                val conn = activeTcpConn
                if (conn != null && conn.connected && !conn.resetOrClosed) {
                    conn.sendData("\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    !closed.get() && isRegistered && useTcp && tunnel.isRunning()
                } else {
                    log("TCP keepalive: reconnecting SIP TCP...")
                    closeActiveTcp()
                    val newConn = tunnel.openTcp(clientPortC, targetPort, useInnerIpsec, timeoutMs = 4000)
                    if (closed.get() || !isRegistered || !tunnel.isRunning()) {
                        try { newConn?.close() } catch (_: Throwable) {}
                        return false
                    }
                    if (newConn != null && newConn.connected) {
                        activeTcpConn = newConn
                        if (closed.get()) {
                            closeActiveTcp()
                            return false
                        }
                        log("TCP keepalive: SIP TCP reconnected")
                    } else {
                        log("WARN: TCP keepalive: SIP TCP reconnect failed")
                    }
                    !closed.get() && isRegistered && useTcp && tunnel.isRunning()
                }
            } catch (e: Throwable) {
                if (!closed.get()) log("WARN: TCP keepalive error: ${e.message}")
                !closed.get() && isRegistered && useTcp && tunnel.isRunning()
            }
        }
    }

    /**
     * Executes one periodic SIP re-REGISTER cycle. Tracks [consecutiveReRegFailures] and triggers
     * [notifyRegistrationLost] on 2 consecutive failures or a failed 401 re-authentication.
     * Safe to invoke from external Doze-safe AlarmManager schedulers.
     *
     * @return `true` if SIP registration remains active; `false` if registration was lost or closed.
     */
    fun performReRegisterStep(): Boolean {
        synchronized(reRegLock) {
            if (closed.get() || !isRegistered || !tunnel.isRunning()) return false
            val deferred = synchronized(deferredReRegLock) {
                if (hasActiveCall()) {
                    deferredReRegisterPending = true
                    true
                } else {
                    deferredReRegisterPending = false
                    false
                }
            }
            if (deferred) {
                log("Deferring periodic SIP re-REGISTER while voice call is active")
                return !closed.get() && isRegistered && tunnel.isRunning()
            }
            val auth = lastAuthHeader ?: return !closed.get() && isRegistered && tunnel.isRunning()
            return try {
                val cseq = cseqCounter.incrementAndGet()
                val resp = sendSipAndWait(cseq, buildRegisterRequest(cseq, auth, regExpiresSec))
                if (closed.get() || !tunnel.isRunning()) return false
                if (resp == null) {
                    val failures = consecutiveReRegFailures.incrementAndGet()
                    log("WARN: Periodic re-REGISTER failed #$failures (timeout)")
                    return if (failures >= 2) {
                        notifyRegistrationLost("Periodic re-REGISTER failed (timeout)")
                        false
                    } else {
                        !closed.get() && isRegistered && tunnel.isRunning()
                    }
                }
                when (resp.statusCode) {
                    200 -> {
                        consecutiveReRegFailures.set(0)
                        parseExpiresSec(resp)?.let { exp ->
                            regExpiresSec = exp.coerceIn(120, 7200)
                        }
                        log("SIP periodic re-REGISTER 200 OK (expires=${regExpiresSec}s)")
                        !closed.get() && isRegistered && tunnel.isRunning()
                    }
                    401 -> {
                        if (runRegisterLoop()) {
                            consecutiveReRegFailures.set(0)
                            !closed.get() && isRegistered && tunnel.isRunning()
                        } else {
                            if (!closed.get()) {
                                notifyRegistrationLost("Re-REGISTER 401 re-auth failed")
                            }
                            false
                        }
                    }
                    423 -> {
                        val minExp = resp.header("Min-Expires")?.trim()?.toIntOrNull()
                        if (minExp != null && minExp > regExpiresSec) {
                            regExpiresSec = minExp.coerceIn(120, 7200)
                        }
                        val failures = consecutiveReRegFailures.incrementAndGet()
                        log("WARN: Periodic re-REGISTER got 423 (expires=${regExpiresSec}s, fail #$failures)")
                        if (failures >= 2) {
                            notifyRegistrationLost("Periodic re-REGISTER failed (${resp.startLine})")
                            false
                        } else {
                            !closed.get() && isRegistered && tunnel.isRunning()
                        }
                    }
                    else -> {
                        val failures = consecutiveReRegFailures.incrementAndGet()
                        log("WARN: Periodic re-REGISTER failed #$failures (${resp.startLine})")
                        if (failures >= 2) {
                            notifyRegistrationLost("Periodic re-REGISTER failed (${resp.startLine})")
                            false
                        } else {
                            !closed.get() && isRegistered && tunnel.isRunning()
                        }
                    }
                }
            } catch (e: Throwable) {
                if (closed.get()) return false
                val failures = consecutiveReRegFailures.incrementAndGet()
                log("WARN: Re-REGISTER error #$failures: ${e.message}")
                if (failures >= 2) {
                    notifyRegistrationLost("Periodic re-REGISTER error: ${e.message}")
                    false
                } else {
                    !closed.get() && isRegistered && tunnel.isRunning()
                }
            }
        }
    }

    private fun startTcpKeepalive() {
        if (useExternalKeepaliveScheduling) return
        tcpKeepaliveThread?.interrupt()
        if (!useTcp) return
        val thread = Thread({
            val self = Thread.currentThread()
            while (!closed.get() && isRegistered && useTcp && tunnel.isRunning() && tcpKeepaliveThread === self) {
                try {
                    Thread.sleep(45_000L)
                    if (closed.get() || !isRegistered || !useTcp || !tunnel.isRunning() || tcpKeepaliveThread !== self) break
                    if (!performTcpKeepaliveStep()) break
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "AnyIMS-SipTcpKA").apply { isDaemon = true }
        tcpKeepaliveThread = thread
        thread.start()
    }

    private fun startPeriodicReRegister() {
        if (useExternalKeepaliveScheduling) return
        reRegThread?.interrupt()
        val intervalMs = maxOf(60L, (regExpiresSec / 2).toLong()) * 1000L
        val thread = Thread({
            val self = Thread.currentThread()
            while (!closed.get() && isRegistered && tunnel.isRunning() && reRegThread === self) {
                try {
                    Thread.sleep(intervalMs)
                    if (closed.get() || !isRegistered || !tunnel.isRunning() || reRegThread !== self) break
                    if (!performReRegisterStep()) break
                } catch (_: InterruptedException) {
                    break
                } catch (e: Throwable) {
                    if (!closed.get()) log("WARN: Re-REGISTER error: ${e.message}")
                }
            }
        }, "AnyIMS-SipReReg").apply { isDaemon = true }
        reRegThread = thread
        thread.start()
    }

    private fun triggerDeferredReRegisterIfNeeded() {
        val shouldTrigger = synchronized(deferredReRegLock) {
            if (deferredReRegisterPending && isRegistered && !closed.get() && !hasActiveCall()) {
                deferredReRegisterPending = false
                true
            } else {
                false
            }
        }
        if (!shouldTrigger) return
        Thread({
            try {
                if (!closed.get() && isRegistered && tunnel.isRunning()) {
                    log("Active call ended -> executing deferred periodic SIP re-REGISTER")
                    performReRegisterStep()
                }
            } catch (t: Throwable) {
                if (!closed.get()) log("WARN: Deferred re-REGISTER error: ${t.message}")
            }
        }, "AnyIMS-DeferredReReg").apply { isDaemon = true; start() }
    }

    private fun notifyRegistrationLost(reason: String) {
        isRegistered = false
        if (regLostReported.compareAndSet(false, true)) {
            onRegistrationLost(reason)
        }
    }

    // =========================================================================
    // SIP Message Builders & Transport Helpers
    // =========================================================================

    private fun buildRegisterRequest(cseq: Int, authHeader: String, expires: Int): ByteArray {
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val transportParam = if (useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC

        return buildString {
            append("REGISTER sip:$imsDomain SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: <$impu>;tag=$regFromTag\r\n")
            append("To: <$impu>\r\n")
            append("Call-ID: $regCallId\r\n")
            append("CSeq: $cseq REGISTER\r\n")
            append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+g.3gpp.smsip;+sip.instance=\"<urn:uuid:$sipInstanceUuid>\";expires=$expires\r\n")
            append("Expires: $expires\r\n")
            append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
            if (useSecAgree) {
                append("Supported: path, sec-agree\r\n")
                append("Require: sec-agree\r\n")
                append("Proxy-Require: sec-agree\r\n")
                append("Security-Client: ")
                append("ipsec-3gpp; alg=hmac-sha-1-96; ealg=aes-cbc; prot=esp; mod=trans; spi-c=$clientSpiC; spi-s=$clientSpiS; port-c=$clientPortC; port-s=$clientPortS, ")
                append("ipsec-3gpp; alg=hmac-sha-1-96; ealg=null; prot=esp; mod=trans; spi-c=$clientSpiC; spi-s=$clientSpiS; port-c=$clientPortC; port-s=$clientPortS\r\n")
                securityVerifyHeader?.let { append("Security-Verify: $it\r\n") }
            } else {
                append("Supported: path\r\n")
            }
            append("Authorization: $authHeader\r\n")
            append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
            append("User-Agent: IM-client/OMA1.0 AnyIMS/0.2\r\n")
            append("Content-Length: 0\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
    }

    private fun buildSipMessageRequest(
        requestUri: String,
        fromUri: String,
        toUri: String,
        cseq: Int,
        body: ByteArray,
        extraHeaders: List<String> = emptyList()
    ): ByteArray {
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val callId = "${UUID.randomUUID().toString().replace("-", "").take(16)}@${tunnel.localIpText}"
        val tag = UUID.randomUUID().toString().replace("-", "").take(10)
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val transportParam = if (useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC

        val hdr = buildString {
            append("MESSAGE $requestUri SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            append("Route: <sip:$pcscfHost:$targetPort$transportParam;lr>\r\n")
            for (sr in serviceRoutes) append("Route: $sr\r\n")
            append("From: <$fromUri>;tag=$tag\r\n")
            append("To: <$toUri>\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseq MESSAGE\r\n")
            append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.smsip;+sip.instance=\"<urn:uuid:$sipInstanceUuid>\"\r\n")
            append("P-Preferred-Identity: <$fromUri>\r\n")
            append("Accept-Contact: *;+g.3gpp.smsip\r\n")
            append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
            if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) {
                append("Require: sec-agree\r\n")
                append("Proxy-Require: sec-agree\r\n")
                append("Security-Verify: $securityVerifyHeader\r\n")
            }
            for (h in extraHeaders) if (h.isNotBlank()) append("$h\r\n")
            append("Content-Type: application/vnd.3gpp.sms\r\n")
            append("Content-Length: ${body.size}\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        return ByteArray(hdr.size + body.size).also {
            System.arraycopy(hdr, 0, it, 0, hdr.size)
            System.arraycopy(body, 0, it, hdr.size, body.size)
        }
    }

    private fun buildInviteRequest(dlg: CallDialog, sdp: String): ByteArray {
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val transportParam = if (useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC
        val sdpBytes = sdp.toByteArray(Charsets.UTF_8)

        val hdr = buildString {
            append("INVITE ${dlg.remoteTarget} SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=${dlg.inviteBranch};rport\r\n")
            append("Max-Forwards: 70\r\n")
            for (r in dlg.routeSet) append("Route: $r\r\n")
            append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
            append("To: <${dlg.remoteUri}>\r\n")
            append("Call-ID: ${dlg.callId}\r\n")
            append("CSeq: ${dlg.inviteCseq} INVITE\r\n")
            append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+sip.instance=\"<urn:uuid:$sipInstanceUuid>\"\r\n")
            append("P-Preferred-Identity: <${dlg.localUri}>\r\n")
            append("P-Preferred-Service: urn:urn-7:3gpp-service.ims.icsi.mmtel\r\n")
            append("Accept-Contact: *;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\"\r\n")
            append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
            append("Supported: 100rel, timer${if (useSecAgree) ", sec-agree" else ""}\r\n")
            if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) {
                append("Require: sec-agree\r\n")
                append("Proxy-Require: sec-agree\r\n")
                append("Security-Verify: $securityVerifyHeader\r\n")
            }
            append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
            append("User-Agent: IM-client/OMA1.0 AnyIMS/0.2\r\n")
            append("Content-Type: application/sdp\r\n")
            append("Content-Length: ${sdpBytes.size}\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        return ByteArray(hdr.size + sdpBytes.size).also {
            System.arraycopy(hdr, 0, it, 0, hdr.size)
            System.arraycopy(sdpBytes, 0, it, hdr.size, sdpBytes.size)
        }
    }

    private fun buildAckRequest(dlg: CallDialog, ackCseq: Int, sameBranchAsInvite: Boolean): ByteArray {
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val branch = if (sameBranchAsInvite) dlg.inviteBranch else "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        return buildString {
            append("ACK ${dlg.remoteTarget} SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            for (r in dlg.routeSet) append("Route: $r\r\n")
            append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
            append("To: <${dlg.remoteUri}>${if (dlg.remoteTag.isNotEmpty()) ";tag=${dlg.remoteTag}" else ""}\r\n")
            append("Call-ID: ${dlg.callId}\r\n")
            append("CSeq: $ackCseq ACK\r\n")
            if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) append("Security-Verify: $securityVerifyHeader\r\n")
            append("Content-Length: 0\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
    }

    private fun buildCancelRequest(dlg: CallDialog): ByteArray {
        val protoUpper = if (useTcp) "TCP" else "UDP"
        return buildString {
            append("CANCEL ${dlg.remoteUri} SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=${dlg.inviteBranch};rport\r\n")
            append("Max-Forwards: 70\r\n")
            for (r in dlg.routeSet) append("Route: $r\r\n")
            append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
            append("To: <${dlg.remoteUri}>\r\n")
            append("Call-ID: ${dlg.callId}\r\n")
            append("CSeq: ${dlg.inviteCseq} CANCEL\r\n")
            if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) append("Security-Verify: $securityVerifyHeader\r\n")
            append("Content-Length: 0\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
    }

    private fun buildInDialogRequest(
        dlg: CallDialog,
        method: String,
        cseq: Int,
        extraHeaders: List<String> = emptyList(),
        sdpBody: String? = null
    ): ByteArray {
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val bodyBytes = sdpBody?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val hdr = buildString {
            append("$method ${dlg.remoteTarget} SIP/2.0\r\n")
            append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
            append("Max-Forwards: 70\r\n")
            for (r in dlg.routeSet) append("Route: $r\r\n")
            append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
            append("To: <${dlg.remoteUri}>${if (dlg.remoteTag.isNotEmpty()) ";tag=${dlg.remoteTag}" else ""}\r\n")
            append("Call-ID: ${dlg.callId}\r\n")
            append("CSeq: $cseq $method\r\n")
            if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) {
                append("Require: sec-agree\r\n")
                append("Proxy-Require: sec-agree\r\n")
                append("Security-Verify: $securityVerifyHeader\r\n")
            }
            append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
            for (h in extraHeaders) append("$h\r\n")
            if (bodyBytes.isNotEmpty()) append("Content-Type: application/sdp\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        return if (bodyBytes.isEmpty()) hdr else ByteArray(hdr.size + bodyBytes.size).also {
            System.arraycopy(hdr, 0, it, 0, hdr.size)
            System.arraycopy(bodyBytes, 0, it, hdr.size, bodyBytes.size)
        }
    }

    private fun sendInviteResponse(
        req: SipMessageCodec.SipMessage,
        code: Int,
        reason: String,
        localTag: String,
        sdpBody: String?,
        extraHeaders: List<String>,
        fromTcpConn: EspTunnel.TcpConn?,
        udpPeerSrcPort: Int,
        udpMyDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        val transportParam = if (useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC
        val bodyBytes = sdpBody?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)

        val hdrBytes = buildString {
            append("SIP/2.0 $code $reason\r\n")
            for (v in req.allHeaders("Via")) append("Via: $v\r\n")
            for (rr in req.allHeaders("Record-Route")) append("Record-Route: $rr\r\n")
            req.header("From")?.let { append("From: $it\r\n") }
            req.header("To")?.let { toVal ->
                val withTag = if (toVal.contains(";tag=", ignoreCase = true)) toVal else "$toVal;tag=$localTag"
                append("To: $withTag\r\n")
            }
            req.header("Call-ID")?.let { append("Call-ID: $it\r\n") }
            req.header("CSeq")?.let { append("CSeq: $it\r\n") }
            append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+sip.instance=\"<urn:uuid:$sipInstanceUuid>\"\r\n")
            append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
            for (h in extraHeaders) append("$h\r\n")
            if (bodyBytes.isNotEmpty()) append("Content-Type: application/sdp\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        val full = ByteArray(hdrBytes.size + bodyBytes.size).also {
            System.arraycopy(hdrBytes, 0, it, 0, hdrBytes.size)
            if (bodyBytes.isNotEmpty()) System.arraycopy(bodyBytes, 0, it, hdrBytes.size, bodyBytes.size)
        }
        if (fromTcpConn != null && fromTcpConn.connected) {
            fromTcpConn.sendData(full)
        } else {
            val sendSrcPort = if (viaInnerIpsec) clientPortS else udpMyDstPort
            tunnel.sendUdp(sendSrcPort, udpPeerSrcPort, full, viaInnerIpsec)
        }
    }

    private fun sendSipResponse(
        req: SipMessageCodec.SipMessage,
        code: Int,
        reason: String,
        fromTcpConn: EspTunnel.TcpConn?,
        udpPeerSrcPort: Int,
        udpMyDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        val respBytes = buildString {
            append("SIP/2.0 $code $reason\r\n")
            for (v in req.allHeaders("Via")) append("Via: $v\r\n")
            req.header("From")?.let { append("From: $it\r\n") }
            req.header("To")?.let { toVal ->
                val withTag = if (toVal.contains(";tag=", ignoreCase = true)) toVal else "$toVal;tag=$regFromTag"
                append("To: $withTag\r\n")
            }
            req.header("Call-ID")?.let { append("Call-ID: $it\r\n") }
            req.header("CSeq")?.let { append("CSeq: $it\r\n") }
            append("Content-Length: 0\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        if (fromTcpConn != null && fromTcpConn.connected) {
            fromTcpConn.sendData(respBytes)
        } else {
            val sendSrcPort = if (viaInnerIpsec) clientPortS else udpMyDstPort
            tunnel.sendUdp(sendSrcPort, udpPeerSrcPort, respBytes, viaInnerIpsec)
        }
    }

    private fun sendSipOneWay(sipBytes: ByteArray) {
        if (closed.get() || !tunnel.isRunning()) return
        if (useTcp) {
            var conn = activeTcpConn
            if (conn == null || !conn.connected) {
                conn = tunnel.openTcp(clientPortC, targetPort, useInnerIpsec, timeoutMs = 4000)
                activeTcpConn = conn
            }
            conn?.sendData(sipBytes)
        } else {
            tunnel.sendUdp(clientPortC, targetPort, sipBytes, useInnerIpsec)
        }
    }

    private fun sendSipAndWait(cseq: Int, sipBytes: ByteArray): SipMessageCodec.SipMessage? {
        if (closed.get() || !tunnel.isRunning()) return null
        val waiter = PendingWaiter()
        pendingResponses[cseq] = waiter
        try {
            if (useTcp) {
                var conn = activeTcpConn
                if (conn == null || !conn.connected) {
                    conn = tunnel.openTcp(clientPortC, targetPort, useInnerIpsec, timeoutMs = 4000)
                    activeTcpConn = conn
                }
                if (conn == null || !conn.connected) return null
                conn.sendData(sipBytes)
                return if (waiter.latch.await(7, TimeUnit.SECONDS)) waiter.response else null
            } else {
                for (retry in 1..3) {
                    if (closed.get() || !tunnel.isRunning()) return null
                    tunnel.sendUdp(clientPortC, targetPort, sipBytes, useInnerIpsec)
                    if (waiter.latch.await(4, TimeUnit.SECONDS)) return waiter.response
                }
                return null
            }
        } finally {
            pendingResponses.remove(cseq)
        }
    }

    private fun closeActiveTcp() {
        val c = activeTcpConn
        activeTcpConn = null
        if (c != null) {
            tcpFramers.remove(c)
            try { c.close() } catch (_: Throwable) {}
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val wasRegistered = isRegistered
        isRegistered = false
        synchronized(deferredReRegLock) { deferredReRegisterPending = false }
        reRegThread?.interrupt()
        tcpKeepaliveThread?.interrupt()
        hangupOrRejectCall()

        // Attempt polite SIP deregister (Expires: 0) before closing TCP
        if (wasRegistered && tunnel.isRunning()) {
            val auth = lastAuthHeader
            if (auth != null) {
                try {
                    val cseq = cseqCounter.incrementAndGet()
                    val req = buildRegisterRequest(cseq, auth, expires = 0)
                    if (useTcp) activeTcpConn?.sendData(req) else tunnel.sendUdp(clientPortC, targetPort, req, useInnerIpsec)
                } catch (_: Throwable) {
                }
            }
        }

        for (w in pendingResponses.values) w.latch.countDown()
        pendingResponses.clear()
        closeActiveTcp()
        tcpFramers.clear()
    }
}
