package io.github.anyims.ui.model

import io.github.anyims.config.AnyImsConfigStore

/**
 * Actions on a VoWiFi slot that disrupt an active IMS transport and therefore
 * require explicit user confirmation while a voice call is in progress.
 */
enum class SensitiveSlotAction {
    DISABLE,
    RECONNECT,
    CRITICAL_CONFIG_CHANGE
}

enum class HealthSeverity {
    OK,
    WARNING,
    CRITICAL
}

data class HealthIssue(
    val code: String,
    val title: String,
    val detail: String,
    val severity: HealthSeverity,
    val actionHint: String
)

data class EnvironmentHealth(
    val isPrivilegedApp: Boolean,
    val hiddenApiExempt: Boolean,
    val hasModifyPhoneState: Boolean,
    val hasReadPrivilegedPhoneState: Boolean,
    val hasReadPhoneState: Boolean,
    val hasRecordAudio: Boolean,
    val overallSeverity: HealthSeverity,
    val canOperateVoWiFi: Boolean,
    val canPlaceVoiceCalls: Boolean,
    val issues: List<HealthIssue>,
    val summaryTitle: String,
    val summarySubtitle: String
)

/**
 * Pure-JVM per-key debouncer blocking rapid double-tap races on switches and action buttons.
 */
class ClickDebouncer(
    private val windowMs: Long = 600L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val lastActionTimestamps = HashMap<String, Long>()

    fun tryAcquire(actionKey: String): Boolean = synchronized(lock) {
        val now = clock()
        val last = lastActionTimestamps[actionKey]
        if (last != null && now >= last && (now - last) < windowMs) {
            return false
        }
        lastActionTimestamps[actionKey] = now
        true
    }

    fun reset(actionKey: String? = null) = synchronized(lock) {
        if (actionKey == null) {
            lastActionTimestamps.clear()
        } else {
            lastActionTimestamps.remove(actionKey)
        }
    }
}

/**
 * Pure-JVM UI interaction guards: active-call confirmation, config diffing, and privilege/permission health.
 */
object UiActionGuard {

    const val ISSUE_NOT_PRIVILEGED = "NOT_PRIVILEGED"
    const val ISSUE_MISSING_MODIFY_PHONE_STATE = "MISSING_MODIFY_PHONE_STATE"
    const val ISSUE_MISSING_READ_PRIVILEGED_PHONE_STATE = "MISSING_READ_PRIVILEGED_PHONE_STATE"
    const val ISSUE_HIDDEN_API_RESTRICTED = "HIDDEN_API_RESTRICTED"
    const val ISSUE_MISSING_READ_PHONE_STATE = "MISSING_READ_PHONE_STATE"
    const val ISSUE_MISSING_RECORD_AUDIO = "MISSING_RECORD_AUDIO"

    /**
     * Guards MaterialSwitch OnCheckedChangeListener against programmatic sync loops AND
     * Android View.restoreHierarchyState() callbacks (which fire while lifecycle is CREATED,
     * before STARTED, and can overwrite duplicated included switch IDs across SIM cards).
     */
    fun canProcessUserSwitchChange(
        isBindingUi: Boolean,
        isLifecycleAtLeastStarted: Boolean
    ): Boolean = !isBindingUi && isLifecycleAtLeastStarted

    /**
     * Returns true whenever [activeCalls] > 0 and [action] would drop or interrupt the active IMS session.
     */
    fun requiresActiveCallConfirmation(activeCalls: Int, action: SensitiveSlotAction): Boolean {
        if (activeCalls <= 0) return false
        return when (action) {
            SensitiveSlotAction.DISABLE,
            SensitiveSlotAction.RECONNECT,
            SensitiveSlotAction.CRITICAL_CONFIG_CHANGE -> true
        }
    }

    /**
     * Mirrors VoWiFiSlotController.onConfigUpdated() critical change detection:
     * returns true if modifying these fields requires tearing down and rebuilding ePDG/SIP.
     */
    fun hasCriticalConfigChanged(
        old: AnyImsConfigStore.SlotConfig,
        new: AnyImsConfigStore.SlotConfig
    ): Boolean {
        val oldApn = old.apn.trim().ifBlank { "ims" }
        val newApn = new.apn.trim().ifBlank { "ims" }
        return old.enabled != new.enabled ||
            old.epdgHostOverride.trim() != new.epdgHostOverride.trim() ||
            oldApn != newApn ||
            old.naiOverride.trim() != new.naiOverride.trim() ||
            old.vpnBypassBindUnderlying != new.vpnBypassBindUnderlying ||
            old.mockLoopbackMode != new.mockLoopbackMode
    }

    /**
     * Returns true if any persisted configuration field differs between [old] and [draft].
     */
    fun hasUnsavedChanges(
        old: AnyImsConfigStore.SlotConfig,
        draft: AnyImsConfigStore.SlotConfig
    ): Boolean {
        val oldApn = old.apn.trim().ifBlank { "ims" }
        val draftApn = draft.apn.trim().ifBlank { "ims" }
        return old.enabled != draft.enabled ||
            old.allowCrossSim != draft.allowCrossSim ||
            old.allowSameSimCellular != draft.allowSameSimCellular ||
            old.vpnBypassBindUnderlying != draft.vpnBypassBindUnderlying ||
            old.epdgHostOverride.trim() != draft.epdgHostOverride.trim() ||
            oldApn != draftApn ||
            old.naiOverride.trim() != draft.naiOverride.trim() ||
            old.smscOverride.trim() != draft.smscOverride.trim() ||
            old.mockLoopbackMode != draft.mockLoopbackMode
    }

    /**
     * Convenience dirty-check for AdvancedEpdgDialogFragment text fields.
     */
    fun hasAdvancedFieldsChanged(
        old: AnyImsConfigStore.SlotConfig,
        epdgHost: String,
        apn: String,
        nai: String,
        smsc: String
    ): Boolean {
        val oldApn = old.apn.trim().ifBlank { "ims" }
        val draftApn = apn.trim()
        return old.epdgHostOverride.trim() != epdgHost.trim() ||
            oldApn != draftApn ||
            old.naiOverride.trim() != nai.trim() ||
            old.smscOverride.trim() != smsc.trim()
    }

    /**
     * Evaluates privileged system install flags and runtime permissions into actionable UI state.
     */
    fun evaluateEnvironmentHealth(
        isPrivilegedApp: Boolean,
        hiddenApiExempt: Boolean = true,
        hasModifyPhoneState: Boolean,
        hasReadPrivilegedPhoneState: Boolean = hasModifyPhoneState,
        hasReadPhoneState: Boolean = true,
        hasRecordAudio: Boolean = true
    ): EnvironmentHealth {
        val issues = mutableListOf<HealthIssue>()

        if (!isPrivilegedApp) {
            issues += HealthIssue(
                code = ISSUE_NOT_PRIVILEGED,
                title = "未通过 Root 模块安装",
                detail = "需刷入 Root 模块并重启",
                severity = HealthSeverity.CRITICAL,
                actionHint = "刷入模块并重启"
            )
        }
        if (!hasModifyPhoneState) {
            issues += HealthIssue(
                code = ISSUE_MISSING_MODIFY_PHONE_STATE,
                title = "缺少电话配置权限",
                detail = "模块权限白名单未生效",
                severity = HealthSeverity.CRITICAL,
                actionHint = "检查模块后重启"
            )
        }
        if (!hasReadPrivilegedPhoneState) {
            issues += HealthIssue(
                code = ISSUE_MISSING_READ_PRIVILEGED_PHONE_STATE,
                title = "缺少 SIM 鉴权权限",
                detail = "无法读取 SIM 鉴权信息",
                severity = HealthSeverity.CRITICAL,
                actionHint = "检查模块后重启"
            )
        }
        if (!hiddenApiExempt) {
            issues += HealthIssue(
                code = ISSUE_HIDDEN_API_RESTRICTED,
                title = "系统隐藏接口受限",
                detail = "部分系统调用可能受阻",
                severity = HealthSeverity.WARNING,
                actionHint = "检查模块状态"
            )
        }
        if (!hasReadPhoneState) {
            issues += HealthIssue(
                code = ISSUE_MISSING_READ_PHONE_STATE,
                title = "缺少手机状态权限",
                detail = "无法显示运营商名称",
                severity = HealthSeverity.WARNING,
                actionHint = "点击授权"
            )
        }
        if (!hasRecordAudio) {
            issues += HealthIssue(
                code = ISSUE_MISSING_RECORD_AUDIO,
                title = "缺少麦克风权限",
                detail = "语音通话需要麦克风",
                severity = HealthSeverity.WARNING,
                actionHint = "点击授权"
            )
        }

        val overall = when {
            issues.any { it.severity == HealthSeverity.CRITICAL } -> HealthSeverity.CRITICAL
            issues.any { it.severity == HealthSeverity.WARNING } -> HealthSeverity.WARNING
            else -> HealthSeverity.OK
        }

        val canOperate = isPrivilegedApp && hasModifyPhoneState && hasReadPrivilegedPhoneState
        val canVoice = canOperate && hasRecordAudio

        val (title, subtitle) = when (overall) {
            HealthSeverity.OK -> "环境正常" to "特权与权限均已就绪"
            HealthSeverity.WARNING -> {
                val warnTitles = issues.joinToString("、") { it.title }
                "缺少 ${issues.size} 项权限" to warnTitles
            }
            HealthSeverity.CRITICAL -> {
                val critCount = issues.count { it.severity == HealthSeverity.CRITICAL }
                "特权未就绪（缺 $critCount 项）" to issues.first { it.severity == HealthSeverity.CRITICAL }.detail
            }
        }

        return EnvironmentHealth(
            isPrivilegedApp = isPrivilegedApp,
            hiddenApiExempt = hiddenApiExempt,
            hasModifyPhoneState = hasModifyPhoneState,
            hasReadPrivilegedPhoneState = hasReadPrivilegedPhoneState,
            hasReadPhoneState = hasReadPhoneState,
            hasRecordAudio = hasRecordAudio,
            overallSeverity = overall,
            canOperateVoWiFi = canOperate,
            canPlaceVoiceCalls = canVoice,
            issues = issues,
            summaryTitle = title,
            summarySubtitle = subtitle
        )
    }
}
