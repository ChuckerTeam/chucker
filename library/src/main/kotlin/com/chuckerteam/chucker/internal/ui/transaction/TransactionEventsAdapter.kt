package com.chuckerteam.chucker.internal.ui.transaction

import android.text.TextUtils
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.databinding.ChuckerTransactionItemSseEventBinding
import com.chuckerteam.chucker.internal.data.entity.SseEvent

internal class TransactionEventsAdapter(
    private val onEventClick: (SseEvent) -> Unit,
) : ListAdapter<SseEvent, TransactionEventsAdapter.SseEventViewHolder>(SseEventDiffCallback) {
    private val expanded = mutableSetOf<Pair<Long, Int>>()

    // Only the unfiltered window determines which events have actually been evicted.
    fun pruneExpansionState(events: List<SseEvent>) {
        val first = events.firstOrNull()
        expanded.removeAll { (transactionId, sequence) ->
            first == null || transactionId != first.transactionId || sequence < first.sequenceNumber
        }
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): SseEventViewHolder {
        val binding =
            ChuckerTransactionItemSseEventBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
        return SseEventViewHolder(binding)
    }

    override fun onBindViewHolder(
        holder: SseEventViewHolder,
        position: Int,
    ) {
        holder.bind(getItem(position))
    }

    inner class SseEventViewHolder(
        private val binding: ChuckerTransactionItemSseEventBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var currentEvent: SseEvent? = null
        private val previewLines = binding.eventData.maxLines

        init {
            binding.root.setOnClickListener {
                currentEvent?.let(onEventClick)
            }
            binding.eventToggle.setOnClickListener {
                val key = currentEvent?.key ?: return@setOnClickListener
                if (!expanded.add(key)) expanded.remove(key)
                showPayload(key in expanded)
            }
            binding.eventData.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                // Wait until RecyclerView has finished laying out the row before changing its height.
                view.doOnPreDraw { updateToggle() }
            }
        }

        fun bind(event: SseEvent) {
            currentEvent = event
            val resources = binding.root.resources
            binding.eventOffset.isVisible = event.hasTiming
            binding.eventOffset.text =
                if (event.hasTiming) resources.getString(R.string.chucker_sse_event_offset, event.offsetMs) else null
            binding.eventType.text = resources.getString(R.string.chucker_sse_event_type, event.eventType)

            val hasEventId = !event.eventId.isNullOrEmpty()
            binding.eventId.isVisible = hasEventId
            if (hasEventId) {
                binding.eventId.text = resources.getString(R.string.chucker_sse_event_id, event.eventId)
            }

            binding.eventToggle.isVisible = false
            binding.eventData.text = event.data
            showPayload(event.key in expanded)
        }

        private fun showPayload(showAll: Boolean) {
            binding.eventData.apply {
                ellipsize = if (showAll) null else TextUtils.TruncateAt.END
                maxLines = if (showAll) Int.MAX_VALUE else previewLines
                requestLayout()
            }
            binding.eventToggle.setText(if (showAll) R.string.chucker_sse_show_less else R.string.chucker_sse_show_more)
        }

        private fun updateToggle() {
            val layout = binding.eventData.layout ?: return
            val lastLine = layout.lineCount - 1
            binding.eventToggle.isVisible =
                lastLine >= previewLines ||
                (lastLine >= 0 && layout.getEllipsisCount(lastLine) > 0) ||
                (lastLine >= 0 && layout.getLineEnd(lastLine) < layout.text.length)
        }
    }

    private object SseEventDiffCallback : DiffUtil.ItemCallback<SseEvent>() {
        override fun areItemsTheSame(
            oldItem: SseEvent,
            newItem: SseEvent,
        ): Boolean = oldItem.transactionId == newItem.transactionId && oldItem.sequenceNumber == newItem.sequenceNumber

        override fun areContentsTheSame(
            oldItem: SseEvent,
            newItem: SseEvent,
        ): Boolean = oldItem == newItem
    }
}

private val SseEvent.key: Pair<Long, Int> get() = transactionId to sequenceNumber
