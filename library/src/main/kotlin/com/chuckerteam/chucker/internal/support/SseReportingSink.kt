package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.SseEvent
import okio.Buffer
import okio.ByteString
import okio.Sink
import okio.Timeout

/**
 * Non-blocking [Sink] for teeing plain `text/event-stream` responses.
 *
 * Always consumes incoming bytes from `source`, incrementally parses SSE events up to
 * [maxSseEvents], caps raw body buffering at [maxContentLength], throttles live updates,
 * and schedules a trailing flush so low-frequency events appear promptly while idle.
 */
internal class SseReportingSink(
    private val maxContentLength: Long,
    private val callback: Callback,
    private val maxSseEvents: Int = SseParser.MAX_SSE_EVENTS,
    streamStartMillis: Long = System.currentTimeMillis(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val scheduleFlush: ((delayMs: Long, action: () -> Unit) -> (() -> Unit))? = null,
) : Sink {
    private val lock = Any()
    private val parser = SseParser(streamStartMillis)
    private val rawBuffer = Buffer()
    private val pendingEvents = mutableListOf<SseEvent>()

    private var totalByteCount = 0L
    private var totalEventCount = 0
    private var lastReportedEventCount = 0
    private var persistedEventCount = 0
    private var isTruncated = false
    private var lastFlushMonotonicMs = monotonicClockMs() - FLUSH_INTERVAL_MS
    private var cancelScheduledFlush: (() -> Unit)? = null
    private var isClosed = false

    override fun write(
        source: Buffer,
        byteCount: Long,
    ) {
        if (byteCount <= 0L) return

        val bytes = source.readByteArray(byteCount)
        synchronized(lock) {
            totalByteCount += byteCount
            if (isClosed) return

            val wallNow = clock()
            val monoNow = monotonicClockMs()
            appendToRawBufferLocked(bytes)
            for (event in parser.feed(bytes, bytes.size, wallNow)) {
                totalEventCount++
                if (persistedEventCount < maxSseEvents) {
                    pendingEvents.add(event)
                    persistedEventCount++
                } else {
                    isTruncated = true
                }
            }

            if (shouldFlushLocked(monoNow)) {
                cancelScheduledFlushLocked()
                flushBatchLocked(wallNow, monoNow)
            } else if (hasPendingDataLocked() && cancelScheduledFlush == null && scheduleFlush != null) {
                val delayMs = (FLUSH_INTERVAL_MS - (monoNow - lastFlushMonotonicMs)).coerceAtLeast(1L)
                cancelScheduledFlush = scheduleFlush.invoke(delayMs) { flush() }
            }
        }
    }

    override fun flush() {
        synchronized(lock) {
            if (isClosed) return
            cancelScheduledFlush = null
            if (hasPendingDataLocked()) {
                flushBatchLocked(clock(), monotonicClockMs())
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            cancelScheduledFlushLocked()
            val now = clock()
            val remaining = drainPendingEventsLocked()
            val rawPayload = rawBuffer.readByteString()
            lastReportedEventCount = totalEventCount
            callback.onStreamClosed(
                rawPayload = rawPayload,
                events = remaining,
                totalEventCount = totalEventCount,
                totalByteCount = totalByteCount,
                isTruncated = isTruncated,
                nowMillis = now,
            )
        }
    }

    override fun timeout(): Timeout = Timeout.NONE

    private fun appendToRawBufferLocked(bytes: ByteArray) {
        val remainingRaw = (maxContentLength - rawBuffer.size).coerceAtLeast(0L)
        if (remainingRaw > 0L) {
            val bytesToWrite = minOf(remainingRaw, bytes.size.toLong()).toInt()
            rawBuffer.write(bytes, 0, bytesToWrite)
        }
    }

    private fun hasPendingDataLocked(): Boolean = pendingEvents.isNotEmpty() || totalEventCount > lastReportedEventCount

    private fun shouldFlushLocked(monoNowMillis: Long): Boolean {
        if (pendingEvents.size >= BATCH_SIZE_THRESHOLD) return true
        return hasPendingDataLocked() && monoNowMillis - lastFlushMonotonicMs >= FLUSH_INTERVAL_MS
    }

    private fun flushBatchLocked(
        wallNowMillis: Long,
        monoNowMillis: Long,
    ) {
        lastFlushMonotonicMs = monoNowMillis
        lastReportedEventCount = totalEventCount
        callback.onEventsBatch(
            events = drainPendingEventsLocked(),
            totalEventCount = totalEventCount,
            totalByteCount = totalByteCount,
            isTruncated = isTruncated,
            nowMillis = wallNowMillis,
        )
    }

    private fun cancelScheduledFlushLocked() {
        cancelScheduledFlush?.invoke()
        cancelScheduledFlush = null
    }

    private fun drainPendingEventsLocked(): List<SseEvent> {
        if (pendingEvents.isEmpty()) return emptyList()
        return pendingEvents.toList().also { pendingEvents.clear() }
    }

    interface Callback {
        fun onEventsBatch(
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        )

        fun onStreamClosed(
            rawPayload: ByteString,
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        )
    }

    private companion object {
        private const val BATCH_SIZE_THRESHOLD = 10
        private const val FLUSH_INTERVAL_MS = 150L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
