package io.github.anyims.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.anyims.R
import io.github.anyims.databinding.ItemAutoDataPriorityCardBinding
import io.github.anyims.ui.model.AutoDataPriorityItemUi
import io.github.anyims.ui.model.BadgeTone
import java.util.Collections

/**
 * Compact 2-row priority-ordered adapter for Auto Data SIM cards supporting drag-and-drop
 * reordering and accessible Up/Down/Remove buttons.
 */
class AutoDataSimPriorityAdapter(
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
    private val onMoveUp: (Int) -> Unit,
    private val onMoveDown: (Int) -> Unit,
    private val onRemove: (AutoDataPriorityItemUi) -> Unit
) : RecyclerView.Adapter<AutoDataSimPriorityAdapter.PriorityViewHolder>() {

    private val items = mutableListOf<AutoDataPriorityItemUi>()
    private var isDragging = false

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return items[position].cardKey.hashCode().toLong()
    }

    override fun getItemCount(): Int = items.size

    @SuppressLint("NotifyDataSetChanged")
    fun submitItems(newItems: List<AutoDataPriorityItemUi>) {
        if (isDragging) return
        if (items == newItems) return
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun setDragging(dragging: Boolean) {
        isDragging = dragging
    }

    fun onItemDragged(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in items.indices || toPosition !in items.indices || fromPosition == toPosition) {
            return false
        }
        if (fromPosition < toPosition) {
            for (i in fromPosition until toPosition) {
                Collections.swap(items, i, i + 1)
            }
        } else {
            for (i in fromPosition downTo toPosition + 1) {
                Collections.swap(items, i, i - 1)
            }
        }
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    fun currentOrderedCardKeys(): List<String> = items.map { it.cardKey }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PriorityViewHolder {
        val binding = ItemAutoDataPriorityCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return PriorityViewHolder(binding, onStartDrag, onMoveUp, onMoveDown, onRemove)
    }

    override fun onBindViewHolder(holder: PriorityViewHolder, position: Int) {
        holder.bind(items[position])
    }

    class PriorityViewHolder(
        private val binding: ItemAutoDataPriorityCardBinding,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
        private val onMoveUp: (Int) -> Unit,
        private val onMoveDown: (Int) -> Unit,
        private val onRemove: (AutoDataPriorityItemUi) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: AutoDataPriorityItemUi? = null

        init {
            @SuppressLint("ClickableViewAccessibility")
            binding.ivDragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(this)
                }
                false
            }
            binding.btnMoveUp.setOnClickListener {
                val pos = adapterPosition
                if (pos > 0) onMoveUp(pos)
            }
            binding.btnMoveDown.setOnClickListener {
                val pos = adapterPosition
                if (pos >= 0) onMoveDown(pos)
            }
            binding.btnRemovePriority.setOnClickListener {
                boundItem?.let(onRemove)
            }
        }

        fun bind(item: AutoDataPriorityItemUi) {
            boundItem = item
            val ctx = binding.root.context

            val rankTone = when {
                item.isCurrentDataSim -> BadgeTone.SUCCESS
                item.isActive -> BadgeTone.INFO
                else -> BadgeTone.NEUTRAL
            }
            val rankColors = UiBadgeStyle.colors(ctx, rankTone)
            binding.tvPriorityRank.text = ctx.getString(R.string.auto_data_sim_rank_badge, item.rank)
            binding.tvPriorityRank.backgroundTintList = ColorStateList.valueOf(rankColors.containerBg)
            binding.tvPriorityRank.setTextColor(rankColors.onContainerFg)

            binding.tvPriorityTitle.text = item.displayTitle
            binding.tvPriorityMeta.text = item.compactMeta
            UiBadgeStyle.applyChip(binding.chipPriorityStatus, item.statusBadge, item.statusTone)

            binding.btnMoveUp.isEnabled = item.canMoveUp
            binding.btnMoveUp.alpha = if (item.canMoveUp) 1.0f else 0.35f
            binding.btnMoveDown.isEnabled = item.canMoveDown
            binding.btnMoveDown.alpha = if (item.canMoveDown) 1.0f else 0.35f
        }
    }
}
