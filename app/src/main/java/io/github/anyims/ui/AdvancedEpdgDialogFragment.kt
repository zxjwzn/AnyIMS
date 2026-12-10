package io.github.anyims.ui

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.databinding.DialogAdvancedEpdgBinding
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.SensitiveSlotAction
import io.github.anyims.ui.model.SlotConfigValidator
import io.github.anyims.ui.model.UiActionGuard

/**
 * Advanced ePDG / IMS APN / NAI / SMSC override editor dialog.
 *
 * Enforces real-time SlotConfigValidator checks, Reset to Auto Defaults,
 * unsaved-changes discard confirmation on cancel/back, rotation draft preservation,
 * and active-call confirmation when saving critical parameters during a call.
 */
class AdvancedEpdgDialogFragment : DialogFragment() {

    private var _binding: DialogAdvancedEpdgBinding? = null
    private val binding get() = _binding!!

    private var slotId: Int = 0
    private lateinit var originalConfig: AnyImsConfigStore.SlotConfig
    private val debouncer = ClickDebouncer(600L)
    private var confirmDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slotId = arguments?.getInt(ARG_SLOT_ID, 0)?.coerceIn(0, 1) ?: 0
        originalConfig = AnyImsConfigStore.load(requireContext().applicationContext, slotId)

        childFragmentManager.setFragmentResultListener(REQUEST_KEY_CALL_GUARD, this) { _, bundle ->
            val confirmed = bundle.getBoolean(ActiveCallGuardDialogFragment.RESULT_CONFIRMED, false)
            if (confirmed) {
                persistCurrentDraftAndFinish()
            }
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogAdvancedEpdgBinding.inflate(layoutInflater)
        isCancelable = false

        val epdgDraft = savedInstanceState?.getString(KEY_DRAFT_EPDG) ?: originalConfig.epdgHostOverride
        val apnDraft = savedInstanceState?.getString(KEY_DRAFT_APN) ?: originalConfig.apn
        val naiDraft = savedInstanceState?.getString(KEY_DRAFT_NAI) ?: originalConfig.naiOverride
        val smscDraft = savedInstanceState?.getString(KEY_DRAFT_SMSC) ?: originalConfig.smscOverride

        binding.etEpdgHost.setText(epdgDraft)
        binding.etImsApn.setText(apnDraft)
        binding.etNaiOverride.setText(naiDraft)
        binding.etSmscOverride.setText(smscDraft)

        val watcher: () -> Unit = { validateAndUpdateButtons() }
        binding.etEpdgHost.doAfterTextChanged { watcher() }
        binding.etImsApn.doAfterTextChanged { watcher() }
        binding.etNaiOverride.doAfterTextChanged { watcher() }
        binding.etSmscOverride.doAfterTextChanged { watcher() }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("${getString(R.string.dialog_epdg_title)}（SIM ${slotId + 1}）")
            .setView(binding.root)
            .setNeutralButton(R.string.action_reset_defaults, null)
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.onBackPressedDispatcher.addCallback(
            dialog,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    attemptCancelOrDismiss()
                }
            }
        )

        return dialog
    }

    override fun onStart() {
        super.onStart()
        val alert = dialog as? AlertDialog ?: return
        // Override button listeners after show() so invalid input or dirty state never auto-dismisses
        alert.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            if (!debouncer.tryAcquire("reset_epdg_defaults")) return@setOnClickListener
            val isAlreadyDefault = currentEpdg().trim().isEmpty() &&
                currentApn().trim() == "ims" &&
                currentNai().trim().isEmpty() &&
                currentSmsc().trim().isEmpty()
            if (isAlreadyDefault) {
                Toast.makeText(requireContext(), "已是默认配置", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.etEpdgHost.setText("")
            binding.etImsApn.setText("ims")
            binding.etNaiOverride.setText("")
            binding.etSmscOverride.setText("")
            validateAndUpdateButtons()
        }
        alert.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            if (!debouncer.tryAcquire("epdg_save")) return@setOnClickListener
            handleSaveClick()
        }
        alert.getButton(DialogInterface.BUTTON_NEGATIVE)?.setOnClickListener {
            if (!debouncer.tryAcquire("epdg_cancel")) return@setOnClickListener
            attemptCancelOrDismiss()
        }
        validateAndUpdateButtons()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            outState.putString(KEY_DRAFT_EPDG, currentEpdg())
            outState.putString(KEY_DRAFT_APN, currentApn())
            outState.putString(KEY_DRAFT_NAI, currentNai())
            outState.putString(KEY_DRAFT_SMSC, currentSmsc())
        }
    }

    override fun onDestroyView() {
        confirmDialog?.dismiss()
        confirmDialog = null
        super.onDestroyView()
        _binding = null
    }

    private fun currentEpdg(): String = _binding?.etEpdgHost?.text?.toString().orEmpty()
    private fun currentApn(): String = _binding?.etImsApn?.text?.toString().orEmpty()
    private fun currentNai(): String = _binding?.etNaiOverride?.text?.toString().orEmpty()
    private fun currentSmsc(): String = _binding?.etSmscOverride?.text?.toString().orEmpty()

    private fun validateAndUpdateButtons(): SlotConfigValidator.ValidationResult {
        val result = SlotConfigValidator.validate(
            epdgHost = currentEpdg(),
            apn = currentApn(),
            nai = currentNai(),
            smsc = currentSmsc()
        )
        _binding?.let { b ->
            applyFieldError(b.tilEpdgHost, result.epdgError)
            applyFieldError(b.tilImsApn, result.apnError)
            applyFieldError(b.tilNaiOverride, result.naiError)
            applyFieldError(b.tilSmscOverride, result.smscError)
        }
        (dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = result.isValid
        return result
    }

    private fun applyFieldError(til: TextInputLayout, error: String?) {
        if (error != null) {
            til.isErrorEnabled = true
            til.error = error
        } else {
            til.error = null
            til.isErrorEnabled = false
        }
    }

    private fun handleSaveClick() {
        val validation = validateAndUpdateButtons()
        if (!validation.isValid) {
            _binding?.let { b ->
                when {
                    validation.epdgError != null -> b.etEpdgHost.requestFocus()
                    validation.apnError != null -> b.etImsApn.requestFocus()
                    validation.naiError != null -> b.etNaiOverride.requestFocus()
                    validation.smscError != null -> b.etSmscOverride.requestFocus()
                }
            }
            return
        }

        val epdg = currentEpdg().trim()
        val apn = currentApn().trim().ifBlank { "ims" }
        val nai = currentNai().trim()
        val smsc = currentSmsc().trim()

        // Skip persistence and reconnect if nothing actually changed
        if (!UiActionGuard.hasAdvancedFieldsChanged(originalConfig, epdg, apn, nai, smsc)) {
            dismissAllowingStateLoss()
            return
        }

        val candidate = originalConfig.copy(
            epdgHostOverride = epdg,
            apn = apn,
            naiOverride = nai,
            smscOverride = smsc
        )
        val appCtx = requireContext().applicationContext
        val status = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
        val isCritical = UiActionGuard.hasCriticalConfigChanged(originalConfig, candidate)

        if (status.enabled && isCritical &&
            UiActionGuard.requiresActiveCallConfirmation(status.activeCalls, SensitiveSlotAction.CRITICAL_CONFIG_CHANGE)
        ) {
            childFragmentManager.showUnique(ActiveCallGuardDialogFragment.TAG) {
                ActiveCallGuardDialogFragment.newInstance(
                    requestKey = REQUEST_KEY_CALL_GUARD,
                    slotId = slotId,
                    activeCalls = status.activeCalls,
                    action = SensitiveSlotAction.CRITICAL_CONFIG_CHANGE
                )
            }
            return
        }

        persistCurrentDraftAndFinish()
    }

    private fun persistCurrentDraftAndFinish() {
        val epdg = currentEpdg().trim()
        val apn = currentApn().trim().ifBlank { "ims" }
        val nai = currentNai().trim()
        val smsc = currentSmsc().trim()
        val appCtx = requireContext().applicationContext
        val targetSlot = slotId

        // SharedPreferences.apply() updates in-memory state immediately and dispatches controller work async
        VoWiFiSessionManager.updateSlotConfig(appCtx, targetSlot) { cur ->
            cur.copy(
                epdgHostOverride = epdg,
                apn = apn,
                naiOverride = nai,
                smscOverride = smsc
            )
        }
        parentFragmentManager.setFragmentResult(
            RESULT_KEY_SAVED,
            bundleOf(ARG_SLOT_ID to targetSlot)
        )
        dismissAllowingStateLoss()
    }

    private fun attemptCancelOrDismiss() {
        val isDirty = UiActionGuard.hasAdvancedFieldsChanged(
            old = originalConfig,
            epdgHost = currentEpdg(),
            apn = currentApn(),
            nai = currentNai(),
            smsc = currentSmsc()
        )
        if (!isDirty) {
            dismissAllowingStateLoss()
            return
        }
        if (confirmDialog?.isShowing == true) return
        val alert = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_unsaved_title)
            .setMessage(R.string.dialog_unsaved_message)
            .setPositiveButton(R.string.action_discard) { _, _ ->
                dismissAllowingStateLoss()
            }
            .setNegativeButton(R.string.action_keep_editing, null)
            .create()
        alert.setOnDismissListener {
            if (confirmDialog === alert) {
                confirmDialog = null
            }
        }
        confirmDialog = alert
        alert.show()
    }

    companion object {
        const val TAG = "advanced_epdg_dialog"
        const val RESULT_KEY_SAVED = "result_advanced_epdg_saved"
        const val ARG_SLOT_ID = "arg_slot_id"

        private const val REQUEST_KEY_CALL_GUARD = "epdg_dialog_call_guard"
        private const val KEY_DRAFT_EPDG = "draft_epdg"
        private const val KEY_DRAFT_APN = "draft_apn"
        private const val KEY_DRAFT_NAI = "draft_nai"
        private const val KEY_DRAFT_SMSC = "draft_smsc"

        fun newInstance(slotId: Int): AdvancedEpdgDialogFragment {
            return AdvancedEpdgDialogFragment().apply {
                arguments = bundleOf(ARG_SLOT_ID to slotId)
            }
        }
    }
}
