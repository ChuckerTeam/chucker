package com.chuckerteam.chucker.internal.support

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

internal class SseParserTest {
    @Test
    fun `parses basic event with default message type`() {
        val parser = SseParser(streamStartMillis = 1000L)
        val raw = "data: hello world\n\n".toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 1140L)

        assertThat(events).hasSize(1)
        val event = events.first()
        assertThat(event.sequenceNumber).isEqualTo(0)
        assertThat(event.eventType).isEqualTo("message")
        assertThat(event.eventId).isNull()
        assertThat(event.data).isEqualTo("hello world")
        assertThat(event.retryMs).isNull()
        assertThat(event.receivedAtMillis).isEqualTo(1140L)
        assertThat(event.offsetMs).isEqualTo(140L)
    }

    @Test
    fun `zero offset remains available even if the clock moves backwards`() {
        val parser = SseParser(streamStartMillis = 1000L)
        val raw = "data: test\n\n".toByteArray()
        for (time in listOf(1000L, 999L)) {
            val event = parser.feed(raw, raw.size, receivedAtMillis = time).single()
            assertThat(event.hasTiming).isTrue()
            assertThat(event.receivedAtMillis).isEqualTo(time)
            assertThat(event.offsetMs).isEqualTo(0L)
        }
    }

    @Test
    fun `parses multi-line data and custom event id retry`() {
        val parser = SseParser(streamStartMillis = 500L)
        val raw =
            (
                "event: delta\n" +
                    "id: evt-42\n" +
                    "retry: 3000\n" +
                    "data: line1\n" +
                    "data:  line2\n" +
                    "data\n\n"
            ).toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 700L)

        assertThat(events).hasSize(1)
        val event = events.first()
        assertThat(event.eventType).isEqualTo("delta")
        assertThat(event.eventId).isEqualTo("evt-42")
        assertThat(event.retryMs).isEqualTo(3000L)
        // Only one leading space is stripped after ':'
        assertThat(event.data).isEqualTo("line1\n line2\n")
    }

    @Test
    fun `ignores comments, unknown fields, invalid retry, and null-char id`() {
        val parser = SseParser(streamStartMillis = 0L)
        val raw =
            (
                ": keepalive comment\n" +
                    "unknown: ignored\n" +
                    "id: bad\u0000id\n" +
                    "retry: 12ab\n" +
                    "data: ok\n\n"
            ).toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 10L)

        assertThat(events).hasSize(1)
        assertThat(events.first().eventId).isNull()
        assertThat(events.first().retryMs).isNull()
        assertThat(events.first().data).isEqualTo("ok")
    }

    @Test
    fun `strips single leading UTF-8 BOM only`() {
        val parser = SseParser(streamStartMillis = 0L)
        val raw = "\uFEFFdata: first\n\n\uFEFFdata: ignored-field\n\n".toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 5L)

        assertThat(events).hasSize(1)
        assertThat(events.first().data).isEqualTo("first")
    }

    @Test
    fun `handles crlf, lf, and cr line endings including crlf split across chunks`() {
        val parser = SseParser(streamStartMillis = 100L)

        val chunk1 = "data: one\r\ndata: two\r".toByteArray()
        val chunk2 = "\n\r\ndata: three\r\r".toByteArray()

        val events1 = parser.feed(chunk1, chunk1.size, receivedAtMillis = 150L)
        val events2 = parser.feed(chunk2, chunk2.size, receivedAtMillis = 200L)

        assertThat(events1).isEmpty()
        assertThat(events2).hasSize(2)
        assertThat(events2[0].data).isEqualTo("one\ntwo")
        assertThat(events2[0].sequenceNumber).isEqualTo(0)
        assertThat(events2[1].data).isEqualTo("three")
        assertThat(events2[1].sequenceNumber).isEqualTo(1)
    }

    @Test
    fun `reassembles multi-byte UTF-8 sequence split across chunks`() {
        val parser = SseParser(streamStartMillis = 0L)
        val full = "data: 你好🚀\n\n".toByteArray(Charsets.UTF_8)
        val splitPoint = 8 // Inside multi-byte UTF-8 sequence

        val part1 = full.copyOfRange(0, splitPoint)
        val part2 = full.copyOfRange(splitPoint, full.size)

        val events1 = parser.feed(part1, part1.size, receivedAtMillis = 10L)
        val events2 = parser.feed(part2, part2.size, receivedAtMillis = 20L)

        assertThat(events1).isEmpty()
        assertThat(events2).hasSize(1)
        assertThat(events2.first().data).isEqualTo("你好🚀")
    }

    @Test
    fun `does not dispatch event without data field or without trailing blank line`() {
        val parser = SseParser(streamStartMillis = 0L)
        val raw = "event: ping\nid: 1\n\ndata: incomplete".toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 50L)

        assertThat(events).isEmpty()
    }

    @Test
    fun `persists id and retry across subsequent events until replaced`() {
        val parser = SseParser(streamStartMillis = 0L)
        val raw =
            (
                "id: 1\nretry: 2500\ndata: first\n\n" +
                    "data: second\n\n" +
                    "id: bad\u0000id\nretry: invalid\ndata: third\n\n" +
                    "id:\nretry: 5000\ndata: fourth\n\n"
            ).toByteArray()

        val events = parser.feed(raw, raw.size, receivedAtMillis = 100L)

        assertThat(events).hasSize(4)
        assertThat(events[0].eventId).isEqualTo("1")
        assertThat(events[0].retryMs).isEqualTo(2500L)
        assertThat(events[1].eventId).isEqualTo("1")
        assertThat(events[1].retryMs).isEqualTo(2500L)
        assertThat(events[2].eventId).isEqualTo("1")
        assertThat(events[2].retryMs).isEqualTo(2500L)
        assertThat(events[3].eventId).isEmpty()
        assertThat(events[3].retryMs).isEqualTo(5000L)
    }

    @Test
    fun `truncates oversized individual event payload within max event data length`() {
        val parser = SseParser(streamStartMillis = 0L)
        val exactLimit = "b".repeat(SseParser.MAX_EVENT_DATA_LENGTH)
        val exactRaw = "data: $exactLimit\n\n".toByteArray()
        val exactEvents = parser.feed(exactRaw, exactRaw.size, receivedAtMillis = 5L)
        assertThat(exactEvents).hasSize(1)
        assertThat(exactEvents.first().data).hasLength(SseParser.MAX_EVENT_DATA_LENGTH)

        val oversized = "a".repeat(SseParser.MAX_EVENT_DATA_LENGTH + 500)
        val raw = "data: $oversized\n\n".toByteArray()
        val events = parser.feed(raw, raw.size, receivedAtMillis = 10L)

        assertThat(events).hasSize(1)
        assertThat(events.first().data).endsWith("\n--- Content truncated ---")
        assertThat(events.first().data.length).isAtMost(SseParser.MAX_EVENT_DATA_LENGTH)

        val nearLimitLine = "c".repeat(SseParser.MAX_EVENT_DATA_LENGTH - 4)
        val multiLineOverflow = "data: $nearLimitLine\ndata: overflow-line\n\n".toByteArray()
        val multiLineEvents = parser.feed(multiLineOverflow, multiLineOverflow.size, receivedAtMillis = 20L)

        assertThat(multiLineEvents).hasSize(1)
        assertThat(multiLineEvents.first().data).endsWith("\n--- Content truncated ---")
        assertThat(multiLineEvents.first().data.length).isAtMost(SseParser.MAX_EVENT_DATA_LENGTH)
    }

    @Test
    fun `bounds oversized lines, comments, unknown fields, and id without corrupting subsequent events`() {
        val parser = SseParser(streamStartMillis = 0L)
        val hugePayload = "d".repeat(SseParser.MAX_LINE_LENGTH + 10_000)
        val hugeIdWithNullPastLimit = "x".repeat(SseParser.MAX_LINE_LENGTH + 10) + "\u0000"
        val stream =
            (
                ": ${"c".repeat(SseParser.MAX_LINE_LENGTH + 500)}\n" +
                    "${"u".repeat(SseParser.MAX_LINE_LENGTH + 500)}\n" +
                    "id: valid-1\n" +
                    "retry: 2500\n" +
                    "data: $hugePayload\n\n" +
                    "id: $hugeIdWithNullPastLimit\n" +
                    "id: ${"y".repeat(SseParser.MAX_EVENT_ID_LENGTH + 1)}\n" +
                    "retry: ${"9".repeat(40)}\n" +
                    "event: ${"e".repeat(SseParser.MAX_EVENT_TYPE_LENGTH + 50)}\n" +
                    "data: next-ok\n\n"
            ).toByteArray()

        val events = parser.feed(stream, stream.size, receivedAtMillis = 100L)

        assertThat(events).hasSize(2)
        assertThat(events[0].data).endsWith("\n--- Content truncated ---")
        assertThat(events[0].data.length).isEqualTo(SseParser.MAX_EVENT_DATA_LENGTH)
        assertThat(events[1].data).isEqualTo("next-ok")
        assertThat(events[1].eventId).isEqualTo("valid-1")
        assertThat(events[1].retryMs).isEqualTo(2500L)
        assertThat(events[1].eventType).hasLength(SseParser.MAX_EVENT_TYPE_LENGTH)
    }
}
