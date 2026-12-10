package io.github.anyims.sim

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.IccOpenLogicalChannelResponse
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.util.Base64
import io.github.anyims.util.HexUtils

/**
 * Privileged TelephonyManager-based USIM / ISIM client.
 *
 * Works on ANY physical carrier SIM card or eUICC WITHOUT OMAPI ARA-M rules because
 * AnyIMS runs as a systemless priv-app holding MODIFY_PHONE_STATE + READ_PRIVILEGED_PHONE_STATE.
 *
 * Important resource discipline:
 * - Logical channels are ALWAYS opened per-operation and immediately closed in `finally`
 *   so we never exhaust the SIM card's 3-4 logical channel slots shared with the modem / LPA.
 * - Falls back automatically to TelephonyManager.getIccAuthentication() if logical channels
 *   are temporarily unavailable or blocked by a vendor RIL quirk.
 */
class PrivilegedUsimClient(
    private val context: Context,
    private val slotId: Int,
    private val subId: Int
) : SimAkaClient {

    companion object {
        private const val AID_USIM_PREFIX = "A0000000871002"
        private const val AID_ISIM_PREFIX = "A0000000871004"
    }

    private fun telephony(): TelephonyManager? {
        val base = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        return if (subId >= 0) base.createForSubscriptionId(subId) else base
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    @Synchronized
    override fun readProfileInfo(log: (String) -> Unit): SimProfileInfo? {
        val tm = telephony() ?: run {
            log("ERROR: TelephonyManager unavailable for slot=$slotId subId=$subId")
            return null
        }

        // 1. Read IMSI directly via privileged TelephonyManager (and verify/read EF_AD, EF_SMSP, EF_MSISDN via USIM channel)
        var imsi: String? = try {
            tm.subscriberId?.takeIf { it.length >= 6 }
        } catch (t: Throwable) {
            log("WARN: getSubscriberId() threw ${t.javaClass.simpleName}: ${t.message}")
            null
        }

        var efAdRaw: ByteArray? = null
        var smsc: String? = null
        var msisdn: String? = null

        withLogicalChannel(tm, AID_USIM_PREFIX) { ch ->
            if (imsi.isNullOrBlank()) {
                val imsiRaw = selectAndReadBinary(tm, ch, "6F07", 9)
                if (imsiRaw != null) {
                    imsi = SimEfParser.decodeImsi(imsiRaw).takeIf { it.length >= 6 }
                }
            }
            efAdRaw = selectAndReadBinary(tm, ch, "6FAD", 4)
            smsc = SimEfParser.decodeSmscFromEfSmsp(selectAndReadRecord(tm, ch, "6F42", 1))
            msisdn = SimEfParser.decodeMsisdnFromEfMsisdn(selectAndReadRecord(tm, ch, "6F40", 1))
        }

        // Fallback: query privileged SmsManager.getSmscAddress() if EF_SMSP channel didn't provide it
        if (smsc.isNullOrBlank()) {
            smsc = try {
                val baseSms = context.getSystemService(SmsManager::class.java)
                val subSms = if (subId >= 0) baseSms?.createForSubscriptionId(subId) else baseSms
                subSms?.smscAddress?.trim()?.trim('"')?.substringBefore(",")?.trim()?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }

        val resolvedImsi = imsi ?: run {
            log("ERROR: Unable to read IMSI from slot=$slotId subId=$subId")
            return null
        }

        val mcc = resolvedImsi.substring(0, 3)
        // Prefer simOperator length if EF_AD unavailable, else EF_AD
        val mncLenFromOp = try {
            val op = tm.simOperator.orEmpty()
            if (op.startsWith(mcc) && op.length in 5..6) op.length - 3 else 0
        } catch (_: Throwable) {
            0
        }
        val mncLen = if (efAdRaw != null && efAdRaw!!.size >= 4 && ((efAdRaw!![3].toInt() and 0x0F) in 2..3)) {
            efAdRaw!![3].toInt() and 0x0F
        } else if (mncLenFromOp in 2..3) {
            mncLenFromOp
        } else {
            SimEfParser.inferMncLength(mcc, efAdRaw)
        }
        val mnc = resolvedImsi.substring(3, 3 + mncLen)

        // 2. Probe optional ISIM application (EF_IMPI 6F02, EF_DOMAIN 6F03, EF_IMPU 6F04)
        var hasIsim = false
        var isimImpi: String? = null
        var isimDomain: String? = null
        var isimImpu: String? = null

        withLogicalChannel(tm, AID_ISIM_PREFIX) { ch ->
            hasIsim = true
            isimImpi = SimEfParser.decodeIsimTlvString(selectAndReadBinary(tm, ch, "6F02", 128))
            isimDomain = SimEfParser.decodeIsimTlvString(selectAndReadBinary(tm, ch, "6F03", 128))
            isimImpu = SimEfParser.decodeIsimTlvString(selectAndReadRecord(tm, ch, "6F04", 1))
        }

        log(
            "SIM[s$slotId/sub$subId]: IMSI=${HexUtils.maskImsi(resolvedImsi)} MCC=$mcc MNC=$mnc " +
                "hasIsim=$hasIsim domain=${isimDomain ?: "(derived)"} smsc=${smsc ?: "(none)"}"
        )

        return SimProfileInfo(
            slotId = slotId,
            subId = subId,
            imsi = resolvedImsi,
            mcc = mcc,
            mnc = mnc,
            mncLength = mncLen,
            hasIsim = hasIsim,
            isimImpi = isimImpi,
            isimDomain = isimDomain,
            isimImpu = isimImpu,
            smscNumber = smsc,
            msisdn = msisdn
        )
    }

    @Synchronized
    override fun authenticateEpdgAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val tm = telephony() ?: return AkaAuthResult.Error("N/A", "", "TelephonyManager unavailable")
        return executeAuthenticateWithFallback(tm, AID_USIM_PREFIX, TelephonyManager.APPTYPE_USIM, "USIM", rand, autn, log)
    }

    @Synchronized
    override fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val tm = telephony() ?: return AkaAuthResult.Error("N/A", "", "TelephonyManager unavailable")
        // Try ISIM first if available; automatically fall back to USIM if ISIM absent or rejected
        val isimRes = executeAuthenticateWithFallback(tm, AID_ISIM_PREFIX, TelephonyManager.APPTYPE_ISIM, "ISIM", rand, autn, log)
        if (isimRes !is AkaAuthResult.Error) return isimRes
        log("ISIM AKA unavailable (${isimRes.sw}), falling back to USIM AKA...")
        return executeAuthenticateWithFallback(tm, AID_USIM_PREFIX, TelephonyManager.APPTYPE_USIM, "USIM", rand, autn, log)
    }

    @SuppressLint("MissingPermission")
    private fun executeAuthenticateWithFallback(
        tm: TelephonyManager,
        aidHex: String,
        appType: Int,
        label: String,
        rand: ByteArray,
        autn: ByteArray,
        log: (String) -> Unit
    ): AkaAuthResult {
        if (rand.size != 16 || autn.size != 16) {
            return AkaAuthResult.Error("N/A", "", "Invalid RAND/AUTN length: ${rand.size}/${autn.size}")
        }
        val challengeData = SimEfParser.buildAkaChallengeData(rand, autn)
        val challengeHex = HexUtils.bytesToHex(challengeData)

        // Path 1: Privileged TelephonyManager.getIccAuthentication (zero logical channel contention!)
        try {
            val b64In = Base64.encodeToString(challengeData, Base64.NO_WRAP)
            val b64Out = tm.getIccAuthentication(appType, TelephonyManager.AUTHTYPE_EAP_AKA, b64In)
            if (!b64Out.isNullOrBlank()) {
                val raw = Base64.decode(b64Out, Base64.DEFAULT)
                val parsed = SimEfParser.parseAkaResponseData(raw, "$label/IccAuth")
                if (parsed !is AkaAuthResult.Error) {
                    log("$label AKA via getIccAuthentication() -> ${parsed.javaClass.simpleName}")
                    return parsed
                }
            }
        } catch (t: Throwable) {
            log("$label getIccAuthentication() unavailable (${t.javaClass.simpleName}), trying logical channel...")
        }

        // Path 2: Privileged Logical Channel APDU (00 88 00 81 22 ...) with immediate channel close
        var apduResult: AkaAuthResult? = null
        val opened = withLogicalChannel(tm, aidHex) { ch ->
            val resp = transmitAutoGetResponse(tm, ch, 0x00, 0x88, 0x00, 0x81, 0x22, challengeHex)
            if (resp == null || resp.size < 2) {
                apduResult = AkaAuthResult.Error("N/A", "", "$label AUTHENTICATE returned null/empty")
            } else {
                val sw = HexUtils.getStatusWord(resp)
                if (sw != "9000" || resp.size < 4) {
                    apduResult = AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "$label AUTHENTICATE SW=$sw")
                } else {
                    val data = resp.copyOfRange(0, resp.size - 2)
                    val parsed = SimEfParser.parseAkaResponseData(data, "$label/APDU", sw)
                    if (parsed is AkaAuthResult.Success) {
                        log("$label AKA via APDU -> Success (RES=${parsed.res.size}B, CK=${parsed.ck.size}B, IK=${parsed.ik.size}B)")
                    } else if (parsed is AkaAuthResult.SyncFailure) {
                        log("$label AKA via APDU -> SyncFailure (AUTS=${parsed.auts.size}B)")
                    }
                    apduResult = parsed
                }
            }
        }
        if (!opened) {
            return AkaAuthResult.Error("NO_CH", "", "$label logical channel could not be opened")
        }
        return apduResult ?: AkaAuthResult.Error("N/A", "", "$label AUTHENTICATE produced no result")
    }

    @SuppressLint("MissingPermission")
    private fun withLogicalChannel(
        tm: TelephonyManager,
        aidHex: String,
        block: (channel: Int) -> Unit
    ): Boolean {
        var chId = -1
        return try {
            val openResp = tm.iccOpenLogicalChannel(aidHex, 0x04)
                .takeIf { it.status == IccOpenLogicalChannelResponse.STATUS_NO_ERROR }
                ?: tm.iccOpenLogicalChannel(aidHex, 0x00)
            if (openResp.status != IccOpenLogicalChannelResponse.STATUS_NO_ERROR) {
                return false
            }
            chId = openResp.channel
            block(chId)
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (chId >= 0) {
                try {
                    tm.iccCloseLogicalChannel(chId)
                } catch (_: Throwable) {
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun transmitAutoGetResponse(
        tm: TelephonyManager,
        ch: Int,
        cla: Int,
        ins: Int,
        p1: Int,
        p2: Int,
        p3: Int,
        dataHex: String
    ): ByteArray? {
        val hexResp = tm.iccTransmitApduLogicalChannel(ch, cla, ins, p1, p2, p3, dataHex) ?: return null
        if (hexResp.length < 4 || hexResp.length % 2 != 0) return null
        var resp = HexUtils.hexToBytes(hexResp)
        if (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte()) {
            val le = resp[resp.size - 1].toInt() and 0xFF
            val grHex = tm.iccTransmitApduLogicalChannel(ch, 0x00, 0xC0, 0x00, 0x00, le, "") ?: return resp
            if (grHex.length >= 4 && grHex.length % 2 == 0) {
                resp = HexUtils.hexToBytes(grHex)
            }
        }
        return resp
    }

    private fun selectFile(tm: TelephonyManager, ch: Int, fidHex: String): Boolean {
        val attempts = listOf(
            Triple(0x00, 0x04, 0x02),
            Triple(0x00, 0x0C, 0x02),
            Triple(0x08, 0x04, 0x02)
        )
        for ((p1, p2, p3) in attempts) {
            val r = transmitAutoGetResponse(tm, ch, 0x00, 0xA4, p1, p2, p3, fidHex) ?: continue
            if (HexUtils.getStatusWord(r) == "9000") return true
        }
        return false
    }

    private fun selectAndReadBinary(tm: TelephonyManager, ch: Int, fidHex: String, expectedLen: Int): ByteArray? {
        if (!selectFile(tm, ch, fidHex)) return null
        var resp = transmitAutoGetResponse(tm, ch, 0x00, 0xB0, 0x00, 0x00, expectedLen, "") ?: return null
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1].toInt() and 0xFF
            resp = transmitAutoGetResponse(tm, ch, 0x00, 0xB0, 0x00, 0x00, le, "") ?: return null
            sw = HexUtils.getStatusWord(resp)
        }
        if (sw != "9000" || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun selectAndReadRecord(tm: TelephonyManager, ch: Int, fidHex: String, recordNum: Int): ByteArray? {
        if (!selectFile(tm, ch, fidHex)) return null
        var resp = transmitAutoGetResponse(tm, ch, 0x00, 0xB2, recordNum, 0x04, 0x00, "") ?: return null
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1].toInt() and 0xFF
            resp = transmitAutoGetResponse(tm, ch, 0x00, 0xB2, recordNum, 0x04, le, "") ?: return null
            sw = HexUtils.getStatusWord(resp)
        }
        if (sw != "9000" || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }
}
