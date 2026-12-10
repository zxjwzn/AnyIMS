package io.github.anyims.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.databinding.SheetNetworkDetailBinding
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.net.NetworkEnvironmentMonitor
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.UiStateMapper

/**
 * Live diagnostic BottomSheet detailing Wi-Fi, Ethernet, Cellular, VPN, Airplane Mode,
 * and per-slot transport recommendation decisions.
 */
class NetworkDetailBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetNetworkDetailBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)

    private val netListener: (NetworkEnvironmentMonitor.NetworkSnapshot) -> Unit = { snap ->
        mainHandler.post {
            if (isAdded && _binding != null) {
                render(snap)
            }
        }
    }

    private val statusListener: (SlotStatusSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                render(NetworkEnvironmentMonitor.currentSnapshot)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetNetworkDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyBottomNavInsetsPadding()

        binding.btnNetClose.setOnClickListener {
            dismissAllowingStateLoss()
        }

        binding.btnNetRefresh.setOnClickListener {
            if (!debouncer.tryAcquire("net_detail_refresh")) return@setOnClickListener
            UiExecutors.actionExecutor.execute {
                val fresh = NetworkEnvironmentMonitor.refreshNow()
                mainHandler.post {
                    if (isAdded && _binding != null) {
                        render(fresh)
                    }
                }
            }
        }

        render(NetworkEnvironmentMonitor.currentSnapshot)
    }

    override fun onStart() {
        super.onStart()
        NetworkEnvironmentMonitor.addListener(netListener)
        VoWiFiSessionManager.addStatusListener(statusListener)
        render(NetworkEnvironmentMonitor.currentSnapshot)
    }

    override fun onStop() {
        NetworkEnvironmentMonitor.removeListener(netListener)
        VoWiFiSessionManager.removeStatusListener(statusListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    private fun render(snapshot: NetworkEnvironmentMonitor.NetworkSnapshot) {
        val b = _binding ?: return
        val ctx = context ?: return
        val appCtx = ctx.applicationContext

        val netUi = UiStateMapper.mapNetwork(snapshot)

        UiBadgeStyle.applyChip(b.chipSheetWifiStatus, netUi.wifi.statusLabel, netUi.wifi.tone)
        b.tvSheetWifiDetail.text = netUi.wifi.detailText

        b.cardSheetEth.isVisible = netUi.ethernet.available
        if (netUi.ethernet.available) {
            UiBadgeStyle.applyChip(b.chipSheetEthStatus, netUi.ethernet.statusLabel, netUi.ethernet.tone)
            b.tvSheetEthDetail.text = netUi.ethernet.detailText
        }

        UiBadgeStyle.applyChip(b.chipSheetCellStatus, netUi.cellular.statusLabel, netUi.cellular.tone)
        b.tvSheetCellDetail.text = netUi.cellular.detailText

        b.tvSheetVpnStatus.text = "${getString(R.string.sheet_network_vpn)}：${netUi.vpnLabel}"
        b.tvSheetTproxyStatus.text = "${getString(R.string.sheet_network_tproxy)}：${netUi.tproxyLabel}"
        val tproxyColor = when {
            netUi.tproxyActive && netUi.tproxyBypassed ->
                ContextCompat.getColor(ctx, R.color.status_info)
            netUi.tproxyActive || netUi.rootTunActive ->
                ContextCompat.getColor(ctx, R.color.status_warning)
            else ->
                MaterialColors.getColor(
                    b.tvSheetTproxyStatus,
                    com.google.android.material.R.attr.colorOnSurface
                )
        }
        b.tvSheetTproxyStatus.setTextColor(tproxyColor)
        b.tvSheetAirplaneStatus.text = "${getString(R.string.sheet_network_airplane)}：${netUi.airplaneLabel}"

        val simMap = UiSimHelper.loadActiveSimInfoMap(appCtx)
        renderSlotDecision(
            slotId = 0,
            simMap = simMap,
            snapshot = snapshot,
            headerSetter = { b.tvSheetSlot0Header.text = it },
            chipView = b.chipSheetSlot0Tech,
            reasonSetter = { b.tvSheetSlot0Reason.text = it }
        )
        renderSlotDecision(
            slotId = 1,
            simMap = simMap,
            snapshot = snapshot,
            headerSetter = { b.tvSheetSlot1Header.text = it },
            chipView = b.chipSheetSlot1Tech,
            reasonSetter = { b.tvSheetSlot1Reason.text = it }
        )
    }

    private fun renderSlotDecision(
        slotId: Int,
        simMap: Map<Int, io.github.anyims.ui.model.SimCardDisplayInfo>,
        snapshot: NetworkEnvironmentMonitor.NetworkSnapshot,
        headerSetter: (String) -> Unit,
        chipView: com.google.android.material.chip.Chip,
        reasonSetter: (String) -> Unit
    ) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val sim = UiSimHelper.forSlot(appCtx, slotId, simMap)
        val cfg = AnyImsConfigStore.load(appCtx, slotId)
        val status = VoWiFiSessionManager.getSlotStatus(appCtx, slotId)
        val effectiveSubId = when {
            sim.isPresent && sim.subId >= 0 -> sim.subId
            status.subId >= 0 -> status.subId
            else -> -1
        }
        val decision = UiStateMapper.explainSlotTransport(slotId, effectiveSubId, cfg, snapshot)

        val slotTitle = getString(R.string.sheet_network_slot_header, slotId + 1)
        val header = when {
            sim.isPresent && sim.carrierName.isNotBlank() -> "$slotTitle · ${sim.carrierName}"
            sim.isPresent -> "$slotTitle (Sub $effectiveSubId)"
            else -> "$slotTitle · 未插卡"
        }
        headerSetter(header)

        val chipText = if (decision.interfaceName != "-") {
            "${decision.recommendedLabel} · ${decision.interfaceName}"
        } else {
            decision.recommendedLabel
        }
        UiBadgeStyle.applyChip(chipView, chipText, decision.tone)
        reasonSetter(decision.explanation)
    }

    companion object {
        const val TAG = "network_detail_sheet"

        fun newInstance(): NetworkDetailBottomSheet = NetworkDetailBottomSheet()
    }
}
