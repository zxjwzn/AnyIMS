package io.github.anyims.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimProfileCodecTest {

    @Test
    fun iccidNormalizationStripsSpacesHyphensAndTrailingBcdPadding() {
        assertEquals(
            "8944100040123456789",
            SimCardIdentity.normalizeIccid(" 8944-1000 4012-3456-789f ")
        )
        assertEquals(
            "8944100040123456789",
            SimCardIdentity.normalizeIccid("8944100040123456789FF")
        )
        assertEquals("6789", SimCardIdentity.extractIccidTail("8944100040123456789F"))
        assertEquals("", SimCardIdentity.normalizeIccid(null))
        assertEquals("", SimCardIdentity.normalizeIccid("   "))
        assertEquals("", SimCardIdentity.normalizeIccid("12345"))
        assertEquals("", SimCardIdentity.normalizeIccid("00000000000000000000"))
        assertEquals("", SimCardIdentity.normalizeIccid("FFFFFFFFFFFFFFFFFFFF"))
    }

    @Test
    fun cardKeyIsDeterministicHashedAndNeverExposesRawIccidOrImsi() {
        val rawIccid = "8944100040123456789"
        val rawImsi = "234159000012345"

        val key1 = SimCardIdentity.buildCardKey(rawIccid, rawImsi, subId = 5)
        val key2 = SimCardIdentity.buildCardKey("8944-1000 4012 3456 789F", null, subId = 99)
        assertNotNull(key1)
        assertEquals(key1, key2)
        assertTrue(key1!!.startsWith(SimCardIdentity.PREFIX_ICCID))
        assertEquals(SimCardIdentity.PREFIX_ICCID.length + 16, key1.length)
        assertFalse(key1.contains("894410"))
        assertFalse(key1.contains("6789"))

        // Different ICCID produces distinct key
        val otherKey = SimCardIdentity.buildCardKey("8935333110998877665", null, subId = 6)
        assertNotEquals(key1, otherKey)

        // IMSI fallback when ICCID missing
        val imsiKey = SimCardIdentity.buildCardKey("", rawImsi, subId = 5)
        assertNotNull(imsiKey)
        assertTrue(imsiKey!!.startsWith(SimCardIdentity.PREFIX_IMSI))
        assertEquals(SimCardIdentity.PREFIX_IMSI.length + 16, imsiKey.length)
        assertFalse(imsiKey.contains("234159"))

        // SubId fallback ONLY when explicitly allowed and subId >= 0
        assertNull(SimCardIdentity.buildCardKey("", "", subId = 5, allowSubIdFallback = false))
        assertNull(SimCardIdentity.buildCardKey("", "", subId = -1, allowSubIdFallback = true))
        assertEquals("sub:5", SimCardIdentity.buildCardKey("", "", subId = 5, allowSubIdFallback = true))

        // Log formatting never contains raw ICCID/IMSI
        val logDesc = SimCardIdentity.formatForLog(key1, SimCardIdentity.extractIccidTail(rawIccid))
        assertTrue(logDesc.endsWith("(****6789)"))
        assertFalse(logDesc.contains("894410"))
        assertEquals("(none)", SimCardIdentity.formatForLog(null))
    }

    @Test
    fun safeDefaultAndSlotConfigRoundTripPreserveAllTenFields() {
        val safe = SimCardConfig.SAFE_DEFAULT
        assertFalse(safe.enabled)
        assertFalse(safe.disableCellularSearch)
        assertTrue(safe.allowCrossSim)
        assertFalse(safe.allowSameSimCellular)
        assertTrue(safe.vpnBypassBindUnderlying)
        assertEquals("", safe.epdgHostOverride)
        assertEquals("ims", safe.apn)
        assertEquals("", safe.naiOverride)
        assertEquals("", safe.smscOverride)
        assertFalse(safe.mockLoopbackMode)

        val custom = SimCardConfig(
            enabled = true,
            disableCellularSearch = true,
            allowCrossSim = false,
            allowSameSimCellular = true,
            vpnBypassBindUnderlying = false,
            epdgHostOverride = " epdg.epc.mnc015.mcc234.pub.3gppnetwork.org ",
            apn = "   ",
            naiOverride = " 023415000000001@nai.epc.mnc015.mcc234.3gppnetwork.org ",
            smscOverride = " +447785016005 ",
            mockLoopbackMode = true
        )
        val slotCfg = custom.toSlotConfig(slotId = 0)
        assertEquals(0, slotCfg.slotId)
        assertEquals("ims", slotCfg.apn)
        assertEquals("epdg.epc.mnc015.mcc234.pub.3gppnetwork.org", slotCfg.epdgHostOverride)

        val roundTripped = SimCardConfig.fromSlotConfig(slotCfg)
        assertEquals(custom.normalized(), roundTripped)
    }

    @Test
    fun profileEffectiveLabelAndPlmnPrecedence() {
        val full = SimCardProfile(
            cardKey = "iccid:0123456789abcdef",
            customAlias = "我的主卡",
            displayName = "VOXI英国卡",
            carrierName = "vodafone UK",
            mcc = "234",
            mnc = "15",
            iccidTail = "6789"
        )
        assertEquals("我的主卡", full.effectiveLabel)
        assertEquals("234/15", full.plmn)
        assertEquals("VOXI英国卡", full.copy(customAlias = "  ").effectiveLabel)
        assertEquals("vodafone UK", full.copy(customAlias = "", displayName = "").effectiveLabel)
        assertEquals("SIM ****6789", full.copy(customAlias = "", displayName = "", carrierName = "").effectiveLabel)
        assertEquals(
            "未知 SIM 卡",
            full.copy(customAlias = "", displayName = "", carrierName = "", iccidTail = "").effectiveLabel
        )
        assertEquals("", full.copy(mnc = "").plmn)
    }

    @Test
    fun codecRoundTripHandlesMultipleProfilesUnicodeEscapesAndSpecialCharacters() {
        val voxi = SimCardProfile(
            cardKey = "iccid:1111222233334444",
            customAlias = "VOXI \"英国\" \\主卡\n测试\t1",
            displayName = "VOXI英国卡",
            carrierName = "vodafone UK",
            mcc = "234",
            mnc = "15",
            iccidTail = "4321",
            isEmbedded = true,
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 1_765_000_123_456L,
            config = SimCardConfig(
                enabled = true,
                disableCellularSearch = true,
                allowCrossSim = true,
                allowSameSimCellular = false,
                vpnBypassBindUnderlying = true,
                epdgHostOverride = "epdg.voxi.example",
                apn = "ims.voxi",
                naiOverride = "user@realm.example",
                smscOverride = "+447785016005",
                mockLoopbackMode = false
            )
        )
        val holafly = SimCardProfile(
            cardKey = "iccid:aaaabbbbccccdddd",
            customAlias = "",
            displayName = "Holafly 旅游流量卡",
            carrierName = "Holafly",
            mcc = "454",
            mnc = "12",
            iccidTail = "9876",
            isEmbedded = true,
            lastSlotId = -1,
            lastSubId = 6,
            lastSeenAtMs = 0L,
            config = SimCardConfig.SAFE_DEFAULT
        )

        val encoded = SimProfileCodec.encodeProfiles(listOf(voxi, holafly))
        val decoded = SimProfileCodec.decodeProfiles(encoded)

        assertEquals(2, decoded.size)
        assertEquals(voxi.normalized(), decoded[0])
        assertEquals(holafly.normalized(), decoded[1])

        // Single profile round-trip
        val singleJson = SimProfileCodec.encodeProfile(voxi)
        assertEquals(voxi.normalized(), SimProfileCodec.decodeProfile(singleJson))
    }

    @Test
    fun codecRecoversGracefullyFromMalformedUnknownFieldsAndMissingOptionalFields() {
        assertEquals(emptyList<SimCardProfile>(), SimProfileCodec.decodeProfiles(null))
        assertEquals(emptyList<SimCardProfile>(), SimProfileCodec.decodeProfiles(""))
        assertEquals(emptyList<SimCardProfile>(), SimProfileCodec.decodeProfiles("{broken json"))
        assertEquals(emptyList<SimCardProfile>(), SimProfileCodec.decodeProfiles("12345"))
        assertNull(SimProfileCodec.decodeProfile("{not valid"))

        // Forward-compatible unknown fields, missing optional config fields, invalid sibling entry,
        // and duplicate cardKey (last wins)
        val messyJson = """
            {
              "version": 99,
              "futureFlag": true,
              "profiles": [
                {"displayName": "Missing cardKey should be skipped"},
                "not-an-object",
                {
                  "cardKey": "iccid:deadbeef00001111",
                  "displayName": "Old Copy",
                  "unknownNested": {"a": [1, 2, null]},
                  "config": {"enabled": true, "apn": ""}
                },
                {
                  "cardKey": "iccid:deadbeef00001111",
                  "displayName": "New Copy \u4E2D\u56FD",
                  "config": {"enabled": false}
                }
              ]
            }
        """.trimIndent()

        val decoded = SimProfileCodec.decodeProfiles(messyJson)
        assertEquals(1, decoded.size)
        val p = decoded[0]
        assertEquals("iccid:deadbeef00001111", p.cardKey)
        assertEquals("New Copy 中国", p.displayName)
        assertFalse(p.config.enabled)
        assertFalse(p.config.disableCellularSearch)
        assertTrue(p.config.allowCrossSim)
        assertTrue(p.config.vpnBypassBindUnderlying)
        assertEquals("ims", p.config.apn)
    }
}
