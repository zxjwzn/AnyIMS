package io.github.anyims.ui

import android.Manifest
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import io.github.anyims.R
import io.github.anyims.databinding.SheetPermissionGuideBinding
import io.github.anyims.ui.model.ClickDebouncer

/**
 * Live audit BottomSheet checking PRIVILEGED flag, hiddenApi exemption, privileged permissions,
 * and runtime permissions, with one-tap runtime grant and permanent-denial fallback to App Settings.
 */
class PermissionGuideBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetPermissionGuideBinding? = null
    private val binding get() = _binding!!

    private val debouncer = ClickDebouncer(600L)

    private val requestRuntimePermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val ctx = context ?: return@registerForActivityResult
        PermissionPromptPrefs.markRequested(ctx, results.keys)
        refreshAudit()
        notifyParentUpdated()

        val deniedPerms = results.filterValues { !it }.keys
        if (deniedPerms.isNotEmpty()) {
            val anyPermanent = deniedPerms.any { perm ->
                !shouldShowRequestPermissionRationale(perm)
            }
            _binding?.let { b ->
                b.tvPermFeedback.isVisible = true
                b.tvPermFeedback.text = if (anyPermanent) {
                    getString(R.string.sheet_perm_denied_permanently)
                } else {
                    "语音通话需要麦克风权限，可重试或去系统设置开启"
                }
            }
        } else {
            _binding?.tvPermFeedback?.isVisible = false
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetPermissionGuideBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyBottomNavInsetsPadding()

        binding.btnPermGuideClose.setOnClickListener {
            dismissAllowingStateLoss()
        }

        binding.btnGrantRuntimePerms.setOnClickListener {
            if (!debouncer.tryAcquire("perm_grant_runtime")) return@setOnClickListener
            handleGrantRuntimePermissionsClick()
        }

        binding.btnOpenAppSettings.setOnClickListener {
            if (!debouncer.tryAcquire("perm_open_settings")) return@setOnClickListener
            val opened = openAppDetailsSettings(requireContext())
            if (!opened) {
                binding.tvPermFeedback.isVisible = true
                binding.tvPermFeedback.text = "无法打开系统设置，请手动前往应用权限开启"
            }
        }

        refreshAudit()
    }

    override fun onResume() {
        super.onResume()
        refreshAudit()
    }

    override fun onDismiss(dialog: DialogInterface) {
        notifyParentUpdated()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun handleGrantRuntimePermissionsClick() {
        val ctx = context ?: return
        val health = UiEnvironmentChecker.inspect(ctx)
        val missingRuntime = buildList {
            if (!health.hasRecordAudio) add(Manifest.permission.RECORD_AUDIO)
            if (!health.hasReadPhoneState) add(Manifest.permission.READ_PHONE_STATE)
        }
        if (missingRuntime.isEmpty()) {
            refreshAudit()
            return
        }

        val allPermanentlyDenied = missingRuntime.all { perm ->
            PermissionPromptPrefs.wasRequested(ctx, perm) && !shouldShowRequestPermissionRationale(perm)
        }
        if (allPermanentlyDenied) {
            binding.tvPermFeedback.isVisible = true
            binding.tvPermFeedback.text = getString(R.string.sheet_perm_denied_permanently)
            return
        }

        PermissionPromptPrefs.markRequested(ctx, missingRuntime)
        requestRuntimePermsLauncher.launch(missingRuntime.toTypedArray())
    }

    private fun refreshAudit() {
        val b = _binding ?: return
        val ctx = context ?: return
        val health = UiEnvironmentChecker.inspect(ctx)

        bindCheckRow(b.ivCheckPrivileged, b.tvStatusPrivileged, health.isPrivilegedApp, isCritical = true)
        bindCheckRow(b.ivCheckHiddenApi, b.tvStatusHiddenApi, health.hiddenApiExempt, isCritical = false)
        bindCheckRow(b.ivCheckModifyPhone, b.tvStatusModifyPhone, health.hasModifyPhoneState, isCritical = true)
        bindCheckRow(b.ivCheckReadPrivPhone, b.tvStatusReadPrivPhone, health.hasReadPrivilegedPhoneState, isCritical = true)
        bindCheckRow(b.ivCheckReadPhone, b.tvStatusReadPhone, health.hasReadPhoneState, isCritical = false)
        bindCheckRow(b.ivCheckRecordAudio, b.tvStatusRecordAudio, health.hasRecordAudio, isCritical = false)

        val needsRootGuide = !health.isPrivilegedApp ||
            !health.hasModifyPhoneState ||
            !health.hasReadPrivilegedPhoneState ||
            !health.hiddenApiExempt
        b.cardRootInstallGuide.isVisible = needsRootGuide

        val missingRuntime = !health.hasRecordAudio || !health.hasReadPhoneState
        b.btnGrantRuntimePerms.isEnabled = missingRuntime
        b.btnGrantRuntimePerms.text = if (missingRuntime) {
            getString(R.string.sheet_perm_grant_mic)
        } else {
            "权限已就绪"
        }

        if (!missingRuntime) {
            b.tvPermFeedback.isVisible = false
        }
    }

    private fun bindCheckRow(
        iconView: ImageView,
        statusView: TextView,
        ok: Boolean,
        isCritical: Boolean
    ) {
        val ctx = iconView.context
        if (ok) {
            val color = ContextCompat.getColor(ctx, R.color.status_success)
            iconView.setImageResource(R.drawable.ic_check_circle)
            iconView.imageTintList = ColorStateList.valueOf(color)
            statusView.text = getString(R.string.sheet_perm_status_granted)
            statusView.setTextColor(color)
        } else {
            val colorRes = if (isCritical) R.color.status_error else R.color.status_warning
            val iconRes = if (isCritical) R.drawable.ic_error else R.drawable.ic_warning
            val color = ContextCompat.getColor(ctx, colorRes)
            iconView.setImageResource(iconRes)
            iconView.imageTintList = ColorStateList.valueOf(color)
            statusView.text = getString(R.string.sheet_perm_status_missing)
            statusView.setTextColor(color)
        }
    }

    private fun notifyParentUpdated() {
        if (isAdded) {
            parentFragmentManager.setFragmentResult(RESULT_KEY_UPDATED, Bundle.EMPTY)
        }
    }

    companion object {
        const val TAG = "permission_guide_sheet"
        const val RESULT_KEY_UPDATED = "result_permission_guide_updated"

        fun newInstance(): PermissionGuideBottomSheet = PermissionGuideBottomSheet()
    }
}
