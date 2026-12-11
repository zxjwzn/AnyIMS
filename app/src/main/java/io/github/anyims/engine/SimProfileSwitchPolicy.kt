package io.github.anyims.engine

import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimCardProfile
import java.util.Locale

/**
 * Pure-JVM representation of a SIM/eSIM subscription observed from Android Telephony.
 */
data class ObservedSubscription(
    val slotId: Int,
    val subId: Int,
    val iccId: String = "",
    val imsi: String = "",
    val displayName: String = "",
    val carrierName: String = "",
    val mcc: String = "",
    val mnc: String = "",
    val isEmbedded: Boolean = false,
    val allowSubIdFallback: Boolean = false
) {
    val isActiveInSlot: Boolean
        get() = slotId >= 0

    fun resolveCardKey(): String? = SimCardIdentity.buildCardKey(
        iccId = iccId,
        imsi = imsi,
        subId = subId,
        allowSubIdFallback = allowSubIdFallback
    )
}

/**
 * Deterministic outcome produced by [SimProfileSwitchPolicy.evaluateSlot].
 */
enum class SlotSwitchActionType {
    /**
     * Slot is transiently empty or SIM identity (ICCID/IMSI) has not finished loading yet.
     * Preserves previous card profile and slot binding without thrashing config.
     */
    HOLD_TRANSIENT_EMPTY,

    /**
     * Global `autoSwitchBySimProfile` is OFF: refresh/remember card metadata only, do NOT
     * overwrite slot config or trigger runtime VoWiFi/cellular switches.
     */
    SYNC_METADATA_ONLY,

    /**
     * First-time upgrade migration: slot had no `boundCardKey` and detected card had no saved
     * profile yet -> seed card profile from existing legacy `s{slot}_*` config seamlessly.
     */
    MIGRATE_FROM_LEGACY_SLOT,

    /**
     * Same card remains bound to this slot -> refresh metadata with no disruptive runtime switch.
     */
    KEEP_CURRENT_CARD,

    /**
     * Slot switched to a previously unseen card -> preserve previous card config, initialize new
     * card with [SimCardConfig.SAFE_DEFAULT], and apply to slot.
     */
    APPLY_NEW_CARD_DEFAULTS,

    /**
     * Slot switched to a previously remembered card (on same or different slot) -> preserve
     * previous card config, load remembered config, and apply to slot.
     */
    APPLY_REMEMBERED_CARD,

    /**
     * Card switched while an active call is in progress on this slot -> preserve profiles and
     * defer destructive runtime apply until calls become idle.
     */
    DEFER_ACTIVE_CALL
}

/**
 * Exact runtime reconciliation order between VoWiFi and cellular search blocking.
 */
enum class RuntimeApplyOrder {
    NONE,
    VOWIFI_ONLY,
    CELLULAR_ONLY,
    /** Tear down VoWiFi cleanly first, then restore cellular search (e.g. VOXI -> Holafly). */
    DISABLE_VOWIFI_THEN_RESTORE_CELLULAR,
    /** Tear down VoWiFi first, then block cellular search. */
    DISABLE_VOWIFI_THEN_BLOCK_CELLULAR,
    /**
     * Block cellular search BEFORE enabling/reconnecting VoWiFi (e.g. Holafly -> VOXI),
     * preserving EPS/IMSI DETACH ordering for HSS MT SMS/call routing.
     */
    BLOCK_CELLULAR_THEN_ENABLE_VOWIFI,
    /** Restore cellular search, then enable/update VoWiFi. */
    RESTORE_CELLULAR_THEN_ENABLE_VOWIFI
}

/**
 * Immutable decision describing store mutations and runtime actions for one physical slot.
 */
data class SlotSwitchDecision(
    val slotId: Int,
    val action: SlotSwitchActionType,
    val targetCardKey: String?,
    val previousBoundCardKey: String?,
    val newBoundCardKey: String?,
    val updatedPreviousProfile: SimCardProfile?,
    val updatedTargetProfile: SimCardProfile?,
    val targetSlotConfig: SimCardConfig?,
    val applyOrder: RuntimeApplyOrder,
    val shouldSuspendStaleVoWifi: Boolean = false
) {
    val shouldApplyRuntime: Boolean
        get() = applyOrder != RuntimeApplyOrder.NONE &&
            (action == SlotSwitchActionType.APPLY_NEW_CARD_DEFAULTS ||
                action == SlotSwitchActionType.APPLY_REMEMBERED_CARD)
}

enum class ConfigMutationTargetAction {
    /** Safe to mirror `AnyImsConfigStore` changes into [targetCardKey] (`boundCardKey`). */
    UPDATE_BOUND_PROFILE,
    /** Slot has never been bound yet -> schedule async profile sync without overwriting any card. */
    SCHEDULE_SYNC_UNBOUND,
    /** Live card differs from boundCardKey -> NEVER overwrite new card or rebind `boundCardKey`. */
    IGNORE_CARD_MISMATCH
}

data class ConfigMutationDecision(
    val action: ConfigMutationTargetAction,
    val targetCardKey: String? = null,
    val shouldScheduleSync: Boolean = false
)

data class ApplyReconcileDecision(
    val shouldPersistRevertToProfile: Boolean,
    val shouldScheduleTransientRetry: Boolean
)

/**
 * Pure-JVM policy engine governing per-SIM/eSIM auto-memory, legacy migration, safe-default
 * switching, transient empty-slot handling, active-call deferral, apply ordering, and inactive
 * downloaded eSIM pre-discovery.
 */
object SimProfileSwitchPolicy {

    /**
     * Decides whether a failed VoWiFi or cellular-block runtime apply should overwrite the card's
     * saved profile in `SimProfileStore` or instead preserve the saved profile and schedule a
     * bounded retry.
     *
     * During an automatic SIM/eSIM card switch (`isCardSwitch == true`), a transient
     * [EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM] (e.g., EasyEUICC mid-switch subscription reset)
     * must NEVER permanently flip the user's saved `enabled=true` profile to `false`.
     */
    fun decidePostApplyReconcile(
        isCardSwitch: Boolean,
        voWifiOutcomeStatus: EnableSlotStatus?,
        cellularState: CellularBlockState?
    ): ApplyReconcileDecision {
        val voWifiPermanentReject = voWifiOutcomeStatus == EnableSlotStatus.REJECTED_UNSUPPORTED_CARRIER
        val voWifiTransientFail = voWifiOutcomeStatus == EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM
        val cellularPermanentReject = cellularState == CellularBlockState.UNSUPPORTED

        if (!isCardSwitch) {
            return ApplyReconcileDecision(
                shouldPersistRevertToProfile = voWifiPermanentReject || voWifiTransientFail || cellularPermanentReject,
                shouldScheduleTransientRetry = false
            )
        }

        return ApplyReconcileDecision(
            shouldPersistRevertToProfile = voWifiPermanentReject || cellularPermanentReject,
            shouldScheduleTransientRetry = voWifiTransientFail
        )
    }

    /**
     * Decides whether a raw `AnyImsConfigStore` slot mutation may safely mirror into a card
     * profile without corrupting an incoming/unapplied card during `DEFER_ACTIVE_CALL`,
     * pre-debounce switch windows, or `autoSwitchEnabled == false`.
     */
    fun decideConfigMutationTarget(
        boundCardKey: String?,
        liveActiveCardKey: String?,
        autoSwitchEnabled: Boolean,
        isDeferredForActiveCall: Boolean
    ): ConfigMutationDecision {
        val bound = boundCardKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ConfigMutationDecision(
                action = ConfigMutationTargetAction.SCHEDULE_SYNC_UNBOUND,
                targetCardKey = null,
                shouldScheduleSync = true
            )
        val live = liveActiveCardKey?.trim()?.takeIf { it.isNotEmpty() }
        if (live == null || live == bound) {
            return ConfigMutationDecision(
                action = ConfigMutationTargetAction.UPDATE_BOUND_PROFILE,
                targetCardKey = bound,
                shouldScheduleSync = false
            )
        }
        // Live active card differs from boundCardKey!
        // NEVER write AnyImsConfigStore into liveActiveCardKey and NEVER rebind boundCardKey.
        if (isDeferredForActiveCall) {
            // Active call is still running on the previously bound card.
            return ConfigMutationDecision(
                action = ConfigMutationTargetAction.UPDATE_BOUND_PROFILE,
                targetCardKey = bound,
                shouldScheduleSync = false
            )
        }
        return ConfigMutationDecision(
            action = ConfigMutationTargetAction.IGNORE_CARD_MISMATCH,
            targetCardKey = null,
            shouldScheduleSync = autoSwitchEnabled
        )
    }

    private val TRANSIENT_CARRIER_NAMES = setOf(
        "无服务",
        "没有服务",
        "仅限紧急呼叫",
        "只能拨打紧急求助电话",
        "正在搜索",
        "正在搜索服务",
        "no service",
        "emergency calls only",
        "searching for service",
        "wifi call",
        "wi-fi calling",
        "vowifi"
    )

    /**
     * Strips transient radio status strings (e.g. `"无服务"`, `"只能拨打紧急求助电话"`,
     * `"No service"`) so card metadata stays clean even when cellular search is blocked.
     */
    fun sanitizeCarrierName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (trimmed.lowercase(Locale.ROOT) in TRANSIENT_CARRIER_NAMES) return ""
        return trimmed
    }

    /**
     * Computes the exact runtime apply order when transitioning a slot from [from] to [to].
     *
     * When [isCardSwitch] is `true`, even identical `enabled = true` settings across two different
     * cards must re-apply CarrierConfig override & reconnect VoWiFi for the new `subId` (and
     * enforce cellular blocking first when `to.disableCellularSearch == true`).
     */
    fun decideApplyOrder(
        from: SimCardConfig,
        to: SimCardConfig,
        isCardSwitch: Boolean = false
    ): RuntimeApplyOrder {
        val normFrom = from.normalized()
        val normTo = to.normalized()

        if (isCardSwitch) {
            return when {
                normTo.enabled && normTo.disableCellularSearch ->
                    RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI

                normTo.enabled && !normTo.disableCellularSearch -> {
                    if (normFrom.disableCellularSearch) {
                        RuntimeApplyOrder.RESTORE_CELLULAR_THEN_ENABLE_VOWIFI
                    } else {
                        RuntimeApplyOrder.VOWIFI_ONLY
                    }
                }

                !normTo.enabled && normTo.disableCellularSearch -> {
                    if (normFrom.enabled) {
                        RuntimeApplyOrder.DISABLE_VOWIFI_THEN_BLOCK_CELLULAR
                    } else {
                        RuntimeApplyOrder.CELLULAR_ONLY
                    }
                }

                // Target: VoWiFi OFF & cellular search ON
                else -> when {
                    normFrom.enabled && normFrom.disableCellularSearch ->
                        RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR
                    normFrom.enabled ->
                        RuntimeApplyOrder.VOWIFI_ONLY
                    normFrom.disableCellularSearch ->
                        RuntimeApplyOrder.CELLULAR_ONLY
                    else ->
                        RuntimeApplyOrder.NONE
                }
            }
        }

        val cellChanged = normFrom.disableCellularSearch != normTo.disableCellularSearch
        val voWifiEnableChanged = normFrom.enabled != normTo.enabled
        val voWifiParamsChanged = normFrom.allowCrossSim != normTo.allowCrossSim ||
            normFrom.allowSameSimCellular != normTo.allowSameSimCellular ||
            normFrom.vpnBypassBindUnderlying != normTo.vpnBypassBindUnderlying ||
            normFrom.epdgHostOverride != normTo.epdgHostOverride ||
            normFrom.apn != normTo.apn ||
            normFrom.naiOverride != normTo.naiOverride ||
            normFrom.smscOverride != normTo.smscOverride ||
            normFrom.mockLoopbackMode != normTo.mockLoopbackMode

        val voWifiNeedsAction = voWifiEnableChanged || (normTo.enabled && voWifiParamsChanged)

        if (!cellChanged && !voWifiNeedsAction) {
            return RuntimeApplyOrder.NONE
        }
        if (!cellChanged) {
            return RuntimeApplyOrder.VOWIFI_ONLY
        }
        if (!voWifiNeedsAction) {
            return RuntimeApplyOrder.CELLULAR_ONLY
        }

        return when {
            !normTo.enabled && !normTo.disableCellularSearch ->
                RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR
            !normTo.enabled && normTo.disableCellularSearch ->
                RuntimeApplyOrder.DISABLE_VOWIFI_THEN_BLOCK_CELLULAR
            normTo.enabled && normTo.disableCellularSearch ->
                RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI
            else ->
                RuntimeApplyOrder.RESTORE_CELLULAR_THEN_ENABLE_VOWIFI
        }
    }

    /**
     * Returns true when switching from [from] to [to] would disturb an active call (toggling
     * VoWiFi, toggling cellular search block, or changing critical VoWiFi tunnel parameters).
     */
    fun isDestructiveDuringCall(
        from: SimCardConfig,
        to: SimCardConfig,
        isCardSwitch: Boolean
    ): Boolean {
        val normFrom = from.normalized()
        val normTo = to.normalized()
        if (normFrom.disableCellularSearch != normTo.disableCellularSearch) return true
        if (normFrom.enabled != normTo.enabled) return true
        if (isCardSwitch && (normFrom.enabled || normTo.enabled)) return true
        if (normTo.enabled && (
                normFrom.epdgHostOverride != normTo.epdgHostOverride ||
                    normFrom.apn != normTo.apn ||
                    normFrom.naiOverride != normTo.naiOverride ||
                    normFrom.vpnBypassBindUnderlying != normTo.vpnBypassBindUnderlying ||
                    normFrom.mockLoopbackMode != normTo.mockLoopbackMode
                )
        ) {
            return true
        }
        return false
    }

    /**
     * Merges freshly observed telephony metadata into an existing [SimCardProfile] (or constructs
     * a new profile with [initialConfig]) without clobbering `customAlias`, `config`, or good
     * prior carrier metadata with transient `"无服务"` placeholders.
     */
    fun mergeProfileMetadata(
        cardKey: String,
        observed: ObservedSubscription,
        existing: SimCardProfile?,
        initialConfig: SimCardConfig,
        nowMs: Long,
        isActiveObservation: Boolean
    ): SimCardProfile {
        val incomingDisplay = observed.displayName.trim()
        val incomingCarrier = sanitizeCarrierName(observed.carrierName)
        val incomingMcc = observed.mcc.trim()
        val incomingMnc = observed.mnc.trim()
        val incomingTail = SimCardIdentity.extractIccidTail(observed.iccId)

        if (existing == null) {
            return SimCardProfile(
                cardKey = cardKey,
                customAlias = "",
                displayName = incomingDisplay,
                carrierName = incomingCarrier,
                mcc = incomingMcc,
                mnc = incomingMnc,
                iccidTail = incomingTail,
                isEmbedded = observed.isEmbedded,
                lastSlotId = if (isActiveObservation) observed.slotId else -1,
                lastSubId = observed.subId,
                lastSeenAtMs = if (isActiveObservation) nowMs else 0L,
                config = initialConfig.normalized()
            ).normalized()
        }

        return existing.copy(
            displayName = incomingDisplay.ifBlank { existing.displayName },
            carrierName = incomingCarrier.ifBlank { existing.carrierName },
            mcc = incomingMcc.ifBlank { existing.mcc },
            mnc = incomingMnc.ifBlank { existing.mnc },
            iccidTail = incomingTail.ifBlank { existing.iccidTail },
            isEmbedded = existing.isEmbedded || observed.isEmbedded,
            lastSlotId = if (isActiveObservation) observed.slotId else existing.lastSlotId,
            lastSubId = if (observed.subId >= 0) observed.subId else existing.lastSubId,
            lastSeenAtMs = if (isActiveObservation) maxOf(existing.lastSeenAtMs, nowMs) else existing.lastSeenAtMs
        ).normalized()
    }

    /**
     * Evaluates a single physical SIM slot given current telephony observation, stored profiles,
     * current `s{slot}_*` config, prior `boundCardKey`, active call count, and auto-switch flag.
     */
    fun evaluateSlot(
        slotId: Int,
        observed: ObservedSubscription?,
        boundCardKey: String?,
        existingProfiles: Map<String, SimCardProfile>,
        currentSlotConfig: SimCardConfig,
        autoSwitchEnabled: Boolean,
        activeCallsOnSlot: Int,
        nowMs: Long
    ): SlotSwitchDecision {
        val normalizedCurrent = currentSlotConfig.normalized()
        val normalizedBound = boundCardKey?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedKey = observed?.takeIf { it.isActiveInSlot }?.resolveCardKey()

        // 1. Transient empty / unready slot during eSIM switch (subId < 0 or missing ICCID+IMSI):
        //    NEVER overwrite previous card profile and NEVER clear boundCardKey.
        if (observed == null || !observed.isActiveInSlot || resolvedKey == null) {
            val slotAbsent = observed == null || !observed.isActiveInSlot
            return SlotSwitchDecision(
                slotId = slotId,
                action = SlotSwitchActionType.HOLD_TRANSIENT_EMPTY,
                targetCardKey = null,
                previousBoundCardKey = normalizedBound,
                newBoundCardKey = normalizedBound,
                updatedPreviousProfile = null,
                updatedTargetProfile = null,
                targetSlotConfig = null,
                applyOrder = RuntimeApplyOrder.NONE,
                shouldSuspendStaleVoWifi = slotAbsent && normalizedCurrent.enabled && activeCallsOnSlot <= 0
            )
        }

        val existingTarget = existingProfiles[resolvedKey]

        // 2. First-time upgrade migration: slot had NO boundCardKey yet AND card has NO profile yet.
        //    Seed this card's profile from existing legacy `s{slot}_*` config so current user
        //    settings (e.g. VOXI enabled=true + disableCellularSearch=true) are preserved seamlessly.
        if (normalizedBound == null && existingTarget == null) {
            val migrated = mergeProfileMetadata(
                cardKey = resolvedKey,
                observed = observed,
                existing = null,
                initialConfig = normalizedCurrent,
                nowMs = nowMs,
                isActiveObservation = true
            )
            return SlotSwitchDecision(
                slotId = slotId,
                action = SlotSwitchActionType.MIGRATE_FROM_LEGACY_SLOT,
                targetCardKey = resolvedKey,
                previousBoundCardKey = null,
                newBoundCardKey = resolvedKey,
                updatedPreviousProfile = null,
                updatedTargetProfile = migrated,
                targetSlotConfig = migrated.config,
                applyOrder = RuntimeApplyOrder.NONE
            )
        }

        // 3. Same card remains bound to this slot: refresh metadata and preserve config.
        if (normalizedBound == resolvedKey) {
            val refreshed = if (existingTarget != null) {
                mergeProfileMetadata(
                    cardKey = resolvedKey,
                    observed = observed,
                    existing = existingTarget,
                    initialConfig = existingTarget.config,
                    nowMs = nowMs,
                    isActiveObservation = true
                )
            } else {
                // Defensive recovery if profile entry was missing while boundCardKey existed
                mergeProfileMetadata(
                    cardKey = resolvedKey,
                    observed = observed,
                    existing = null,
                    initialConfig = normalizedCurrent,
                    nowMs = nowMs,
                    isActiveObservation = true
                )
            }
            return SlotSwitchDecision(
                slotId = slotId,
                action = SlotSwitchActionType.KEEP_CURRENT_CARD,
                targetCardKey = resolvedKey,
                previousBoundCardKey = normalizedBound,
                newBoundCardKey = resolvedKey,
                updatedPreviousProfile = null,
                updatedTargetProfile = refreshed,
                targetSlotConfig = refreshed.config,
                applyOrder = RuntimeApplyOrder.NONE
            )
        }

        // 4. Card differs from boundCardKey (or slot was unbound and detected a remembered card).
        //    First check global auto-switch setting.
        if (!autoSwitchEnabled) {
            val targetProfile = mergeProfileMetadata(
                cardKey = resolvedKey,
                observed = observed,
                existing = existingTarget,
                initialConfig = SimCardConfig.SAFE_DEFAULT,
                nowMs = nowMs,
                isActiveObservation = true
            )
            return SlotSwitchDecision(
                slotId = slotId,
                action = SlotSwitchActionType.SYNC_METADATA_ONLY,
                targetCardKey = resolvedKey,
                previousBoundCardKey = normalizedBound,
                newBoundCardKey = normalizedBound,
                updatedPreviousProfile = null,
                updatedTargetProfile = targetProfile,
                targetSlotConfig = null,
                applyOrder = RuntimeApplyOrder.NONE
            )
        }

        // Preserve previous bound card's authoritative saved profile under old cardKey without
        // clobbering it with `normalizedCurrent` (which may reflect manual edits made while
        // `autoSwitchEnabled` was temporarily turned off on another card).
        val updatedPrev = if (normalizedBound != null) {
            existingProfiles[normalizedBound]
        } else {
            null
        }

        val isRemembered = existingTarget != null
        val targetConfig = existingTarget?.config?.normalized() ?: SimCardConfig.SAFE_DEFAULT
        val targetProfile = mergeProfileMetadata(
            cardKey = resolvedKey,
            observed = observed,
            existing = existingTarget,
            initialConfig = targetConfig,
            nowMs = nowMs,
            isActiveObservation = true
        )

        // 5. Active call guard: defer destructive runtime apply while calls > 0 on this slot.
        if (activeCallsOnSlot > 0 && isDestructiveDuringCall(normalizedCurrent, targetConfig, isCardSwitch = true)) {
            return SlotSwitchDecision(
                slotId = slotId,
                action = SlotSwitchActionType.DEFER_ACTIVE_CALL,
                targetCardKey = resolvedKey,
                previousBoundCardKey = normalizedBound,
                newBoundCardKey = normalizedBound,
                updatedPreviousProfile = updatedPrev,
                updatedTargetProfile = targetProfile,
                targetSlotConfig = null,
                applyOrder = RuntimeApplyOrder.NONE
            )
        }

        val order = decideApplyOrder(
            from = normalizedCurrent,
            to = targetConfig,
            isCardSwitch = true
        )
        return SlotSwitchDecision(
            slotId = slotId,
            action = if (isRemembered) {
                SlotSwitchActionType.APPLY_REMEMBERED_CARD
            } else {
                SlotSwitchActionType.APPLY_NEW_CARD_DEFAULTS
            },
            targetCardKey = resolvedKey,
            previousBoundCardKey = normalizedBound,
            newBoundCardKey = resolvedKey,
            updatedPreviousProfile = updatedPrev,
            updatedTargetProfile = targetProfile,
            targetSlotConfig = targetConfig,
            applyOrder = order
        )
    }

    /**
     * Reconciles pre-discovered inactive / downloaded eSIMs & historical subscriptions into the
     * profile map with [SimCardConfig.SAFE_DEFAULT] while respecting user-deleted tombstones
     * ([dismissedCardKeys]) and never overwriting active card profiles.
     */
    fun reconcileInactiveSubscriptions(
        observedInactive: List<ObservedSubscription>,
        existingProfiles: Map<String, SimCardProfile>,
        activeCardKeys: Set<String>,
        dismissedCardKeys: Set<String>,
        nowMs: Long
    ): Map<String, SimCardProfile> {
        val result = LinkedHashMap<String, SimCardProfile>(existingProfiles)
        for (sub in observedInactive) {
            if (sub.isActiveInSlot) continue
            // Inactive pre-discovery strictly requires ICCID or IMSI (never subId fallback)
            val cardKey = SimCardIdentity.buildCardKey(
                iccId = sub.iccId,
                imsi = sub.imsi,
                subId = sub.subId,
                allowSubIdFallback = false
            ) ?: continue
            if (cardKey in activeCardKeys) continue
            if (cardKey in dismissedCardKeys) continue

            val existing = result[cardKey]
            val merged = mergeProfileMetadata(
                cardKey = cardKey,
                observed = sub,
                existing = existing,
                initialConfig = SimCardConfig.SAFE_DEFAULT,
                nowMs = nowMs,
                isActiveObservation = false
            )
            result[cardKey] = merged
        }
        return result
    }
}
