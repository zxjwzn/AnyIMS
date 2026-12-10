package io.github.anyims.ui

import android.app.Dialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardProfile
import io.github.anyims.databinding.SheetSimProfileEditBinding
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.SensitiveSlotAction
import io.github.anyims.ui.model.SimProfileUiMapper
import io.github.anyims.ui.model.SlotConfigValidator
import io.github.anyims.ui.model.UiActionGuard

/**
 * L3 Modal BottomSheet for editing a remembered SIM/eSIM profile's custom alias and full config.
 *
 * Enforces real-time [SlotConfigValidator] checks, unsaved-change discard confirmation,
 * rotation draft preservation, and active-call / DDS / last-SIM safety guards when saving
 * a card that is currently active in a slot.
 */
class SimProfileEditBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetSimProfileEditBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)

    private var cardKey: String = ""
    private var originalProfile: SimCardProfile? = null
    private var isBindingUi: Boolean = false
    private var isSaving: Boolean = false
    private var advancedExpanded: Boolean = false

    private var unsavedConfirmDialog: AlertDialog? = null
    private var cellularConfirmDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cardKey = arguments?.getString(ARG_CARD_KEY).orEmpty().trim()
        val appCtx = requireContext().applicationContext
        originalProfile = if (cardKey.isNotEmpty()) {
            SimProfileManager.getProfile(appCtx, cardKey)
        } else {
            null
        }

        childFragmentManager.setFragmentResultListener(REQUEST_KEY_CALL_GUARD, this) { _, bundle ->
            val confirmed = bundle.getBoolean(ActiveCallGuardDialogFragment.RESULT_CONFIRMED, false)
            if (!confirmed) return@setFragmentResultListener
            val slotId = bundle.getInt(ActiveCallGuardDialogFragment.RESULT_SLOT_ID, -1)
            if (slotId in 0..1) {
                evaluateAndSaveActiveCard(
                    activeSlotId = slotId,
                    skipCallGuard = true,
                    skipCellConfirm = false
                )
            }
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val sheetDialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        isCancelable = false
        sheetDialog.setCanceledOnTouchOutside(false)
        @Suppress("DEPRECATION")
        sheetDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sheetDialog.onBackPressedDispatcher.addCallback(
            sheetDialog,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    attemptCancelOrDismiss()
                }
            }
        )
        return sheetDialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetSimProfileEditBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyActionBarInsets()

        val profile = originalProfile
        if (profile == null) {
            dismissAllowingStateLoss()
            return
        }

        val appCtx = requireContext().applicationContext
        val activeSlotId = SimProfileManager.getSnapshot(appCtx).activeSlotFor(profile.cardKey)
        val itemUi = SimProfileUiMapper.mapItem(profile, activeSlotId)

        binding.tvEditTitle.text = itemUi.displayTitle
        UiBadgeStyle.applyChip(binding.chipEditStatus, itemUi.statusBadge, itemUi.statusTone)
        binding.tvEditSubtitle.text = "${itemUi.typeBadge} · ${itemUi.subtitle}"
        binding.tvEditApplyHint.text = if (activeSlotId != null) {
            getString(R.string.sheet_sim_edit_hint_active, activeSlotId + 1)
        } else {
            getString(R.string.sheet_sim_edit_hint_inactive)
        }

        val initialAlias = savedInstanceState?.getString(KEY_DRAFT_ALIAS) ?: profile.customAlias
        val initialConfig = if (savedInstanceState != null) {
            SimCardConfig(
                enabled = savedInstanceState.getBoolean(KEY_DRAFT_ENABLED, profile.config.enabled),
                disableCellularSearch = savedInstanceState.getBoolean(
                    KEY_DRAFT_DISABLE_CELL,
                    profile.config.disableCellularSearch
                ),
                allowCrossSim = savedInstanceState.getBoolean(
                    KEY_DRAFT_CROSS_SIM,
                    profile.config.allowCrossSim
                ),
                allowSameSimCellular = savedInstanceState.getBoolean(
                    KEY_DRAFT_SAME_SIM,
                    profile.config.allowSameSimCellular
                ),
                vpnBypassBindUnderlying = savedInstanceState.getBoolean(
                    KEY_DRAFT_VPN_BYPASS,
                    profile.config.vpnBypassBindUnderlying
                ),
                epdgHostOverride = savedInstanceState.getString(
                    KEY_DRAFT_EPDG,
                    profile.config.epdgHostOverride
                ).orEmpty(),
                apn = savedInstanceState.getString(KEY_DRAFT_APN, profile.config.apn).orEmpty(),
                naiOverride = savedInstanceState.getString(
                    KEY_DRAFT_NAI,
                    profile.config.naiOverride
                ).orEmpty(),
                smscOverride = savedInstanceState.getString(
                    KEY_DRAFT_SMSC,
                    profile.config.smscOverride
                ).orEmpty(),
                mockLoopbackMode = savedInstanceState.getBoolean(
                    KEY_DRAFT_MOCK,
                    profile.config.mockLoopbackMode
                )
            )
        } else {
            profile.config.normalized()
        }

        advancedExpanded = savedInstanceState?.getBoolean(KEY_ADV_EXPANDED)
            ?: SimProfileUiMapper.hasAdvancedOverrides(initialConfig)

        bindInitialFormValues(initialAlias, initialConfig)
        setupFormInteractions()
        applyAdvancedExpandedUi()
        validateAndUpdateUi()
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = sheetDialog.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return
        BottomSheetBehavior.from(bottomSheet).apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            val cfg = currentDraftConfig()
            outState.putString(KEY_DRAFT_ALIAS, currentAlias())
            outState.putBoolean(KEY_DRAFT_ENABLED, cfg.enabled)
            outState.putBoolean(KEY_DRAFT_DISABLE_CELL, cfg.disableCellularSearch)
            outState.putBoolean(KEY_DRAFT_CROSS_SIM, cfg.allowCrossSim)
            outState.putBoolean(KEY_DRAFT_SAME_SIM, cfg.allowSameSimCellular)
            outState.putBoolean(KEY_DRAFT_VPN_BYPASS, cfg.vpnBypassBindUnderlying)
            outState.putBoolean(KEY_DRAFT_MOCK, cfg.mockLoopbackMode)
            outState.putString(KEY_DRAFT_EPDG, currentEpdg())
            outState.putString(KEY_DRAFT_APN, currentApn())
            outState.putString(KEY_DRAFT_NAI, currentNai())
            outState.putString(KEY_DRAFT_SMSC, currentSmsc())
            outState.putBoolean(KEY_ADV_EXPANDED, advancedExpanded)
        }
    }

    override fun onDestroyView() {
        unsavedConfirmDialog?.dismiss()
        unsavedConfirmDialog = null
        cellularConfirmDialog?.dismiss()
        cellularConfirmDialog = null
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    private fun applyActionBarInsets() {
        val actionBar = binding.layoutEditActionBar
        val initialBottom = actionBar.paddingBottom
        val initialLeft = actionBar.paddingLeft
        val initialRight = actionBar.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(actionBar) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // BottomSheetDialog already resizes its window above the IME; adding ime.bottom
            // again would double-count keyboard height and collapse the scrollable form body.
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) ||
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
            v.updatePadding(
                left = initialLeft + bars.left,
                right = initialRight + bars.right,
                bottom = if (imeVisible) initialBottom else initialBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(actionBar)
    }

    private fun bindInitialFormValues(alias: String, config: SimCardConfig) {
        isBindingUi = true
        binding.etEditAlias.setText(alias)
        bindSwitchInitial(binding.switchEditVowifi, config.enabled)
        bindSwitchInitial(binding.switchEditDisableCellular, config.disableCellularSearch)
        bindSwitchInitial(binding.switchEditCrossSim, config.allowCrossSim)
        bindSwitchInitial(binding.switchEditVpnBypass, config.vpnBypassBindUnderlying)
        bindSwitchInitial(binding.switchEditSameSim, config.allowSameSimCellular)
        bindSwitchInitial(binding.switchEditMock, config.mockLoopbackMode)
        binding.etEditEpdg.setText(config.epdgHostOverride)
        binding.etEditApn.setText(config.apn)
        binding.etEditNai.setText(config.naiOverride)
        binding.etEditSmsc.setText(config.smscOverride)
        isBindingUi = false
    }

    private fun bindSwitchInitial(sw: MaterialSwitch, checked: Boolean) {
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = checked
        sw.setOnCheckedChangeListener { _, _ ->
            if (!UiActionGuard.canProcessUserSwitchChange(
                    isBindingUi = isBindingUi,
                    isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
            ) {
                return@setOnCheckedChangeListener
            }
            hideFeedback()
        }
    }

    private fun setupFormInteractions() {
        binding.rowEditVowifi.setOnClickListener {
            if (!isSaving) binding.switchEditVowifi.toggle()
        }
        binding.rowEditDisableCellular.setOnClickListener {
            if (!isSaving) binding.switchEditDisableCellular.toggle()
        }
        binding.rowEditCrossSim.setOnClickListener {
            if (!isSaving) binding.switchEditCrossSim.toggle()
        }
        binding.rowEditVpnBypass.setOnClickListener {
            if (!isSaving) binding.switchEditVpnBypass.toggle()
        }
        binding.rowEditSameSim.setOnClickListener {
            if (!isSaving) binding.switchEditSameSim.toggle()
        }
        binding.rowEditMock.setOnClickListener {
            if (!isSaving) binding.switchEditMock.toggle()
        }

        binding.rowEditAdvancedToggle.setOnClickListener {
            advancedExpanded = !advancedExpanded
            applyAdvancedExpandedUi()
        }

        binding.btnEditResetAdvanced.setOnClickListener {
            if (!debouncer.tryAcquire("sim_edit_reset_adv") || isSaving) return@setOnClickListener
            val isAlreadyDefault = currentEpdg().trim().isEmpty() &&
                currentApn().trim() == "ims" &&
                currentNai().trim().isEmpty() &&
                currentSmsc().trim().isEmpty()
            if (isAlreadyDefault) {
                Toast.makeText(requireContext(), R.string.sheet_sim_edit_already_default, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.etEditEpdg.setText("")
            binding.etEditApn.setText("ims")
            binding.etEditNai.setText("")
            binding.etEditSmsc.setText("")
            validateAndUpdateUi()
        }

        val textWatcher: () -> Unit = {
            if (!isBindingUi) {
                hideFeedback()
                validateAndUpdateUi()
            }
        }
        binding.etEditAlias.doAfterTextChanged { if (!isBindingUi) hideFeedback() }
        binding.etEditEpdg.doAfterTextChanged { textWatcher() }
        binding.etEditApn.doAfterTextChanged { textWatcher() }
        binding.etEditNai.doAfterTextChanged { textWatcher() }
        binding.etEditSmsc.doAfterTextChanged { textWatcher() }

        binding.btnEditClose.setOnClickListener {
            if (!debouncer.tryAcquire("sim_edit_close")) return@setOnClickListener
            attemptCancelOrDismiss()
        }
        binding.btnEditCancel.setOnClickListener {
            if (!debouncer.tryAcquire("sim_edit_cancel")) return@setOnClickListener
            attemptCancelOrDismiss()
        }
        binding.btnEditSave.setOnClickListener {
            if (!debouncer.tryAcquire("sim_edit_save")) return@setOnClickListener
            handleSaveClick()
        }
    }

    private fun applyAdvancedExpandedUi() {
        val b = _binding ?: return
        b.layoutEditAdvancedFields.isVisible = advancedExpanded
        b.tvEditAdvancedToggleLabel.setText(
            if (advancedExpanded) R.string.sheet_sim_edit_collapse else R.string.sheet_sim_edit_expand
        )
    }

    private fun validateAndUpdateUi(): SlotConfigValidator.ValidationResult {
        val result = SlotConfigValidator.validate(
            epdgHost = currentEpdg(),
            apn = currentApn(),
            nai = currentNai(),
            smsc = currentSmsc()
        )
        _binding?.let { b ->
            applyFieldError(b.tilEditEpdg, result.epdgError)
            applyFieldError(b.tilEditApn, result.apnError)
            applyFieldError(b.tilEditNai, result.naiError)
            applyFieldError(b.tilEditSmsc, result.smscError)
            b.tvEditAdvancedSummary.text = SimProfileUiMapper.formatAdvancedSummary(currentDraftConfig())
            b.btnEditSave.isEnabled = result.isValid && !isSaving
        }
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
        if (isSaving) return
        val orig = originalProfile ?: run {
            dismissAllowingStateLoss()
            return
        }

        val validation = validateAndUpdateUi()
        if (!validation.isValid) {
            if (!advancedExpanded) {
                advancedExpanded = true
                applyAdvancedExpandedUi()
            }
            _binding?.let { b ->
                when {
                    validation.epdgError != null -> b.etEditEpdg.requestFocus()
                    validation.apnError != null -> b.etEditApn.requestFocus()
                    validation.naiError != null -> b.etEditNai.requestFocus()
                    validation.smscError != null -> b.etEditSmsc.requestFocus()
                }
            }
            return
        }

        val draftAlias = currentAlias().trim()
        val draftConfig = currentDraftConfig().normalized()
        if (!SimProfileUiMapper.hasProfileDraftChanged(orig, draftAlias, draftConfig)) {
            dismissAllowingStateLoss()
            return
        }

        val appCtx = requireContext().applicationContext
        val activeSlotId = SimProfileManager.getSnapshot(appCtx).activeSlotFor(orig.cardKey)
        if (activeSlotId != null && activeSlotId in 0..1) {
            evaluateAndSaveActiveCard(
                activeSlotId = activeSlotId,
                skipCallGuard = false,
                skipCellConfirm = false
            )
        } else {
            executeSave(applyIfActive = false)
        }
    }

    private fun evaluateAndSaveActiveCard(
        activeSlotId: Int,
        skipCallGuard: Boolean,
        skipCellConfirm: Boolean
    ) {
        if (isSaving || !isAdded || _binding == null) return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val draftConfig = currentDraftConfig().normalized()
        val liveSlotCfg = AnyImsConfigStore.load(appCtx, activeSlotId)
        val liveStatus = VoWiFiSessionManager.getSlotStatus(appCtx, activeSlotId)
        val candidateSlotCfg = draftConfig.toSlotConfig(activeSlotId)

        // 1. Check privilege when turning VoWiFi ON for an active slot
        if (!liveSlotCfg.enabled && draftConfig.enabled) {
            val health = UiEnvironmentChecker.inspect(appCtx)
            if (!health.canOperateVoWiFi) {
                showFeedback(getString(R.string.home_not_privileged_toast))
                return
            }
        }

        // 2. Hard-blocking checks when turning Disable Cellular Search ON for an active slot
        val enablingCellBlock = !liveSlotCfg.disableCellularSearch && draftConfig.disableCellularSearch
        val cellDecision = if (enablingCellBlock) {
            CellularBlockUiHelper.evaluateEnableDecision(appCtx, activeSlotId)
        } else {
            null
        }
        when (cellDecision) {
            CellularBlockUiHelper.EnableDecision.NoSim -> {
                showFeedback(getString(R.string.home_no_sim_toast))
                return
            }
            CellularBlockUiHelper.EnableDecision.NotPrivileged -> {
                showFeedback(getString(R.string.home_not_privileged_toast))
                return
            }
            CellularBlockUiHelper.EnableDecision.ActiveCall -> {
                showFeedback(getString(R.string.slot_detail_cell_block_active_call_snackbar))
                return
            }
            else -> Unit
        }

        // 3. Active-call guard when disabling VoWiFi or changing critical parameters mid-call
        if (!skipCallGuard) {
            val sensitiveAction = when {
                liveStatus.enabled && !draftConfig.enabled -> SensitiveSlotAction.DISABLE
                liveStatus.enabled && draftConfig.enabled &&
                    UiActionGuard.hasCriticalConfigChanged(liveSlotCfg, candidateSlotCfg) ->
                    SensitiveSlotAction.CRITICAL_CONFIG_CHANGE
                else -> null
            }
            if (sensitiveAction != null &&
                UiActionGuard.requiresActiveCallConfirmation(liveStatus.activeCalls, sensitiveAction)
            ) {
                childFragmentManager.showUnique(ActiveCallGuardDialogFragment.TAG) {
                    ActiveCallGuardDialogFragment.newInstance(
                        requestKey = REQUEST_KEY_CALL_GUARD,
                        slotId = activeSlotId,
                        activeCalls = liveStatus.activeCalls,
                        action = sensitiveAction
                    )
                }
                return
            }
        }

        // 4. DDS / Last-SIM confirmation dialog when enabling cellular search block
        if (!skipCellConfirm && cellDecision is CellularBlockUiHelper.EnableDecision.ConfirmDialog) {
            if (cellularConfirmDialog?.isShowing == true) return
            cellularConfirmDialog = CellularBlockUiHelper.buildConfirmDialog(
                context = ctx,
                titleRes = cellDecision.titleRes,
                messageRes = cellDecision.messageRes,
                onConfirm = {
                    evaluateAndSaveActiveCard(
                        activeSlotId = activeSlotId,
                        skipCallGuard = true,
                        skipCellConfirm = true
                    )
                },
                onCancel = {},
                onDismissed = {
                    cellularConfirmDialog = null
                }
            )
            return
        }

        executeSave(applyIfActive = true)
    }

    private fun executeSave(applyIfActive: Boolean) {
        val orig = originalProfile ?: return
        val appCtx = requireContext().applicationContext
        val draftAlias = currentAlias().trim()
        val draftConfig = currentDraftConfig().normalized()

        isSaving = true
        _binding?.let { b ->
            b.btnEditSave.isEnabled = false
            b.btnEditCancel.isEnabled = false
            b.btnEditClose.isEnabled = false
        }
        hideFeedback()

        UiExecutors.actionExecutor.execute {
            val outcomeResult = try {
                val latestBase = SimProfileManager.getProfile(appCtx, orig.cardKey) ?: orig
                val updated = latestBase.copy(
                    customAlias = draftAlias,
                    config = draftConfig
                ).normalized()
                Result.success(
                    SimProfileManager.saveProfile(
                        context = appCtx,
                        profile = updated,
                        applyIfActive = applyIfActive
                    )
                )
            } catch (t: Throwable) {
                Result.failure(t)
            }

            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                isSaving = false
                val failure = outcomeResult.exceptionOrNull()
                if (failure != null) {
                    binding.btnEditSave.isEnabled = true
                    binding.btnEditCancel.isEnabled = true
                    binding.btnEditClose.isEnabled = true
                    val reason = failure.message?.takeIf { it.isNotBlank() }
                        ?: failure.javaClass.simpleName
                    showFeedback(getString(R.string.sheet_sim_edit_save_failed, reason))
                    return@post
                }

                val outcome = outcomeResult.getOrNull() ?: run {
                    binding.btnEditSave.isEnabled = true
                    binding.btnEditCancel.isEnabled = true
                    binding.btnEditClose.isEnabled = true
                    showFeedback(getString(R.string.sheet_sim_edit_save_failed, "未知错误"))
                    return@post
                }
                if (!outcome.isSaved) {
                    binding.btnEditSave.isEnabled = true
                    binding.btnEditCancel.isEnabled = true
                    binding.btnEditClose.isEnabled = true
                    showFeedback(getString(R.string.sheet_sim_edit_save_failed, outcome.status.name))
                    return@post
                }

                val warnMsg = listOf(outcome.voWifiMessage, outcome.cellularMessage)
                    .filter { it.isNotBlank() }
                    .joinToString("；")
                parentFragmentManager.setFragmentResult(
                    RESULT_KEY_SAVED,
                    bundleOf(
                        RESULT_CARD_KEY to outcome.profile.cardKey,
                        RESULT_STATUS to outcome.status.name,
                        RESULT_APPLIED_SLOT_ID to (outcome.appliedSlotId ?: -1),
                        RESULT_WARNING_MSG to warnMsg
                    )
                )
                dismissAllowingStateLoss()
            }
        }
    }

    private fun attemptCancelOrDismiss() {
        if (isSaving) return
        val orig = originalProfile
        val isDirty = orig != null && SimProfileUiMapper.hasProfileDraftChanged(
            original = orig,
            draftAlias = currentAlias(),
            draftConfig = currentDraftConfig()
        )
        if (!isDirty) {
            dismissAllowingStateLoss()
            return
        }
        if (unsavedConfirmDialog?.isShowing == true) return
        val alert = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_unsaved_title)
            .setMessage(R.string.dialog_unsaved_message)
            .setPositiveButton(R.string.action_discard) { _, _ ->
                dismissAllowingStateLoss()
            }
            .setNegativeButton(R.string.action_keep_editing, null)
            .create()
        alert.setOnDismissListener {
            if (unsavedConfirmDialog === alert) {
                unsavedConfirmDialog = null
            }
        }
        unsavedConfirmDialog = alert
        alert.show()
    }

    private fun showFeedback(message: String) {
        _binding?.let { b ->
            b.tvEditFeedback.isVisible = true
            b.tvEditFeedback.text = message
        }
    }

    private fun hideFeedback() {
        _binding?.let { b ->
            b.tvEditFeedback.isVisible = false
            b.tvEditFeedback.text = ""
        }
    }

    private fun currentAlias(): String = _binding?.etEditAlias?.text?.toString().orEmpty()
    private fun currentEpdg(): String = _binding?.etEditEpdg?.text?.toString().orEmpty()
    private fun currentApn(): String = _binding?.etEditApn?.text?.toString().orEmpty()
    private fun currentNai(): String = _binding?.etEditNai?.text?.toString().orEmpty()
    private fun currentSmsc(): String = _binding?.etEditSmsc?.text?.toString().orEmpty()

    private fun currentDraftConfig(): SimCardConfig {
        val b = _binding ?: return originalProfile?.config ?: SimCardConfig.SAFE_DEFAULT
        return SimCardConfig(
            enabled = b.switchEditVowifi.isChecked,
            disableCellularSearch = b.switchEditDisableCellular.isChecked,
            allowCrossSim = b.switchEditCrossSim.isChecked,
            allowSameSimCellular = b.switchEditSameSim.isChecked,
            vpnBypassBindUnderlying = b.switchEditVpnBypass.isChecked,
            epdgHostOverride = currentEpdg().trim(),
            apn = currentApn().trim().ifBlank { "ims" },
            naiOverride = currentNai().trim(),
            smscOverride = currentSmsc().trim(),
            mockLoopbackMode = b.switchEditMock.isChecked
        )
    }

    companion object {
        const val TAG = "sim_profile_edit_sheet"
        const val RESULT_KEY_SAVED = "result_sim_profile_saved"
        const val RESULT_CARD_KEY = "result_card_key"
        const val RESULT_STATUS = "result_save_status"
        const val RESULT_APPLIED_SLOT_ID = "result_applied_slot_id"
        const val RESULT_WARNING_MSG = "result_warning_msg"

        private const val ARG_CARD_KEY = "arg_card_key"
        private const val REQUEST_KEY_CALL_GUARD = "sim_profile_edit_call_guard"

        private const val KEY_DRAFT_ALIAS = "draft_alias"
        private const val KEY_DRAFT_ENABLED = "draft_enabled"
        private const val KEY_DRAFT_DISABLE_CELL = "draft_disable_cell"
        private const val KEY_DRAFT_CROSS_SIM = "draft_cross_sim"
        private const val KEY_DRAFT_SAME_SIM = "draft_same_sim"
        private const val KEY_DRAFT_VPN_BYPASS = "draft_vpn_bypass"
        private const val KEY_DRAFT_MOCK = "draft_mock"
        private const val KEY_DRAFT_EPDG = "draft_epdg"
        private const val KEY_DRAFT_APN = "draft_apn"
        private const val KEY_DRAFT_NAI = "draft_nai"
        private const val KEY_DRAFT_SMSC = "draft_smsc"
        private const val KEY_ADV_EXPANDED = "draft_adv_expanded"

        fun newInstance(cardKey: String): SimProfileEditBottomSheet {
            return SimProfileEditBottomSheet().apply {
                arguments = bundleOf(ARG_CARD_KEY to cardKey)
            }
        }
    }
}
