package io.github.anyims.ui.model

import io.github.anyims.config.AutoDataSimConfig
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.AutoDataSimState
import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardProfile
import io.github.anyims.config.SimProfilesSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDataSimUiMapperTest {

    private val profileVoxi = SimCardProfile(
        cardKey = "iccid:voxi111111111111",
        customAlias = "VOXI 英国卡",
        displayName = "vodafone UK",
        mcc = "234",
        mnc = "15",
        iccidTail = "7135",
        isEmbedded = true,
        lastSlotId = 0,
        lastSubId = 5,
        config = SimCardConfig(enabled = true, disableCellularSearch = true)
    )

    private val profileCmcc = SimCardProfile(
        cardKey = "iccid:cmcc222222222222",
        displayName = "中国移动",
        mcc = "460",
        mnc = "02",
        iccidTail = "2582",
        isEmbedded = false,
        lastSlotId = 1,
        lastSubId = 2,
        config = SimCardConfig(enabled = false, disableCellularSearch = false)
    )

    private val profileHolafly = SimCardProfile(
        cardKey = "iccid:hola333333333333",
        displayName = "Holafly 新加坡",
        mcc = "454",
        mnc = "12",
        iccidTail = "9012",
        isEmbedded = true,
        lastSlotId = -1,
        lastSubId = 6,
        lastSeenAtMs = 1_700_000_000_000L,
        config = SimCardConfig.SAFE_DEFAULT
    )

    private val profilesSnapshot = SimProfilesSnapshot(
        profiles = listOf(profileVoxi, profileCmcc, profileHolafly),
        activeSlotCardKeys = mapOf(0 to profileVoxi.cardKey, 1 to profileCmcc.cardKey),
        autoSwitchEnabled = true
    )

    @Test
    fun summarizeForSettingsProducesConciseSingleLineSubtitles() {
        val off = AutoDataSimUiMapper.summarizeForSettings(
            AutoDataSimSnapshot(config = AutoDataSimConfig(mode = AutoDataSimMode.OFF)),
            profilesSnapshot
        )
        assertEquals("已关闭", off.subtitle)

        val onChange = AutoDataSimUiMapper.summarizeForSettings(
            AutoDataSimSnapshot(
                config = AutoDataSimConfig(
                    mode = AutoDataSimMode.ON_SIM_CHANGE,
                    priorityCardKeys = listOf(profileHolafly.cardKey, profileCmcc.cardKey)
                ),
                currentDefaultDataCardKey = profileCmcc.cardKey
            ),
            profilesSnapshot
        )
        assertEquals("仅换卡时 · 中国移动", onChange.subtitle)

        val always = AutoDataSimUiMapper.summarizeForSettings(
            AutoDataSimSnapshot(
                config = AutoDataSimConfig(
                    mode = AutoDataSimMode.ALWAYS_ENFORCE,
                    priorityCardKeys = listOf(profileHolafly.cardKey, profileCmcc.cardKey)
                )
            ),
            profilesSnapshot
        )
        assertEquals("始终覆盖 · 2 张", always.subtitle)
    }

    @Test
    fun mapStatusLineProducesConciseCopyForAllStates() {
        val baseCfg = AutoDataSimConfig(
            mode = AutoDataSimMode.ON_SIM_CHANGE,
            priorityCardKeys = listOf(profileHolafly.cardKey, profileCmcc.cardKey)
        )
        for (state in AutoDataSimState.entries) {
            val snap = AutoDataSimSnapshot(
                config = baseCfg,
                state = state,
                currentDefaultDataSubId = 2,
                currentDefaultDataSlotId = 1,
                currentDefaultDataCardKey = profileCmcc.cardKey,
                resolvedTargetCardKey = profileCmcc.cardKey,
                resolvedTargetSlotId = 1,
                resolvedTargetSubId = 2,
                lastError = if (state == AutoDataSimState.COOLDOWN_ERROR) "权限不足" else ""
            )
            val line = AutoDataSimUiMapper.mapStatusLine(snap, profilesSnapshot)
            assertTrue("Status line blank for $state", line.text.isNotBlank())
            assertTrue("Status line too verbose for $state: ${line.text}", line.text.length <= 28)
            if (state == AutoDataSimState.IDLE_MATCHED) {
                assertEquals(BadgeTone.SUCCESS, line.tone)
                assertEquals("当前：中国移动 · 卡槽 2", line.text)
            }
            if (state == AutoDataSimState.COOLDOWN_ERROR) {
                assertEquals(BadgeTone.ERROR, line.tone)
                assertEquals("权限不足", line.text)
            }
        }
    }

    @Test
    fun mapPriorityListProducesCompactTwoRowItemsWithSingleStatusPill() {
        val snap = AutoDataSimSnapshot(
            config = AutoDataSimConfig(
                mode = AutoDataSimMode.ALWAYS_ENFORCE,
                priorityCardKeys = listOf(profileHolafly.cardKey, profileVoxi.cardKey, profileCmcc.cardKey),
                skipCellularBlockedCards = true
            ),
            state = AutoDataSimState.IDLE_MATCHED,
            currentDefaultDataSubId = 2,
            currentDefaultDataSlotId = 1,
            currentDefaultDataCardKey = profileCmcc.cardKey,
            resolvedTargetCardKey = profileCmcc.cardKey,
            resolvedTargetSlotId = 1,
            resolvedTargetSubId = 2,
            skippedBlockedCardKeys = setOf(profileVoxi.cardKey)
        )

        val items = AutoDataSimUiMapper.mapPriorityList(snap, profilesSnapshot)
        assertEquals(3, items.size)

        // #1 Holafly (historical inactive eSIM)
        assertEquals(1, items[0].rank)
        assertEquals("历史卡", items[0].statusBadge)
        assertEquals("****9012 · eSIM", items[0].compactMeta)
        assertFalse(items[0].canMoveUp)
        assertTrue(items[0].canMoveDown)

        // #2 VOXI (active slot 0, cellular blocked -> skipped!)
        assertEquals(2, items[1].rank)
        assertEquals("卡槽 1 · 已跳过", items[1].statusBadge)
        assertEquals(BadgeTone.WARNING, items[1].statusTone)
        assertEquals("****7135 · eSIM", items[1].compactMeta)
        assertTrue(items[1].canMoveUp)
        assertTrue(items[1].canMoveDown)

        // #3 CMCC (active slot 1, current data SIM!)
        assertEquals(3, items[2].rank)
        assertEquals("卡槽 2 · 上网卡", items[2].statusBadge)
        assertEquals(BadgeTone.SUCCESS, items[2].statusTone)
        assertEquals("****2582 · 实体卡", items[2].compactMeta)
        assertTrue(items[2].isCurrentDataSim)
        assertTrue(items[2].canMoveUp)
        assertFalse(items[2].canMoveDown)
    }

    @Test
    fun mapAvailablePickerCandidatesExcludesAlreadyPrioritizedCards() {
        val snap = AutoDataSimSnapshot(
            config = AutoDataSimConfig(
                mode = AutoDataSimMode.ON_SIM_CHANGE,
                priorityCardKeys = listOf(profileCmcc.cardKey)
            )
        )
        val candidates = AutoDataSimUiMapper.mapAvailablePickerCandidates(snap, profilesSnapshot)
        assertEquals(2, candidates.size)
        // Active card VOXI sorted ahead of inactive historical Holafly
        assertEquals(profileVoxi.cardKey, candidates[0].cardKey)
        assertEquals("卡槽 1", candidates[0].statusBadge)
        assertEquals("****7135 · eSIM", candidates[0].compactMeta)
        assertTrue(candidates[0].isActive)

        assertEquals(profileHolafly.cardKey, candidates[1].cardKey)
        assertEquals("历史卡", candidates[1].statusBadge)
        assertEquals("****9012 · eSIM", candidates[1].compactMeta)
        assertFalse(candidates[1].isActive)
    }
}
