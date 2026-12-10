package io.github.anyims.ui

import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardProfile
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.ConfigPillUi
import io.github.anyims.ui.model.SimProfileUiMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class SimProfileUiMapperTest {

    private val utcZone: ZoneId = ZoneId.of("UTC")

    private fun mkProfile(
        cardKey: String,
        customAlias: String = "",
        displayName: String = "",
        carrierName: String = "",
        mcc: String = "",
        mnc: String = "",
        iccidTail: String = "",
        isEmbedded: Boolean = false,
        lastSlotId: Int = -1,
        lastSubId: Int = -1,
        lastSeenAtMs: Long = 0L,
        config: SimCardConfig = SimCardConfig.SAFE_DEFAULT
    ) = SimCardProfile(
        cardKey = cardKey,
        customAlias = customAlias,
        displayName = displayName,
        carrierName = carrierName,
        mcc = mcc,
        mnc = mnc,
        iccidTail = iccidTail,
        isEmbedded = isEmbedded,
        lastSlotId = lastSlotId,
        lastSubId = lastSubId,
        lastSeenAtMs = lastSeenAtMs,
        config = config
    )

    @Test
    fun mapListSortsActiveBySlotAscThenInactiveByLastSeenDescAndTieBreakers() {
        val voxiActiveSlot0 = mkProfile(
            cardKey = "iccid:voxi0001",
            displayName = "VOXI英国卡",
            mcc = "234",
            mnc = "15",
            iccidTail = "1234",
            isEmbedded = true,
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 1_000L,
            config = SimCardConfig(enabled = true, disableCellularSearch = true)
        )
        val cmccActiveSlot1 = mkProfile(
            cardKey = "iccid:cmcc0002",
            displayName = "中国移动",
            mcc = "460",
            mnc = "02",
            iccidTail = "5678",
            isEmbedded = false,
            lastSlotId = 1,
            lastSubId = 2,
            lastSeenAtMs = 500L
        )
        val holaflyRecentInactive = mkProfile(
            cardKey = "iccid:holafly03",
            displayName = "Holafly",
            mcc = "208",
            mnc = "01",
            iccidTail = "9999",
            isEmbedded = true,
            lastSlotId = 0,
            lastSubId = 6,
            lastSeenAtMs = 9_000L
        )
        val cmhkOlderInactive = mkProfile(
            cardKey = "iccid:cmhk0004",
            displayName = "中国移动香港",
            mcc = "454",
            mnc = "12",
            iccidTail = "4321",
            isEmbedded = true,
            lastSubId = 4,
            lastSeenAtMs = 5_000L
        )
        val preDiscoveredHighSub = mkProfile(
            cardKey = "iccid:pre0005",
            displayName = "Beta eSIM",
            isEmbedded = true,
            lastSubId = 10,
            lastSeenAtMs = 0L
        )
        val preDiscoveredLowSubA = mkProfile(
            cardKey = "iccid:pre0006",
            displayName = "alpha",
            isEmbedded = true,
            lastSubId = 3,
            lastSeenAtMs = 0L
        )
        val preDiscoveredLowSubB = mkProfile(
            cardKey = "iccid:pre0007",
            displayName = "Charlie",
            isEmbedded = false,
            lastSubId = 3,
            lastSeenAtMs = 0L
        )

        val snapshot = SimProfilesSnapshot(
            profiles = listOf(
                preDiscoveredLowSubB,
                cmhkOlderInactive,
                cmccActiveSlot1,
                preDiscoveredLowSubA,
                holaflyRecentInactive,
                preDiscoveredHighSub,
                voxiActiveSlot0
            ),
            activeSlotCardKeys = mapOf(
                1 to "iccid:cmcc0002",
                0 to "iccid:voxi0001"
            ),
            autoSwitchEnabled = true
        )

        val items = SimProfileUiMapper.mapList(snapshot, utcZone)
        assertEquals(
            listOf(
                "iccid:voxi0001",
                "iccid:cmcc0002",
                "iccid:holafly03",
                "iccid:cmhk0004",
                "iccid:pre0005",
                "iccid:pre0006",
                "iccid:pre0007"
            ),
            items.map { it.cardKey }
        )

        assertTrue(items[0].isActive)
        assertEquals(0, items[0].activeSlotId)
        assertFalse(items[0].canDelete)
        assertEquals("卡槽 1 使用中", items[0].statusBadge)
        assertEquals(BadgeTone.SUCCESS, items[0].statusTone)

        assertTrue(items[1].isActive)
        assertEquals(1, items[1].activeSlotId)
        assertFalse(items[1].canDelete)
        assertEquals("卡槽 2 使用中", items[1].statusBadge)

        assertFalse(items[2].isActive)
        assertNull(items[2].activeSlotId)
        assertTrue(items[2].canDelete)
        assertEquals("历史卡", items[2].statusBadge)
        assertEquals(BadgeTone.NEUTRAL, items[2].statusTone)
    }

    @Test
    fun mapItemFormatsTitlesSubtitlesBadgesAndFootersAcrossMetadataVariants() {
        // 1. Custom alias differing from displayName -> alias as title, displayName + PLMN + ICCID tail in subtitle
        val aliased = mkProfile(
            cardKey = "iccid:a1",
            customAlias = "英国主力号",
            displayName = "VOXI英国卡",
            carrierName = "Vodafone UK",
            mcc = "234",
            mnc = "15",
            iccidTail = "ab12",
            isEmbedded = true,
            lastSeenAtMs = 1_765_372_800_000L // 2025-12-10 13:20:00 UTC
        )
        val aliasedActive = SimProfileUiMapper.mapItem(aliased, activeSlotId = 0, zoneId = utcZone)
        assertEquals("英国主力号", aliasedActive.displayTitle)
        assertEquals("VOXI英国卡 · 234/15 · ICCID 尾号 ****AB12", aliasedActive.subtitle)
        assertEquals("eSIM", aliasedActive.typeBadge)
        assertEquals(BadgeTone.INFO, aliasedActive.typeTone)
        assertEquals("当前正在卡槽 1 生效", aliasedActive.footerText)

        // 2. Inactive with lastSeenAtMs > 0 -> formatted UTC timestamp
        val aliasedInactive = SimProfileUiMapper.mapItem(aliased, activeSlotId = null, zoneId = utcZone)
        assertEquals("上次使用 2025-12-10 13:20", aliasedInactive.footerText)

        // 3. Alias equal to displayName (case-insensitive) -> does not duplicate name in subtitle
        val sameAlias = mkProfile(
            cardKey = "iccid:a2",
            customAlias = "voxi",
            displayName = "VOXI",
            mcc = "234",
            mnc = "15",
            iccidTail = "7890",
            isEmbedded = false
        )
        val sameAliasUi = SimProfileUiMapper.mapItem(sameAlias, activeSlotId = null, zoneId = utcZone)
        assertEquals("voxi", sameAliasUi.displayTitle)
        assertEquals("234/15 · ICCID 尾号 ****7890", sameAliasUi.subtitle)
        assertEquals("实体卡", sameAliasUi.typeBadge)
        assertEquals(BadgeTone.NEUTRAL, sameAliasUi.typeTone)
        assertEquals("历史 SIM 记录", sameAliasUi.footerText)

        // 4. Pre-discovered inactive eSIM with no PLMN/ICCID tail -> falls back to Sub ID
        val minimalEsim = mkProfile(
            cardKey = "sub:12",
            isEmbedded = true,
            lastSubId = 12,
            lastSeenAtMs = 0L
        )
        val minimalEsimUi = SimProfileUiMapper.mapItem(minimalEsim, activeSlotId = null, zoneId = utcZone)
        assertEquals("未知 SIM 卡", minimalEsimUi.displayTitle)
        assertEquals("Sub 12", minimalEsimUi.subtitle)
        assertEquals("已下载 eSIM · 尚未启用", minimalEsimUi.footerText)

        // 5. Completely empty metadata -> clean fallback text
        val bare = mkProfile(cardKey = "imsi:deadbeef")
        val bareUi = SimProfileUiMapper.mapItem(bare, activeSlotId = null, zoneId = utcZone)
        assertEquals("未知 SIM 卡", bareUi.displayTitle)
        assertEquals("已记忆配置", bareUi.subtitle)
    }

    @Test
    fun buildConfigPillsAndCompactPillsReflectDefaultsAndOverrides() {
        val defaultPills = SimProfileUiMapper.buildConfigPills(SimCardConfig.SAFE_DEFAULT)
        assertEquals(
            listOf(
                ConfigPillUi("VoWiFi 关", BadgeTone.NEUTRAL),
                ConfigPillUi("禁搜网 关", BadgeTone.NEUTRAL)
            ),
            defaultPills
        )
        assertEquals(defaultPills, SimProfileUiMapper.compactPills(defaultPills, 4))

        val richCfg = SimCardConfig(
            enabled = true,
            disableCellularSearch = true,
            allowCrossSim = false,
            allowSameSimCellular = false,
            vpnBypassBindUnderlying = false,
            epdgHostOverride = "epdg.example.com",
            apn = "ims.custom",
            naiOverride = "user@example.com",
            smscOverride = "+447785016005",
            mockLoopbackMode = true
        )
        val richPills = SimProfileUiMapper.buildConfigPills(richCfg)
        val labels = richPills.map { it.label }
        assertEquals(
            listOf(
                "VoWiFi 开",
                "禁搜网 开",
                "自定义 ePDG",
                "APN ims.custom",
                "自定义 NAI",
                "自定义 SMSC",
                "模拟模式",
                "仅 Wi-Fi",
                "走系统 VPN"
            ),
            labels
        )
        assertEquals(BadgeTone.SUCCESS, richPills[0].tone)
        assertEquals(BadgeTone.WARNING, richPills[1].tone)

        val compacted = SimProfileUiMapper.compactPills(richPills, maxVisible = 4)
        assertEquals(4, compacted.size)
        assertEquals(
            listOf("VoWiFi 开", "禁搜网 开", "自定义 ePDG", "+6 项"),
            compacted.map { it.label }
        )

        // Same-SIM cellular overrides "仅 Wi-Fi" pill
        val sameSimPills = SimProfileUiMapper.buildConfigPills(
            SimCardConfig(allowCrossSim = false, allowSameSimCellular = true)
        ).map { it.label }
        assertTrue(sameSimPills.contains("本卡流量"))
        assertFalse(sameSimPills.contains("仅 Wi-Fi"))

        // Edge cases for compactPills
        assertTrue(SimProfileUiMapper.compactPills(richPills, maxVisible = 0).isEmpty())
        assertEquals(
            listOf(ConfigPillUi("+9 项", BadgeTone.NEUTRAL)),
            SimProfileUiMapper.compactPills(richPills, maxVisible = 1)
        )
    }

    @Test
    fun advancedSummaryAndDraftChangeDetectionHandleNormalization() {
        val baseProfile = mkProfile(
            cardKey = "iccid:1234",
            customAlias = "VOXI",
            config = SimCardConfig(enabled = true, apn = "ims")
        )

        assertFalse(SimProfileUiMapper.hasAdvancedOverrides(baseProfile.config))
        assertEquals("全部自动（默认）", SimProfileUiMapper.formatAdvancedSummary(baseProfile.config))

        val overrideCfg = SimCardConfig(
            epdgHostOverride = " epdg.voxi.co.uk ",
            apn = "vims",
            naiOverride = "023415@ims.mnc015.mcc234.3gppnetwork.org",
            smscOverride = "+447785016005"
        )
        assertTrue(SimProfileUiMapper.hasAdvancedOverrides(overrideCfg))
        val summary = SimProfileUiMapper.formatAdvancedSummary(overrideCfg)
        assertTrue(summary.contains("ePDG: epdg.voxi.co.uk"))
        assertTrue(summary.contains("APN: vims"))
        assertTrue(summary.contains("NAI: 023415@ims.mnc015.mcc234.3gppnetwork.org"))
        assertTrue(summary.contains("SMSC: +447785016005"))

        // Whitespace-only or blank APN vs "ims" is not treated as a change
        assertFalse(
            SimProfileUiMapper.hasProfileDraftChanged(
                original = baseProfile,
                draftAlias = "  VOXI  ",
                draftConfig = baseProfile.config.copy(apn = "  ", epdgHostOverride = "   ")
            )
        )
        assertTrue(
            SimProfileUiMapper.hasProfileDraftChanged(
                original = baseProfile,
                draftAlias = "VOXI UK",
                draftConfig = baseProfile.config
            )
        )
        assertTrue(
            SimProfileUiMapper.hasProfileDraftChanged(
                original = baseProfile,
                draftAlias = "VOXI",
                draftConfig = baseProfile.config.copy(disableCellularSearch = true)
            )
        )
    }

    @Test
    fun summarizeCountsOnlyProfilesPresentInSnapshot() {
        val empty = SimProfileUiMapper.summarize(
            SimProfilesSnapshot(emptyList(), emptyMap(), autoSwitchEnabled = true)
        )
        assertEquals(0, empty.totalCount)
        assertEquals(0, empty.activeCount)
        assertTrue(empty.autoSwitchEnabled)

        val snap = SimProfilesSnapshot(
            profiles = listOf(
                mkProfile("iccid:1"),
                mkProfile("iccid:2"),
                mkProfile("iccid:3")
            ),
            activeSlotCardKeys = mapOf(
                0 to "iccid:1",
                1 to "iccid:stale-missing"
            ),
            autoSwitchEnabled = false
        )
        val summary = SimProfileUiMapper.summarize(snap)
        assertEquals(3, summary.totalCount)
        assertEquals(1, summary.activeCount)
        assertFalse(summary.autoSwitchEnabled)
    }
}
