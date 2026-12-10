package io.github.anyims.sim

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import io.github.anyims.util.AnyImsLog

/**
 * PoC 1 Privileged SIM Access Probe.
 * Verifies whether a priv-app holding MODIFY_PHONE_STATE + READ_PRIVILEGED_PHONE_STATE
 * can read IMSI/SMSC/ISIM and execute USIM/ISIM AKA authentication WITHOUT OMAPI ARA-M rules
 * (i.e. working on ordinary physical carrier SIMs as well as eUICCs).
 */
class PrivilegedSimProbe(private val context: Context) {

    companion object {
        private const val TAG = "SimProbe"
        private const val AID_USIM_PREFIX = "A0000000871002"
        private const val AID_ISIM_PREFIX = "A0000000871004"

        // Harmless synthetic 3G/AKA challenge (16B RAND + 16B AUTN): verifies card reaches AKA engine
        // without altering card state or locking SIM (expected real card response: MAC failure 9862 or null).
        private fun buildFakeAkaChallengeDataHex(): String {
            val sb = StringBuilder()
            sb.append("10")
            repeat(16) { sb.append("11") }
            sb.append("10")
            repeat(16) { sb.append("22") }
            return sb.toString()
        }

        private fun buildFakeAkaChallengeBase64(): String {
            val payload = ByteArray(34)
            payload[0] = 0x10
            for (i in 1..16) payload[i] = 0x11
            payload[17] = 0x10
            for (i in 18..33) payload[i] = 0x22
            return Base64.encodeToString(payload, Base64.NO_WRAP)
        }
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    fun runProbe(): String {
        val report = StringBuilder()
        fun log(line: String) {
            report.appendLine(line)
            AnyImsLog.i(TAG, line)
        }

        log("========================================")
        log("AnyIMS PoC 1: Privileged SIM Access Probe")
        log("========================================")

        val defaultTm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        if (defaultTm == null || subMgr == null) {
            log("ERROR: TelephonyManager or SubscriptionManager unavailable")
            return report.toString()
        }

        val subs = try {
            subMgr.activeSubscriptionInfoList.orEmpty()
        } catch (t: Throwable) {
            log("ERROR listing subscriptions: ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }

        log("Active subscriptions: ${subs.size}")
        val fakeChallengeB64 = buildFakeAkaChallengeBase64()
        val fakeChallengeHex = buildFakeAkaChallengeDataHex()

        for (sub in subs) {
            val slot = sub.simSlotIndex
            val subId = sub.subscriptionId
            val tm = defaultTm.createForSubscriptionId(subId)
            log("\n--- Slot $slot (subId=$subId, carrier=${sub.carrierName}, mccMnc=${tm.simOperator}) ---")

            // 1. Direct IMSI read
            try {
                val imsi = tm.subscriberId
                val masked = if (!imsi.isNullOrEmpty() && imsi.length >= 9) {
                    "${imsi.take(6)}******${imsi.takeLast(3)} (len=${imsi.length})"
                } else {
                    imsi ?: "null"
                }
                log("  [1] getSubscriberId(): PASS -> $masked")
            } catch (t: Throwable) {
                log("  [1] getSubscriberId(): FAIL -> ${t.javaClass.simpleName}: ${t.message}")
            }

            // 2. TelephonyManager.getIccAuthentication (USIM & ISIM)
            for ((label, appType) in listOf(
                "USIM" to TelephonyManager.APPTYPE_USIM,
                "ISIM" to TelephonyManager.APPTYPE_ISIM
            )) {
                try {
                    val resp = tm.getIccAuthentication(
                        appType,
                        TelephonyManager.AUTHTYPE_EAP_AKA,
                        fakeChallengeB64
                    )
                    log("  [2] getIccAuthentication($label, EAP_AKA): PERMISSION_PASS -> resp=${resp ?: "null (expected MAC fail on fake challenge)"}")
                } catch (t: Throwable) {
                    log("  [2] getIccAuthentication($label, EAP_AKA): FAIL -> ${t.javaClass.simpleName}: ${t.message}")
                }
            }

            // 3. Privileged Logical Channel APDU (USIM) - open, read EF_IMSI & EF_AD, test AUTHENTICATE, close immediately
            probeLogicalChannel(tm, "USIM", AID_USIM_PREFIX, fakeChallengeHex, ::log)

            // 4. Privileged Logical Channel APDU (ISIM)
            probeLogicalChannel(tm, "ISIM", AID_ISIM_PREFIX, fakeChallengeHex, ::log)
        }

        log("========================================")
        return report.toString()
    }

    private fun probeLogicalChannel(
        tm: TelephonyManager,
        label: String,
        aidHex: String,
        fakeChallengeHex: String,
        log: (String) -> Unit
    ) {
        var chId = -1
        try {
            val openResp = tm.iccOpenLogicalChannel(aidHex, 0x04)
                .takeIf { it.status == android.telephony.IccOpenLogicalChannelResponse.STATUS_NO_ERROR }
                ?: tm.iccOpenLogicalChannel(aidHex, 0x00)

            if (openResp.status != android.telephony.IccOpenLogicalChannelResponse.STATUS_NO_ERROR) {
                log("  [3] iccOpenLogicalChannel($label): status=${openResp.status} (app absent or rejected)")
                return
            }
            chId = openResp.channel
            log("  [3] iccOpenLogicalChannel($label): PASS -> channel=$chId")

            if (label == "USIM") {
                val selImsi = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xA4, 0x00, 0x04, 0x02, "6F07")
                val readImsi = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xB0, 0x00, 0x00, 0x09, "")
                val imsiMasked = if (readImsi != null && readImsi.length >= 10) {
                    "${readImsi.take(8)}...${readImsi.takeLast(4)} (len=${readImsi.length})"
                } else {
                    readImsi ?: "null"
                }
                log("      USIM EF_IMSI: selectSW=${selImsi?.takeLast(4)}, read=$imsiMasked")

                val selAd = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xA4, 0x00, 0x04, 0x02, "6FAD")
                val readAd = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xB0, 0x00, 0x00, 0x04, "")
                log("      USIM EF_AD  : selectSW=${selAd?.takeLast(4)}, read=$readAd")
            } else {
                val selDomain = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xA4, 0x00, 0x04, 0x02, "6F03")
                val readDomain = tm.iccTransmitApduLogicalChannel(chId, 0x00, 0xB0, 0x00, 0x00, 0x40, "")
                log("      ISIM EF_DOMAIN: selectSW=${selDomain?.takeLast(4)}, rawLen=${readDomain?.length ?: 0}")
            }

            // Send harmless AUTHENTICATE APDU (CLA=00 INS=88 P1=00 P2=81 Lc=22 DATA=fakeChallenge)
            val authResp = tm.iccTransmitApduLogicalChannel(
                chId, 0x00, 0x88, 0x00, 0x81, 0x22, fakeChallengeHex
            )
            val sw = authResp?.takeLast(4) ?: "null"
            val verdict = when {
                sw.equals("9862", ignoreCase = true) -> "PASS (SW=9862 MAC fail on fake challenge -> AKA engine reached!)"
                sw.startsWith("61", ignoreCase = true) || sw == "9000" -> "PASS (SW=$sw -> AKA engine reached!)"
                else -> "SW=$sw (raw=$authResp)"
            }
            log("      $label AUTHENTICATE APDU: $verdict")
        } catch (t: Throwable) {
            log("  [3] iccOpenLogicalChannel($label): FAIL -> ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (chId >= 0) {
                try {
                    val closed = tm.iccCloseLogicalChannel(chId)
                    log("      iccCloseLogicalChannel($label, ch=$chId) -> $closed")
                } catch (_: Throwable) {
                }
            }
        }
    }
}
