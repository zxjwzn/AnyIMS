package io.github.anyims.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.anyims.databinding.ItemSimProfileCardBinding
import io.github.anyims.ui.model.BadgeTone
import io.github.anyims.ui.model.SimProfileItemUi
import io.github.anyims.ui.model.SimProfileUiMapper

/**
 * DiffUtil-backed Material 3 card adapter for remembered SIM/eSIM profiles.
 */
class SimProfileAdapter(
    private val onEditClick: (SimProfileItemUi) -> Unit,
    private val onDeleteClick: (SimProfileItemUi) -> Unit
) : ListAdapter<SimProfileItemUi, SimProfileAdapter.ProfileViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProfileViewHolder {
        val binding = ItemSimProfileCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ProfileViewHolder(binding, onEditClick, onDeleteClick)
    }

    override fun onBindViewHolder(holder: ProfileViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ProfileViewHolder(
        private val binding: ItemSimProfileCardBinding,
        private val onEditClick: (SimProfileItemUi) -> Unit,
        private val onDeleteClick: (SimProfileItemUi) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: SimProfileItemUi? = null
        private val pillChips = listOf(
            binding.chipPill0,
            binding.chipPill1,
            binding.chipPill2,
            binding.chipPill3
        )

        init {
            binding.cardSimProfile.setOnClickListener {
                boundItem?.let(onEditClick)
            }
            binding.btnProfileEdit.setOnClickListener {
                boundItem?.let(onEditClick)
            }
            binding.btnProfileDelete.setOnClickListener {
                boundItem?.let(onDeleteClick)
            }
        }

        fun bind(item: SimProfileItemUi) {
            boundItem = item
            val ctx = binding.root.context

            val iconTone = if (item.isActive) BadgeTone.SUCCESS else BadgeTone.NEUTRAL
            binding.ivProfileSimIcon.imageTintList = ColorStateList.valueOf(
                UiBadgeStyle.colors(ctx, iconTone).accentFg
            )

            binding.tvProfileTitle.text = item.displayTitle
            binding.tvProfileSubtitle.text = item.subtitle
            binding.tvProfileFooter.text = item.footerText

            UiBadgeStyle.applyChip(binding.chipProfileType, item.typeBadge, item.typeTone)
            UiBadgeStyle.applyChip(binding.chipProfileStatus, item.statusBadge, item.statusTone)

            val visiblePills = SimProfileUiMapper.compactPills(item.configPills, pillChips.size)
            for (i in pillChips.indices) {
                val chip = pillChips[i]
                if (i < visiblePills.size) {
                    val pill = visiblePills[i]
                    chip.isVisible = true
                    UiBadgeStyle.applyChip(chip, pill.label, pill.tone)
                } else {
                    chip.isVisible = false
                }
            }

            binding.btnProfileDelete.isVisible = item.canDelete
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<SimProfileItemUi>() {
            override fun areItemsTheSame(
                oldItem: SimProfileItemUi,
                newItem: SimProfileItemUi
            ): Boolean = oldItem.cardKey == newItem.cardKey

            override fun areContentsTheSame(
                oldItem: SimProfileItemUi,
                newItem: SimProfileItemUi
            ): Boolean = oldItem == newItem
        }
    }
}
