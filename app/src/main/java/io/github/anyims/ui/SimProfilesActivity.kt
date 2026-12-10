package io.github.anyims.ui

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MenuItem
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.config.DeleteProfileStatus
import io.github.anyims.config.SaveProfileStatus
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.ActivitySimProfilesBinding
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.SimProfileItemUi
import io.github.anyims.ui.model.SimProfileUiMapper
import io.github.anyims.ui.model.UiActionGuard

/**
 * L2 Remembered SIM/eSIM Profiles Activity:
 * Lists all active and historical/downloaded SIM/eSIM cards with their saved AnyIMS configs,
 * hosts the global "切卡自动切换配置" toggle, opens [SimProfileEditBottomSheet] on tap,
 * and allows deleting inactive card records with confirmation.
 */
class SimProfilesActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySimProfilesBinding
    private lateinit var adapter: SimProfileAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private var isBindingAutoSwitch: Boolean = false
    private var deleteConfirmDialog: AlertDialog? = null

    private val profilesListener: (SimProfilesSnapshot) -> Unit = { snapshot ->
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                renderSnapshot(snapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SimProfileManager.ensureStarted(applicationContext)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySimProfilesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupToolbarAndBackNavigation()
        setupControls()
        setupFragmentResultListeners()

        renderSnapshot(SimProfileManager.getSnapshot(applicationContext))
    }

    override fun onStart() {
        super.onStart()
        SimProfileManager.addProfilesListener(profilesListener)
        renderSnapshot(SimProfileManager.getSnapshot(applicationContext))
        triggerSync(showFeedback = false, reason = "profiles_page_open")
    }

    override fun onStop() {
        SimProfileManager.removeProfilesListener(profilesListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onDestroy() {
        val dlg = deleteConfirmDialog
        deleteConfirmDialog = null
        if (dlg?.isShowing == true) {
            dlg.dismiss()
        }
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val initialAppBarTop = binding.appBarSimProfiles.paddingTop
        val initialContentLeft = binding.layoutSimProfilesContent.paddingLeft
        val initialContentRight = binding.layoutSimProfilesContent.paddingRight
        val initialRvBottom = binding.rvSimProfiles.paddingBottom
        val initialEmptyBottom = binding.layoutEmptyProfiles.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinatorSimProfiles) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarSimProfiles.updatePadding(
                top = initialAppBarTop + sysBars.top,
                left = sysBars.left,
                right = sysBars.right
            )
            binding.layoutSimProfilesContent.updatePadding(
                left = initialContentLeft + sysBars.left,
                right = initialContentRight + sysBars.right
            )
            binding.rvSimProfiles.updatePadding(
                bottom = initialRvBottom + sysBars.bottom
            )
            binding.layoutEmptyProfiles.updatePadding(
                bottom = initialEmptyBottom + sysBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.coordinatorSimProfiles)
    }

    private fun setupToolbarAndBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })

        binding.toolbarSimProfiles.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        val syncItem = binding.toolbarSimProfiles.menu.add(
            0,
            MENU_ID_SYNC,
            0,
            R.string.action_refresh
        )
        syncItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_refresh)?.mutate()
        if (icon != null) {
            val tintColor = MaterialColors.getColor(
                binding.toolbarSimProfiles,
                com.google.android.material.R.attr.colorOnSurface
            )
            DrawableCompat.setTint(icon, tintColor)
            syncItem.icon = icon
        }

        binding.toolbarSimProfiles.setOnMenuItemClickListener { item ->
            if (item.itemId == MENU_ID_SYNC) {
                if (debouncer.tryAcquire("profiles_toolbar_sync")) {
                    triggerSync(showFeedback = true, reason = "manual_ui")
                }
                true
            } else {
                false
            }
        }
    }

    private fun setupControls() {
        binding.rowAutoSwitch.setOnClickListener {
            binding.switchAutoSwitch.toggle()
        }

        adapter = SimProfileAdapter(
            onEditClick = { item -> openEditSheet(item) },
            onDeleteClick = { item -> promptDeleteProfile(item) }
        )
        binding.rvSimProfiles.layoutManager = LinearLayoutManager(this)
        binding.rvSimProfiles.adapter = adapter
        binding.rvSimProfiles.itemAnimator = null

        binding.btnEmptyRescan.setOnClickListener {
            if (!debouncer.tryAcquire("profiles_empty_rescan")) return@setOnClickListener
            triggerSync(showFeedback = true, reason = "empty_rescan")
        }
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            SimProfileEditBottomSheet.RESULT_KEY_SAVED,
            this
        ) { _, bundle ->
            renderSnapshot(SimProfileManager.getSnapshot(applicationContext))
            val statusName = bundle.getString(SimProfileEditBottomSheet.RESULT_STATUS)
            val appliedSlot = bundle.getInt(SimProfileEditBottomSheet.RESULT_APPLIED_SLOT_ID, -1)
            val warningMsg = bundle.getString(SimProfileEditBottomSheet.RESULT_WARNING_MSG).orEmpty()
            val status = runCatching { SaveProfileStatus.valueOf(statusName.orEmpty()) }.getOrNull()

            when (status) {
                SaveProfileStatus.SAVED_PARTIAL_WARNING -> {
                    val msg = warningMsg.ifBlank {
                        if (appliedSlot >= 0) {
                            getString(R.string.sim_profiles_saved_active_snackbar, appliedSlot + 1)
                        } else {
                            getString(R.string.slot_detail_config_saved)
                        }
                    }
                    Snackbar.make(binding.coordinatorSimProfiles, msg, Snackbar.LENGTH_LONG).show()
                }
                SaveProfileStatus.SAVED_AND_APPLIED -> {
                    val msg = if (appliedSlot >= 0) {
                        getString(R.string.sim_profiles_saved_active_snackbar, appliedSlot + 1)
                    } else {
                        getString(R.string.slot_detail_config_saved)
                    }
                    showSnackbar(msg)
                }
                SaveProfileStatus.SAVED_ONLY -> {
                    showSnackbar(getString(R.string.sim_profiles_saved_inactive_snackbar))
                }
                else -> Unit
            }
        }
    }

    private fun renderSnapshot(snapshot: SimProfilesSnapshot) {
        if (isFinishing || isDestroyed) return
        bindAutoSwitch(snapshot.autoSwitchEnabled)

        val items = SimProfileUiMapper.mapList(snapshot)
        adapter.submitList(items)

        val isEmpty = items.isEmpty()
        binding.layoutProfilesHeader.isVisible = !isEmpty
        binding.rvSimProfiles.isVisible = !isEmpty
        binding.layoutEmptyProfiles.isVisible = isEmpty

        if (!isEmpty) {
            binding.tvProfilesCount.text = getString(R.string.sim_profiles_section_count, items.size)
        }
    }

    private fun bindAutoSwitch(enabled: Boolean) {
        isBindingAutoSwitch = true
        binding.switchAutoSwitch.setOnCheckedChangeListener(null)
        if (binding.switchAutoSwitch.isChecked != enabled) {
            binding.switchAutoSwitch.isChecked = enabled
        }
        binding.switchAutoSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAutoSwitchChanged(isChecked)
        }
        isBindingAutoSwitch = false

        binding.tvAutoSwitchDesc.setText(
            if (enabled) {
                R.string.sim_profiles_auto_switch_desc
            } else {
                R.string.sim_profiles_auto_switch_off_desc
            }
        )
    }

    private fun handleAutoSwitchChanged(newEnabled: Boolean) {
        if (!UiActionGuard.canProcessUserSwitchChange(
                isBindingUi = isBindingAutoSwitch,
                isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        ) {
            return
        }
        if (!debouncer.tryAcquire("profiles_toggle_auto_switch")) {
            bindAutoSwitch(!newEnabled)
            return
        }
        SimProfileManager.setAutoSwitchEnabled(applicationContext, newEnabled)
        binding.tvAutoSwitchDesc.setText(
            if (newEnabled) {
                R.string.sim_profiles_auto_switch_desc
            } else {
                R.string.sim_profiles_auto_switch_off_desc
            }
        )
    }

    private fun openEditSheet(item: SimProfileItemUi) {
        if (!debouncer.tryAcquire("edit_profile_${item.cardKey}")) return
        supportFragmentManager.showUnique(SimProfileEditBottomSheet.TAG) {
            SimProfileEditBottomSheet.newInstance(item.cardKey)
        }
    }

    private fun promptDeleteProfile(item: SimProfileItemUi) {
        if (!debouncer.tryAcquire("delete_profile_${item.cardKey}")) return
        if (!item.canDelete) {
            showSnackbar(getString(R.string.sim_profiles_delete_active_blocked))
            return
        }
        if (deleteConfirmDialog?.isShowing == true) return

        val dialog = MaterialAlertDialogBuilder(this)
            .setIcon(R.drawable.ic_warning)
            .setTitle(R.string.sim_profiles_delete_dialog_title)
            .setMessage(getString(R.string.sim_profiles_delete_dialog_msg, item.displayTitle))
            .setPositiveButton(R.string.sim_profiles_delete_confirm) { _, _ ->
                performDeleteProfile(item.cardKey)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnDismissListener {
            if (deleteConfirmDialog === dialog) {
                deleteConfirmDialog = null
            }
        }
        deleteConfirmDialog = dialog
        dialog.show()
        val errorColor = ContextCompat.getColor(this, R.color.status_error)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(errorColor)
    }

    private fun performDeleteProfile(cardKey: String) {
        val appCtx = applicationContext
        UiExecutors.actionExecutor.execute {
            val outcome = SimProfileManager.deleteProfile(appCtx, cardKey)
            val latest = SimProfileManager.getSnapshot(appCtx)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                renderSnapshot(latest)
                when (outcome.status) {
                    DeleteProfileStatus.DELETED ->
                        showSnackbar(getString(R.string.sim_profiles_deleted_snackbar))
                    DeleteProfileStatus.REFUSED_ACTIVE_CARD ->
                        showSnackbar(getString(R.string.sim_profiles_delete_active_blocked))
                    DeleteProfileStatus.NOT_FOUND -> Unit
                }
            }
        }
    }

    private fun triggerSync(showFeedback: Boolean, reason: String) {
        val appCtx = applicationContext
        UiExecutors.actionExecutor.execute {
            val fresh = SimProfileManager.syncActiveSlotsNow(appCtx, reason)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                renderSnapshot(fresh)
                if (showFeedback) {
                    showSnackbar(getString(R.string.sim_profiles_synced_snackbar))
                }
            }
        }
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.coordinatorSimProfiles, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val MENU_ID_SYNC = 1001

        fun createIntent(context: Context): Intent {
            return Intent(context, SimProfilesActivity::class.java)
        }
    }
}
