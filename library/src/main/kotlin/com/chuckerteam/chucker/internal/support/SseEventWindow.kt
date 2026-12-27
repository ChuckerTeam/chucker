package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.SseEvent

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

/** Only touched under the queue lock until the worker takes ownership of the batch. */
internal class PendingSseEvents {
    val events = ArrayDeque<SseEvent>()
    var bytes = 0L
        private set
    var truncated = false
        private set

    /** Returns true for byte pressure. Normal rolling-window eviction only sets [truncated]. */
    fun append(
        incoming: List<SseEvent>,
        limit: Int,
        availableBytes: Long,
    ): Boolean {
        // Even a close with no new events may carry a larger transaction snapshot.
        var overBudget = trimTo(availableBytes)
        for (event in incoming) {
            if (events.size == limit) bytes -= events.first().estimatedBytes()
            if (events.addLatest(event, limit)) truncated = true
            bytes += event.estimatedBytes()
            if (trimTo(availableBytes)) overBudget = true
        }
        if (overBudget) truncated = true
        return overBudget
    }

    private fun trimTo(availableBytes: Long): Boolean {
        val overBudget = bytes > availableBytes
        while (bytes > availableBytes) {
            bytes -= events.removeFirst().estimatedBytes()
        }
        return overBudget
    }
}
