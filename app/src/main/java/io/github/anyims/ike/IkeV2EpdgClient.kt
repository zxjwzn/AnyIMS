package io.github.anyims.ike

import android.net.Network
import io.github.anyims.sim.AkaAuthResult
import io.github.anyims.sim.SimAkaClient
import io.github.anyims.sim.SimProfileInfo
import io.github.anyims.util.HexUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Network-aware RFC 7296 + RFC 7383 (SKF fragmentation) + 3GPP TS 24.302 ePDG IKEv2 client.
 *
 * Key multi-network improvements:
 * - Optionally binds DNS resolution and UDP DatagramSockets to a specific Android [Network]
 *   (e.g. raw wlan0 or Cross-SIM rmnet_data) to bypass active VPNs and guarantee correct egress.
 * - Matches resolved IPv4/IPv6 ePDG address against the bound network's address family.
 * - Supports cooperative cancellation via [isCancelled] so network handoffs abort stale attempts immediately.
 */
class IkeV2EpdgClient {

    companion object {
        private const val EXCH_IKE_SA_INIT = 34
        private const val EXCH_IKE_AUTH = 35
        private const val EXCH_INFORMATIONAL = 37

        private const val FLAG_INITIATOR = 0x08

        private const val PL_NONE = 0
        private const val PL_SA = 33
        private const val PL_KE = 34
        private const val PL_IDI = 35
        private const val PL_IDR = 36
        private const val PL_CERT = 37
        private const val PL_AUTH = 39
        private const val PL_NONCE = 40
        private const val PL_NOTIFY = 41
        private const val PL_DELETE = 42
        private const val PL_TSI = 44
        private const val PL_TSR = 45
        private const val PL_SK = 46
        private const val PL_CP = 47
        private const val PL_EAP = 48
        private const val PL_SKF = 53

        private const val N_NO_PROPOSAL_CHOSEN = 14
        private const val N_INVALID_KE_PAYLOAD = 17
        private const val N_AUTHENTICATION_FAILED = 24
        private const val N_INTERNAL_ADDRESS_FAILURE = 36
        private const val N_FAILED_CP_REQUIRED = 37
        private const val N_TS_UNACCEPTABLE = 38
        private const val N_INITIAL_CONTACT = 16384
        private const val N_NAT_DETECTION_SOURCE_IP = 16388
        private const val N_NAT_DETECTION_DESTINATION_IP = 16389
        private const val N_COOKIE = 16390
        private const val N_MOBIKE_SUPPORTED = 16396
        private const val N_EAP_ONLY_AUTHENTICATION = 16417
        private const val N_IKEV2_FRAGMENTATION_SUPPORTED = 16430
        private const val N_SIGNATURE_HASH_ALGORITHMS = 16431

        private const val CFG_INTERNAL_IP4_ADDRESS = 1
        private const val CFG_INTERNAL_IP4_NETMASK = 2
        private const val CFG_INTERNAL_IP4_DNS = 3
        private const val CFG_INTERNAL_IP6_ADDRESS = 8
        private const val CFG_INTERNAL_IP6_DNS = 10
        private const val CFG_P_CSCF_IP4_ADDRESS = 20
        private const val CFG_P_CSCF_IP6_ADDRESS = 21

        fun selectPreferredRemoteAddr(
            candidates: Array<InetAddress>,
            networkHasIpv4: Boolean,
            networkHasIpv6: Boolean
        ): InetAddress {
            if (candidates.isEmpty()) throw IllegalArgumentException("Empty DNS candidates")
            return when {
                networkHasIpv4 && !networkHasIpv6 -> candidates.firstOrNull { it is Inet4Address } ?: candidates[0]
                networkHasIpv6 && !networkHasIpv4 -> candidates.firstOrNull { it is Inet6Address } ?: candidates[0]
                else -> candidates.firstOrNull { it is Inet4Address } ?: candidates[0]
            }
        }

        fun buildAuthCandidates(
            profile: SimProfileInfo,
            apnClean: String,
            customNai: String
        ): List<AuthAttemptConfig> {
            val trimmedNai = customNai.trim()
            val cleanApn = apnClean.trim().ifEmpty { "ims" }
            if (trimmedNai.isNotEmpty()) {
                return listOf(
                    AuthAttemptConfig("custom NAI", trimmedNai, cleanApn, eapOnlyNotify = false),
                    AuthAttemptConfig("custom NAI + EAP_ONLY(16417)", trimmedNai, cleanApn, eapOnlyNotify = true)
                )
            }
            val wlanDomain = "wlan.mnc${profile.mnc3}.mcc${profile.mcc}.3gppnetwork.org"
            val apnOiGprs = "$cleanApn.mnc${profile.mnc3}.mcc${profile.mcc}.gprs"
            val list = mutableListOf(
                AuthAttemptConfig("default 0@nai.epc", profile.defaultEapAkaNai, cleanApn, eapOnlyNotify = false),
                AuthAttemptConfig("0@nai.epc + EAP_ONLY(16417)", profile.defaultEapAkaNai, cleanApn, eapOnlyNotify = true),
                AuthAttemptConfig("0@wlan (classic WLAN NAI)", "0${profile.imsi}@$wlanDomain", cleanApn, eapOnlyNotify = false),
                AuthAttemptConfig("0@wlan + EAP_ONLY(16417)", "0${profile.imsi}@$wlanDomain", cleanApn, eapOnlyNotify = true),
                AuthAttemptConfig("6@nai.epc (EAP-AKA')", profile.defaultEapAkaPrimeNai, cleanApn, eapOnlyNotify = false),
                AuthAttemptConfig("6@wlan (WLAN EAP-AKA')", "6${profile.imsi}@$wlanDomain", cleanApn, eapOnlyNotify = false)
            )
            if (!cleanApn.contains(".")) {
                list.add(
                    AuthAttemptConfig("full APN OI ($apnOiGprs)", profile.defaultEapAkaNai, apnOiGprs, eapOnlyNotify = false)
                )
            }
            return list
        }

        fun upgradeIdentityForAkaPrime(
            currentIdentity: String,
            allowPrimePrefixUpgrade: Boolean
        ): String {
            return if (allowPrimePrefixUpgrade && currentIdentity.startsWith("0")) {
                "6" + currentIdentity.substring(1)
            } else {
                currentIdentity
            }
        }
    }

    data class AuthAttemptConfig(
        val label: String,
        val nai: String,
        val idr: String,
        val eapOnlyNotify: Boolean
    )

    private data class AttemptOutcome(
        val result: EpdgResult,
        val rejectedAtAuth1: Boolean = false
    )

    data class LiveEpdgTunnel(
        val socket: DatagramSocket,
        val boundNetworkHandle: Long?,
        val remoteAddr: InetAddress,
        val remotePort: Int,
        val useNonEspMarkerForIke: Boolean,
        val spiI: ByteArray,
        val spiR: ByteArray,
        val ikeKeys: IkeCrypto.IkeSaKeys,
        val childKeys: IkeCrypto.ChildSaKeys,
        val nextIkeMsgId: Int,
        val internalIpv4: List<String>,
        val internalIpv6: List<String>,
        val pcscfIpv4: List<String>,
        val pcscfIpv6: List<String>
    )

    data class EpdgResult(
        val success: Boolean,
        val internalIpv4: List<String> = emptyList(),
        val internalIpv6: List<String> = emptyList(),
        val pcscfIpv4: List<String> = emptyList(),
        val pcscfIpv6: List<String> = emptyList(),
        val dnsServers: List<String> = emptyList(),
        val extraAttrs: List<String> = emptyList(),
        val negotiatedIkeSuite: String = "",
        val negotiatedChildSuite: String = "",
        val childSpiI: String = "",
        val childSpiR: String = "",
        val liveTunnel: LiveEpdgTunnel? = null,
        val failureReason: String = ""
    )

    private data class Payload(val type: Int, val body: ByteArray)
    private data class NotifyInfo(val protocolId: Int, val type: Int, val data: ByteArray)

    fun connectAndAcquireImsConfig(
        simClient: SimAkaClient,
        profile: SimProfileInfo,
        boundNetwork: Network? = null,
        networkHasIpv4: Boolean = true,
        networkHasIpv6: Boolean = true,
        epdgHostOverride: String = "",
        apn: String = "ims",
        naiOverride: String = "",
        keepAlive: Boolean = true,
        isCancelled: () -> Boolean = { false },
        log: (String) -> Unit
    ): EpdgResult {
        if (isCancelled()) return EpdgResult(false, failureReason = "Cancelled before start")

        val epdgHost = epdgHostOverride.trim().ifEmpty { profile.defaultEpdgFqdn }
        val apnClean = apn.trim().ifEmpty { "ims" }
        val customNai = naiOverride.trim()
        val initialNai = customNai.ifEmpty { profile.defaultEapAkaNai }

        log("ePDG target=$epdgHost, APN=$apnClean, IDi=${HexUtils.maskNaiOrSip(initialNai)}, boundNet=${boundNetwork?.networkHandle ?: "default"}")

        // 1. DNS Resolution (bound to underlying Network when bypassing VPN)
        val remoteAddr: InetAddress = try {
            val all = if (boundNetwork != null) {
                try {
                    boundNetwork.getAllByName(epdgHost)
                } catch (e: Throwable) {
                    log("WARN: boundNetwork DNS failed (${e.message}), falling back to system DNS")
                    InetAddress.getAllByName(epdgHost)
                }
            } else {
                InetAddress.getAllByName(epdgHost)
            }
            if (all.isEmpty()) throw IllegalStateException("Empty DNS response")
            val chosen = selectPreferredRemoteAddr(all, networkHasIpv4, networkHasIpv6)
            log("DNS resolved (${all.size}): ${all.joinToString { it.hostAddress ?: "?" }} -> selected ${chosen.hostAddress}")
            chosen
        } catch (e: Throwable) {
            val msg = "DNS resolution failed ($epdgHost): ${e.javaClass.simpleName}: ${e.message}"
            log("ERROR: $msg")
            return EpdgResult(false, failureReason = msg)
        }

        if (isCancelled()) return EpdgResult(false, failureReason = "Cancelled after DNS")

        val candidates = buildAuthCandidates(profile, apnClean, customNai)
        var lastResult = EpdgResult(false, failureReason = "IKEv2 connection failed")
        for ((idx, cfg) in candidates.withIndex()) {
            if (isCancelled()) return EpdgResult(false, failureReason = "Cancelled before fallback #${idx + 1}")
            if (idx > 0) {
                log("Fallback #${idx + 1}/${candidates.size}: ${cfg.label} (IDi=${HexUtils.maskNaiOrSip(cfg.nai)}, IDr=${cfg.idr}, EAP_ONLY=${cfg.eapOnlyNotify})")
            }
            val outcome = connectOnce(
                simClient = simClient,
                boundNetwork = boundNetwork,
                remoteAddr = remoteAddr,
                initialIdentity = cfg.nai,
                idrValue = cfg.idr,
                eapOnlyNotify = cfg.eapOnlyNotify,
                allowPrimePrefixUpgrade = customNai.isEmpty(),
                keepAlive = keepAlive,
                isCancelled = isCancelled,
                log = log
            )
            lastResult = outcome.result
            if (outcome.result.success || !outcome.rejectedAtAuth1) {
                return outcome.result
            }
        }

        if (candidates.size > 1) {
            log("ERROR: All ${candidates.size} NAI/IDr/EAP_ONLY combinations rejected at IKE_AUTH #1 with AUTHENTICATION_FAILED (24)")
        }
        return lastResult
    }

    private fun connectOnce(
        simClient: SimAkaClient,
        boundNetwork: Network?,
        remoteAddr: InetAddress,
        initialIdentity: String,
        idrValue: String,
        eapOnlyNotify: Boolean,
        allowPrimePrefixUpgrade: Boolean,
        keepAlive: Boolean,
        isCancelled: () -> Boolean,
        log: (String) -> Unit
    ): AttemptOutcome {
        var identity = initialIdentity
        val socket = DatagramSocket()
        socket.soTimeout = 7000
        var keepSocketOpen = false
        try {
            if (boundNetwork != null) {
                try {
                    boundNetwork.bindSocket(socket)
                } catch (e: Throwable) {
                    log("WARN: boundNetwork.bindSocket() failed (${e.message}), continuing on default route")
                }
            }

            val localAddr = resolveLocalAddressFor(remoteAddr, boundNetwork)
            val localPort = socket.localPort
            log("Local egress=${localAddr.hostAddress}:$localPort")

            val spiI = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
            var spiR = ByteArray(8)
            val ni = ByteArray(32).also { IkeCrypto.random.nextBytes(it) }
            var currentDhGroup = IkeCrypto.DH_GROUP_14
            var cookie: ByteArray? = null

            // 2. IKE_SA_INIT (COOKIE + INVALID_KE_PAYLOAD auto-retry)
            var dhPair: IkeCrypto.DhKeyPair
            var realMessage1: ByteArray
            var initRespPayloads: List<Payload>
            var usePort4500 = true

            var initAttempt = 0
            while (true) {
                if (isCancelled()) return AttemptOutcome(EpdgResult(false, failureReason = "Cancelled during IKE_SA_INIT"))
                initAttempt++
                if (initAttempt > 4) {
                    return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT exceeded max retries"))
                }

                dhPair = IkeCrypto.generateDhKeyPair(currentDhGroup)
                val initPayloads = mutableListOf<Payload>()
                if (cookie != null) {
                    initPayloads.add(Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_COOKIE, cookie)))
                }
                initPayloads.add(Payload(PL_SA, buildIkeSaProposals()))
                initPayloads.add(Payload(PL_KE, buildKeBody(currentDhGroup, dhPair.publicKeyBytes)))
                initPayloads.add(Payload(PL_NONCE, ni))
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(0, ByteArray(0), N_NAT_DETECTION_SOURCE_IP, computeNatHash(spiI, ByteArray(8), localAddr, localPort))
                    )
                )
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(0, ByteArray(0), N_NAT_DETECTION_DESTINATION_IP, computeNatHash(spiI, ByteArray(8), remoteAddr, 500))
                    )
                )
                initPayloads.add(Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_IKEV2_FRAGMENTATION_SUPPORTED, ByteArray(0))))
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(0, ByteArray(0), N_SIGNATURE_HASH_ALGORITHMS, byteArrayOf(0x00, 0x02, 0x00, 0x03, 0x00, 0x04))
                    )
                )

                realMessage1 = encodeUnencryptedIkeMessage(spiI, ByteArray(8), EXCH_IKE_SA_INIT, FLAG_INITIATOR, 0, initPayloads)
                log(">>> IKE_SA_INIT -> ${remoteAddr.hostAddress}:500 (DH=$currentDhGroup, ${realMessage1.size}B)")
                val respRaw = sendAndReceive(socket, remoteAddr, 500, false, realMessage1, isCancelled, log)
                    ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT timeout (check UDP 500 reachability)"))

                if (respRaw.size < 28) {
                    return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT malformed response (${respRaw.size}B)"))
                }

                spiR = respRaw.copyOfRange(8, 16)
                val firstPl = respRaw[16].toInt() and 0xFF
                initRespPayloads = parsePayloads(firstPl, respRaw, 28, respRaw.size)
                val notifies = initRespPayloads.filter { it.type == PL_NOTIFY }.map { parseNotify(it.body) }
                log("<<< IKE_SA_INIT resp (${respRaw.size}B), payloads=${initRespPayloads.map { payloadName(it.type) }}")

                val cookieNotify = notifies.firstOrNull { it.type == N_COOKIE }
                if (cookieNotify != null) {
                    log("Server requested COOKIE, retrying IKE_SA_INIT...")
                    cookie = cookieNotify.data
                    continue
                }

                val invalidKe = notifies.firstOrNull { it.type == N_INVALID_KE_PAYLOAD && it.data.size >= 2 }
                if (invalidKe != null) {
                    val reqGroup = ((invalidKe.data[0].toInt() and 0xFF) shl 8) or (invalidKe.data[1].toInt() and 0xFF)
                    log("Server requested DH Group $reqGroup, retrying IKE_SA_INIT...")
                    currentDhGroup = reqGroup
                    continue
                }

                val fatalNotify = notifies.firstOrNull { it.type in 1..16383 }
                if (fatalNotify != null && initRespPayloads.none { it.type == PL_SA }) {
                    val reason = "IKE_SA_INIT rejected: ${notifyName(fatalNotify.type)} (${fatalNotify.type})"
                    log("ERROR: $reason")
                    return AttemptOutcome(EpdgResult(false, failureReason = reason))
                }

                val expectedSrcHash = computeNatHash(spiI, spiR, localAddr, localPort)
                val expectedDstHash = computeNatHash(spiI, spiR, remoteAddr, 500)
                val srcMatches = notifies.any { it.type == N_NAT_DETECTION_SOURCE_IP && it.data.contentEquals(expectedSrcHash) }
                val dstMatches = notifies.any { it.type == N_NAT_DETECTION_DESTINATION_IP && it.data.contentEquals(expectedDstHash) }
                val hasNatNotify = notifies.any { it.type == N_NAT_DETECTION_SOURCE_IP || it.type == N_NAT_DETECTION_DESTINATION_IP }
                usePort4500 = hasNatNotify && !(srcMatches && dstMatches)
                log("NAT detection: srcMatch=$srcMatches dstMatch=$dstMatches -> port=${if (usePort4500) 4500 else 500}")
                break
            }

            val sar1 = initRespPayloads.firstOrNull { it.type == PL_SA }
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT missing SA payload"))
            val ker = initRespPayloads.firstOrNull { it.type == PL_KE }
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT missing KE payload"))
            val nr = initRespPayloads.firstOrNull { it.type == PL_NONCE }?.body
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT missing Nonce payload"))

            val suite = parseChosenIkeProposal(sar1.body)
            val peerKePub = ker.body.copyOfRange(4, ker.body.size)
            val sharedSecret = dhPair.computeSharedSecret(peerKePub)
            val ikeKeys = IkeCrypto.deriveIkeSaKeys(suite, ni, nr, sharedSecret, spiI, spiR)
            log("Negotiated IKE suite: $suite")

            // 3. IKE_AUTH #1
            val targetPort = if (usePort4500) 4500 else 500
            val childSpiI = ByteArray(4).also { IkeCrypto.random.nextBytes(it) }
            val idiBody = buildIdBody(3, identity.toByteArray(Charsets.US_ASCII))
            val idrBody = buildIdBody(2, idrValue.toByteArray(Charsets.US_ASCII))

            val auth1Inner = mutableListOf(
                Payload(PL_IDI, idiBody),
                Payload(PL_IDR, idrBody),
                Payload(PL_CP, buildCpRequestBody()),
                Payload(PL_SA, buildChildSaProposals(childSpiI)),
                Payload(PL_TSI, buildAllTrafficSelectors()),
                Payload(PL_TSR, buildAllTrafficSelectors()),
                Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_INITIAL_CONTACT, ByteArray(0))),
                Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_MOBIKE_SUPPORTED, ByteArray(0)))
            )
            if (eapOnlyNotify) {
                auth1Inner.add(Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_EAP_ONLY_AUTHENTICATION, ByteArray(0))))
            }

            var msgId = 1
            log(">>> IKE_AUTH #$msgId -> :$targetPort")
            var respPayloads = sendEncryptedAndReceive(
                socket, remoteAddr, targetPort, usePort4500,
                ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId, auth1Inner, isCancelled, log
            ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "IKE_AUTH #1 timeout"))

            // 4. EAP-AKA / EAP-AKA' loop
            var msk: ByteArray? = null
            var sentFinalAuth = false
            var loopCount = 0

            while (loopCount < 8) {
                if (isCancelled()) return AttemptOutcome(EpdgResult(false, failureReason = "Cancelled during IKE_AUTH"))
                loopCount++

                respPayloads.firstOrNull { it.type == PL_IDR }?.let {
                    log("    Peer IDr: ${decodeIdBody(it.body)}")
                }
                respPayloads.filter { it.type == PL_CERT }.forEachIndexed { idx, certPl ->
                    log("    Peer CERT#$idx: ${summarizeCertPayload(certPl.body)}")
                }

                val notifies = respPayloads.filter { it.type == PL_NOTIFY }.map { parseNotify(it.body) }
                val cpPl = respPayloads.firstOrNull { it.type == PL_CP }
                val sar2Pl = respPayloads.firstOrNull { it.type == PL_SA }

                if (cpPl != null || (sentFinalAuth && sar2Pl != null)) {
                    log("IKE_AUTH completed! ePDG tunnel established.")
                    val baseResult = parseFinalSuccess(cpPl?.body, sar2Pl?.body, ikeKeys, childSpiI, log)
                    if (keepAlive && sar2Pl != null) {
                        val (childSuite, childSpiRBytes) = parseChosenChildProposal(sar2Pl.body)
                        val childKeys = IkeCrypto.deriveChildSaKeys(ikeKeys, childSuite, ni, nr, childSpiI, childSpiRBytes)
                        keepSocketOpen = true
                        return AttemptOutcome(
                            baseResult.copy(
                                negotiatedChildSuite = childSuite.toString(),
                                liveTunnel = LiveEpdgTunnel(
                                    socket = socket,
                                    boundNetworkHandle = boundNetwork?.networkHandle,
                                    remoteAddr = remoteAddr,
                                    remotePort = targetPort,
                                    useNonEspMarkerForIke = usePort4500,
                                    spiI = spiI,
                                    spiR = spiR,
                                    ikeKeys = ikeKeys,
                                    childKeys = childKeys,
                                    nextIkeMsgId = msgId + 1,
                                    internalIpv4 = baseResult.internalIpv4,
                                    internalIpv6 = baseResult.internalIpv6,
                                    pcscfIpv4 = baseResult.pcscfIpv4,
                                    pcscfIpv6 = baseResult.pcscfIpv6
                                )
                            )
                        )
                    }
                    try {
                        msgId++
                        sendEncryptedAndReceive(
                            socket, remoteAddr, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_INFORMATIONAL, msgId,
                            listOf(Payload(PL_DELETE, byteArrayOf(1, 0, 0, 0))), isCancelled, log
                        )
                    } catch (_: Throwable) {
                    }
                    return AttemptOutcome(baseResult)
                }

                val errNotify = notifies.firstOrNull { it.type in 1..16383 }
                if (errNotify != null && respPayloads.none { it.type == PL_EAP }) {
                    val reason = "ePDG rejected IKE_AUTH: ${notifyName(errNotify.type)} (${errNotify.type})"
                    log("ERROR: $reason")
                    return AttemptOutcome(
                        result = EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason),
                        rejectedAtAuth1 = (msgId == 1 && errNotify.type == N_AUTHENTICATION_FAILED)
                    )
                }

                val eapPl = respPayloads.firstOrNull { it.type == PL_EAP }
                    ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "IKE_AUTH missing EAP and CP payloads"))

                val eap = EapAkaCrypto.parseEap(eapPl.body)
                log("    EAP code=${eap.code} id=${eap.identifier} type=${eap.type} subtype=${eap.subtype}")

                when (eap.code) {
                    EapAkaCrypto.EAP_CODE_FAILURE -> {
                        return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "Carrier returned EAP-Failure"))
                    }

                    EapAkaCrypto.EAP_CODE_SUCCESS -> {
                        val validMsk = msk
                            ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "EAP-Success without MSK"))
                        val prfIdi = IkeCrypto.prf(suite.prfId, ikeKeys.skPi, idiBody)
                        val signedOctets = ByteArray(realMessage1.size + nr.size + prfIdi.size)
                        System.arraycopy(realMessage1, 0, signedOctets, 0, realMessage1.size)
                        System.arraycopy(nr, 0, signedOctets, realMessage1.size, nr.size)
                        System.arraycopy(prfIdi, 0, signedOctets, realMessage1.size + nr.size, prfIdi.size)

                        val authKey = IkeCrypto.prf(suite.prfId, validMsk, "Key Pad for IKEv2".toByteArray(Charsets.US_ASCII))
                        val authMac = IkeCrypto.prf(suite.prfId, authKey, signedOctets)
                        val authBody = ByteArray(4 + authMac.size)
                        authBody[0] = 2
                        System.arraycopy(authMac, 0, authBody, 4, authMac.size)

                        sentFinalAuth = true
                        msgId++
                        log(">>> Final IKE_AUTH #$msgId (MSK AUTH)")
                        respPayloads = sendEncryptedAndReceive(
                            socket, remoteAddr, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId,
                            listOf(Payload(PL_AUTH, authBody)), isCancelled, log
                        ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "Final IKE_AUTH timeout"))
                    }

                    EapAkaCrypto.EAP_CODE_REQUEST -> {
                        val eapResponse: ByteArray = when {
                            eap.type == EapAkaCrypto.EAP_TYPE_IDENTITY -> {
                                EapAkaCrypto.buildEapIdentityResponse(eap.identifier, identity)
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_IDENTITY -> {
                                if (eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) {
                                    identity = upgradeIdentityForAkaPrime(identity, allowPrimePrefixUpgrade)
                                }
                                EapAkaCrypto.buildAkaIdentityResponse(eap.identifier, eap.type, identity)
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_CHALLENGE -> {
                                val rand = EapAkaCrypto.extractRand(eap)
                                val autn = EapAkaCrypto.extractAutn(eap)
                                if (rand == null || autn == null) {
                                    return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "AKA-Challenge missing RAND/AUTN"))
                                }
                                when (val akaRes = simClient.authenticateEpdgAka(rand, autn, log)) {
                                    is AkaAuthResult.SyncFailure -> {
                                        log("    -> Sending AKA-Sync-Failure (AUTS)")
                                        EapAkaCrypto.buildAkaSyncFailureResponse(eap.identifier, eap.type, akaRes.auts)
                                    }
                                    is AkaAuthResult.Error -> {
                                        return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "SIM AKA error: ${akaRes.message}"))
                                    }
                                    is AkaAuthResult.Success -> {
                                        val keys = if (eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) {
                                            val netName = EapAkaCrypto.extractKdfInput(eap) ?: "WLAN".toByteArray(Charsets.US_ASCII)
                                            EapAkaCrypto.deriveEapAkaPrimeKeys(identity, akaRes.ck, akaRes.ik, autn, netName)
                                        } else {
                                            EapAkaCrypto.deriveEapAkaKeys(identity, akaRes.ck, akaRes.ik)
                                        }
                                        val macOk = EapAkaCrypto.verifyAtMac(eap, keys)
                                        log("    Server AT_MAC verify=${if (macOk) "PASS" else "MISMATCH"}")
                                        msk = keys.msk
                                        EapAkaCrypto.buildAkaChallengeResponse(eap.identifier, eap.type, akaRes.res, keys)
                                    }
                                }
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_NOTIFICATION -> {
                                val code = EapAkaCrypto.extractNotificationCode(eap)
                                log("    AKA-Notification code=$code")
                                EapAkaCrypto.buildAkaNotificationResponse(eap.identifier, eap.type)
                            }
                            else -> {
                                return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "Unsupported EAP type=${eap.type} subtype=${eap.subtype}"))
                            }
                        }

                        msgId++
                        respPayloads = sendEncryptedAndReceive(
                            socket, remoteAddr, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId,
                            listOf(Payload(PL_EAP, eapResponse)), isCancelled, log
                        ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "IKE_AUTH #$msgId timeout"))
                    }

                    else -> return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "Unknown EAP code: ${eap.code}"))
                }
            }
            return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "EAP round limit exceeded"))
        } catch (e: Throwable) {
            val msg = "IKEv2 error: ${e.javaClass.simpleName}: ${e.message}"
            log("ERROR: $msg")
            return AttemptOutcome(EpdgResult(false, failureReason = msg))
        } finally {
            if (!keepSocketOpen) {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun sendEncryptedAndReceive(
        socket: DatagramSocket,
        remoteAddr: InetAddress,
        port: Int,
        addNonEspMarker: Boolean,
        keys: IkeCrypto.IkeSaKeys,
        spiI: ByteArray,
        spiR: ByteArray,
        exchangeType: Int,
        messageId: Int,
        innerPayloads: List<Payload>,
        isCancelled: () -> Boolean,
        log: (String) -> Unit
    ): List<Payload>? {
        val (firstInnerType, innerBytes) = encodePayloadChain(innerPayloads)
        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys = keys,
            spiI = spiI,
            spiR = spiR,
            exchangeType = exchangeType,
            flags = FLAG_INITIATOR,
            messageId = messageId,
            firstInnerPayloadType = firstInnerType,
            innerPlaintext = innerBytes
        )

        val wireBytes = wrapUdpWire(packet, addNonEspMarker)
        val fragMap = mutableMapOf<Int, ByteArray>()
        var totalFrags = -1
        var firstInnerFromFrag1 = PL_NONE

        for (retry in 1..2) {
            if (isCancelled()) return null
            socket.send(DatagramPacket(wireBytes, wireBytes.size, remoteAddr, port))
            val deadline = System.currentTimeMillis() + 7000
            while (System.currentTimeMillis() < deadline) {
                if (isCancelled()) return null
                val buf = ByteArray(8192)
                val dp = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(dp)
                } catch (_: SocketTimeoutException) {
                    break
                }
                val unwrapped = unwrapUdpWire(buf.copyOfRange(0, dp.length), addNonEspMarker)
                if (unwrapped.size < 28) continue
                val ikeLen = readInt32(unwrapped, 24)
                val raw = if (ikeLen in 28..unwrapped.size) unwrapped.copyOfRange(0, ikeLen) else unwrapped
                val respMsgId = readInt32(raw, 20)
                if (respMsgId != messageId) continue

                val nextPl = raw[16].toInt() and 0xFF
                if (nextPl == PL_SK) {
                    val innerFirst = raw[28].toInt() and 0xFF
                    val plain = IkeCrypto.decryptSkOrSkfPayload(keys, raw, 32)
                    return parsePayloads(innerFirst, plain, 0, plain.size)
                } else if (nextPl == PL_SKF) {
                    if (raw.size < 36) continue
                    val innerFirst = raw[28].toInt() and 0xFF
                    val fragNum = readUInt16(raw, 32)
                    val total = readUInt16(raw, 34)
                    val plainFrag = IkeCrypto.decryptSkOrSkfPayload(keys, raw, 36)
                    fragMap[fragNum] = plainFrag
                    totalFrags = total
                    if (fragNum == 1) firstInnerFromFrag1 = innerFirst
                    if (totalFrags > 0 && fragMap.size == totalFrags) {
                        val combined = ByteArrayOutputStream()
                        for (i in 1..totalFrags) combined.write(fragMap[i] ?: ByteArray(0))
                        val fullPlain = combined.toByteArray()
                        log("    Reassembled IKEv2 SKF ($totalFrags frags, ${fullPlain.size}B)")
                        return parsePayloads(firstInnerFromFrag1, fullPlain, 0, fullPlain.size)
                    }
                } else {
                    return parsePayloads(nextPl, raw, 28, raw.size)
                }
            }
            if (retry == 1) log("    Retrying IKE msgId=$messageId...")
        }
        return null
    }

    private fun sendAndReceive(
        socket: DatagramSocket,
        remoteAddr: InetAddress,
        port: Int,
        addNonEspMarker: Boolean,
        ikePacket: ByteArray,
        isCancelled: () -> Boolean,
        log: (String) -> Unit
    ): ByteArray? {
        val wire = wrapUdpWire(ikePacket, addNonEspMarker)
        for (retry in 1..2) {
            if (isCancelled()) return null
            socket.send(DatagramPacket(wire, wire.size, remoteAddr, port))
            val buf = ByteArray(8192)
            val dp = DatagramPacket(buf, buf.size)
            try {
                socket.receive(dp)
                return unwrapUdpWire(buf.copyOfRange(0, dp.length), addNonEspMarker)
            } catch (_: SocketTimeoutException) {
                if (retry == 1) log("    UDP :$port timeout, retrying...")
            }
        }
        return null
    }

    private fun wrapUdpWire(ikePacket: ByteArray, addNonEspMarker: Boolean): ByteArray {
        if (!addNonEspMarker) return ikePacket
        return ByteArray(4 + ikePacket.size).also { System.arraycopy(ikePacket, 0, it, 4, ikePacket.size) }
    }

    private fun unwrapUdpWire(raw: ByteArray, stripNonEspMarker: Boolean): ByteArray {
        if (!stripNonEspMarker) return raw
        if (raw.size >= 4 && raw[0].toInt() == 0 && raw[1].toInt() == 0 && raw[2].toInt() == 0 && raw[3].toInt() == 0) {
            return raw.copyOfRange(4, raw.size)
        }
        return raw
    }

    private fun resolveLocalAddressFor(remote: InetAddress, boundNetwork: Network?): InetAddress {
        val probe = DatagramSocket()
        return try {
            if (boundNetwork != null) {
                try { boundNetwork.bindSocket(probe) } catch (_: Throwable) {}
            }
            probe.connect(remote, 500)
            probe.localAddress ?: InetAddress.getByName("0.0.0.0")
        } finally {
            probe.close()
        }
    }

    private fun computeNatHash(spiI: ByteArray, spiR: ByteArray, addr: InetAddress, port: Int): ByteArray {
        val portBytes = byteArrayOf(((port ushr 8) and 0xFF).toByte(), (port and 0xFF).toByte())
        return IkeCrypto.sha1(spiI, spiR, addr.address, portBytes)
    }

    private fun encodeUnencryptedIkeMessage(
        spiI: ByteArray,
        spiR: ByteArray,
        exchangeType: Int,
        flags: Int,
        messageId: Int,
        payloads: List<Payload>
    ): ByteArray {
        val (firstType, body) = encodePayloadChain(payloads)
        val totalLen = 28 + body.size
        val packet = ByteArray(totalLen)
        IkeCrypto.writeIkeHeader(packet, spiI, spiR, firstType, exchangeType, flags, messageId, totalLen)
        System.arraycopy(body, 0, packet, 28, body.size)
        return packet
    }

    private fun encodePayloadChain(payloads: List<Payload>): Pair<Int, ByteArray> {
        if (payloads.isEmpty()) return PL_NONE to ByteArray(0)
        val out = ByteArrayOutputStream()
        for (i in payloads.indices) {
            val pl = payloads[i]
            val nextType = if (i + 1 < payloads.size) payloads[i + 1].type else PL_NONE
            val totalLen = 4 + pl.body.size
            out.write(nextType)
            out.write(0)
            out.write((totalLen ushr 8) and 0xFF)
            out.write(totalLen and 0xFF)
            out.write(pl.body)
        }
        return payloads[0].type to out.toByteArray()
    }

    private fun parsePayloads(firstType: Int, data: ByteArray, startOffset: Int, endOffset: Int): List<Payload> {
        val list = mutableListOf<Payload>()
        var curType = firstType
        var pos = startOffset
        while (curType != PL_NONE && pos + 4 <= endOffset) {
            val nextType = data[pos].toInt() and 0xFF
            val len = readUInt16(data, pos + 2)
            if (len < 4 || pos + len > endOffset) break
            list.add(Payload(curType, data.copyOfRange(pos + 4, pos + len)))
            pos += len
            curType = nextType
        }
        return list
    }

    private fun buildIkeSaProposals(): ByteArray {
        val prop1Transforms = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 128),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_256),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA1),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_384),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_512),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_384_192),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_512_256),
            buildTransform(4, IkeCrypto.DH_GROUP_14),
            buildTransform(4, IkeCrypto.DH_GROUP_19),
            buildTransform(4, IkeCrypto.DH_GROUP_2),
            buildTransform(4, IkeCrypto.DH_GROUP_15),
            buildTransform(4, IkeCrypto.DH_GROUP_16),
            buildTransform(4, IkeCrypto.DH_GROUP_20)
        )
        val prop2Transforms = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 128),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_256),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_384),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA1),
            buildTransform(4, IkeCrypto.DH_GROUP_14),
            buildTransform(4, IkeCrypto.DH_GROUP_19),
            buildTransform(4, IkeCrypto.DH_GROUP_15),
            buildTransform(4, IkeCrypto.DH_GROUP_20)
        )
        val out = ByteArrayOutputStream()
        out.write(buildProposal(false, 1, 1, ByteArray(0), prop1Transforms))
        out.write(buildProposal(true, 2, 1, ByteArray(0), prop2Transforms))
        return out.toByteArray()
    }

    private fun buildChildSaProposals(spi: ByteArray): ByteArray {
        val prop1 = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96),
            buildTransform(5, 0)
        )
        val prop2 = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 128),
            buildTransform(5, 0)
        )
        val out = ByteArrayOutputStream()
        out.write(buildProposal(false, 1, 3, spi, prop1))
        out.write(buildProposal(true, 2, 3, spi, prop2))
        return out.toByteArray()
    }

    private fun buildProposal(isLast: Boolean, proposalNum: Int, protocolId: Int, spi: ByteArray, transforms: List<ByteArray>): ByteArray {
        val tfBytes = ByteArrayOutputStream()
        for (i in transforms.indices) {
            val t = transforms[i].copyOf()
            t[0] = if (i + 1 < transforms.size) 3 else 0
            tfBytes.write(t)
        }
        val tfAll = tfBytes.toByteArray()
        val totalLen = 8 + spi.size + tfAll.size
        val out = ByteArrayOutputStream()
        out.write(if (isLast) 0 else 2)
        out.write(0)
        out.write((totalLen ushr 8) and 0xFF)
        out.write(totalLen and 0xFF)
        out.write(proposalNum)
        out.write(protocolId)
        out.write(spi.size)
        out.write(transforms.size)
        out.write(spi)
        out.write(tfAll)
        return out.toByteArray()
    }

    private fun buildTransform(type: Int, id: Int, keyLenBits: Int? = null): ByteArray {
        val len = if (keyLenBits != null) 12 else 8
        val out = ByteArray(len)
        out[0] = 3
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = type.toByte()
        out[6] = ((id ushr 8) and 0xFF).toByte()
        out[7] = (id and 0xFF).toByte()
        if (keyLenBits != null) {
            out[8] = 0x80.toByte()
            out[9] = 14
            out[10] = ((keyLenBits ushr 8) and 0xFF).toByte()
            out[11] = (keyLenBits and 0xFF).toByte()
        }
        return out
    }

    private fun parseChosenIkeProposal(saBody: ByteArray): IkeCrypto.NegotiatedIkeSuite {
        val spiSize = saBody[6].toInt() and 0xFF
        val numTransforms = saBody[7].toInt() and 0xFF
        var pos = 8 + spiSize
        var encrId = IkeCrypto.ENCR_AES_CBC
        var encrBits = 128
        var prfId = IkeCrypto.PRF_HMAC_SHA2_256
        var integId = 0
        var dhGroup = IkeCrypto.DH_GROUP_14
        for (i in 0 until numTransforms) {
            if (pos + 8 > saBody.size) break
            val tLen = readUInt16(saBody, pos + 2)
            val tType = saBody[pos + 4].toInt() and 0xFF
            val tId = readUInt16(saBody, pos + 6)
            when (tType) {
                1 -> {
                    encrId = tId
                    if (tLen >= 12 && (saBody[pos + 8].toInt() and 0x80) != 0 && (saBody[pos + 9].toInt() and 0xFF) == 14) {
                        encrBits = readUInt16(saBody, pos + 10)
                    }
                }
                2 -> prfId = tId
                3 -> integId = tId
                4 -> dhGroup = tId
            }
            pos += tLen
        }
        return IkeCrypto.NegotiatedIkeSuite(encrId, encrBits, prfId, integId, dhGroup)
    }

    private fun buildKeBody(dhGroup: Int, pubBytes: ByteArray): ByteArray {
        val out = ByteArray(4 + pubBytes.size)
        out[0] = ((dhGroup ushr 8) and 0xFF).toByte()
        out[1] = (dhGroup and 0xFF).toByte()
        System.arraycopy(pubBytes, 0, out, 4, pubBytes.size)
        return out
    }

    private fun buildIdBody(idType: Int, value: ByteArray): ByteArray {
        val out = ByteArray(4 + value.size)
        out[0] = idType.toByte()
        System.arraycopy(value, 0, out, 4, value.size)
        return out
    }

    private fun decodeIdBody(body: ByteArray): String {
        if (body.size <= 4) return "(empty)"
        val idType = body[0].toInt() and 0xFF
        val data = body.copyOfRange(4, body.size)
        return when (idType) {
            1 -> try { InetAddress.getByAddress(data).hostAddress ?: HexUtils.bytesToHex(data) } catch (_: Throwable) { HexUtils.bytesToHex(data) }
            2, 3 -> "type=$idType (${String(data, Charsets.UTF_8)})"
            else -> "type=$idType (${HexUtils.bytesToHex(data)})"
        }
    }

    private fun buildNotifyBody(protocolId: Int, spi: ByteArray, notifyType: Int, data: ByteArray): ByteArray {
        val out = ByteArray(4 + spi.size + data.size)
        out[0] = protocolId.toByte()
        out[1] = spi.size.toByte()
        out[2] = ((notifyType ushr 8) and 0xFF).toByte()
        out[3] = (notifyType and 0xFF).toByte()
        System.arraycopy(spi, 0, out, 4, spi.size)
        System.arraycopy(data, 0, out, 4 + spi.size, data.size)
        return out
    }

    private fun parseNotify(body: ByteArray): NotifyInfo {
        if (body.size < 4) return NotifyInfo(0, 0, ByteArray(0))
        val proto = body[0].toInt() and 0xFF
        val spiSize = body[1].toInt() and 0xFF
        val type = readUInt16(body, 2)
        val dataStart = minOf(4 + spiSize, body.size)
        return NotifyInfo(proto, type, body.copyOfRange(dataStart, body.size))
    }

    private fun buildCpRequestBody(): ByteArray {
        val attrs = listOf(
            CFG_INTERNAL_IP4_ADDRESS, CFG_INTERNAL_IP4_DNS,
            CFG_INTERNAL_IP6_ADDRESS, CFG_INTERNAL_IP6_DNS,
            CFG_P_CSCF_IP4_ADDRESS, CFG_P_CSCF_IP6_ADDRESS
        )
        val out = ByteArrayOutputStream()
        out.write(1); out.write(0); out.write(0); out.write(0)
        for (a in attrs) {
            out.write((a ushr 8) and 0xFF); out.write(a and 0xFF)
            out.write(0); out.write(0)
        }
        return out.toByteArray()
    }

    private fun buildAllTrafficSelectors(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(2); out.write(0); out.write(0); out.write(0)
        out.write(byteArrayOf(7, 0, 0, 16, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        out.write(byteArrayOf(8, 0, 0, 40, 0, 0, 0xFF.toByte(), 0xFF.toByte()))
        out.write(ByteArray(16))
        out.write(ByteArray(16) { 0xFF.toByte() })
        return out.toByteArray()
    }

    private fun parseChosenChildProposal(saBody: ByteArray): Pair<IkeCrypto.NegotiatedChildSuite, ByteArray> {
        val spiSize = saBody[6].toInt() and 0xFF
        val numTransforms = saBody[7].toInt() and 0xFF
        val spiR = if (spiSize > 0 && 8 + spiSize <= saBody.size) saBody.copyOfRange(8, 8 + spiSize) else ByteArray(4)
        var pos = 8 + spiSize
        var encrId = IkeCrypto.ENCR_AES_CBC
        var encrBits = 128
        var integId = 0
        for (i in 0 until numTransforms) {
            if (pos + 8 > saBody.size) break
            val tLen = readUInt16(saBody, pos + 2)
            val tType = saBody[pos + 4].toInt() and 0xFF
            val tId = readUInt16(saBody, pos + 6)
            when (tType) {
                1 -> {
                    encrId = tId
                    if (tLen >= 12 && (saBody[pos + 8].toInt() and 0x80) != 0 && (saBody[pos + 9].toInt() and 0xFF) == 14) {
                        encrBits = readUInt16(saBody, pos + 10)
                    }
                }
                3 -> integId = tId
            }
            pos += tLen
        }
        return IkeCrypto.NegotiatedChildSuite(encrId, encrBits, integId) to spiR
    }

    private fun parseFinalSuccess(
        cpBody: ByteArray?,
        sar2Body: ByteArray?,
        ikeKeys: IkeCrypto.IkeSaKeys,
        childSpiI: ByteArray,
        log: (String) -> Unit
    ): EpdgResult {
        val ipv4s = mutableListOf<String>()
        val ipv6s = mutableListOf<String>()
        val pcscf4s = mutableListOf<String>()
        val pcscf6s = mutableListOf<String>()
        val dns = mutableListOf<String>()
        val extras = mutableListOf<String>()

        if (cpBody != null && cpBody.size >= 4) {
            var pos = 4
            while (pos + 4 <= cpBody.size) {
                val attrType = readUInt16(cpBody, pos) and 0x7FFF
                val attrLen = readUInt16(cpBody, pos + 2)
                if (pos + 4 + attrLen > cpBody.size) break
                val v = cpBody.copyOfRange(pos + 4, pos + 4 + attrLen)
                pos += 4 + attrLen
                when (attrType) {
                    CFG_INTERNAL_IP4_ADDRESS -> if (v.size == 4) ipv4s.add(InetAddress.getByAddress(v).hostAddress ?: "")
                    CFG_INTERNAL_IP4_NETMASK -> if (v.size == 4) extras.add("NETMASK4=${InetAddress.getByAddress(v).hostAddress}")
                    CFG_INTERNAL_IP4_DNS -> if (v.size == 4) dns.add(InetAddress.getByAddress(v).hostAddress ?: "")
                    CFG_INTERNAL_IP6_ADDRESS -> if (v.size >= 16) {
                        val ip = InetAddress.getByAddress(v.copyOfRange(0, 16)).hostAddress ?: ""
                        val prefix = if (v.size >= 17) "/${v[16].toInt() and 0xFF}" else ""
                        ipv6s.add("$ip$prefix")
                    }
                    CFG_INTERNAL_IP6_DNS -> if (v.size == 16) dns.add(InetAddress.getByAddress(v).hostAddress ?: "")
                    CFG_P_CSCF_IP4_ADDRESS -> if (v.size == 4) pcscf4s.add(InetAddress.getByAddress(v).hostAddress ?: "")
                    CFG_P_CSCF_IP6_ADDRESS -> if (v.size == 16) pcscf6s.add(InetAddress.getByAddress(v).hostAddress ?: "")
                }
            }
        }

        var childSpiR = ""
        var childSuiteStr = ""
        if (sar2Body != null && sar2Body.size >= 8) {
            val (cSuite, spiRBytes) = parseChosenChildProposal(sar2Body)
            childSpiR = HexUtils.bytesToHex(spiRBytes)
            childSuiteStr = cSuite.toString()
            if (!cSuite.isAead && cSuite.integId == 0) {
                log("INFO: Peer Child SA omitted INTEG transform (raw SAr2=${HexUtils.bytesToHex(sar2Body)})")
            }
        }

        log("ePDG IPv4=$ipv4s IPv6=$ipv6s P-CSCFv4=$pcscf4s P-CSCFv6=$pcscf6s Child=$childSuiteStr")
        return EpdgResult(
            success = true,
            internalIpv4 = ipv4s,
            internalIpv6 = ipv6s,
            pcscfIpv4 = pcscf4s,
            pcscfIpv6 = pcscf6s,
            dnsServers = dns,
            extraAttrs = extras,
            negotiatedIkeSuite = ikeKeys.suite.toString(),
            negotiatedChildSuite = childSuiteStr,
            childSpiI = HexUtils.bytesToHex(childSpiI),
            childSpiR = childSpiR
        )
    }

    private fun summarizeCertPayload(body: ByteArray): String {
        if (body.size < 2) return "(empty)"
        if ((body[0].toInt() and 0xFF) != 4) return "encoding=${body[0].toInt() and 0xFF}"
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(ByteArrayInputStream(body, 1, body.size - 1)) as X509Certificate
            "X.509 [${cert.subjectX500Principal.name}]"
        } catch (e: Throwable) {
            "X.509 parse error: ${e.message}"
        }
    }

    private fun payloadName(t: Int): String = when (t) {
        PL_SA -> "SA"; PL_KE -> "KE"; PL_IDI -> "IDi"; PL_IDR -> "IDr"; PL_CERT -> "CERT"
        PL_AUTH -> "AUTH"; PL_NONCE -> "Nonce"; PL_NOTIFY -> "N"; PL_DELETE -> "D"
        PL_TSI -> "TSi"; PL_TSR -> "TSr"; PL_SK -> "SK"; PL_CP -> "CP"; PL_EAP -> "EAP"; PL_SKF -> "SKF"
        else -> "PL($t)"
    }

    private fun notifyName(t: Int): String = when (t) {
        N_NO_PROPOSAL_CHOSEN -> "NO_PROPOSAL_CHOSEN"; N_INVALID_KE_PAYLOAD -> "INVALID_KE_PAYLOAD"
        N_AUTHENTICATION_FAILED -> "AUTHENTICATION_FAILED"; N_INTERNAL_ADDRESS_FAILURE -> "INTERNAL_ADDRESS_FAILURE"
        N_FAILED_CP_REQUIRED -> "FAILED_CP_REQUIRED"; N_TS_UNACCEPTABLE -> "TS_UNACCEPTABLE"
        N_INITIAL_CONTACT -> "INITIAL_CONTACT"; N_NAT_DETECTION_SOURCE_IP -> "NAT_DETECTION_SOURCE_IP"
        N_NAT_DETECTION_DESTINATION_IP -> "NAT_DETECTION_DESTINATION_IP"; N_COOKIE -> "COOKIE"
        16394 -> "ESP_TFC_PADDING_NOT_SUPPORTED"; 16395 -> "NON_FIRST_FRAGMENTS_ALSO"
        N_MOBIKE_SUPPORTED -> "MOBIKE_SUPPORTED"; N_EAP_ONLY_AUTHENTICATION -> "EAP_ONLY_AUTHENTICATION"
        N_IKEV2_FRAGMENTATION_SUPPORTED -> "IKEV2_FRAGMENTATION_SUPPORTED"
        N_SIGNATURE_HASH_ALGORITHMS -> "SIGNATURE_HASH_ALGORITHMS"
        10500 -> "3GPP_PDN_CONNECTION_REJECTION"; 11000 -> "3GPP_NO_SUBSCRIPTION"; 11001 -> "3GPP_NETWORK_FAILURE"
        else -> "NOTIFY_$t"
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readInt32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}
