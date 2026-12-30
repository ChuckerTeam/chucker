package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.SseEvent

internal const val DEFAULT_MAX_SSE_EVENTS = 500

/** Appends an event and returns whether the oldest event was evicted. */
internal fun ArrayDeque<SseEvent>.addLatest(
    event: SseEvent,
    limit: Int,
): Boolean {
    val full = size == limit
    if (full) removeFirst()
    addLast(event)
    return full
}

/** Owned by one decoder or used under the queue lock until the worker takes the batch. */
internal class SseEventWindow {
    val events = ArrayDeque<SseEvent>()
    var bytes = 0L
        private set
    var truncated = false
        private set

    /** Returns true for byte pressure. Normal rolling-window eviction only sets [truncated]. */
    fun append(
        incoming: List<SseEvent>,
        firstSequence: Int,
        availableBytes: Long,
    ): Boolean {
        while (events.isNotEmpty() && events.first().sequenceNumber < firstSequence) {
            bytes -= events.removeFirst().estimatedBytes()
            truncated = true
        }
        // A larger snapshot on close can make an already queued event too large on its own.
        var overBudget = bytes > availableBytes
        if (overBudget) {
            discardOversized(availableBytes)
            trimTo(availableBytes)
        }
        for (event in incoming) {
            val eventBytes = event.estimatedBytes()
            if (event.sequenceNumber < firstSequence) {
                truncated = true
            } else if (eventBytes > availableBytes) {
                // Evicting older events cannot make this event fit.
                overBudget = true
            } else {
                events.addLast(event)
                bytes += eventBytes
                if (trimTo(availableBytes)) overBudget = true
            }
        }
        if (overBudget) truncated = true
        return overBudget
    }

    private fun discardOversized(availableBytes: Long) {
        repeat(events.size) {
            val event = events.removeFirst()
            val size = event.estimatedBytes()
            if (size > availableBytes) {
                bytes -= size
            } else {
                events.addLast(event)
            }
        }
    }

    private fun trimTo(availableBytes: Long): Boolean {
        val overBudget = bytes > availableBytes
        while (bytes > availableBytes) {
            bytes -= events.removeFirst().estimatedBytes()
        }
        return overBudget
    }
}
