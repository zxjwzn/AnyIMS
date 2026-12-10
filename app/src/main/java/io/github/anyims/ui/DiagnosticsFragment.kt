package io.github.anyims.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.databinding.FragmentDiagnosticsBinding
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.LogFilterEngine
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * L1 Diagnostics & Live Logs Tab:
 * DiffUtil-backed RecyclerView driven by LogFilterEngine, throttled real-time search & log streaming,
 * level filter chips, auto-scroll-to-bottom tracking + FAB, SIM Probe, Status Dump, Filter/Export, and Clear.
 */
class DiagnosticsFragment : Fragment(), ScrollableTab {

    private var _binding: FragmentDiagnosticsBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)

    private lateinit var logAdapter: LogAdapter
    private lateinit var layoutManager: LinearLayoutManager

    private var selectedLevel: LogFilterEngine.LogLevel = LogFilterEngine.LogLevel.ALL
    private var tagFilter: String = ""
    private var searchQuery: String = ""
    private var autoScrollEnabled: Boolean = true
    private var isSyncingFilterUi: Boolean = false
    private var lastTotalCount: Int = 0
    private val pendingLogRefresh = AtomicBoolean(false)
    private var confirmDialog: AlertDialog? = null

    private val coalescedLogRefresh = Runnable {
        pendingLogRefresh.set(false)
        if (isAdded && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && _binding != null) {
            refreshLogList()
        }
    }

    private val searchDebounceRunnable = Runnable {
        if (isAdded && _binding != null) {
            refreshLogList()
        }
    }

    private val logListener: (String) -> Unit = {
        scheduleCoalescedLogRefresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            selectedLevel = LogFilterEngine.LogLevel.fromCode(
                savedInstanceState.getString(KEY_LEVEL, LogFilterEngine.LogLevel.ALL.code)
            )
            tagFilter = savedInstanceState.getString(KEY_TAG, "")
            searchQuery = savedInstanceState.getString(KEY_QUERY, "")
            autoScrollEnabled = savedInstanceState.getBoolean(KEY_AUTO_SCROLL, true)
        }

        childFragmentManager.setFragmentResultListener(LogFilterBottomSheet.RESULT_KEY, this) { _, bundle ->
            when (bundle.getString(LogFilterBottomSheet.EXTRA_ACTION)) {
                LogFilterBottomSheet.ACTION_APPLY -> {
                    selectedLevel = LogFilterEngine.LogLevel.fromCode(
                        bundle.getString(LogFilterBottomSheet.EXTRA_LEVEL, LogFilterEngine.LogLevel.ALL.code)
                    )
                    tagFilter = bundle.getString(LogFilterBottomSheet.EXTRA_TAG, "").trim()
                    syncFilterWidgetsFromState()
                    refreshLogList()
                }
                LogFilterBottomSheet.ACTION_CLEARED -> {
                    refreshLogList()
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDiagnosticsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        logAdapter = LogAdapter { entry ->
            val ctx = context ?: return@LogAdapter
            val copied = copyToClipboard(ctx, "AnyIMS Log Line", entry.rawLine)
            showSnackbar(if (copied) "已复制" else "复制失败")
        }
        layoutManager = LinearLayoutManager(requireContext()).apply {
            stackFromEnd = false
        }
        binding.rvLogs.layoutManager = layoutManager
        binding.rvLogs.adapter = logAdapter
        binding.rvLogs.itemAnimator = null

        binding.rvLogs.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    hideSoftKeyboard()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val atBottom = !recyclerView.canScrollVertically(1)
                if (atBottom) {
                    autoScrollEnabled = true
                    binding.fabScrollBottom.hide()
                } else if (dy < 0) {
                    autoScrollEnabled = false
                    if (logAdapter.itemCount > 0) {
                        binding.fabScrollBottom.show()
                    }
                }
            }
        })

        binding.fabScrollBottom.setOnClickListener {
            autoScrollEnabled = true
            scrollLogsToBottom(smooth = true)
            binding.fabScrollBottom.hide()
        }

        // Quick Diagnostic Actions
        binding.btnDiagProbeSim.setOnClickListener {
            if (!debouncer.tryAcquire("diag_probe_sim")) return@setOnClickListener
            childFragmentManager.showUnique(SimProbeBottomSheet.TAG) {
                SimProbeBottomSheet.newInstance()
            }
        }

        binding.btnDiagDumpStatus.setOnClickListener {
            if (!debouncer.tryAcquire("diag_dump_status")) return@setOnClickListener
            val appCtx = context?.applicationContext ?: return@setOnClickListener
            UiExecutors.actionExecutor.execute {
                UiDiagnosticsHelper.dumpStatusToLog(appCtx)
                mainHandler.post {
                    if (isAdded && _binding != null) {
                        refreshLogList()
                        showSnackbar(getString(R.string.diag_status_dumped))
                    }
                }
            }
        }

        binding.btnDiagFilterExport.setOnClickListener {
            if (!debouncer.tryAcquire("diag_filter_export")) return@setOnClickListener
            childFragmentManager.showUnique(LogFilterBottomSheet.TAG) {
                LogFilterBottomSheet.newInstance(selectedLevel, tagFilter, searchQuery)
            }
        }

        binding.btnDiagClearLog.setOnClickListener {
            if (!debouncer.tryAcquire("diag_clear_log")) return@setOnClickListener
            if (lastTotalCount == 0 && AnyImsLog.lineCount() == 0) {
                showSnackbar("暂无日志")
                return@setOnClickListener
            }
            if (confirmDialog?.isShowing == true) return@setOnClickListener
            val alert = MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.diag_clear_confirm_title)
                .setMessage(R.string.diag_clear_confirm_msg)
                .setPositiveButton(R.string.action_clear) { _, _ ->
                    AnyImsLog.clear()
                    refreshLogList()
                    showSnackbar(getString(R.string.diag_cleared_snackbar))
                }
                .setNegativeButton(R.string.action_cancel, null)
                .create()
            alert.setOnDismissListener {
                if (confirmDialog === alert) {
                    confirmDialog = null
                }
            }
            confirmDialog = alert
            alert.show()
        }

        // Search input (150ms debounce)
        binding.etLogSearch.doAfterTextChanged { editable ->
            if (isSyncingFilterUi) return@doAfterTextChanged
            searchQuery = editable?.toString().orEmpty()
            mainHandler.removeCallbacks(searchDebounceRunnable)
            mainHandler.postDelayed(searchDebounceRunnable, SEARCH_DEBOUNCE_MS)
        }

        // Level filter chips
        binding.chipGroupLogLevel.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingFilterUi) return@setOnCheckedStateChangeListener
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            selectedLevel = when (id) {
                R.id.chip_level_i -> LogFilterEngine.LogLevel.INFO
                R.id.chip_level_w -> LogFilterEngine.LogLevel.WARN
                R.id.chip_level_e -> LogFilterEngine.LogLevel.ERROR
                else -> LogFilterEngine.LogLevel.ALL
            }
            refreshLogList()
        }

        binding.chipActiveTagFilter.setOnCloseIconClickListener {
            tagFilter = ""
            syncFilterWidgetsFromState()
            refreshLogList()
        }

        binding.btnResetLogFilter.setOnClickListener {
            selectedLevel = LogFilterEngine.LogLevel.ALL
            tagFilter = ""
            searchQuery = ""
            syncFilterWidgetsFromState()
            refreshLogList()
        }

        syncFilterWidgetsFromState()
        refreshLogList()
    }

    override fun onStart() {
        super.onStart()
        AnyImsLog.addListener(logListener)
        refreshLogList()
    }

    override fun onStop() {
        AnyImsLog.removeListener(logListener)
        pendingLogRefresh.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LEVEL, selectedLevel.code)
        outState.putString(KEY_TAG, tagFilter)
        outState.putString(KEY_QUERY, searchQuery)
        outState.putBoolean(KEY_AUTO_SCROLL, autoScrollEnabled)
    }

    override fun onDestroyView() {
        pendingLogRefresh.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        confirmDialog?.dismiss()
        confirmDialog = null
        _binding?.rvLogs?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    override fun scrollToTop() {
        val b = _binding ?: return
        if (logAdapter.itemCount > 0) {
            autoScrollEnabled = false
            b.rvLogs.smoothScrollToPosition(0)
        }
    }

    private fun scheduleCoalescedLogRefresh() {
        if (!pendingLogRefresh.compareAndSet(false, true)) return
        mainHandler.postDelayed(coalescedLogRefresh, LOG_COALESCE_MS)
    }

    private fun syncFilterWidgetsFromState() {
        val b = _binding ?: return
        isSyncingFilterUi = true

        val targetChipId = when (selectedLevel) {
            LogFilterEngine.LogLevel.INFO -> R.id.chip_level_i
            LogFilterEngine.LogLevel.WARN -> R.id.chip_level_w
            LogFilterEngine.LogLevel.ERROR -> R.id.chip_level_e
            LogFilterEngine.LogLevel.ALL -> R.id.chip_level_all
        }
        if (b.chipGroupLogLevel.checkedChipId != targetChipId) {
            b.chipGroupLogLevel.check(targetChipId)
        }

        val currentSearch = b.etLogSearch.text?.toString().orEmpty()
        if (currentSearch != searchQuery) {
            b.etLogSearch.setText(searchQuery)
            b.etLogSearch.setSelection(searchQuery.length)
        }

        if (tagFilter.isNotBlank()) {
            b.chipActiveTagFilter.isVisible = true
            b.chipActiveTagFilter.text = "Tag: $tagFilter"
        } else {
            b.chipActiveTagFilter.isVisible = false
        }

        isSyncingFilterUi = false
    }

    private fun refreshLogList() {
        val b = _binding ?: return
        val rawLines = AnyImsLog.snapshotLines()
        val criteria = LogFilterEngine.LogFilterCriteria(
            level = selectedLevel,
            tagQuery = tagFilter,
            textQuery = searchQuery,
            maxLines = LogFilterEngine.DEFAULT_MAX_LINES
        )
        val result = LogFilterEngine.filterLines(rawLines, criteria)
        lastTotalCount = result.totalCount

        b.btnDiagClearLog.isEnabled = result.totalCount > 0
        b.tvLogStats.text = if (result.truncated) {
            getString(
                R.string.diag_stats_truncated_format,
                result.entries.size,
                result.matchedCount,
                result.totalCount
            )
        } else {
            getString(R.string.diag_stats_format, result.entries.size, result.totalCount)
        }

        val isEmpty = result.entries.isEmpty()
        b.rvLogs.isVisible = !isEmpty
        b.layoutEmptyLogs.isVisible = isEmpty

        if (isEmpty) {
            b.fabScrollBottom.hide()
            b.tvEmptyLogsSubtitle.isVisible = false
            if (result.totalCount == 0) {
                b.tvEmptyLogsTitle.setText(R.string.diag_empty_title)
                b.btnResetLogFilter.isVisible = false
            } else {
                b.tvEmptyLogsTitle.text = "无匹配日志"
                b.btnResetLogFilter.isVisible = true
            }
        }

        val shouldFollowBottom = autoScrollEnabled && !isEmpty
        logAdapter.submitList(result.entries) {
            if (shouldFollowBottom && isAdded && _binding != null) {
                scrollLogsToBottom(smooth = false)
            }
        }
    }

    private fun scrollLogsToBottom(smooth: Boolean) {
        val b = _binding ?: return
        val count = logAdapter.itemCount
        if (count <= 0) return
        if (smooth) {
            b.rvLogs.smoothScrollToPosition(count - 1)
        } else {
            b.rvLogs.scrollToPosition(count - 1)
        }
    }

    private fun hideSoftKeyboard() {
        val view = _binding?.etLogSearch ?: return
        if (view.hasFocus()) {
            view.clearFocus()
        }
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun showSnackbar(message: String) {
        val root = _binding?.diagRoot ?: return
        Snackbar.make(root, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val LOG_COALESCE_MS = 120L
        private const val SEARCH_DEBOUNCE_MS = 150L
        private const val KEY_LEVEL = "diag_key_level"
        private const val KEY_TAG = "diag_key_tag"
        private const val KEY_QUERY = "diag_key_query"
        private const val KEY_AUTO_SCROLL = "diag_key_auto_scroll"
    }
}
