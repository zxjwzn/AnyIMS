package io.github.anyims.ui

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.anyims.R
import io.github.anyims.ui.model.SensitiveSlotAction
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rotation-safe confirmation guard shown whenever activeCalls > 0 and the user attempts a
 * destructive slot action (DISABLE, RECONNECT, or CRITICAL_CONFIG_CHANGE).
 *
 * Results are delivered exclusively via FragmentResult so configuration changes never drop callbacks.
 */
class ActiveCallGuardDialogFragment : DialogFragment() {

    private val dispatched = AtomicBoolean(false)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val slotId = args.getInt(ARG_SLOT_ID, 0)
        val activeCalls = args.getInt(ARG_ACTIVE_CALLS, 1).coerceAtLeast(1)
        val actionName = args.getString(ARG_ACTION) ?: SensitiveSlotAction.DISABLE.name
        val action = runCatching { SensitiveSlotAction.valueOf(actionName) }
            .getOrDefault(SensitiveSlotAction.DISABLE)

        val messageRes = when (action) {
            SensitiveSlotAction.DISABLE -> R.string.dialog_call_guard_msg_disable
            SensitiveSlotAction.RECONNECT -> R.string.dialog_call_guard_msg_reconnect
            SensitiveSlotAction.CRITICAL_CONFIG_CHANGE -> R.string.dialog_call_guard_msg_config
        }

        return MaterialAlertDialogBuilder(requireContext())
            .setIcon(R.drawable.ic_warning)
            .setTitle(R.string.dialog_call_guard_title)
            .setMessage(getString(messageRes, slotId + 1, activeCalls))
            .setPositiveButton(R.string.dialog_call_guard_confirm) { _, _ ->
                dispatchResult(confirmed = true)
            }
            .setNegativeButton(R.string.action_cancel) { _, _ ->
                dispatchResult(confirmed = false)
            }
            .create()
    }

    override fun onStart() {
        super.onStart()
        val alert = dialog as? AlertDialog ?: return
        val errorColor = ContextCompat.getColor(requireContext(), R.color.status_error)
        alert.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(errorColor)
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        dispatchResult(confirmed = false)
    }

    private fun dispatchResult(confirmed: Boolean) {
        if (!dispatched.compareAndSet(false, true)) return
        val args = arguments ?: return
        val requestKey = args.getString(ARG_REQUEST_KEY) ?: return
        val resultBundle = bundleOf(
            RESULT_CONFIRMED to confirmed,
            RESULT_SLOT_ID to args.getInt(ARG_SLOT_ID, 0),
            RESULT_ACTION to (args.getString(ARG_ACTION) ?: SensitiveSlotAction.DISABLE.name)
        )
        args.getBundle(ARG_PAYLOAD)?.let { payload ->
            resultBundle.putBundle(RESULT_PAYLOAD, payload)
        }
        parentFragmentManager.setFragmentResult(requestKey, resultBundle)
    }

    companion object {
        const val TAG = "active_call_guard"

        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_SLOT_ID = "arg_slot_id"
        private const val ARG_ACTIVE_CALLS = "arg_active_calls"
        private const val ARG_ACTION = "arg_action"
        private const val ARG_PAYLOAD = "arg_payload"

        const val RESULT_CONFIRMED = "result_confirmed"
        const val RESULT_SLOT_ID = "result_slot_id"
        const val RESULT_ACTION = "result_action"
        const val RESULT_PAYLOAD = "result_payload"

        fun newInstance(
            requestKey: String,
            slotId: Int,
            activeCalls: Int,
            action: SensitiveSlotAction,
            payload: Bundle? = null
        ): ActiveCallGuardDialogFragment {
            return ActiveCallGuardDialogFragment().apply {
                arguments = bundleOf(
                    ARG_REQUEST_KEY to requestKey,
                    ARG_SLOT_ID to slotId,
                    ARG_ACTIVE_CALLS to activeCalls,
                    ARG_ACTION to action.name
                ).apply {
                    if (payload != null) putBundle(ARG_PAYLOAD, payload)
                }
            }
        }
    }
}
