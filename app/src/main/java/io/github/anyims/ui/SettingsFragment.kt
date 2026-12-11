package io.github.anyims.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import io.github.anyims.R
import io.github.anyims.config.AnyImsConfigStore
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.FragmentSettingsBinding
import io.github.anyims.engine.AutoDataSimController
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.engine.SlotStatusSnapshot
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ui.model.AutoDataSimUiMapper
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.HealthSeverity
import io.github.anyims.ui.model.SimProfileUiMapper
import io.github.anyims.ui.model.UiActionGuard

/**
 * L1 Settings Tab:
 * Compact environment health card (opens Permission Guide), Boot Auto-Restore status, and About.
 */
class SettingsFragment : Fragment(), ScrollableTab {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private var isBindingBootSwitch: Boolean = false

    private val statusListener: (SlotStatusSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshBootRestoreSummary()
            }
        }
    }

    private val profilesListener: (SimProfilesSnapshot) -> Unit = { snapshot ->
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshSimProfilesSummary(snapshot)
                refreshAutoDataSimSummary(profilesSnapshot = snapshot)
            }
        }
    }

    private val autoDataListener: (AutoDataSimSnapshot) -> Unit = { snapshot ->
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshAutoDataSimSummary(autoSnapshot = snapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.cardSystemHealth.setOnClickListener {
            if (!debouncer.tryAcquire("settings_open_perm_guide")) return@setOnClickListener
            childFragmentManager.showUnique(PermissionGuideBottomSheet.TAG) {
                PermissionGuideBottomSheet.newInstance()
            }
        }

        binding.rowSimProfiles.setOnClickListener {
            if (!debouncer.tryAcquire("settings_open_sim_profiles")) return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            startActivity(SimProfilesActivity.createIntent(ctx))
        }

        binding.rowAutoDataSim.setOnClickListener {
            if (!debouncer.tryAcquire("settings_open_auto_data_sim")) return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            startActivity(AutoDataSimActivity.createIntent(ctx))
        }

        binding.cardBootRestoreInfo.setOnClickListener {
            binding.switchBootRestore.toggle()
        }

        binding.rowAboutAnyims.setOnClickListener {
            if (!debouncer.tryAcquire("settings_open_about")) return@setOnClickListener
            childFragmentManager.showUnique(AboutBottomSheet.TAG) {
                AboutBottomSheet.newInstance()
            }
        }

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        VoWiFiSessionManager.addStatusListener(statusListener)
        SimProfileManager.addProfilesListener(profilesListener)
        AutoDataSimController.addListener(autoDataListener)
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onStop() {
        VoWiFiSessionManager.removeStatusListener(statusListener)
        SimProfileManager.removeProfilesListener(profilesListener)
        AutoDataSimController.removeListener(autoDataListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    override fun scrollToTop() {
        _binding?.scrollSettings?.smoothScrollTo(0, 0)
    }

    fun refreshAll() {
        if (!isAdded || _binding == null) return
        refreshHealthCard()
        refreshSimProfilesSummary()
        refreshAutoDataSimSummary()
        refreshBootRestoreSummary()
        refreshAboutSubtitle()
    }

    private fun refreshSimProfilesSummary(snapshot: SimProfilesSnapshot? = null) {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val snap = snapshot ?: SimProfileManager.getSnapshot(appCtx)
        val summary = SimProfileUiMapper.summarize(snap)
        b.tvSimProfilesSubtitle.text = when {
            summary.totalCount == 0 ->
                getString(R.string.settings_sim_profiles_subtitle_empty)
            !summary.autoSwitchEnabled ->
                getString(R.string.settings_sim_profiles_subtitle_count_paused, summary.totalCount)
            else ->
                getString(
                    R.string.settings_sim_profiles_subtitle_count,
                    summary.totalCount,
                    summary.activeCount
                )
        }
    }

    private fun refreshAutoDataSimSummary(
        autoSnapshot: AutoDataSimSnapshot? = null,
        profilesSnapshot: SimProfilesSnapshot? = null
    ) {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val autoSnap = autoSnapshot ?: AutoDataSimController.getSnapshot(appCtx)
        val profSnap = profilesSnapshot ?: SimProfileManager.getSnapshot(appCtx)
        val summary = AutoDataSimUiMapper.summarizeForSettings(autoSnap, profSnap)
        b.tvAutoDataSimSubtitle.text = summary.subtitle
    }

    private fun refreshHealthCard() {
        val b = _binding ?: return
        val ctx = context ?: return
        val health = UiEnvironmentChecker.inspect(ctx)

        val (iconRes, badgeText, badgeTone, cardBgRes) = when (health.overallSeverity) {
            HealthSeverity.OK -> Quad(
                R.drawable.ic_check_circle,
                "正常",
                BadgeTone.SUCCESS,
                R.color.status_success_container
            )
            HealthSeverity.WARNING -> Quad(
                R.drawable.ic_warning,
                "待授权",
                BadgeTone.WARNING,
                R.color.status_warning_container
            )
            HealthSeverity.CRITICAL -> Quad(
                R.drawable.ic_error,
                "异常",
                BadgeTone.ERROR,
                R.color.status_error_container
            )
        }

        val toneColors = UiBadgeStyle.colors(ctx, badgeTone)
        b.cardSystemHealth.setCardBackgroundColor(ContextCompat.getColor(ctx, cardBgRes))
        b.ivHealthIcon.setImageResource(iconRes)
        b.ivHealthIcon.imageTintList = ColorStateList.valueOf(toneColors.onContainerFg)
        b.tvHealthTitle.text = health.summaryTitle
        b.tvHealthTitle.setTextColor(toneColors.onContainerFg)
        b.tvHealthSubtitle.text = health.summarySubtitle
        b.tvHealthSubtitle.setTextColor(toneColors.onContainerFg)

        UiBadgeStyle.applyChip(b.chipHealthBadge, badgeText, badgeTone)
        val badgeBg = ColorUtils.compositeColors(
            ColorUtils.setAlphaComponent(toneColors.onContainerFg, 28),
            toneColors.containerBg
        )
        val badgeStroke = ColorUtils.setAlphaComponent(toneColors.onContainerFg, 115)
        b.chipHealthBadge.chipBackgroundColor = ColorStateList.valueOf(badgeBg)
        b.chipHealthBadge.chipStrokeWidth = resources.displayMetrics.density * 1f
        b.chipHealthBadge.chipStrokeColor = ColorStateList.valueOf(badgeStroke)
    }

    private fun refreshBootRestoreSummary() {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val autoRestore = AnyImsConfigStore.isAutoRestoreOnBoot(appCtx)
        val enabledSlots = (0..1).filter { AnyImsConfigStore.load(appCtx, it).enabled }

        isBindingBootSwitch = true
        b.switchBootRestore.setOnCheckedChangeListener(null)
        if (b.switchBootRestore.isChecked != autoRestore) {
            b.switchBootRestore.isChecked = autoRestore
        }
        b.switchBootRestore.setOnCheckedChangeListener { _, isChecked ->
            if (!UiActionGuard.canProcessUserSwitchChange(
                    isBindingUi = isBindingBootSwitch,
                    isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
            ) {
                return@setOnCheckedChangeListener
            }
            AnyImsConfigStore.setAutoRestoreOnBoot(appCtx, isChecked)
            refreshBootRestoreSummary()
        }
        isBindingBootSwitch = false

        b.tvBootRestoreStatus.text = when {
            !autoRestore -> getString(R.string.settings_boot_restore_status_off)
            enabledSlots.isEmpty() -> getString(R.string.settings_boot_restore_status_none)
            else -> {
                val slotNames = enabledSlots.joinToString("、") { "SIM ${it + 1}" }
                getString(R.string.settings_boot_restore_status_active, slotNames)
            }
        }
    }

    private fun refreshAboutSubtitle() {
        val b = _binding ?: return
        val ctx = context ?: return
        val ver = UiPackageInfo.read(ctx)
        b.tvAboutSubtitle.text = getString(R.string.settings_about_subtitle, ver.versionName)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
