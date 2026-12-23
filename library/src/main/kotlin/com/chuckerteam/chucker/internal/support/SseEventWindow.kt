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
