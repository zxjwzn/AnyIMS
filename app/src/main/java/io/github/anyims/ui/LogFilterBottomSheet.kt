package io.github.anyims.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.anyims.R
import io.github.anyims.databinding.SheetLogFilterBinding
import io.github.anyims.ui.model.ClickDebouncer
import io.github.anyims.ui.model.LogFilterEngine
import io.github.anyims.util.AnyImsLog

/**
 * BottomSheet for filtering logs by level & component tag, copying filtered logs,
 * sharing via ACTION_SEND with truncation/ActivityNotFound fallbacks, and clearing all logs.
 */
class LogFilterBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetLogFilterBinding? = null
    private val binding get() = _binding!!

    private val debouncer = ClickDebouncer(600L)
    private var selectedLevel: LogFilterEngine.LogLevel = LogFilterEngine.LogLevel.ALL
    private var tagQuery: String = ""
    private var searchQuery: String = ""
    private var isSyncingUi: Boolean = false
    private var confirmDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = arguments
        val levelCode = savedInstanceState?.getString(KEY_LEVEL)
            ?: args?.getString(ARG_LEVEL)
            ?: LogFilterEngine.LogLevel.ALL.code
        selectedLevel = LogFilterEngine.LogLevel.fromCode(levelCode)
        tagQuery = savedInstanceState?.getString(KEY_TAG)
            ?: args?.getString(ARG_TAG)
            ?: ""
        searchQuery = args?.getString(ARG_QUERY) ?: ""
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetLogFilterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyBottomNavInsetsPadding()

        isSyncingUi = true
        selectLevelChip(selectedLevel)
        binding.etSheetTagFilter.setText(tagQuery)
        isSyncingUi = false

        binding.btnSheetClose.setOnClickListener {
            dismissAllowingStateLoss()
        }

        binding.chipGroupSheetLevel.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingUi) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            selectedLevel = when (checkedId) {
                R.id.chip_sheet_i -> LogFilterEngine.LogLevel.INFO
                R.id.chip_sheet_w -> LogFilterEngine.LogLevel.WARN
                R.id.chip_sheet_e -> LogFilterEngine.LogLevel.ERROR
                else -> LogFilterEngine.LogLevel.ALL
            }
            refreshPreview()
        }

        binding.etSheetTagFilter.doAfterTextChanged { editable ->
            if (isSyncingUi) return@doAfterTextChanged
            tagQuery = editable?.toString().orEmpty()
            refreshPreview()
        }

        binding.btnSheetApplyFilter.setOnClickListener {
            if (!debouncer.tryAcquire("log_sheet_apply")) return@setOnClickListener
            parentFragmentManager.setFragmentResult(
                RESULT_KEY,
                bundleOf(
                    EXTRA_ACTION to ACTION_APPLY,
                    EXTRA_LEVEL to selectedLevel.code,
                    EXTRA_TAG to tagQuery.trim()
                )
            )
            dismissAllowingStateLoss()
        }

        binding.btnSheetCopyLogs.setOnClickListener {
            if (!debouncer.tryAcquire("log_sheet_copy")) return@setOnClickListener
            copyFilteredLogs()
        }

        binding.btnSheetShareLogs.setOnClickListener {
            if (!debouncer.tryAcquire("log_sheet_share")) return@setOnClickListener
            shareFilteredLogs()
        }

        binding.btnSheetClearAll.setOnClickListener {
            if (!debouncer.tryAcquire("log_sheet_clear")) return@setOnClickListener
            confirmClearAllLogs()
        }

        populateQuickTagChips()
        refreshPreview()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LEVEL, selectedLevel.code)
        outState.putString(KEY_TAG, tagQuery)
    }

    override fun onDestroyView() {
        confirmDialog?.dismiss()
        confirmDialog = null
        _binding = null
        super.onDestroyView()
    }

    private fun selectLevelChip(level: LogFilterEngine.LogLevel) {
        val id = when (level) {
            LogFilterEngine.LogLevel.INFO -> R.id.chip_sheet_i
            LogFilterEngine.LogLevel.WARN -> R.id.chip_sheet_w
            LogFilterEngine.LogLevel.ERROR -> R.id.chip_sheet_e
            LogFilterEngine.LogLevel.ALL -> R.id.chip_sheet_all
        }
        binding.chipGroupSheetLevel.check(id)
    }

    private fun populateQuickTagChips() {
        val b = _binding ?: return
        val ctx = context ?: return
        b.chipGroupQuickTags.removeAllViews()

        val parsed = LogFilterEngine.parseLines(AnyImsLog.snapshotLines())
        val dynamicTags = LogFilterEngine.extractUniqueTags(parsed)
        val preferred = listOf("NetEnv", "SlotCtrl", "Status", "SimProbe", "AnyImsService", "VoWiFiMgr")
        val combined = linkedSetOf<String>()
        for (t in preferred) {
            if (dynamicTags.any { it.contains(t, ignoreCase = true) }) {
                combined.add(t)
            }
        }
        for (t in dynamicTags) {
            if (combined.size >= 8) break
            combined.add(t)
        }
        if (combined.isEmpty()) {
            combined.addAll(listOf("NetEnv", "SlotCtrl", "Status", "SimProbe"))
        }

        for (tag in combined) {
            val chip = Chip(ctx).apply {
                text = tag
                isCheckable = false
                setEnsureMinTouchTargetSize(false)
                setOnClickListener {
                    binding.etSheetTagFilter.setText(tag)
                    binding.etSheetTagFilter.setSelection(tag.length)
                }
            }
            b.chipGroupQuickTags.addView(chip)
        }
    }

    private fun currentFilteredResult(): LogFilterEngine.LogFilterResult {
        val criteria = LogFilterEngine.LogFilterCriteria(
            level = selectedLevel,
            tagQuery = tagQuery,
            textQuery = searchQuery,
            maxLines = LogFilterEngine.DEFAULT_MAX_LINES
        )
        return LogFilterEngine.filterLines(AnyImsLog.snapshotLines(), criteria)
    }

    private fun refreshPreview() {
        val b = _binding ?: return
        val result = currentFilteredResult()
        b.tvSheetMatchCount.text = "匹配 ${result.matchedCount} / ${result.totalCount} 条"
        b.btnSheetClearAll.isEnabled = result.totalCount > 0
    }

    private fun buildExportHeader(count: Int): String {
        val ver = UiPackageInfo.read(requireContext())
        return "AnyIMS v${ver.versionName} (${ver.versionCode}) | level=${selectedLevel.code}" +
            (if (tagQuery.isNotBlank()) " tag=${tagQuery.trim()}" else "") +
            (if (searchQuery.isNotBlank()) " query=${searchQuery.trim()}" else "") +
            " | lines=$count"
    }

    private fun copyFilteredLogs() {
        val result = currentFilteredResult()
        if (result.entries.isEmpty()) {
            Toast.makeText(requireContext(), R.string.sheet_log_nothing_to_export, Toast.LENGTH_SHORT).show()
            return
        }
        val exported = LogFilterEngine.formatForExport(
            entries = result.entries,
            header = buildExportHeader(result.entries.size),
            maxChars = LogFilterEngine.DEFAULT_MAX_EXPORT_CHARS
        )
        val ok = copyToClipboard(requireContext(), getString(R.string.sheet_log_share_subject), exported)
        val msg = if (ok) {
            getString(R.string.sheet_log_copied, result.entries.size)
        } else {
            "日志复制失败"
        }
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
    }

    private fun shareFilteredLogs() {
        val result = currentFilteredResult()
        if (result.entries.isEmpty()) {
            Toast.makeText(requireContext(), R.string.sheet_log_nothing_to_export, Toast.LENGTH_SHORT).show()
            return
        }
        val exported = LogFilterEngine.formatForExport(
            entries = result.entries,
            header = buildExportHeader(result.entries.size),
            maxChars = LogFilterEngine.DEFAULT_MAX_EXPORT_CHARS
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.sheet_log_share_subject))
            putExtra(Intent.EXTRA_TEXT, exported)
        }
        try {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.sheet_log_share)))
        } catch (_: ActivityNotFoundException) {
            copyToClipboard(requireContext(), getString(R.string.sheet_log_share_subject), exported)
            Toast.makeText(requireContext(), "无法分享，已复制到剪贴板", Toast.LENGTH_SHORT).show()
        } catch (_: RuntimeException) {
            copyToClipboard(requireContext(), getString(R.string.sheet_log_share_subject), exported)
            Toast.makeText(requireContext(), "日志较大，已复制到剪贴板", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmClearAllLogs() {
        if (confirmDialog?.isShowing == true) return
        val alert = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.diag_clear_confirm_title)
            .setMessage(R.string.diag_clear_confirm_msg)
            .setPositiveButton(R.string.action_clear) { _, _ ->
                AnyImsLog.clear()
                refreshPreview()
                parentFragmentManager.setFragmentResult(
                    RESULT_KEY,
                    bundleOf(EXTRA_ACTION to ACTION_CLEARED)
                )
                Toast.makeText(requireContext(), R.string.diag_cleared_snackbar, Toast.LENGTH_SHORT).show()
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

    companion object {
        const val TAG = "log_filter_sheet"
        const val RESULT_KEY = "result_log_filter_sheet"
        const val EXTRA_ACTION = "extra_action"
        const val EXTRA_LEVEL = "extra_level"
        const val EXTRA_TAG = "extra_tag"
        const val ACTION_APPLY = "action_apply"
        const val ACTION_CLEARED = "action_cleared"

        private const val ARG_LEVEL = "arg_level"
        private const val ARG_TAG = "arg_tag"
        private const val ARG_QUERY = "arg_query"
        private const val KEY_LEVEL = "key_level"
        private const val KEY_TAG = "key_tag"

        fun newInstance(
            level: LogFilterEngine.LogLevel,
            tagFilter: String,
            searchQuery: String
        ): LogFilterBottomSheet {
            return LogFilterBottomSheet().apply {
                arguments = bundleOf(
                    ARG_LEVEL to level.code,
                    ARG_TAG to tagFilter,
                    ARG_QUERY to searchQuery
                )
            }
        }
    }
}
