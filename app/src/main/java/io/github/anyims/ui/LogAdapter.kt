package io.github.anyims.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.anyims.R
import io.github.anyims.databinding.ItemLogEntryBinding
import io.github.anyims.ui.model.LogFilterEngine

/**
 * DiffUtil-backed RecyclerView adapter rendering parsed AnyImsLog lines with color-coded
 * level pills, safe per-row display truncation, and long-press copy support.
 */
class LogAdapter(
    private val onItemLongClick: (LogFilterEngine.LogEntry) -> Unit
) : ListAdapter<LogFilterEngine.LogEntry, LogAdapter.LogViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogViewHolder {
        val binding = ItemLogEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LogViewHolder(binding, onItemLongClick)
    }

    override fun onBindViewHolder(holder: LogViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class LogViewHolder(
        private val binding: ItemLogEntryBinding,
        private val onItemLongClick: (LogFilterEngine.LogEntry) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundEntry: LogFilterEngine.LogEntry? = null

        init {
            binding.root.setOnLongClickListener {
                val entry = boundEntry ?: return@setOnLongClickListener false
                onItemLongClick(entry)
                true
            }
        }

        fun bind(entry: LogFilterEngine.LogEntry) {
            boundEntry = entry
            val ctx = binding.root.context

            val (bgRes, fgRes) = when (entry.level) {
                LogFilterEngine.LogLevel.ERROR -> R.color.log_level_error_bg to R.color.log_level_error_fg
                LogFilterEngine.LogLevel.WARN -> R.color.log_level_warn_bg to R.color.log_level_warn_fg
                LogFilterEngine.LogLevel.INFO,
                LogFilterEngine.LogLevel.ALL -> R.color.log_level_info_bg to R.color.log_level_info_fg
            }

            binding.tvLogLevelBadge.text = entry.level.code
            binding.tvLogLevelBadge.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, bgRes))
            binding.tvLogLevelBadge.setTextColor(ContextCompat.getColor(ctx, fgRes))

            if (entry.timestamp.isNotEmpty()) {
                binding.tvLogTimestamp.visibility = View.VISIBLE
                binding.tvLogTimestamp.text = entry.timestamp
            } else {
                binding.tvLogTimestamp.visibility = View.GONE
            }

            binding.tvLogTag.text = entry.tag.ifEmpty { "RAW" }

            // Guard RecyclerView layout performance against exceptionally long hex dump lines
            val displayMsg = if (entry.message.length > MAX_DISPLAY_CHARS) {
                entry.message.substring(0, MAX_DISPLAY_CHARS) + "… (已截断显示，长按可复制完整行)"
            } else {
                entry.message
            }
            binding.tvLogMessage.text = displayMsg
        }
    }

    companion object {
        private const val MAX_DISPLAY_CHARS = 1_500

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<LogFilterEngine.LogEntry>() {
            override fun areItemsTheSame(
                oldItem: LogFilterEngine.LogEntry,
                newItem: LogFilterEngine.LogEntry
            ): Boolean {
                return oldItem.index == newItem.index && oldItem.rawLine == newItem.rawLine
            }

            override fun areContentsTheSame(
                oldItem: LogFilterEngine.LogEntry,
                newItem: LogFilterEngine.LogEntry
            ): Boolean {
                return oldItem == newItem
            }
        }
    }
}
