package io.github.anyims.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MenuItem
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.config.AutoDataSimMode
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.AutoDataSimState
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.ActivityAutoDataSimBinding
import io.github.anyims.engine.AutoDataSimController
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.ui.model.AutoDataPriorityItemUi
import io.github.anyims.ui.model.AutoDataSimUiMapper
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.UiActionGuard

/**
 * L2 Auto Data SIM Priority Activity:
 * Minimal, intuitive Material 3 management screen with a dedicated Master Enable switch,
 * 2-way trigger mode selector (`仅换卡/切卡时` / `始终覆盖`), `跳过禁搜网卡` toggle,
 * and a compact 2-row draggable priority list.
 */
class AutoDataSimActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAutoDataSimBinding
    private lateinit var adapter: AutoDataSimPriorityAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private var applyMenuItem: MenuItem? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private var isBindingControls = false
    private var dragMoved = false

    private val autoDataListener: (AutoDataSimSnapshot) -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                renderAll()
            }
        }
    }

    private val profilesListener: (SimProfilesSnapshot) -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                renderAll()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SimProfileManager.ensureStarted(applicationContext)
        AutoDataSimController.ensureStarted(applicationContext)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityAutoDataSimBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupToolbarAndBackNavigation()
        setupControls()
        setupFragmentResultListeners()

        renderAll()
    }

    override fun onStart() {
        super.onStart()
        AutoDataSimController.addListener(autoDataListener)
        SimProfileManager.addProfilesListener(profilesListener)
        renderAll()
        AutoDataSimController.refreshSnapshotAsync(applicationContext)
    }

    override fun onStop() {
        AutoDataSimController.removeListener(autoDataListener)
        SimProfileManager.removeProfilesListener(profilesListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onDestroy() {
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

        val initialAppBarTop = binding.appBarAutoDataSim.paddingTop
        val initialContentLeft = binding.layoutAutoDataContent.paddingLeft
        val initialContentRight = binding.layoutAutoDataContent.paddingRight
        val initialRvBottom = binding.rvPriorityCards.paddingBottom
        val initialEmptyBottom = binding.layoutPriorityEmpty.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinatorAutoDataSim) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarAutoDataSim.updatePadding(
                top = initialAppBarTop + sysBars.top,
                left = sysBars.left,
                right = sysBars.right
            )
            binding.layoutAutoDataContent.updatePadding(
                left = initialContentLeft + sysBars.left,
                right = initialContentRight + sysBars.right
            )
            binding.rvPriorityCards.updatePadding(bottom = initialRvBottom + sysBars.bottom)
            binding.layoutPriorityEmpty.updatePadding(bottom = initialEmptyBottom + sysBars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.coordinatorAutoDataSim)
    }

    private fun setupToolbarAndBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })

        binding.toolbarAutoDataSim.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        val item = binding.toolbarAutoDataSim.menu.add(
            0,
            MENU_ID_APPLY_NOW,
            0,
            R.string.auto_data_sim_action_apply_now
        )
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        applyMenuItem = item

        binding.toolbarAutoDataSim.setOnMenuItemClickListener { menuItem ->
            if (menuItem.itemId == MENU_ID_APPLY_NOW) {
                if (debouncer.tryAcquire("auto_data_apply_now")) {
                    handleApplyNow()
                }
                true
            } else {
                false
            }
        }
    }

    private fun setupControls() {
        binding.rowAutoDataEnable.setOnClickListener {
            binding.switchAutoDataEnable.toggle()
        }

        binding.toggleAutoDataMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isBindingControls) return@addOnButtonCheckedListener
            val targetMode = when (checkedId) {
                R.id.btn_mode_on_sim_change -> AutoDataSimMode.ON_SIM_CHANGE
                R.id.btn_mode_always -> AutoDataSimMode.ALWAYS_ENFORCE
                else -> return@addOnButtonCheckedListener
            }
            AutoDataSimController.setMode(applicationContext, targetMode)
        }

        binding.rowSkipBlocked.setOnClickListener {
            binding.switchSkipBlocked.toggle()
        }

        val openPicker = {
            if (debouncer.tryAcquire("auto_data_open_picker")) {
                supportFragmentManager.showUnique(AutoDataSimPickerBottomSheet.TAG) {
                    AutoDataSimPickerBottomSheet.newInstance()
                }
            }
        }
        binding.btnAddPriorityCard.setOnClickListener { openPicker() }
        binding.btnEmptyAddCard.setOnClickListener { openPicker() }

        adapter = AutoDataSimPriorityAdapter(
            onStartDrag = { vh -> itemTouchHelper.startDrag(vh) },
            onMoveUp = { pos ->
                if (pos > 0) {
                    AutoDataSimController.movePriorityCard(applicationContext, pos, pos - 1)
                }
            },
            onMoveDown = { pos ->
                if (pos >= 0 && pos < adapter.itemCount - 1) {
                    AutoDataSimController.movePriorityCard(applicationContext, pos, pos + 1)
                }
            },
            onRemove = { item -> handleRemovePriorityItem(item) }
        )

        binding.rvPriorityCards.layoutManager = LinearLayoutManager(this)
        binding.rvPriorityCards.adapter = adapter
        binding.rvPriorityCards.itemAnimator = null

        val touchCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    dragMoved = false
                    adapter.setDragging(true)
                    viewHolder?.itemView?.alpha = 0.88f
                }
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (from < 0 || to < 0) return false
                val moved = adapter.onItemDragged(from, to)
                if (moved) dragMoved = true
                return moved
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1.0f
                val committedOrder = if (dragMoved) adapter.currentOrderedCardKeys() else null
                dragMoved = false
                adapter.setDragging(false)
                if (committedOrder != null) {
                    AutoDataSimController.setPriorityCardKeys(applicationContext, committedOrder)
                }
                renderAll()
            }
        }
        itemTouchHelper = ItemTouchHelper(touchCallback)
        itemTouchHelper.attachToRecyclerView(binding.rvPriorityCards)
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            AutoDataSimPickerBottomSheet.RESULT_KEY_ADDED,
            this
        ) { _, bundle ->
            val added = bundle.getInt(AutoDataSimPickerBottomSheet.RESULT_ADDED_COUNT, 0)
            renderAll()
            if (added > 0) {
                showSnackbar(getString(R.string.auto_data_sim_added_snackbar, added))
            }
        }
    }

    private fun renderAll() {
        if (isFinishing || isDestroyed) return
        val autoSnap = AutoDataSimController.getSnapshot(applicationContext)
        val profilesSnap = SimProfileManager.getSnapshot(applicationContext)
        val cfg = autoSnap.config.normalized()
        val enabled = cfg.isEnabled

        // 1. Single concise status line under the Master Enable switch
        val statusLine = AutoDataSimUiMapper.mapStatusLine(autoSnap, profilesSnap)
        binding.tvAutoDataStatusLine.text = statusLine.text
        val statusColor = when (statusLine.tone) {
            BadgeTone.ERROR, BadgeTone.WARNING -> UiBadgeStyle.colors(this, statusLine.tone).accentFg
            else -> MaterialColors.getColor(
                binding.tvAutoDataStatusLine,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        }
        binding.tvAutoDataStatusLine.setTextColor(statusColor)

        // 2. Master Enable switch + collapsible options (2-way mode + skip blocked)
        isBindingControls = true

        binding.switchAutoDataEnable.setOnCheckedChangeListener(null)
        if (binding.switchAutoDataEnable.isChecked != enabled) {
            binding.switchAutoDataEnable.isChecked = enabled
        }
        binding.switchAutoDataEnable.setOnCheckedChangeListener { _, isChecked ->
            if (!UiActionGuard.canProcessUserSwitchChange(
                    isBindingUi = isBindingControls,
                    isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
            ) {
                return@setOnCheckedChangeListener
            }
            AutoDataSimController.setEnabled(applicationContext, isChecked)
        }

        binding.layoutAutoDataOptions.isVisible = enabled
        val activeModeBtnId = when (cfg.effectiveActiveMode) {
            AutoDataSimMode.ALWAYS_ENFORCE -> R.id.btn_mode_always
            else -> R.id.btn_mode_on_sim_change
        }
        if (binding.toggleAutoDataMode.checkedButtonId != activeModeBtnId) {
            binding.toggleAutoDataMode.check(activeModeBtnId)
        }

        binding.switchSkipBlocked.setOnCheckedChangeListener(null)
        if (binding.switchSkipBlocked.isChecked != cfg.skipCellularBlockedCards) {
            binding.switchSkipBlocked.isChecked = cfg.skipCellularBlockedCards
        }
        binding.switchSkipBlocked.setOnCheckedChangeListener { _, isChecked ->
            if (!UiActionGuard.canProcessUserSwitchChange(
                    isBindingUi = isBindingControls,
                    isLifecycleAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
            ) {
                return@setOnCheckedChangeListener
            }
            AutoDataSimController.setSkipCellularBlocked(applicationContext, isChecked)
        }

        isBindingControls = false

        // 3. Priority list & empty state
        val items = AutoDataSimUiMapper.mapPriorityList(autoSnap, profilesSnap)
        adapter.submitItems(items)

        val isEmpty = items.isEmpty()
        binding.rvPriorityCards.isVisible = !isEmpty
        binding.layoutPriorityEmpty.isVisible = isEmpty
        binding.btnAddPriorityCard.isVisible = !isEmpty
        binding.tvPrioritySectionTitle.text = if (isEmpty) {
            getString(R.string.auto_data_sim_priority_header)
        } else {
            getString(R.string.auto_data_sim_priority_header_count, items.size)
        }

        applyMenuItem?.isVisible = enabled && !isEmpty
    }

    private fun handleRemovePriorityItem(item: AutoDataPriorityItemUi) {
        AutoDataSimController.removeCardFromPriority(applicationContext, item.cardKey)
        showSnackbar(getString(R.string.auto_data_sim_removed_snackbar, item.displayTitle))
    }

    private fun handleApplyNow() {
        val cfg = AutoDataSimController.getConfig(applicationContext)
        if (!cfg.isEnabled) {
            showSnackbar(getString(R.string.auto_data_sim_apply_off_snackbar))
            return
        }
        if (cfg.priorityCardKeys.isEmpty()) {
            showSnackbar(getString(R.string.auto_data_sim_apply_empty_snackbar))
            return
        }
        val appCtx = applicationContext
        UiExecutors.actionExecutor.execute {
            val result = AutoDataSimController.applyNow(appCtx)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                renderAll()
                val msg = when (result.state) {
                    AutoDataSimState.IDLE_MATCHED ->
                        getString(R.string.auto_data_sim_apply_matched_snackbar)
                    AutoDataSimState.IDLE_NO_PRIORITY_MATCH ->
                        getString(R.string.auto_data_sim_apply_no_match_snackbar)
                    AutoDataSimState.DEFERRED_ACTIVE_CALL ->
                        getString(R.string.auto_data_sim_apply_deferred_snackbar)
                    AutoDataSimState.COOLDOWN_ERROR ->
                        getString(
                            R.string.auto_data_sim_apply_failed_snackbar,
                            result.lastError.ifBlank { "未知错误" }
                        )
                    else -> null
                }
                if (msg != null) showSnackbar(msg)
            }
        }
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.coordinatorAutoDataSim, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val MENU_ID_APPLY_NOW = 2001

        fun createIntent(context: Context): Intent {
            return Intent(context, AutoDataSimActivity::class.java)
        }
    }
}
