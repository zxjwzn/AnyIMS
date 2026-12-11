package io.github.anyims.engine

import io.github.anyims.config.AutoDataSimConfig
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimState

/**
 * Trigger reason passed into [AutoDataSimPolicy.evaluate].
 */
enum class AutoDataTrigger {
    /** Cold start initialization of controller. */
    INIT,

    /** Active SIM / eSIM subscription change (insert, remove, eSIM switch, profile sync). */
    SIM_EVENT,

    /** System default data subscription changed (`ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED` / Settings). */
    DEFAULT_DATA_CHANGED,

    /** A slot's cellular-search-block state changed. */
    CELLULAR_BLOCK_CHANGED,

    /** User updated mode, priority order, or skip-blocked setting. */
    CONFIG_CHANGED,

    /** User explicitly requested an immediate apply ("立即应用"). */
    MANUAL_APPLY,

    /** All active calls returned to idle, resuming any deferred switch. */
    CALL_IDLE,

    /** Boot restoration phase (runs after SIM profile sync & cellular-block restore). */
    BOOT_RESTORE
}

/**
 * Pure-JVM representation of one currently active SIM/eSIM slot candidate for mobile data.
 */
data class ActiveDataCandidate(
    val slotId: Int,
    val subId: Int,
    val cardKey: String,
    val isCellularBlocked: Boolean = false
)

/**
 * Anti-thrash retry/cooldown tracker for repeated failed DDS switch attempts.
 */
data class AutoDataRetryState(
    val targetSubId: Int = -1,
    val consecutiveFailures: Int = 0,
    val lastAttemptElapsedMs: Long = 0L,
    val cooldownUntilElapsedMs: Long = 0L
) {
    companion object {
        val CLEAN = AutoDataRetryState()
    }
}

data class AutoDataEvaluationInput(
    val config: AutoDataSimConfig,
    val trigger: AutoDataTrigger,
    val activeCandidates: List<ActiveDataCandidate>,
    val hasUnresolvedActiveSlot: Boolean,
    val currentDefaultDataSubId: Int,
    val lastObservedActiveCardKeys: Set<String>?,
    val anyActiveCall: Boolean,
    val nowElapsedMs: Long,
    val retryState: AutoDataRetryState = AutoDataRetryState.CLEAN,
    val hasPendingDeferredSwitch: Boolean = false,
    /**
     * True when [SimProfileManager] has not finished applying a pending SIM/eSIM card switch or
     * [CellularSearchController] is actively applying/restoring a slot's cellular-block state.
     * Holds baseline so stale pre-switch slot cellular-block state can NEVER poison
     * `lastObservedActiveCardKeys` in [AutoDataSimMode.ON_SIM_CHANGE] mode.
     */
    val hasPendingProfileOrBlockTransition: Boolean = false
)

enum class AutoDataDecisionAction {
    /** Do not change system DDS. */
    NO_OP,

    /** An active slot is transiently loading identity; keep prior baseline and wait. */
    HOLD_TRANSIENT,

    /** Desired switch is deferred while a voice call is active (protects Cross-SIM calls). */
    DEFER_ACTIVE_CALL,

    /** Switch skipped due to retry backoff / anti-thrash cooldown after repeated failures. */
    COOLDOWN_SKIP,

    /** Invoke `setDefaultDataSubId(target.subId)` to switch system default data SIM. */
    SWITCH_DEFAULT_DATA
}

data class AutoDataEvaluationDecision(
    val action: AutoDataDecisionAction,
    val target: ActiveDataCandidate? = null,
    val skippedBlockedCardKeys: Set<String> = emptySet(),
    val newBaselineActiveCardKeys: Set<String>? = null,
    val simSetChanged: Boolean = false,
    val resultingState: AutoDataSimState,
    val resetRetryState: Boolean = false,
    val clearPendingDeferred: Boolean = false,
    val reason: String
)

/**
 * Pure-JVM decision engine for priority-based automatic default mobile-data SIM (DDS) switching.
 *
 * Design guarantees:
 * 1. Only cards explicitly listed in `config.priorityCardKeys` are candidates (prevents roaming shock).
 * 2. When `skipCellularBlockedCards` is enabled, cards whose slot is currently blocked by
 *    "禁止搜索信号" are skipped in favor of the next highest-priority eligible active card.
 * 3. Transient loading slots (`hasUnresolvedActiveSlot`) hold baseline & defer action until loaded.
 * 4. In [AutoDataSimMode.ON_SIM_CHANGE], switching ONLY fires when the active card set actually
 *    changes (insert/remove pSIM, enable/disable/switch eSIM, offline swap on boot), when resuming
 *    a call-deferred SIM change, or on explicit [AutoDataTrigger.MANUAL_APPLY] — never fighting
 *    subsequent manual DDS picks in system Settings.
 * 5. In [AutoDataSimMode.ALWAYS_ENFORCE], any drift away from the highest-priority eligible active
 *    card triggers enforcement with anti-thrash retry backoff & cooldown protection.
 * 6. Active voice calls defer automatic DDS switches so Cross-SIM VoWiFi calls never drop mid-call.
 */
object AutoDataSimPolicy {
    const val MIN_RETRY_INTERVAL_MS = 2_500L
    const val MAX_CONSECUTIVE_FAILURES = 3
    const val FAILURE_COOLDOWN_MS = 60_000L
    const val SELF_ECHO_SUPPRESS_WINDOW_MS = 1_500L
    const val MAX_TRANSIENT_RETRIES = 8
    const val TRANSIENT_RETRY_DELAY_MS = 650L

    /**
     * Returns `true` when [AutoDataSimController] should schedule a bounded follow-up evaluation
     * after receiving [AutoDataDecisionAction.HOLD_TRANSIENT] (prevents staying permanently stuck
     * in `TRANSIENT_SIM_LOADING` if a broadcast was coalesced or missed).
     */
    fun shouldScheduleTransientRetry(
        decision: AutoDataEvaluationDecision,
        consecutiveTransientRetries: Int
    ): Boolean {
        return decision.action == AutoDataDecisionAction.HOLD_TRANSIENT &&
            consecutiveTransientRetries < MAX_TRANSIENT_RETRIES
    }

    /**
     * Resolves the highest-priority eligible active card from [config] and [activeCandidates],
     * returning `(bestCandidate, skippedBlockedCardKeys)`.
     */
    fun selectBestCandidate(
        config: AutoDataSimConfig,
        activeCandidates: List<ActiveDataCandidate>
    ): Pair<ActiveDataCandidate?, Set<String>> {
        val norm = config.normalized()
        if (norm.priorityCardKeys.isEmpty() || activeCandidates.isEmpty()) {
            return null to emptySet()
        }

        // Map cardKey -> valid active candidate (lowest slotId wins deterministically if duplicate)
        val byKey = HashMap<String, ActiveDataCandidate>(activeCandidates.size)
        for (c in activeCandidates.sortedBy { it.slotId }) {
            val key = c.cardKey.trim()
            if (key.isEmpty() || c.slotId < 0 || c.subId < 0) continue
            if (!byKey.containsKey(key)) {
                byKey[key] = c.copy(cardKey = key)
            }
        }

        val skipped = LinkedHashSet<String>()
        for (priorityKey in norm.priorityCardKeys) {
            val candidate = byKey[priorityKey] ?: continue
            if (norm.skipCellularBlockedCards && candidate.isCellularBlocked) {
                skipped.add(priorityKey)
                continue
            }
            return candidate to skipped
        }
        return null to skipped
    }

    /**
     * Reorders [priorityCardKeys] by moving the element at [fromIndex] to [toIndex].
     * Returns an unchanged normalized list when indices are invalid or equal.
     */
    fun movePriorityItem(
        priorityCardKeys: List<String>,
        fromIndex: Int,
        toIndex: Int
    ): List<String> {
        val list = priorityCardKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) {
            return list
        }
        val moved = list.removeAt(fromIndex)
        list.add(toIndex, moved)
        return list
    }

    /**
     * Updates [retryState] after an attempted `setDefaultDataSubId(targetSubId)` call.
     */
    fun recordSwitchAttemptResult(
        prev: AutoDataRetryState,
        targetSubId: Int,
        succeeded: Boolean,
        nowElapsedMs: Long
    ): AutoDataRetryState {
        if (succeeded) {
            return AutoDataRetryState.CLEAN
        }
        val failures = if (prev.targetSubId == targetSubId) {
            prev.consecutiveFailures + 1
        } else {
            1
        }
        val cooldownUntil = if (failures >= MAX_CONSECUTIVE_FAILURES) {
            nowElapsedMs + FAILURE_COOLDOWN_MS
        } else {
            0L
        }
        return AutoDataRetryState(
            targetSubId = targetSubId,
            consecutiveFailures = failures,
            lastAttemptElapsedMs = nowElapsedMs,
            cooldownUntilElapsedMs = cooldownUntil
        )
    }

    /**
     * Returns `true` when an incoming `DEFAULT_DATA_CHANGED` notification is likely a self-echo
     * immediately following our own `setDefaultDataSubId(lastSwitchedSubId)` call.
     */
    fun isSelfEchoDefaultDataChange(
        currentDefaultDataSubId: Int,
        lastSelfSwitchedSubId: Int,
        lastSelfSwitchElapsedMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        if (lastSelfSwitchedSubId < 0 || lastSelfSwitchElapsedMs <= 0L) return false
        if (currentDefaultDataSubId != lastSelfSwitchedSubId) return false
        val elapsed = nowElapsedMs - lastSelfSwitchElapsedMs
        return elapsed in 0L until SELF_ECHO_SUPPRESS_WINDOW_MS
    }

    fun evaluate(input: AutoDataEvaluationInput): AutoDataEvaluationDecision {
        val config = input.config.normalized()
        val currentActiveSet = input.activeCandidates
            .mapNotNull { c -> c.cardKey.trim().takeIf { it.isNotEmpty() && c.slotId >= 0 && c.subId >= 0 } }
            .toSet()

        // 1. Transient SIM/eSIM loading slot OR in-flight profile/cellular-block transition:
        //    wait without mutating baseline or switching DDS so stale pre-switch slot state
        //    can NEVER poison `lastObservedActiveCardKeys`.
        if (input.hasUnresolvedActiveSlot || input.hasPendingProfileOrBlockTransition) {
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.HOLD_TRANSIENT,
                target = null,
                skippedBlockedCardKeys = emptySet(),
                newBaselineActiveCardKeys = null,
                simSetChanged = false,
                resultingState = if (config.mode == AutoDataSimMode.OFF) {
                    AutoDataSimState.DISABLED
                } else {
                    AutoDataSimState.TRANSIENT_SIM_LOADING
                },
                reason = if (input.hasPendingProfileOrBlockTransition) {
                    "pendingProfileOrBlockTransition(${input.trigger})"
                } else {
                    "transientUnresolvedActiveSlot(${input.trigger})"
                }
            )
        }

        val (bestCandidate, skippedBlocked) = selectBestCandidate(config, input.activeCandidates)

        // 2. Mode OFF: keep baseline up-to-date so future enabling starts cleanly; never switch.
        if (config.mode == AutoDataSimMode.OFF) {
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.NO_OP,
                target = bestCandidate,
                skippedBlockedCardKeys = skippedBlocked,
                newBaselineActiveCardKeys = currentActiveSet,
                simSetChanged = false,
                resultingState = AutoDataSimState.DISABLED,
                resetRetryState = true,
                clearPendingDeferred = true,
                reason = "modeOff"
            )
        }

        val simSetChanged = input.lastObservedActiveCardKeys != null &&
            currentActiveSet != input.lastObservedActiveCardKeys

        // 3. Determine whether this trigger is permitted to act under the selected mode.
        val triggerAllowsSwitch = when (config.mode) {
            AutoDataSimMode.OFF -> false
            AutoDataSimMode.ALWAYS_ENFORCE -> true
            AutoDataSimMode.ON_SIM_CHANGE -> {
                input.trigger == AutoDataTrigger.MANUAL_APPLY ||
                    simSetChanged ||
                    (input.trigger == AutoDataTrigger.CALL_IDLE && input.hasPendingDeferredSwitch)
            }
        }

        // 4. No priority match among currently active eligible cards
        if (bestCandidate == null) {
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.NO_OP,
                target = null,
                skippedBlockedCardKeys = skippedBlocked,
                newBaselineActiveCardKeys = currentActiveSet,
                simSetChanged = simSetChanged,
                resultingState = AutoDataSimState.IDLE_NO_PRIORITY_MATCH,
                resetRetryState = true,
                clearPendingDeferred = true,
                reason = if (skippedBlocked.isNotEmpty()) {
                    "allMatchingPriorityCardsBlocked"
                } else {
                    "noPriorityMatch"
                }
            )
        }

        // 5. System default data SIM already matches highest-priority eligible active card
        if (bestCandidate.subId == input.currentDefaultDataSubId) {
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.NO_OP,
                target = bestCandidate,
                skippedBlockedCardKeys = skippedBlocked,
                newBaselineActiveCardKeys = currentActiveSet,
                simSetChanged = simSetChanged,
                resultingState = AutoDataSimState.IDLE_MATCHED,
                resetRetryState = true,
                clearPendingDeferred = true,
                reason = "alreadyMatched(subId=${bestCandidate.subId})"
            )
        }

        // 6. Mode ON_SIM_CHANGE and no SIM-set change occurred -> respect current manual DDS choice
        if (!triggerAllowsSwitch) {
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.NO_OP,
                target = bestCandidate,
                skippedBlockedCardKeys = skippedBlocked,
                newBaselineActiveCardKeys = currentActiveSet,
                simSetChanged = false,
                resultingState = AutoDataSimState.IDLE_AWAITING_SIM_CHANGE,
                clearPendingDeferred = false,
                reason = "onSimChangeAwaitingChange(${input.trigger})"
            )
        }

        // 7. Active voice call guard: defer automatic switches until calls become idle so an
        //    ongoing Cross-SIM VoWiFi call is never interrupted mid-conversation.
        if (input.anyActiveCall && input.trigger != AutoDataTrigger.MANUAL_APPLY) {
            // Preserve prior baseline while deferred so ON_SIM_CHANGE still knows a SIM change
            // happened even if the process stays alive through multiple events before call idle.
            return AutoDataEvaluationDecision(
                action = AutoDataDecisionAction.DEFER_ACTIVE_CALL,
                target = bestCandidate,
                skippedBlockedCardKeys = skippedBlocked,
                newBaselineActiveCardKeys = null,
                simSetChanged = simSetChanged,
                resultingState = AutoDataSimState.DEFERRED_ACTIVE_CALL,
                reason = "deferredActiveCall(${input.trigger})"
            )
        }

        // 8. Anti-thrash retry / cooldown guard (bypassed on explicit user intent or new SIM set)
        val bypassRetryGuard = input.trigger == AutoDataTrigger.MANUAL_APPLY ||
            input.trigger == AutoDataTrigger.CONFIG_CHANGED ||
            simSetChanged
        if (!bypassRetryGuard && input.retryState.targetSubId == bestCandidate.subId) {
            val inCooldown = input.retryState.cooldownUntilElapsedMs > 0L &&
                input.nowElapsedMs < input.retryState.cooldownUntilElapsedMs
            val tooSoon = input.retryState.lastAttemptElapsedMs > 0L &&
                input.nowElapsedMs >= input.retryState.lastAttemptElapsedMs &&
                (input.nowElapsedMs - input.retryState.lastAttemptElapsedMs) < MIN_RETRY_INTERVAL_MS
            if (inCooldown || tooSoon) {
                return AutoDataEvaluationDecision(
                    action = AutoDataDecisionAction.COOLDOWN_SKIP,
                    target = bestCandidate,
                    skippedBlockedCardKeys = skippedBlocked,
                    newBaselineActiveCardKeys = currentActiveSet,
                    simSetChanged = simSetChanged,
                    resultingState = AutoDataSimState.COOLDOWN_ERROR,
                    reason = if (inCooldown) "retryCooldownActive" else "retryBackoffTooSoon"
                )
            }
        }

        // 9. Execute DDS switch!
        return AutoDataEvaluationDecision(
            action = AutoDataDecisionAction.SWITCH_DEFAULT_DATA,
            target = bestCandidate,
            skippedBlockedCardKeys = skippedBlocked,
            newBaselineActiveCardKeys = currentActiveSet,
            simSetChanged = simSetChanged,
            resultingState = AutoDataSimState.APPLYING,
            resetRetryState = bypassRetryGuard,
            clearPendingDeferred = true,
            reason = "switch(${input.trigger},simChanged=$simSetChanged,cur=${input.currentDefaultDataSubId}->${bestCandidate.subId})"
        )
    }
}
