package io.github.anyims.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.engine.CellularBlockSnapshot
import io.github.anyims.engine.CellularBlockState
import io.github.anyims.engine.CellularSearchPolicy
import io.github.anyims.engine.CellularToggleWarning
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.net.NetworkEnvironmentMonitor

/**
 * UI state mapping, safety evaluation, and Material 3 confirmation dialog builder
 * for per-SIM "禁止搜索信号" toggles on [HomeFragment] (L1).
 */
internal object CellularBlockUiHelper {

    sealed class EnableDecision {
        object Proceed : EnableDecision()
        object NoSim : EnableDecision()
        object NotPrivileged : EnableDecision()
        object ActiveCall : EnableDecision()
        data class ConfirmDialog(
            @param:StringRes val titleRes: Int,
            @param:StringRes val messageRes: Int
        ) : EnableDecision()
    }

    fun isSwitchChecked(snapshot: CellularBlockSnapshot): Boolean = when (snapshot.state) {
        CellularBlockState.BLOCKED_MODEM,
        CellularBlockState.BLOCKED_RADIO_OFF,
        CellularBlockState.BLOCKED_PLMN -> true
        CellularBlockState.APPLYING,
        CellularBlockState.PENDING_CALL_IDLE,
        CellularBlockState.ACTIVE_NORMAL -> snapshot.desiredDisabled
        CellularBlockState.UNSUPPORTED -> false
    }

    fun canToggleSwitch(
        simPresent: Boolean,
        config: AnyImsConfigStore.SlotConfig,
        snapshot: CellularBlockSnapshot
    ): Boolean {
        return (simPresent || config.disableCellularSearch || snapshot.desiredDisabled) &&
            snapshot.state != CellularBlockState.APPLYING
    }

    @StringRes
    fun homeStatusTextRes(state: CellularBlockState): Int? = when (state) {
        CellularBlockState.ACTIVE_NORMAL -> null
        CellularBlockState.APPLYING -> R.string.home_cell_block_state_applying
        CellularBlockState.BLOCKED_MODEM -> R.string.home_cell_block_state_modem
        CellularBlockState.BLOCKED_RADIO_OFF -> R.string.home_cell_block_state_radio_off
        CellularBlockState.BLOCKED_PLMN -> R.string.home_cell_block_state_plmn
        CellularBlockState.PENDING_CALL_IDLE -> R.string.home_cell_block_state_pending_call
        CellularBlockState.UNSUPPORTED -> R.string.home_cell_block_state_unsupported
    }

    fun evaluateEnableDecision(context: Context, slotId: Int): EnableDecision {
        val appCtx = context.applicationContext
        val simMap = UiSimHelper.loadActiveSimInfoMap(appCtx)
        val simInfo = UiSimHelper.forSlot(appCtx, slotId, simMap)
        if (!simInfo.isPresent) {
            return EnableDecision.NoSim
        }

        val health = UiEnvironmentChecker.inspect(appCtx)
        if (!health.isPrivilegedApp || !health.hasModifyPhoneState) {
            return EnableDecision.NotPrivileged
        }

        val status = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
        val targetSubId = when {
            simInfo.subId >= 0 -> simInfo.subId
            status.subId >= 0 -> status.subId
            else -> SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        val defaultDataSubId = NetworkEnvironmentMonitor.currentSnapshot.defaultDataSubId
        val activeCallsOnSlot = effectiveActiveCallsForSlot(appCtx, status, targetSubId)
        val otherActiveSlotIds = simMap.keys.filter { it != slotId }
        val otherBlockedSlotIds = otherActiveSlotIds.filter { otherSlot ->
            val snap = VoWiFiSessionManager.getCellularBlockSnapshot(appCtx, otherSlot)
            snap.isActivelyBlocked || snap.desiredDisabled
        }.toSet()

        return when (
            CellularSearchPolicy.evaluateEnableWarning(
                targetSlotId = slotId,
                targetSubId = targetSubId,
                defaultDataSubId = defaultDataSubId,
                activeCallsOnSlot = activeCallsOnSlot,
                otherActiveSlotIds = otherActiveSlotIds,
                otherBlockedSlotIds = otherBlockedSlotIds
            )
        ) {
            CellularToggleWarning.ACTIVE_CALL -> EnableDecision.ActiveCall
            CellularToggleWarning.DEFAULT_DATA_SIM -> EnableDecision.ConfirmDialog(
                titleRes = R.string.dialog_cell_block_dds_title,
                messageRes = R.string.dialog_cell_block_dds_message
            )
            CellularToggleWarning.LAST_ACTIVE_CELLULAR_SIM -> EnableDecision.ConfirmDialog(
                titleRes = R.string.dialog_cell_block_last_sim_title,
                messageRes = R.string.dialog_cell_block_last_sim_message
            )
            CellularToggleWarning.NONE -> EnableDecision.Proceed
        }
    }

    fun buildConfirmDialog(
        context: Context,
        @StringRes titleRes: Int,
        @StringRes messageRes: Int,
        onConfirm: () -> Unit,
        onCancel: () -> Unit,
        onDismissed: () -> Unit
    ): AlertDialog {
        var confirmed = false
        val dialog = MaterialAlertDialogBuilder(context)
            .setIcon(R.drawable.ic_warning)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setPositiveButton(R.string.dialog_cell_block_confirm) { _, _ ->
                confirmed = true
                onConfirm()
            }
            .setNegativeButton(R.string.action_cancel) { _, _ ->
                onCancel()
            }
            .setOnCancelListener {
                onCancel()
            }
            .setOnDismissListener {
                onDismissed()
                if (!confirmed) {
                    onCancel()
                }
            }
            .create()
        dialog.show()
        val warnColor = ContextCompat.getColor(context, R.color.status_error)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(warnColor)
        return dialog
    }

    fun resultSnackbarMessage(
        context: Context,
        disable: Boolean,
        result: CellularBlockSnapshot
    ): String {
        return when {
            result.state == CellularBlockState.UNSUPPORTED -> {
                if (result.lastError.isNotBlank()) {
                    context.getString(R.string.slot_detail_cell_block_unsupported_reason, result.lastError)
                } else {
                    context.getString(R.string.slot_detail_cell_block_state_unsupported)
                }
            }
            result.state == CellularBlockState.PENDING_CALL_IDLE ->
                context.getString(R.string.slot_detail_cell_block_state_pending_call)
            disable && result.isActivelyBlocked ->
                context.getString(R.string.slot_detail_cell_block_enabled_snackbar)
            !disable && result.state == CellularBlockState.ACTIVE_NORMAL ->
                context.getString(R.string.slot_detail_cell_block_disabled_snackbar)
            result.lastError.isNotBlank() ->
                result.lastError
            disable ->
                context.getString(R.string.slot_detail_cell_block_enabled_snackbar)
            else ->
                context.getString(R.string.slot_detail_cell_block_disabled_snackbar)
        }
    }

    @SuppressLint("MissingPermission")
    private fun effectiveActiveCallsForSlot(
        appCtx: Context,
        status: SlotStatusSnapshot,
        targetSubId: Int
    ): Int {
        if (status.activeCalls > 0) return status.activeCalls
        if (targetSubId < 0) return 0
        return try {
            val tm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return 0
            val callState = tm.createForSubscriptionId(targetSubId).callStateForSubscription
            if (callState != TelephonyManager.CALL_STATE_IDLE) 1 else 0
        } catch (_: Throwable) {
            0
        }
    }
}
