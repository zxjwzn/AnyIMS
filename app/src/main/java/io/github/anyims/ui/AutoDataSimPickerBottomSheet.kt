package io.github.anyims.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.setFragmentResult
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import io.github.anyims.R
import io.github.anyims.config.AutoDataSimSnapshot
import io.github.anyims.config.SimProfilesSnapshot
import io.github.anyims.databinding.ItemAutoDataPickerCardBinding
import io.github.anyims.databinding.SheetAutoDataSimPickerBinding
import io.github.anyims.engine.AutoDataSimController
import io.github.anyims.engine.SimProfileManager
import io.github.anyims.ui.model.AutoDataPickerCandidateUi
import io.github.anyims.ui.model.AutoDataSimUiMapper
import io.github.anyims.ui.model.ClickDebouncer

/**
 * L3 BottomSheet allowing the user to select one or more remembered active/historical SIM/eSIM
 * profiles to append to the Auto Data SIM priority list.
 */
class AutoDataSimPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetAutoDataSimPickerBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private val selectedCardKeys = LinkedHashSet<String>()
    private lateinit var adapter: PickerAdapter

    private val profilesListener: (SimProfilesSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshCandidates()
            }
        }
    }

    private val autoDataListener: (AutoDataSimSnapshot) -> Unit = {
        mainHandler.post {
            if (isAdded && _binding != null) {
                refreshCandidates()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetAutoDataSimPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val initialBottom = binding.layoutPickerFooter.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSheetAutoDataPicker) { _, insets ->
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.layoutPickerFooter.updatePadding(bottom = initialBottom + navBars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootSheetAutoDataPicker)

        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList(STATE_SELECTED_KEYS)?.let {
                selectedCardKeys.addAll(it)
            }
        }

        adapter = PickerAdapter(
            isSelected = { key -> key in selectedCardKeys },
            onToggle = { item ->
                if (!selectedCardKeys.add(item.cardKey)) {
                    selectedCardKeys.remove(item.cardKey)
                }
                refreshConfirmButton()
                adapter.notifyItemChangedByKey(item.cardKey)
            }
        )
        binding.rvPickerCandidates.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPickerCandidates.adapter = adapter
        binding.rvPickerCandidates.itemAnimator = null

        binding.btnPickerClose.setOnClickListener { dismiss() }
        binding.btnPickerCancel.setOnClickListener { dismiss() }

        binding.btnPickerRescan.setOnClickListener {
            if (!debouncer.tryAcquire("auto_data_picker_rescan")) return@setOnClickListener
            val appCtx = context?.applicationContext ?: return@setOnClickListener
            UiExecutors.actionExecutor.execute {
                SimProfileManager.syncActiveSlotsNow(appCtx, "auto_data_picker_rescan")
                mainHandler.post {
                    if (isAdded && _binding != null) {
                        refreshCandidates()
                    }
                }
            }
        }

        binding.btnPickerConfirm.setOnClickListener {
            if (!debouncer.tryAcquire("auto_data_picker_confirm")) return@setOnClickListener
            if (selectedCardKeys.isEmpty()) return@setOnClickListener
            val keysToAdd = ArrayList(selectedCardKeys)
            val appCtx = context?.applicationContext ?: return@setOnClickListener
            AutoDataSimController.addCardsToPriority(appCtx, keysToAdd)
            setFragmentResult(
                RESULT_KEY_ADDED,
                bundleOf(RESULT_ADDED_COUNT to keysToAdd.size)
            )
            dismiss()
        }

        refreshCandidates()
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
        SimProfileManager.addProfilesListener(profilesListener)
        AutoDataSimController.addListener(autoDataListener)
        refreshCandidates()
    }

    override fun onStop() {
        SimProfileManager.removeProfilesListener(profilesListener)
        AutoDataSimController.removeListener(autoDataListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_SELECTED_KEYS, ArrayList(selectedCardKeys))
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    private fun refreshCandidates() {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val autoSnap = AutoDataSimController.getSnapshot(appCtx)
        val profilesSnap = SimProfileManager.getSnapshot(appCtx)
        val candidates = AutoDataSimUiMapper.mapAvailablePickerCandidates(autoSnap, profilesSnap)

        // Drop any stale selection that was already added concurrently
        val availableKeys = candidates.map { it.cardKey }.toSet()
        selectedCardKeys.retainAll(availableKeys)

        adapter.submitList(candidates)
        val isEmpty = candidates.isEmpty()
        b.rvPickerCandidates.isVisible = !isEmpty
        b.layoutPickerEmpty.isVisible = isEmpty
        refreshConfirmButton()
    }

    private fun refreshConfirmButton() {
        val b = _binding ?: return
        val count = selectedCardKeys.size
        b.btnPickerConfirm.isEnabled = count > 0
        b.btnPickerConfirm.text = if (count > 0) {
            getString(R.string.auto_data_sim_picker_confirm_count, count)
        } else {
            getString(R.string.auto_data_sim_picker_confirm_zero)
        }
    }

    private class PickerAdapter(
        private val isSelected: (String) -> Boolean,
        private val onToggle: (AutoDataPickerCandidateUi) -> Unit
    ) : ListAdapter<AutoDataPickerCandidateUi, PickerAdapter.CandidateViewHolder>(DIFF) {

        fun notifyItemChangedByKey(cardKey: String) {
            val idx = currentList.indexOfFirst { it.cardKey == cardKey }
            if (idx >= 0) notifyItemChanged(idx)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandidateViewHolder {
            val binding = ItemAutoDataPickerCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return CandidateViewHolder(binding, isSelected, onToggle)
        }

        override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        class CandidateViewHolder(
            private val binding: ItemAutoDataPickerCardBinding,
            private val isSelected: (String) -> Boolean,
            private val onToggle: (AutoDataPickerCandidateUi) -> Unit
        ) : RecyclerView.ViewHolder(binding.root) {

            private var bound: AutoDataPickerCandidateUi? = null

            init {
                binding.cardPickerCandidate.setOnClickListener {
                    bound?.let(onToggle)
                }
            }

            fun bind(item: AutoDataPickerCandidateUi) {
                bound = item
                binding.cbPickerSelect.isChecked = isSelected(item.cardKey)
                binding.tvPickerTitle.text = item.displayTitle
                binding.tvPickerMeta.text = item.compactMeta
                UiBadgeStyle.applyChip(binding.chipPickerStatus, item.statusBadge, item.statusTone)
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<AutoDataPickerCandidateUi>() {
                override fun areItemsTheSame(
                    oldItem: AutoDataPickerCandidateUi,
                    newItem: AutoDataPickerCandidateUi
                ): Boolean = oldItem.cardKey == newItem.cardKey

                override fun areContentsTheSame(
                    oldItem: AutoDataPickerCandidateUi,
                    newItem: AutoDataPickerCandidateUi
                ): Boolean = oldItem == newItem
            }
        }
    }

    companion object {
        const val TAG = "AutoDataSimPickerBottomSheet"
        const val RESULT_KEY_ADDED = "auto_data_sim_picker_added"
        const val RESULT_ADDED_COUNT = "added_count"
        private const val STATE_SELECTED_KEYS = "selected_card_keys"

        fun newInstance(): AutoDataSimPickerBottomSheet = AutoDataSimPickerBottomSheet()
    }
}
