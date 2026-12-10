package io.github.anyims.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.ActivitySlotDetailBinding
import io.github.anyims.engine.CellularBlockSnapshot
import io.github.anyims.engine.EnableSlotStatus
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.SensitiveSlotAction
import io.github.anyims.ui.model.UiActionGuard
import io.github.anyims.ui.model.UiStateMapper

/**
 * L2 Slot Detail Activity:
 * Full live IMS telemetry, interactive transport switches (Cross-SIM, VPN Bypass, Same-SIM Cell,
 * Mock Loopback), Advanced ePDG/APN/NAI/SMSC summary & editor dialog, Reconnect & Enable/Disable
 * controls with ActiveCallGuardDialogFragment, and graceful missing/removed SIM handling.
 */
class SlotDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySlotDetailBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)

    private var slotId: Int = -1
    private var isBindingUi: Boolean = false

    private val statusListener: (SlotStatusSnapshot) -> Unit = { snap ->
        if (snap.slotId == slotId) {
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    refreshAll()
                }
            }
        }
    }

    private val cellularBlockListener: (CellularBlockSnapshot) -> Unit = { snap ->
        if (snap.slotId == slotId) {
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    refreshAll()
                }
            }
        }
    }

    private val netListener: (NetworkEnvironmentMonitor.NetworkSnapshot) -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                refreshAll()
            }
        }
    }

    private val profilesListener: (SimProfilesSnapshot) -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                refreshAll()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        slotId = savedInstanceState?.getInt(KEY_SLOT_ID, -1)
            ?: intent.getIntExtra(EXTRA_SLOT_ID, -1)
        if (slotId !in 0..1) {
            Toast.makeText(this, "无效卡槽", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySlotDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupToolbarAndBackNavigation()
        setupFragmentResultListeners()
        setupControls()

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        VoWiFiSessionManager.addStatusListener(statusListener)
        VoWiFiSessionManager.addCellularBlockListener(cellularBlockListener)
        NetworkEnvironmentMonitor.addListener(netListener)
        SimProfileManager.addProfilesListener(profilesListener)
        refreshAll()
    }

    override fun onStop() {
        VoWiFiSessionManager.removeStatusListener(statusListener)
        VoWiFiSessionManager.removeCellularBlockListener(cellularBlockListener)
        NetworkEnvironmentMonitor.removeListener(netListener)
        SimProfileManager.removeProfilesListener(profilesListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SLOT_ID, slotId)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val initialAppBarTop = binding.appBarSlotDetail.paddingTop
        val initialBarBottom = binding.layoutDetailActionBar.paddingBottom
        val initialBarLeft = binding.layoutDetailActionBar.paddingLeft
        val initialBarRight = binding.layoutDetailActionBar.paddingRight
        val initialScrollLeft = binding.scrollSlotDetail.paddingLeft
        val initialScrollRight = binding.scrollSlotDetail.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinatorSlotDetail) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarSlotDetail.updatePadding(
                top = initialAppBarTop + sysBars.top,
                left = sysBars.left,
                right = sysBars.right
            )
            binding.scrollSlotDetail.updatePadding(
                left = initialScrollLeft + sysBars.left,
                right = initialScrollRight + sysBars.right
            )
            binding.layoutDetailActionBar.updatePadding(
                left = initialBarLeft + sysBars.left,
                right = initialBarRight + sysBars.right,
                bottom = initialBarBottom + sysBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.coordinatorSlotDetail)
    }

    private fun setupToolbarAndBackNavigation() {
        binding.toolbarSlotDetail.title = getString(R.string.slot_detail_title, slotId + 1)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })

        binding.toolbarSlotDetail.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            AdvancedEpdgDialogFragment.RESULT_KEY_SAVED,
            this
        ) { _, _ ->
            refreshAll()
            showSnackbar(getString(R.string.slot_detail_config_saved))
        }

        supportFragmentManager.setFragmentResultListener(
            REQUEST_KEY_CALL_GUARD,
            this
        ) { _, bundle ->
            val confirmed = bundle.getBoolean(ActiveCallGuardDialogFragment.RESULT_CONFIRMED, false)
            if (!confirmed) {
                refreshAll()
                return@setFragmentResultListener
            }
            val actionName = bundle.getString(ActiveCallGuardDialogFragment.RESULT_ACTION)
                ?: return@setFragmentResultListener
            when (runCatching { SensitiveSlotAction.valueOf(actionName) }.getOrNull()) {
                SensitiveSlotAction.DISABLE -> performDisableSlot()
                SensitiveSlotAction.RECONNECT -> performReconnectSlot()
                SensitiveSlotAction.CRITICAL_CONFIG_CHANGE -> {
                    val payload = bundle.getBundle(ActiveCallGuardDialogFragment.RESULT_PAYLOAD)
                    val switchKey = payload?.getString(KEY_PENDING_SWITCH) ?: return@setFragmentResultListener
                    val checked = payload.getBoolean(KEY_PENDING_VALUE, false)
                    applyTransportSwitchChange(switchKey, checked)
                }
                null -> Unit
            }
        }
    }

    private fun setupControls() {
        val openAdvanced = android.view.View.OnClickListener {
            if (!debouncer.tryAcquire("detail_edit_epdg")) return@OnClickListener
            supportFragmentManager.showUnique(AdvancedEpdgDialogFragment.TAG) {
                AdvancedEpdgDialogFragment.newInstance(slotId)
            }
        }
        binding.cardDetailAdvanced.setOnClickListener(openAdvanced)
        binding.btnEditAdvancedEpdg.setOnClickListener(openAdvanced)

        binding.btnDetailReconnect.setOnClickListener {
            if (!debouncer.tryAcquire("detail_reconnect_$slotId")) return@setOnClickListener
            val st = VoWiFiSessionManager.getSlotStatus(applicationContext, slotId)
            if (!st.enabled) return@setOnClickListener
            if (UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, SensitiveSlotAction.RECONNECT)) {
                showCallGuard(st.activeCalls, SensitiveSlotAction.RECONNECT)
            } else {
                performReconnectSlot()
            }
        }

        binding.btnDetailToggleEnable.setOnClickListener {
            if (!debouncer.tryAcquire("detail_toggle_$slotId")) return@setOnClickListener
            val st = VoWiFiSessionManager.getSlotStatus(applicationContext, slotId)
            if (st.enabled) {
                if (UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, SensitiveSlotAction.DISABLE)) {
                    showCallGuard(st.activeCalls, SensitiveSlotAction.DISABLE)
                } else {
                    performDisableSlot()
                }
            } else {
                val sim = UiSimHelper.forSlot(applicationContext, slotId)
                if (!sim.isPresent) {
                    showSnackbar(getString(R.string.home_no_sim_toast))
                    return@setOnClickListener
                }
                val health = UiEnvironmentChecker.inspect(applicationContext)
                if (!health.canOperateVoWiFi) {
                    showSnackbar(getString(R.string.home_not_privileged_toast))
                    return@setOnClickListener
                }
                performEnableSlot()
            }
        }
    }

    private fun refreshAll() {
        if (isFinishing || isDestroyed) return
        val appCtx = applicationContext
        val baseSimInfo = UiSimHelper.forSlot(appCtx, slotId)
        val simInfo = if (baseSimInfo.isPresent) {
            val activeAlias = SimProfileManager.getActiveProfileForSlot(appCtx, slotId)
                ?.customAlias
                ?.trim()
                .orEmpty()
            if (activeAlias.isNotEmpty()) baseSimInfo.copy(carrierName = activeAlias) else baseSimInfo
        } else {
            baseSimInfo
        }
        val status = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
        val config = AnyImsConfigStore.load(appCtx, slotId)
        val cellBlockSnap = VoWiFiSessionManager.getCellularBlockSnapshot(appCtx, slotId)
        val netSnap = NetworkEnvironmentMonitor.currentSnapshot
        val model = UiStateMapper.mapSlot(
            snapshot = status,
            config = config,
            simInfo = simInfo,
            networkSnapshot = netSnap,
            cellularSearchBlocked = cellBlockSnap.isActivelyBlocked
        )

        // Header & No-SIM warning
        val subTitlePart = if (simInfo.isPresent) {
            simInfo.carrierName.ifBlank { "SIM ${slotId + 1}" }
        } else {
            "未插卡"
        }
        binding.toolbarSlotDetail.title = "SIM ${slotId + 1} · $subTitlePart"
        binding.cardDetailNoSim.isVisible = !simInfo.isPresent

        // Telemetry Card
        UiBadgeStyle.applyChip(binding.chipDetailStatus, model.badgeLabel, model.badgeTone)
        binding.chipDetailMock.isVisible = status.mockLoopbackMode
        if (status.mockLoopbackMode) {
            UiBadgeStyle.applyChip(binding.chipDetailMock, "模拟", BadgeTone.WARNING)
        }
        binding.progressDetailConnecting.isVisible = model.isBusyConnecting

        val effectiveSubId = when {
            simInfo.isPresent && simInfo.subId >= 0 -> simInfo.subId
            status.subId >= 0 -> status.subId
            else -> -1
        }
        val boundText = when {
            status.boundToImsService -> getString(R.string.slot_value_bound)
            status.isStandbyOnStockIms -> "原厂待机"
            else -> getString(R.string.slot_value_unbound)
        }
        val metaParts = buildList {
            if (simInfo.isPresent && (simInfo.mcc.isNotBlank() || simInfo.mnc.isNotBlank())) {
                add("${simInfo.mcc}/${simInfo.mnc}")
            }
            if (effectiveSubId >= 0) {
                add("Sub $effectiveSubId")
            }
            add(boundText)
            if (cellBlockSnap.isActivelyBlocked) {
                add(getString(R.string.slot_cellular_blocked_tag))
            }
            if (status.activeCalls > 0) {
                add(getString(R.string.slot_active_calls_count, status.activeCalls))
            }
        }
        binding.tvDetailMeta.text = metaParts.joinToString(" · ")

        binding.tvDetailNumber.isVisible = model.associatedNumber.isNotBlank()
        if (model.associatedNumber.isNotBlank()) {
            binding.tvDetailNumber.text = "${getString(R.string.slot_label_number)}: ${model.associatedNumber}"
        }
        binding.tvDetailImsIp.isVisible = status.imsLocalIp.isNotBlank()
        if (status.imsLocalIp.isNotBlank()) {
            binding.tvDetailImsIp.text = "${getString(R.string.slot_label_ims_ip)}: ${status.imsLocalIp}"
        }
        binding.tvDetailPcscf.isVisible = status.pcscfIp.isNotBlank()
        if (status.pcscfIp.isNotBlank()) {
            binding.tvDetailPcscf.text = "${getString(R.string.slot_label_pcscf)}: ${status.pcscfIp}"
        }

        val handoffMsg = model.pendingHandoffBanner
        binding.cardDetailHandoffBanner.isVisible = !handoffMsg.isNullOrBlank()
        if (!handoffMsg.isNullOrBlank()) {
            binding.tvDetailHandoffText.text = handoffMsg
        }

        val hasError = model.lastErrorRaw.isNotBlank() || !model.errorRecoveryTip.isNullOrBlank()
        binding.cardDetailErrorBanner.isVisible = hasError
        if (hasError) {
            val bannerTone = when {
                status.isStandbyOnStockIms && model.lastErrorRaw.isBlank() -> BadgeTone.INFO
                model.lastErrorRaw.isBlank() && model.badgeTone == BadgeTone.WARNING -> BadgeTone.WARNING
                else -> BadgeTone.ERROR
            }
            val bannerColors = UiBadgeStyle.colors(this, bannerTone)
            binding.cardDetailErrorBanner.setCardBackgroundColor(bannerColors.containerBg)
            binding.tvDetailErrorTip.setTextColor(bannerColors.onContainerFg)
            binding.tvDetailErrorRaw.setTextColor(bannerColors.onContainerFg)
            binding.tvDetailErrorTip.isVisible = !model.errorRecoveryTip.isNullOrBlank()
            binding.tvDetailErrorTip.text = model.errorRecoveryTip.orEmpty()
            binding.tvDetailErrorRaw.isVisible = model.lastErrorRaw.isNotBlank()
            binding.tvDetailErrorRaw.text = model.lastErrorRaw
        }

        // Transport Policy Switches (strictly guarded against programmatic feedback loops)
        syncTransportSwitches(config)

        // Advanced Parameters Summary (show only non-default overrides)
        val overrides = buildList {
            if (config.epdgHostOverride.isNotBlank()) {
                add("${getString(R.string.slot_detail_adv_epdg_label)}: ${config.epdgHostOverride}")
            }
            val effectiveApn = config.apn.ifBlank { "ims" }
            if (effectiveApn != "ims") {
                add("${getString(R.string.slot_detail_adv_apn_label)}: $effectiveApn")
            }
            if (config.naiOverride.isNotBlank()) {
                add("${getString(R.string.slot_detail_adv_nai_label)}: ${config.naiOverride}")
            }
            if (config.smscOverride.isNotBlank()) {
                add("${getString(R.string.slot_detail_adv_smsc_label)}: ${config.smscOverride}")
            }
        }
        binding.tvAdvSummary.text = if (overrides.isEmpty()) {
            getString(R.string.slot_detail_auto_value)
        } else {
            overrides.joinToString("\n")
        }

        // Bottom Action Bar
        binding.btnDetailReconnect.isEnabled = model.canReconnect
        binding.btnDetailToggleEnable.isEnabled = model.canToggle
        val onSurface = MaterialColors.getColor(
            binding.btnDetailToggleEnable,
            com.google.android.material.R.attr.colorOnSurface
        )
        val disabledBg = ColorUtils.setAlphaComponent(onSurface, 31) // M3 12% onSurface
        val disabledFg = ColorUtils.setAlphaComponent(onSurface, 97) // M3 38% onSurface
        val states = arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf()
        )
        if (status.enabled) {
            binding.btnDetailToggleEnable.setText(R.string.action_disable)
            val enabledBg = ContextCompat.getColor(this, R.color.status_error_container)
            val enabledFg = ContextCompat.getColor(this, R.color.status_on_error_container)
            binding.btnDetailToggleEnable.backgroundTintList =
                ColorStateList(states, intArrayOf(disabledBg, enabledBg))
            binding.btnDetailToggleEnable.setTextColor(
                ColorStateList(states, intArrayOf(disabledFg, enabledFg))
            )
        } else {
            binding.btnDetailToggleEnable.setText(R.string.action_enable)
            val enabledBg = MaterialColors.getColor(
                binding.btnDetailToggleEnable,
                androidx.appcompat.R.attr.colorPrimary
            )
            val enabledFg = MaterialColors.getColor(
                binding.btnDetailToggleEnable,
                com.google.android.material.R.attr.colorOnPrimary
            )
            binding.btnDetailToggleEnable.backgroundTintList =
                ColorStateList(states, intArrayOf(disabledBg, enabledBg))
            binding.btnDetailToggleEnable.setTextColor(
                ColorStateList(states, intArrayOf(disabledFg, enabledFg))
            )
        }
    }

    private fun syncTransportSwitches(config: AnyImsConfigStore.SlotConfig) {
        isBindingUi = true
        bindSwitch(binding.switchAllowCrossSim, SWITCH_CROSS_SIM, config.allowCrossSim)
        bindSwitch(binding.switchVpnBypass, SWITCH_VPN_BYPASS, config.vpnBypassBindUnderlying)
        bindSwitch(binding.switchAllowSameSim, SWITCH_SAME_SIM_CELL, config.allowSameSimCellular)
        bindSwitch(binding.switchMockLoopback, SWITCH_MOCK_LOOPBACK, config.mockLoopbackMode)
        isBindingUi = false
    }

    private fun bindSwitch(switchView: MaterialSwitch, key: String, checked: Boolean) {
        switchView.setOnCheckedChangeListener(null)
        if (switchView.isChecked != checked) {
            switchView.isChecked = checked
        }
        switchView.setOnCheckedChangeListener { _, isChecked ->
            handleTransportSwitchToggled(switchView, key, isChecked)
        }
    }

    private fun handleTransportSwitchToggled(switchView: MaterialSwitch, key: String, newChecked: Boolean) {
        if (!UiActionGuard.canProcessUserSwitchChange(
                isBindingUi = isBindingUi,
                isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        ) {
            return
        }
        if (!debouncer.tryAcquire("detail_sw_$key")) {
            revertSwitchProgrammatically(switchView, key, !newChecked)
            return
        }

        val oldCfg = AnyImsConfigStore.load(applicationContext, slotId)
        val candidate = applyToConfig(oldCfg, key, newChecked)
        val st = VoWiFiSessionManager.getSlotStatus(applicationContext, slotId)
        val isCritical = UiActionGuard.hasCriticalConfigChanged(oldCfg, candidate)

        if (st.enabled && isCritical &&
            UiActionGuard.requiresActiveCallConfirmation(st.activeCalls, SensitiveSlotAction.CRITICAL_CONFIG_CHANGE)
        ) {
            revertSwitchProgrammatically(switchView, key, !newChecked)
            showCallGuard(
                activeCalls = st.activeCalls,
                action = SensitiveSlotAction.CRITICAL_CONFIG_CHANGE,
                payload = bundleOf(
                    KEY_PENDING_SWITCH to key,
                    KEY_PENDING_VALUE to newChecked
                )
            )
            return
        }

        applyTransportSwitchChange(key, newChecked)
    }

    private fun revertSwitchProgrammatically(switchView: MaterialSwitch, key: String, value: Boolean) {
        isBindingUi = true
        bindSwitch(switchView, key, value)
        isBindingUi = false
    }

    private fun applyToConfig(
        cur: AnyImsConfigStore.SlotConfig,
        key: String,
        value: Boolean
    ): AnyImsConfigStore.SlotConfig = when (key) {
        SWITCH_CROSS_SIM -> cur.copy(allowCrossSim = value)
        SWITCH_VPN_BYPASS -> cur.copy(vpnBypassBindUnderlying = value)
        SWITCH_SAME_SIM_CELL -> cur.copy(allowSameSimCellular = value)
        SWITCH_MOCK_LOOPBACK -> cur.copy(mockLoopbackMode = value)
        else -> cur
    }

    private fun applyTransportSwitchChange(key: String, value: Boolean) {
        VoWiFiSessionManager.updateSlotConfig(applicationContext, slotId) { cur ->
            applyToConfig(cur, key, value)
        }
        refreshAll()
        showSnackbar(getString(R.string.slot_detail_config_saved))
    }

    private fun performEnableSlot() {
        val appCtx = applicationContext
        val targetSlot = slotId
        UiExecutors.actionExecutor.execute {
            val outcome = VoWiFiSessionManager.enableSlotDetailed(appCtx, targetSlot)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                refreshAll()
                when (outcome.status) {
                    EnableSlotStatus.ENABLED_CONNECTING ->
                        showSnackbar(getString(R.string.home_slot_enabled_snackbar, targetSlot + 1))

                    EnableSlotStatus.ENABLED_STANDBY_STOCK ->
                        Snackbar.make(
                            binding.coordinatorSlotDetail,
                            "SIM ${targetSlot + 1} 已开启（暂用原厂网络，联网后自动切换）",
                            Snackbar.LENGTH_LONG
                        ).show()

                    EnableSlotStatus.REJECTED_UNSUPPORTED_CARRIER ->
                        Snackbar.make(
                            binding.coordinatorSlotDetail,
                            outcome.message,
                            Snackbar.LENGTH_LONG
                        ).setAction(R.string.action_edit) {
                            supportFragmentManager.showUnique(AdvancedEpdgDialogFragment.TAG) {
                                AdvancedEpdgDialogFragment.newInstance(targetSlot)
                            }
                        }.show()

                    EnableSlotStatus.FAILED_PRIVILEGE_OR_SIM ->
                        showSnackbar(outcome.message.ifBlank { "开启失败，请检查 Root 模块是否生效" })
                }
            }
        }
    }

    private fun performDisableSlot() {
        val appCtx = applicationContext
        val targetSlot = slotId
        UiExecutors.actionExecutor.execute {
            VoWiFiSessionManager.disableSlot(appCtx, targetSlot)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                refreshAll()
                showSnackbar(getString(R.string.home_slot_disabled_snackbar, targetSlot + 1))
            }
        }
    }

    private fun performReconnectSlot() {
        val appCtx = applicationContext
        val targetSlot = slotId
        UiExecutors.actionExecutor.execute {
            VoWiFiSessionManager.reconnectSlot(appCtx, targetSlot)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                refreshAll()
                showSnackbar(getString(R.string.home_slot_reconnecting_snackbar, targetSlot + 1))
            }
        }
    }

    private fun showCallGuard(
        activeCalls: Int,
        action: SensitiveSlotAction,
        payload: Bundle? = null
    ) {
        supportFragmentManager.showUnique(ActiveCallGuardDialogFragment.TAG) {
            ActiveCallGuardDialogFragment.newInstance(
                requestKey = REQUEST_KEY_CALL_GUARD,
                slotId = slotId,
                activeCalls = activeCalls,
                action = action,
                payload = payload
            )
        }
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.coordinatorSlotDetail, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_SLOT_ID = "extra_slot_id"

        private const val KEY_SLOT_ID = "key_slot_id"
        private const val REQUEST_KEY_CALL_GUARD = "detail_active_call_guard"
        private const val KEY_PENDING_SWITCH = "pending_switch_key"
        private const val KEY_PENDING_VALUE = "pending_switch_val"

        private const val SWITCH_CROSS_SIM = "allow_cross_sim"
        private const val SWITCH_VPN_BYPASS = "vpn_bypass"
        private const val SWITCH_SAME_SIM_CELL = "allow_same_sim_cell"
        private const val SWITCH_MOCK_LOOPBACK = "mock_loopback"

        fun createIntent(context: Context, slotId: Int): Intent {
            return Intent(context, SlotDetailActivity::class.java).putExtra(EXTRA_SLOT_ID, slotId)
        }
    }
}
