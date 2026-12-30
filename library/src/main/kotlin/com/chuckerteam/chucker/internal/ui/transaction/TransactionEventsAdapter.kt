package com.chuckerteam.chucker.internal.ui.transaction

import android.view.LayoutInflater
import android.view.ViewGroup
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

        init {
            binding.root.setOnClickListener {
                currentEvent?.let(onEventClick)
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

            binding.eventData.text = event.data
        }
    }

    private object SseEventDiffCallback : DiffUtil.ItemCallback<SseEvent>() {
        override fun areItemsTheSame(
            oldItem: SseEvent,
            newItem: SseEvent,
        ): Boolean = oldItem.sequenceNumber == newItem.sequenceNumber

        override fun areContentsTheSame(
            oldItem: SseEvent,
            newItem: SseEvent,
        ): Boolean = oldItem == newItem
    }
}
