package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.util.NoLoggerRule
import com.google.common.truth.Truth.assertThat
import okio.Buffer
import okio.ByteString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(NoLoggerRule::class)
internal class SseReportingSinkTest {
    @Test
    fun `consumes full source bytes even past maxContentLength and maxSseEvents`() {
        var now = 1000L
        val cb = RecordingCallback()
        val sink =
            SseReportingSink(
                maxContentLength = 50L,
                maxSseEvents = 5,
                streamStartMillis = 1000L,
                clock = { now },
                callback = cb,
            )

        val payload = (1..8).joinToString("") { "data: event-$it\n\n" }
        val source = Buffer().writeUtf8(payload)
        val totalSize = source.size

        now = 1050L
        sink.write(source, totalSize)
        assertThat(source.size).isEqualTo(0L)

        now = 1200L
        sink.close()

        val persisted = cb.batches.flatten()
        assertThat(persisted).hasSize(5)
        assertThat(persisted.map { it.data })
            .containsExactly("event-4", "event-5", "event-6", "event-7", "event-8")
            .inOrder()
        assertThat(cb.closedTotalEvents).isEqualTo(8)
        assertThat(cb.closedTotalBytes).isEqualTo(totalSize)
        assertThat(cb.closedTruncated).isTrue()
        assertThat(cb.closedRawPayload?.size).isEqualTo(50)
    }

    @Test
    fun `close is idempotent`() {
        val cb = RecordingCallback()
        val sink = SseReportingSink(maxContentLength = 1024L, callback = cb)

        sink.close()
        sink.close()

        assertThat(cb.closeCount).isEqualTo(1)
    }

    @Test
    fun `continues reporting live event count updates after reaching maxSseEvents cap`() {
        var now = 1000L
        val cb = RecordingCallback()
        val sink =
            SseReportingSink(
                maxContentLength = 1024L,
                maxSseEvents = 2,
                streamStartMillis = 1000L,
                clock = { now },
                monotonicClockMs = { now },
                callback = cb,
            )

        val chunk1 = Buffer().writeUtf8("data: 1\n\ndata: 2\n\ndata: 3\n\n")
        sink.write(chunk1, chunk1.size)
        now = 1200L
        val chunk2 = Buffer().writeUtf8("data: 4\n\n")
        sink.write(chunk2, chunk2.size)

        assertThat(cb.reportedCounts).containsExactly(3, 4).inOrder()
        assertThat(cb.batches.flatten().map { it.data }).containsExactly("2", "3", "4").inOrder()
    }

    @Test
    fun `schedules trailing flush for low-frequency events and cancels safely on close`() {
        var wallNow = 1000L
        var monoNow = 0L
        val cb = RecordingCallback()
        val scheduledActions = mutableListOf<() -> Unit>()
        var cancelCount = 0

        val sink =
            SseReportingSink(
                maxContentLength = 1024L,
                streamStartMillis = 1000L,
                clock = { wallNow },
                monotonicClockMs = { monoNow },
                scheduleFlush = { _, action ->
                    scheduledActions.add(action)
                    val cancel: () -> Unit = { cancelCount++ }
                    cancel
                },
                callback = cb,
            )

        sink.write(Buffer().writeUtf8("data: first\n\n"), 13L)
        assertThat(cb.batches).hasSize(1)
        assertThat(scheduledActions).isEmpty()

        monoNow = 50L
        wallNow = 1050L
        sink.write(Buffer().writeUtf8("data: second\n\n"), 14L)
        monoNow = 80L
        wallNow = 1080L
        sink.write(Buffer().writeUtf8("data: third\n\n"), 13L)
        assertThat(scheduledActions).hasSize(1)
        assertThat(cb.batches).hasSize(1)

        monoNow = 150L
        wallNow = 1150L
        scheduledActions.first().invoke()
        assertThat(cb.batches).hasSize(2)
        assertThat(cb.batches[1].map { it.data }).containsExactly("second", "third").inOrder()

        monoNow = 200L
        wallNow = 1200L
        sink.write(Buffer().writeUtf8("data: fourth\n\n"), 14L)
        assertThat(scheduledActions).hasSize(2)
        sink.close()
        assertThat(cancelCount).isEqualTo(1)
        assertThat(cb.batches).hasSize(3)
        scheduledActions[1].invoke()
        assertThat(cb.batches).hasSize(3)
    }

    private class RecordingCallback : SseReportingSink.Callback {
        val batches = mutableListOf<List<SseEvent>>()
        val reportedCounts = mutableListOf<Int>()
        var closedRawPayload: ByteString? = null
        var closedTotalEvents = 0
        var closedTotalBytes = 0L
        var closedTruncated = false
        var closeCount = 0

        override fun onEventsBatch(
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        ) {
            reportedCounts.add(totalEventCount)
            batches.add(events)
        }

        override fun onStreamClosed(
            rawPayload: ByteString,
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        ) {
            closeCount++
            closedRawPayload = rawPayload
            closedTotalEvents = totalEventCount
            closedTotalBytes = totalByteCount
            closedTruncated = isTruncated
            if (events.isNotEmpty()) batches.add(events)
        }
    }
}
