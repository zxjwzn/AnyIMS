package io.github.anyims.ui.model

import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.AutoDataSimState
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimCardProfile
import io.github.anyims.config.SimProfilesSnapshot
import java.util.Locale

data class AutoDataSimSettingsSummaryUi(
    val mode: AutoDataSimMode,
    val priorityCount: Int,
    val activeDataLabel: String?,
    val subtitle: String
)

data class AutoDataSimStatusLineUi(
    val text: String,
    val tone: BadgeTone
)

data class AutoDataPriorityItemUi(
    val rank: Int,
    val cardKey: String,
    val displayTitle: String,
    val compactMeta: String,
    val statusBadge: String,
    val statusTone: BadgeTone,
    val isActive: Boolean,
    val isCurrentDataSim: Boolean,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean
)

data class AutoDataPickerCandidateUi(
    val cardKey: String,
    val displayTitle: String,
    val compactMeta: String,
    val statusBadge: String,
    val statusTone: BadgeTone,
    val isActive: Boolean
)

/**
 * Pure-JVM presentation mapper for the Auto Data SIM priority feature.
 * Produces ultra-concise labels and compact badges with zero Android framework dependencies.
 */
object AutoDataSimUiMapper {

    fun summarizeForSettings(
        autoSnap: AutoDataSimSnapshot,
        profilesSnap: SimProfilesSnapshot
    ): AutoDataSimSettingsSummaryUi {
        val cfg = autoSnap.config.normalized()
        val profileByKey = profilesSnap.profiles.associateBy { it.cardKey }
        val activeDataLabel = autoSnap.currentDefaultDataCardKey?.let { key ->
            profileByKey[key]?.effectiveLabel
        }
        val count = cfg.priorityCardKeys.size
        val subtitle = when (cfg.mode) {
            AutoDataSimMode.OFF -> "已关闭"
            AutoDataSimMode.ON_SIM_CHANGE -> when {
                !activeDataLabel.isNullOrBlank() -> "仅换卡时 · $activeDataLabel"
                count > 0 -> "仅换卡时 · $count 张"
                else -> "仅换卡时"
            }
            AutoDataSimMode.ALWAYS_ENFORCE -> when {
                !activeDataLabel.isNullOrBlank() -> "始终覆盖 · $activeDataLabel"
                count > 0 -> "始终覆盖 · $count 张"
                else -> "始终覆盖"
            }
        }
        return AutoDataSimSettingsSummaryUi(
            mode = cfg.mode,
            priorityCount = count,
            activeDataLabel = activeDataLabel,
            subtitle = subtitle
        )
    }

    /**
     * Single concise status line shown right beneath the Master Enable switch.
     */
    fun mapStatusLine(
        autoSnap: AutoDataSimSnapshot,
        profilesSnap: SimProfilesSnapshot
    ): AutoDataSimStatusLineUi {
        val profileByKey = profilesSnap.profiles.associateBy { it.cardKey }
        val currentLabel = when {
            autoSnap.currentDefaultDataCardKey != null -> {
                val label = resolveLabel(autoSnap.currentDefaultDataCardKey, profileByKey)
                val slotPart = autoSnap.currentDefaultDataSlotId?.takeIf { it >= 0 }
                    ?.let { " · 卡槽 ${it + 1}" }
                    .orEmpty()
                "$label$slotPart"
            }
            autoSnap.currentDefaultDataSlotId != null && autoSnap.currentDefaultDataSlotId >= 0 ->
                "卡槽 ${autoSnap.currentDefaultDataSlotId + 1}"
            else -> null
        }

        return when (autoSnap.state) {
            AutoDataSimState.DISABLED -> AutoDataSimStatusLineUi(
                text = if (currentLabel != null) "已关闭 · 当前 $currentLabel" else "已关闭",
                tone = BadgeTone.NEUTRAL
            )

            AutoDataSimState.APPLYING -> AutoDataSimStatusLineUi(
                text = "正在切换上网卡…",
                tone = BadgeTone.INFO
            )

            AutoDataSimState.DEFERRED_ACTIVE_CALL -> AutoDataSimStatusLineUi(
                text = "通话结束后自动切换",
                tone = BadgeTone.WARNING
            )

            AutoDataSimState.TRANSIENT_SIM_LOADING -> AutoDataSimStatusLineUi(
                text = "等待 SIM 就绪…",
                tone = BadgeTone.INFO
            )

            AutoDataSimState.COOLDOWN_ERROR -> AutoDataSimStatusLineUi(
                text = autoSnap.lastError.ifBlank { "切换失败，请检查权限" },
                tone = BadgeTone.ERROR
            )

            AutoDataSimState.IDLE_NO_PRIORITY_MATCH -> AutoDataSimStatusLineUi(
                text = if (currentLabel != null) "当前：$currentLabel · 未命中" else "未命中优先级卡",
                tone = BadgeTone.NEUTRAL
            )

            AutoDataSimState.IDLE_AWAITING_SIM_CHANGE -> AutoDataSimStatusLineUi(
                text = if (currentLabel != null) "当前：$currentLabel" else "等待换卡触发",
                tone = BadgeTone.INFO
            )

            AutoDataSimState.IDLE_MATCHED -> AutoDataSimStatusLineUi(
                text = if (currentLabel != null) "当前：$currentLabel" else "已生效",
                tone = BadgeTone.SUCCESS
            )
        }
    }

    fun mapPriorityList(
        autoSnap: AutoDataSimSnapshot,
        profilesSnap: SimProfilesSnapshot
    ): List<AutoDataPriorityItemUi> {
        val cfg = autoSnap.config.normalized()
        val keys = cfg.priorityCardKeys
        if (keys.isEmpty()) return emptyList()

        val profileByKey = profilesSnap.profiles.associateBy { it.cardKey }
        val total = keys.size

        return keys.mapIndexed { index, cardKey ->
            val profile = profileByKey[cardKey]
            val activeSlot = profilesSnap.activeSlotFor(cardKey)
            val isActive = activeSlot != null && activeSlot >= 0
            val isCurrentData = autoSnap.currentDefaultDataCardKey == cardKey
            val isSkippedBlocked = cardKey in autoSnap.skippedBlockedCardKeys ||
                (isActive && cfg.skipCellularBlockedCards && profile?.config?.disableCellularSearch == true)

            val displayTitle = profile?.effectiveLabel ?: SimCardIdentity.formatForLog(cardKey)
            val compactMeta = formatCompactMeta(profile, cardKey)

            val (statusBadge, statusTone) = when {
                isActive && isCurrentData -> "卡槽 ${activeSlot!! + 1} · 上网卡" to BadgeTone.SUCCESS
                isActive && isSkippedBlocked -> "卡槽 ${activeSlot!! + 1} · 已跳过" to BadgeTone.WARNING
                isActive -> "卡槽 ${activeSlot!! + 1}" to BadgeTone.INFO
                else -> "历史卡" to BadgeTone.NEUTRAL
            }

            AutoDataPriorityItemUi(
                rank = index + 1,
                cardKey = cardKey,
                displayTitle = displayTitle,
                compactMeta = compactMeta,
                statusBadge = statusBadge,
                statusTone = statusTone,
                isActive = isActive,
                isCurrentDataSim = isCurrentData,
                canMoveUp = index > 0,
                canMoveDown = index < total - 1
            )
        }
    }

    fun mapAvailablePickerCandidates(
        autoSnap: AutoDataSimSnapshot,
        profilesSnap: SimProfilesSnapshot
    ): List<AutoDataPickerCandidateUi> {
        val existingSet = autoSnap.config.normalized().priorityCardKeys.toSet()
        val mappedProfiles = SimProfileUiMapper.mapList(profilesSnap)
        return mappedProfiles
            .filter { it.cardKey !in existingSet }
            .map { item ->
                val statusBadge = if (item.activeSlotId != null) {
                    "卡槽 ${item.activeSlotId + 1}"
                } else {
                    "历史卡"
                }
                val statusTone = if (item.isActive) BadgeTone.SUCCESS else BadgeTone.NEUTRAL
                AutoDataPickerCandidateUi(
                    cardKey = item.cardKey,
                    displayTitle = item.displayTitle,
                    compactMeta = formatCompactMeta(item.profile, item.cardKey),
                    statusBadge = statusBadge,
                    statusTone = statusTone,
                    isActive = item.isActive
                )
            }
    }

    fun formatCompactMeta(profile: SimCardProfile?, fallbackKey: String): String {
        if (profile == null) return fallbackKey
        val parts = mutableListOf<String>()
        val tail = profile.iccidTail.trim().uppercase(Locale.ROOT).takeLast(4)
        if (tail.isNotEmpty()) {
            parts += "****$tail"
        } else if (profile.plmn.isNotEmpty()) {
            parts += profile.plmn
        }
        parts += if (profile.isEmbedded) "eSIM" else "实体卡"
        return parts.joinToString(" · ")
    }

    private fun resolveLabel(
        cardKey: String,
        profileByKey: Map<String, SimCardProfile>
    ): String {
        return profileByKey[cardKey]?.effectiveLabel ?: SimCardIdentity.formatForLog(cardKey)
    }
}
