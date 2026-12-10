package io.github.anyims.ui.model

import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardProfile
import io.github.anyims.config.SimProfilesSnapshot
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ConfigPillUi(
    val label: String,
    val tone: BadgeTone
)

data class SimProfileItemUi(
    val cardKey: String,
    val displayTitle: String,
    val subtitle: String,
    val statusBadge: String,
    val statusTone: BadgeTone,
    val typeBadge: String,
    val typeTone: BadgeTone,
    val isActive: Boolean,
    val activeSlotId: Int?,
    val canDelete: Boolean,
    val configPills: List<ConfigPillUi>,
    val footerText: String,
    val profile: SimCardProfile
)

data class SimProfilesSummaryUi(
    val totalCount: Int,
    val activeCount: Int,
    val autoSwitchEnabled: Boolean
)

/**
 * Pure-JVM presentation mapper for remembered SIM/eSIM profiles.
 * Zero Android framework runtime dependencies for exhaustive unit testing.
 */
object SimProfileUiMapper {

    private val LAST_SEEN_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun summarize(snapshot: SimProfilesSnapshot): SimProfilesSummaryUi {
        val activeKeys = snapshot.activeSlotCardKeys.values.toSet()
        val activeCount = snapshot.profiles.count { it.cardKey in activeKeys }
        return SimProfilesSummaryUi(
            totalCount = snapshot.profiles.size,
            activeCount = activeCount,
            autoSwitchEnabled = snapshot.autoSwitchEnabled
        )
    }

    fun mapList(
        snapshot: SimProfilesSnapshot,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<SimProfileItemUi> = mapList(
        profiles = snapshot.profiles,
        activeSlotCardKeys = snapshot.activeSlotCardKeys,
        zoneId = zoneId
    )

    fun mapList(
        profiles: List<SimCardProfile>,
        activeSlotCardKeys: Map<Int, String>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<SimProfileItemUi> {
        val cardKeyToSlot = HashMap<String, Int>(activeSlotCardKeys.size)
        for ((slotId, rawKey) in activeSlotCardKeys.entries.sortedBy { it.key }) {
            val key = rawKey.trim()
            if (slotId >= 0 && key.isNotEmpty() && !cardKeyToSlot.containsKey(key)) {
                cardKeyToSlot[key] = slotId
            }
        }

        val sorted = profiles.sortedWith(
            compareBy<SimCardProfile> { profile ->
                val slot = cardKeyToSlot[profile.cardKey]
                if (slot != null) 0 else 1
            }.thenBy { profile ->
                cardKeyToSlot[profile.cardKey] ?: Int.MAX_VALUE
            }.thenByDescending { profile ->
                if (cardKeyToSlot.containsKey(profile.cardKey)) 0L else profile.lastSeenAtMs
            }.thenByDescending { profile ->
                if (cardKeyToSlot.containsKey(profile.cardKey)) 0 else profile.lastSubId
            }.thenBy { profile ->
                profile.effectiveLabel.lowercase(Locale.ROOT)
            }.thenBy { profile ->
                profile.cardKey
            }
        )

        return sorted.map { profile ->
            mapItem(
                profile = profile,
                activeSlotId = cardKeyToSlot[profile.cardKey],
                zoneId = zoneId
            )
        }
    }

    fun mapItem(
        profile: SimCardProfile,
        activeSlotId: Int?,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): SimProfileItemUi {
        val normalized = profile.normalized()
        val isActive = activeSlotId != null && activeSlotId >= 0
        val effectiveSlot = if (isActive) activeSlotId else null

        val statusBadge = if (effectiveSlot != null) {
            "卡槽 ${effectiveSlot + 1} 使用中"
        } else {
            "历史卡"
        }
        val statusTone = if (isActive) BadgeTone.SUCCESS else BadgeTone.NEUTRAL

        val typeBadge = if (normalized.isEmbedded) "eSIM" else "实体卡"
        val typeTone = if (normalized.isEmbedded) BadgeTone.INFO else BadgeTone.NEUTRAL

        val footerText = when {
            effectiveSlot != null -> "当前正在卡槽 ${effectiveSlot + 1} 生效"
            normalized.lastSeenAtMs > 0L -> "上次使用 ${formatLastSeen(normalized.lastSeenAtMs, zoneId)}"
            normalized.isEmbedded -> "已下载 eSIM · 尚未启用"
            else -> "历史 SIM 记录"
        }

        return SimProfileItemUi(
            cardKey = normalized.cardKey,
            displayTitle = normalized.effectiveLabel,
            subtitle = formatSubtitle(normalized),
            statusBadge = statusBadge,
            statusTone = statusTone,
            typeBadge = typeBadge,
            typeTone = typeTone,
            isActive = isActive,
            activeSlotId = effectiveSlot,
            canDelete = !isActive,
            configPills = buildConfigPills(normalized.config),
            footerText = footerText,
            profile = normalized
        )
    }

    fun formatSubtitle(profile: SimCardProfile): String {
        val parts = mutableListOf<String>()
        val alias = profile.customAlias.trim()
        val systemName = profile.displayName.trim().ifBlank { profile.carrierName.trim() }
        if (alias.isNotEmpty() && systemName.isNotEmpty() && !alias.equals(systemName, ignoreCase = true)) {
            parts += systemName
        }
        if (profile.plmn.isNotEmpty()) {
            parts += profile.plmn
        }
        val tail = profile.iccidTail.trim().uppercase(Locale.ROOT).takeLast(4)
        if (tail.isNotEmpty()) {
            parts += "ICCID 尾号 ****$tail"
        }
        if (parts.isEmpty()) {
            if (profile.lastSubId >= 0) {
                parts += "Sub ${profile.lastSubId}"
            } else {
                parts += "已记忆配置"
            }
        }
        return parts.joinToString(" · ")
    }

    fun buildConfigPills(config: SimCardConfig): List<ConfigPillUi> {
        val c = config.normalized()
        val pills = mutableListOf<ConfigPillUi>()
        pills += if (c.enabled) {
            ConfigPillUi("VoWiFi 开", BadgeTone.SUCCESS)
        } else {
            ConfigPillUi("VoWiFi 关", BadgeTone.NEUTRAL)
        }
        pills += if (c.disableCellularSearch) {
            ConfigPillUi("禁搜网 开", BadgeTone.WARNING)
        } else {
            ConfigPillUi("禁搜网 关", BadgeTone.NEUTRAL)
        }
        if (c.epdgHostOverride.isNotEmpty()) {
            pills += ConfigPillUi("自定义 ePDG", BadgeTone.INFO)
        }
        if (c.apn != "ims") {
            pills += ConfigPillUi("APN ${c.apn}", BadgeTone.INFO)
        }
        if (c.naiOverride.isNotEmpty()) {
            pills += ConfigPillUi("自定义 NAI", BadgeTone.INFO)
        }
        if (c.smscOverride.isNotEmpty()) {
            pills += ConfigPillUi("自定义 SMSC", BadgeTone.INFO)
        }
        if (c.mockLoopbackMode) {
            pills += ConfigPillUi("模拟模式", BadgeTone.WARNING)
        }
        if (c.allowSameSimCellular) {
            pills += ConfigPillUi("本卡流量", BadgeTone.INFO)
        }
        if (!c.allowCrossSim && !c.allowSameSimCellular) {
            pills += ConfigPillUi("仅 Wi-Fi", BadgeTone.NEUTRAL)
        }
        if (!c.vpnBypassBindUnderlying) {
            pills += ConfigPillUi("走系统 VPN", BadgeTone.NEUTRAL)
        }
        return pills
    }

    /**
     * Compacts a pill list to at most [maxVisible] badges, summarizing overflow as `"+N 项"`.
     */
    fun compactPills(pills: List<ConfigPillUi>, maxVisible: Int = 4): List<ConfigPillUi> {
        if (maxVisible <= 0) return emptyList()
        if (pills.size <= maxVisible) return pills
        if (maxVisible == 1) {
            return listOf(ConfigPillUi("+${pills.size} 项", BadgeTone.NEUTRAL))
        }
        val overflowCount = pills.size - (maxVisible - 1)
        return pills.take(maxVisible - 1) + ConfigPillUi("+$overflowCount 项", BadgeTone.NEUTRAL)
    }

    fun hasAdvancedOverrides(config: SimCardConfig): Boolean {
        val c = config.normalized()
        return c.epdgHostOverride.isNotEmpty() ||
            c.apn != "ims" ||
            c.naiOverride.isNotEmpty() ||
            c.smscOverride.isNotEmpty()
    }

    fun formatAdvancedSummary(config: SimCardConfig): String {
        val c = config.normalized()
        val overrides = buildList {
            if (c.epdgHostOverride.isNotEmpty()) add("ePDG: ${c.epdgHostOverride}")
            if (c.apn != "ims") add("APN: ${c.apn}")
            if (c.naiOverride.isNotEmpty()) add("NAI: ${c.naiOverride}")
            if (c.smscOverride.isNotEmpty()) add("SMSC: ${c.smscOverride}")
        }
        return if (overrides.isEmpty()) "全部自动（默认）" else overrides.joinToString(" · ")
    }

    fun hasProfileDraftChanged(
        original: SimCardProfile,
        draftAlias: String,
        draftConfig: SimCardConfig
    ): Boolean {
        val normOrig = original.normalized()
        val normDraftCfg = draftConfig.normalized()
        return normOrig.customAlias != draftAlias.trim() || normOrig.config != normDraftCfg
    }

    fun formatLastSeen(lastSeenAtMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        return LAST_SEEN_FORMATTER.format(Instant.ofEpochMilli(lastSeenAtMs).atZone(zoneId))
    }
}
