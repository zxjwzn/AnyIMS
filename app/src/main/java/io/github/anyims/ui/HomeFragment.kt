package io.github.anyims.ui

import android.Manifest
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.FragmentHomeBinding
import io.github.anyims.databinding.ItemSimSlotCardBinding
import io.github.anyims.engine.CellularBlockSnapshot
import io.github.anyims.engine.EnableSlotStatus
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.HealthSeverity
import io.github.anyims.ui.model.SensitiveSlotAction
import io.github.anyims.ui.model.SimCardDisplayInfo
import io.github.anyims.ui.model.UiActionGuard
import io.github.anyims.ui.model.UiStateMapper

/**
 * L1 Overview Tab: live privilege/permission alert banner, live network summary card,
 * and SIM 1 / SIM 2 Material 3 control cards with debounced switches and active-call guards.
 */
class HomeFragment : Fragment(), ScrollableTab {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private var isBindingSlotUi: Boolean = false
    private var cellularConfirmDialog: AlertDialog? = null

    private val statusListener: (SlotStatusSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshSlotCards()
                (activity as? MainActivity)?.refreshToolbarSubtitle()
            }
        }
    }

    private val cellularBlockListener: (CellularBlockSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshSlotCards()
            }
        }
    }

    private val netListener: (NetworkEnvironmentMonitor.NetworkSnapshot) -> Unit = { snap ->
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshNetworkCard(snap)
                refreshSlotCards()
            }
        }
    }

    private val profilesListener: (SimProfilesSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshSlotCards()
                (activity as? MainActivity)?.refreshToolbarSubtitle()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        childFragmentManager.setFragmentResultListener(REQUEST_KEY_CALL_GUARD, this) { _, bundle ->
            val confirmed = bundle.getBoolean(ActiveCallGuardDialogFragment.RESULT_CONFIRMED, false)
            if (!confirmed) {
                refreshSlotCards()
                return@setFragmentResultListener
            }
            val slotId = bundle.getInt(ActiveCallGuardDialogFragment.RESULT_SLOT_ID, 0)
            val actionName = bundle.getString(ActiveCallGuardDialogFragment.RESULT_ACTION)
                ?: return@setFragmentResultListener
            when (runCatching { SensitiveSlotAction.valueOf(actionName) }.getOrNull()) {
                SensitiveSlotAction.DISABLE -> performDisableSlot(slotId)
                SensitiveSlotAction.RECONNECT -> performReconnectSlot(slotId)
                else -> Unit
            }
        }

        childFragmentManager.setFragmentResultListener(
            PermissionGuideBottomSheet.RESULT_KEY_UPDATED,
            this
        ) { _, _ ->
            if (isAdded && _binding != null) {
                refreshAll()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val alertClick = View.OnClickListener {
            if (!debouncer.tryAcquire("home_env_alert")) return@OnClickListener
            handleEnvironmentAlertAction()
        }
        binding.cardEnvAlert.setOnClickListener(alertClick)
        binding.btnEnvAlertAction.setOnClickListener(alertClick)

        binding.cardNetworkSummary.setOnClickListener {
            if (!debouncer.tryAcquire("open_net_detail")) return@setOnClickListener
            childFragmentManager.showUnique(NetworkDetailBottomSheet.TAG) {
                NetworkDetailBottomSheet.newInstance()
            }
        }

        setupSlotCardActions(binding.cardSlot0, slotId = 0)
        setupSlotCardActions(binding.cardSlot1, slotId = 1)

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        VoWiFiSessionManager.addStatusListener(statusListener)
        VoWiFiSessionManager.addCellularBlockListener(cellularBlockListener)
        NetworkEnvironmentMonitor.addListener(netListener)
        SimProfileManager.addProfilesListener(profilesListener)
        context?.applicationContext?.let { appCtx ->
            SimProfileManager.scheduleSync(appCtx, "homeOnStart", delayMs = 150L)
        }
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        refreshEnvironmentAlert()
        refreshSlotCards()
        (activity as? MainActivity)?.refreshToolbarSubtitle()
    }

    override fun onStop() {
        VoWiFiSessionManager.removeStatusListener(statusListener)
        VoWiFiSessionManager.removeCellularBlockListener(cellularBlockListener)
        NetworkEnvironmentMonitor.removeListener(netListener)
        SimProfileManager.removeProfilesListener(profilesListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onDestroyView() {
        val dlg = cellularConfirmDialog
        cellularConfirmDialog = null
        if (dlg?.isShowing == true) {
            dlg.dismiss()
        }
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    override fun scrollToTop() {
        _binding?.scrollHome?.smoothScrollTo(0, 0)
    }

    fun refreshAll() {
        if (!isAdded || _binding == null) return
        refreshEnvironmentAlert()
        refreshNetworkCard(NetworkEnvironmentMonitor.currentSnapshot)
        refreshSlotCards()
        (activity as? MainActivity)?.refreshToolbarSubtitle()
    }

    fun triggerManualRefresh() {
        if (!debouncer.tryAcquire("toolbar_refresh")) return
        val appCtx = context?.applicationContext ?: return
        UiExecutors.actionExecutor.execute {
            SimProfileManager.syncActiveSlotsNow(appCtx, "home_refresh")
            val freshNet = NetworkEnvironmentMonitor.refreshNow()
            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                refreshEnvironmentAlert()
                refreshNetworkCard(freshNet)
                refreshSlotCards()
                (activity as? MainActivity)?.refreshToolbarSubtitle()
                showSnackbar("已刷新")
            }
        }
    }

    private fun setupSlotCardActions(card: ItemSimSlotCardBinding, slotId: Int) {
        card.btnSlotReconnect.setOnClickListener {
            if (!debouncer.tryAcquire("reconnect_slot_$slotId")) return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            val st = VoWiFiSessionManager.getSlotStatus(ctx.applicationContext, slotId)
            if (!st.enabled) return@setOnClickListener
            if (UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, SensitiveSlotAction.RECONNECT)) {
                showActiveCallGuard(slotId, st.activeCalls, SensitiveSlotAction.RECONNECT)
            } else {
                performReconnectSlot(slotId)
            }
        }

        card.rowSlotVowifi.setOnClickListener {
            if (card.switchSlotEnable.isEnabled) {
                card.switchSlotEnable.toggle()
            }
        }

        card.rowSlotCellularBlock.setOnClickListener {
            if (card.switchSlotCellularBlock.isEnabled) {
                card.switchSlotCellularBlock.toggle()
            }
        }

        val openDetails = View.OnClickListener {
            if (!debouncer.tryAcquire("details_slot_$slotId")) return@OnClickListener
            val ctx = context ?: return@OnClickListener
            startActivity(SlotDetailActivity.createIntent(ctx, slotId))
        }
        card.layoutSlotHeader.setOnClickListener(openDetails)
        card.btnSlotDetails.setOnClickListener(openDetails)
    }

    private fun handleCellularBlockToggle(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        wantDisable: Boolean
    ) {
        if (!UiActionGuard.canProcessUserSwitchChange(
                isBindingUi = isBindingSlotUi,
                isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        ) {
            return
        }
        val ctx = context ?: return
        val appCtx = ctx.applicationContext

        if (!debouncer.tryAcquire("toggle_cell_block_$slotId")) {
            setCellularSwitchCheckedProgrammatically(card, slotId, !wantDisable)
            return
        }

        if (!wantDisable) {
            performSetCellularSearchDisabled(card, slotId, disable = false)
            return
        }

        when (val decision = CellularBlockUiHelper.evaluateEnableDecision(appCtx, slotId)) {
            CellularBlockUiHelper.EnableDecision.NoSim -> {
                setCellularSwitchCheckedProgrammatically(card, slotId, false)
                showSnackbar(getString(R.string.home_no_sim_toast))
            }
            CellularBlockUiHelper.EnableDecision.NotPrivileged -> {
                setCellularSwitchCheckedProgrammatically(card, slotId, false)
                Snackbar.make(binding.root, R.string.home_not_privileged_toast, Snackbar.LENGTH_LONG)
                    .setAction(R.string.action_view_guide) { openPermissionGuide() }
                    .show()
            }
            CellularBlockUiHelper.EnableDecision.ActiveCall -> {
                setCellularSwitchCheckedProgrammatically(card, slotId, false)
                showSnackbar(getString(R.string.slot_detail_cell_block_active_call_snackbar))
            }
            is CellularBlockUiHelper.EnableDecision.ConfirmDialog -> {
                showCellularBlockConfirmDialog(
                    card = card,
                    slotId = slotId,
                    titleRes = decision.titleRes,
                    messageRes = decision.messageRes
                )
            }
            CellularBlockUiHelper.EnableDecision.Proceed -> {
                performSetCellularSearchDisabled(card, slotId, disable = true)
            }
        }
    }

    private fun showCellularBlockConfirmDialog(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        titleRes: Int,
        messageRes: Int
    ) {
        val ctx = context ?: return
        if (!isAdded || _binding == null) return
        if (cellularConfirmDialog?.isShowing == true) return

        cellularConfirmDialog = CellularBlockUiHelper.buildConfirmDialog(
            context = ctx,
            titleRes = titleRes,
            messageRes = messageRes,
            onConfirm = {
                performSetCellularSearchDisabled(card, slotId, disable = true)
            },
            onCancel = {
                if (isAdded && _binding != null) {
                    setCellularSwitchCheckedProgrammatically(card, slotId, false)
                }
            },
            onDismissed = {
                cellularConfirmDialog = null
            }
        )
    }

    private fun performSetCellularSearchDisabled(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        disable: Boolean
    ) {
        val appCtx = context?.applicationContext ?: return

        isBindingSlotUi = true
        card.switchSlotCellularBlock.setOnCheckedChangeListener(null)
        card.switchSlotCellularBlock.isChecked = disable
        card.switchSlotCellularBlock.isEnabled = false
        card.switchSlotCellularBlock.setOnCheckedChangeListener { _, isChecked ->
            handleCellularBlockToggle(card, slotId, isChecked)
        }
        card.tvSlotCellularBlockStatus.isVisible = true
        card.tvSlotCellularBlockStatus.setText(R.string.home_cell_block_state_applying)
        isBindingSlotUi = false

        UiExecutors.cellularBlockExecutor.execute {
            val result = VoWiFiSessionManager.setCellularSearchDisabled(appCtx, slotId, disable)
            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                refreshSlotCards()
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@post
                val ctx = context ?: return@post
                showSnackbar(CellularBlockUiHelper.resultSnackbarMessage(ctx, disable, result))
            }
        }
    }

    private fun handleSlotSwitchToggle(card: ItemSimSlotCardBinding, slotId: Int, wantEnabled: Boolean) {
        if (!UiActionGuard.canProcessUserSwitchChange(
                isBindingUi = isBindingSlotUi,
                isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        ) {
            return
        }
        val ctx = context ?: return
        val appCtx = ctx.applicationContext

        if (!debouncer.tryAcquire("toggle_slot_$slotId")) {
            setSwitchCheckedProgrammatically(card, slotId, !wantEnabled)
            return
        }

        if (wantEnabled) {
            val sim = UiSimHelper.forSlot(appCtx, slotId)
            if (!sim.isPresent) {
                setSwitchCheckedProgrammatically(card, slotId, false)
                showSnackbar(getString(R.string.home_no_sim_toast))
                return
            }

            val health = UiEnvironmentChecker.inspect(appCtx)
            if (!health.canOperateVoWiFi) {
                setSwitchCheckedProgrammatically(card, slotId, false)
                Snackbar.make(binding.root, R.string.home_not_privileged_toast, Snackbar.LENGTH_LONG)
                    .setAction(R.string.action_view_guide) { openPermissionGuide() }
                    .show()
                return
            }

            performEnableSlot(slotId)
        } else {
            val st = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
            if (UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, SensitiveSlotAction.DISABLE)) {
                // Immediately revert visual switch until user explicitly confirms dropping the call
                setSwitchCheckedProgrammatically(card, slotId, true)
                showActiveCallGuard(slotId, st.activeCalls, SensitiveSlotAction.DISABLE)
            } else {
                performDisableSlot(slotId)
            }
        }
    }

    private fun performEnableSlot(slotId: Int) {
        val appCtx = context?.applicationContext ?: return
        UiExecutors.actionExecutor.execute {
            val outcome = VoWiFiSessionManager.enableSlotDetailed(appCtx, slotId)
            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                refreshSlotCards()
                when (outcome.status) {
                    EnableSlotStatus.ENABLED_CONNECTING ->
                        showSnackbar(getString(R.string.home_slot_enabled_snackbar, slotId + 1))

                    EnableSlotStatus.ENABLED_STANDBY_STOCK ->
                        Snackbar.make(
                            binding.root,
                            "SIM ${slotId + 1} 已开启（暂用原厂网络，联网后自动切换）",
                            Snackbar.LENGTH_LONG
                        ).show()

                    EnableSlotStatus.REJECTED_UNSUPPORTED_CARRIER ->
                        Snackbar.make(
                            binding.root,
                            "SIM ${slotId + 1} ${outcome.message}",
                            Snackbar.LENGTH_LONG
                        ).setAction(R.string.action_details) {
                            context?.let { startActivity(SlotDetailActivity.createIntent(it, slotId)) }
                        }.show()

                    EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM ->
                        Snackbar.make(
                            binding.root,
                            outcome.message.ifBlank { "开启失败，请检查 Root 模块是否生效" },
                            Snackbar.LENGTH_LONG
                        ).setAction(R.string.action_view_guide) { openPermissionGuide() }.show()
                }
            }
        }
    }

    private fun performDisableSlot(slotId: Int) {
        val appCtx = context?.applicationContext ?: return
        UiExecutors.actionExecutor.execute {
            VoWiFiSessionManager.disableSlot(appCtx, slotId)
            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                refreshSlotCards()
                showSnackbar(getString(R.string.home_slot_disabled_snackbar, slotId + 1))
            }
        }
    }

    private fun performReconnectSlot(slotId: Int) {
        val appCtx = context?.applicationContext ?: return
        UiExecutors.actionExecutor.execute {
            VoWiFiSessionManager.reconnectSlot(appCtx, slotId)
            mainHandler.post {
                if (!isAdded || _binding == null) return@post
                refreshSlotCards()
                showSnackbar(getString(R.string.home_slot_reconnecting_snackbar, slotId + 1))
            }
        }
    }

    private fun showActiveCallGuard(slotId: Int, activeCalls: Int, action: SensitiveSlotAction) {
        childFragmentManager.showUnique(ActiveCallGuardDialogFragment.TAG) {
            ActiveCallGuardDialogFragment.newInstance(
                requestKey = REQUEST_KEY_CALL_GUARD,
                slotId = slotId,
                activeCalls = activeCalls,
                action = action
            )
        }
    }

    private fun refreshEnvironmentAlert() {
        val b = _binding ?: return
        val ctx = context ?: return
        val health = UiEnvironmentChecker.inspect(ctx)

        if (health.overallSeverity == HealthSeverity.OK) {
            b.cardEnvAlert.isVisible = false
            return
        }

        b.cardEnvAlert.isVisible = true
        val isCritical = health.overallSeverity == HealthSeverity.CRITICAL
        val bgColor = ContextCompat.getColor(
            ctx,
            if (isCritical) R.color.status_error_container else R.color.status_warning_container
        )
        val fgColor = ContextCompat.getColor(
            ctx,
            if (isCritical) R.color.status_on_error_container else R.color.status_on_warning_container
        )

        b.cardEnvAlert.setCardBackgroundColor(bgColor)
        b.ivEnvAlertIcon.setImageResource(if (isCritical) R.drawable.ic_error else R.drawable.ic_warning)
        b.ivEnvAlertIcon.imageTintList = ColorStateList.valueOf(fgColor)
        b.tvEnvAlertTitle.text = health.summaryTitle
        b.tvEnvAlertTitle.setTextColor(fgColor)
        b.tvEnvAlertSubtitle.text = health.summarySubtitle
        b.tvEnvAlertSubtitle.setTextColor(fgColor)
        b.btnEnvAlertAction.setTextColor(fgColor)

        val missingRuntime = buildMissingRuntimePermissions(health)
        val canDirectRequest = !isCritical && missingRuntime.isNotEmpty() && !areAllPermanentlyDenied(missingRuntime)
        b.btnEnvAlertAction.text = when {
            isCritical -> getString(R.string.action_view_guide)
            canDirectRequest -> getString(R.string.action_grant_now)
            else -> getString(R.string.home_health_action_fix)
        }
    }

    private fun handleEnvironmentAlertAction() {
        val ctx = context ?: return
        val health = UiEnvironmentChecker.inspect(ctx)
        val missingRuntime = buildMissingRuntimePermissions(health)

        if (health.overallSeverity == HealthSeverity.WARNING &&
            missingRuntime.isNotEmpty() &&
            !areAllPermanentlyDenied(missingRuntime)
        ) {
            (activity as? MainActivity)?.requestRuntimePermissions(missingRuntime.toTypedArray())
        } else {
            openPermissionGuide()
        }
    }

    private fun buildMissingRuntimePermissions(health: io.github.anyims.ui.model.EnvironmentHealth): List<String> {
        return buildList {
            if (!health.hasRecordAudio) add(Manifest.permission.RECORD_AUDIO)
            if (!health.hasReadPhoneState) add(Manifest.permission.READ_PHONE_STATE)
        }
    }

    private fun areAllPermanentlyDenied(perms: List<String>): Boolean {
        val ctx = context ?: return false
        return perms.all { perm ->
            PermissionPromptPrefs.wasRequested(ctx, perm) && !shouldShowRequestPermissionRationale(perm)
        }
    }

    private fun openPermissionGuide() {
        childFragmentManager.showUnique(PermissionGuideBottomSheet.TAG) {
            PermissionGuideBottomSheet.newInstance()
        }
    }

    private fun refreshNetworkCard(snapshot: NetworkEnvironmentMonitor.NetworkSnapshot) {
        val b = _binding ?: return
        val ctx = context ?: return
        val netUi = UiStateMapper.mapNetwork(snapshot)

        b.tvNetHeadline.text = netUi.headline
        b.tvNetSubline.text = netUi.shortSubline

        val iconRes = when {
            netUi.wifi.available -> R.drawable.ic_wifi
            netUi.airplaneModeOn -> R.drawable.ic_airplane
            netUi.cellular.available -> R.drawable.ic_signal_cellular
            else -> R.drawable.ic_wifi
        }
        val toneColors = UiBadgeStyle.colors(ctx, netUi.tone)
        b.ivNetIcon.setImageResource(iconRes)
        b.ivNetIcon.imageTintList = ColorStateList.valueOf(toneColors.accentFg)

        val hasTransparentProxy = netUi.tproxyActive || netUi.rootTunActive
        val anyFlag = netUi.vpnActive || hasTransparentProxy || netUi.airplaneModeOn
        b.chipGroupNetFlags.isVisible = anyFlag

        b.chipNetVpn.isVisible = netUi.vpnActive
        if (netUi.vpnActive) {
            UiBadgeStyle.applyChip(b.chipNetVpn, "VPN", BadgeTone.INFO)
        }

        b.chipNetTproxy.isVisible = hasTransparentProxy
        if (hasTransparentProxy) {
            val (label, chipTone) = when {
                netUi.tproxyActive && netUi.tproxyBypassed -> "TPROXY 已放行" to BadgeTone.INFO
                netUi.tproxyActive -> "TPROXY 未放行" to BadgeTone.WARNING
                else -> "Root TUN" to BadgeTone.WARNING
            }
            UiBadgeStyle.applyChip(b.chipNetTproxy, label, chipTone)
        }

        b.chipNetAirplane.isVisible = netUi.airplaneModeOn
        if (netUi.airplaneModeOn) {
            UiBadgeStyle.applyChip(b.chipNetAirplane, "飞行模式", BadgeTone.WARNING)
        }
    }

    private fun refreshSlotCards() {
        val b = _binding ?: return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val simMap = UiSimHelper.loadActiveSimInfoMap(appCtx)
        val netSnap = NetworkEnvironmentMonitor.currentSnapshot

        bindSlotCard(b.cardSlot0, slotId = 0, simMap = simMap, netSnap = netSnap)
        bindSlotCard(b.cardSlot1, slotId = 1, simMap = simMap, netSnap = netSnap)
    }

    private fun bindSlotCard(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        simMap: Map<Int, SimCardDisplayInfo>,
        netSnap: NetworkEnvironmentMonitor.NetworkSnapshot
    ) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val baseSimInfo = UiSimHelper.forSlot(appCtx, slotId, simMap)
        val simInfo = if (baseSimInfo.isPresent) {
            val activeAlias = SimProfileManager.getActiveProfileForSlot(appCtx, slotId)
                ?.customAlias
                ?.trim()
                .orEmpty()
            if (activeAlias.isNotEmpty()) baseSimInfo.copy(carrierName = activeAlias) else baseSimInfo
        } else {
            baseSimInfo
        }
        val snapshot = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
        val config = AnyImsConfigStore.load(appCtx, slotId)
        val cellBlockSnap = VoWiFiSessionManager.getCellularBlockSnapshot(appCtx, slotId)
        val model = UiStateMapper.mapSlot(
            snapshot = snapshot,
            config = config,
            simInfo = simInfo,
            networkSnapshot = netSnap,
            cellularSearchBlocked = cellBlockSnap.isActivelyBlocked,
            cellularBlockState = cellBlockSnap.state
        )

        card.tvSlotTitle.text = model.title
        card.tvSlotSubtitle.text = model.subtitle

        val simIconTint = if (model.isSimPresent) {
            UiBadgeStyle.colors(ctx, if (model.isEnabled) model.badgeTone else BadgeTone.INFO).accentFg
        } else {
            UiBadgeStyle.colors(ctx, BadgeTone.NEUTRAL).accentFg
        }
        card.ivSlotSimIcon.imageTintList = ColorStateList.valueOf(simIconTint)

        UiBadgeStyle.applyChip(card.chipSlotStatus, model.badgeLabel, model.badgeTone)
        card.chipSlotMock.isVisible = snapshot.mockLoopbackMode
        if (snapshot.mockLoopbackMode) {
            UiBadgeStyle.applyChip(card.chipSlotMock, "模拟", BadgeTone.WARNING)
        }

        card.progressSlotConnecting.isVisible = model.isBusyConnecting

        card.tvSlotNumber.isVisible = model.associatedNumber.isNotBlank()
        if (model.associatedNumber.isNotBlank()) {
            card.tvSlotNumber.text = model.associatedNumber
        }

        val handoffMsg = model.pendingHandoffBanner
        card.cardSlotHandoffBanner.isVisible = !handoffMsg.isNullOrBlank()
        if (!handoffMsg.isNullOrBlank()) {
            card.tvSlotHandoffText.text = handoffMsg
        }

        val tipText = model.errorRecoveryTip?.takeIf { it.isNotBlank() }
            ?: model.lastErrorRaw.takeIf { it.isNotBlank() }
        card.cardSlotErrorBanner.isVisible = !tipText.isNullOrBlank()
        if (!tipText.isNullOrBlank()) {
            val bannerTone = when {
                snapshot.isStandbyOnStockIms && model.lastErrorRaw.isBlank() -> BadgeTone.INFO
                model.lastErrorRaw.isBlank() && model.badgeTone == BadgeTone.WARNING -> BadgeTone.WARNING
                else -> BadgeTone.ERROR
            }
            val bannerColors = UiBadgeStyle.colors(ctx, bannerTone)
            card.cardSlotErrorBanner.setCardBackgroundColor(bannerColors.containerBg)
            card.tvSlotErrorTip.setTextColor(bannerColors.onContainerFg)
            card.tvSlotErrorTip.text = tipText
        }

        // Programmatic switch sync without triggering OnCheckedChangeListener feedback loops
        card.switchSlotEnable.isEnabled = model.canToggle
        setSwitchCheckedProgrammatically(card, slotId, model.isEnabled)

        val cellChecked = CellularBlockUiHelper.isSwitchChecked(cellBlockSnap)
        val cellCanToggle = CellularBlockUiHelper.canToggleSwitch(model.isSimPresent, config, cellBlockSnap)
        card.switchSlotCellularBlock.isEnabled = cellCanToggle
        setCellularSwitchCheckedProgrammatically(card, slotId, cellChecked)

        val cellStatusRes = CellularBlockUiHelper.homeStatusTextRes(cellBlockSnap.state)
        card.tvSlotCellularBlockStatus.isVisible = cellStatusRes != null
        if (cellStatusRes != null) {
            card.tvSlotCellularBlockStatus.setText(cellStatusRes)
        }

        card.btnSlotReconnect.isEnabled = model.canReconnect
        card.btnSlotDetails.isEnabled = true
    }

    private fun setCellularSwitchCheckedProgrammatically(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        checked: Boolean
    ) {
        isBindingSlotUi = true
        card.switchSlotCellularBlock.setOnCheckedChangeListener(null)
        if (card.switchSlotCellularBlock.isChecked != checked) {
            card.switchSlotCellularBlock.isChecked = checked
        }
        card.switchSlotCellularBlock.setOnCheckedChangeListener { _, isChecked ->
            handleCellularBlockToggle(card, slotId, isChecked)
        }
        isBindingSlotUi = false
    }

    private fun setSwitchCheckedProgrammatically(
        card: ItemSimSlotCardBinding,
        slotId: Int,
        checked: Boolean
    ) {
        isBindingSlotUi = true
        card.switchSlotEnable.setOnCheckedChangeListener(null)
        if (card.switchSlotEnable.isChecked != checked) {
            card.switchSlotEnable.isChecked = checked
        }
        card.switchSlotEnable.setOnCheckedChangeListener { _, isChecked ->
            handleSlotSwitchToggle(card, slotId, isChecked)
        }
        isBindingSlotUi = false
    }

    private fun showSnackbar(message: String) {
        val root = _binding?.root ?: return
        Snackbar.make(root, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_KEY_CALL_GUARD = "home_active_call_guard"
    }
}
