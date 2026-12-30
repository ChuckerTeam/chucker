package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.SseEvent
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Incremental WHATWG-compliant Server-Sent Events (SSE) parser.
 *
 * Processes arbitrary byte chunks (including split UTF-8 multi-byte sequences and
 * `\r\n` / `\n` / `\r` line endings across chunk boundaries) without buffering the
 * entire response stream. Preserves stream-level `id:` and `retry:` values across
 * subsequent events until replaced, per the WHATWG EventSource specification.
 */
internal class SseParser(
    private val streamStartMillis: Long,
) {
    private val decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

    private val pendingUtf8 = ByteArray(MAX_UTF8_BYTES)
    private var pendingUtf8Length = 0
    private var bomChecked = false

    private val currentLine = StringBuilder()
    private var currentLineTruncated = false
    private var lastCharWasCr = false

    private var nextSequenceNumber = 0
    private var lastEventId: String? = null
    private var lastRetryMs: Long? = null
    private var eventTypeBuffer = ""
    private val dataBuffer = StringBuilder()
    private var hasData = false
    private var isDataTruncated = false

    fun feed(
        bytes: ByteArray,
        length: Int,
        receivedAtMillis: Long,
    ): List<SseEvent> {
        if (length <= 0) return emptyList()

        val decoded = decodeChunk(bytes, length)
        if (decoded.isEmpty()) return emptyList()

        val events = mutableListOf<SseEvent>()
        var startIndex = 0
        if (!bomChecked) {
            bomChecked = true
            if (decoded[0] == UTF8_BOM) {
                startIndex = 1
            }
        }

        for (i in startIndex until decoded.length) {
            processChar(decoded[i], receivedAtMillis, events)
        }
        return events
    }

    private fun decodeChunk(
        bytes: ByteArray,
        length: Int,
    ): String {
        val totalLength = pendingUtf8Length + length
        val combined = ByteArray(totalLength)
        if (pendingUtf8Length > 0) {
            pendingUtf8.copyInto(combined, endIndex = pendingUtf8Length)
        }
        bytes.copyInto(combined, destinationOffset = pendingUtf8Length, startIndex = 0, endIndex = length)

        val inBuffer = ByteBuffer.wrap(combined)
        val outBuffer = CharBuffer.allocate(DECODE_CHAR_BUFFER_SIZE)
        val result = StringBuilder(totalLength)

        while (true) {
            val coderResult = decoder.decode(inBuffer, outBuffer, false)
            outBuffer.flip()
            result.append(outBuffer)
            outBuffer.clear()
            if (!coderResult.isOverflow) {
                break
            }
        }

        pendingUtf8Length = inBuffer.remaining()
        if (pendingUtf8Length > 0) {
            inBuffer.get(pendingUtf8, 0, pendingUtf8Length)
        }
        return result.toString()
    }

    private fun processChar(
        ch: Char,
        receivedAtMillis: Long,
        events: MutableList<SseEvent>,
    ) {
        if (lastCharWasCr) {
            lastCharWasCr = false
            if (ch == '\n') {
                return
            }
        }
        when (ch) {
            '\r' -> {
                processLine(currentLine.toString(), currentLineTruncated, receivedAtMillis, events)
                currentLine.setLength(0)
                currentLineTruncated = false
                lastCharWasCr = true
            }
            '\n' -> {
                processLine(currentLine.toString(), currentLineTruncated, receivedAtMillis, events)
                currentLine.setLength(0)
                currentLineTruncated = false
            }
            else -> {
                if (currentLine.length < MAX_LINE_LENGTH) {
                    currentLine.append(ch)
                } else {
                    currentLineTruncated = true
                }
            }
        }
    }

    private fun processLine(
        line: String,
        lineTruncated: Boolean,
        receivedAtMillis: Long,
        events: MutableList<SseEvent>,
    ) {
        if (line.isEmpty()) {
            dispatchEvent(receivedAtMillis)?.let(events::add)
            return
        }
        if (line[0] == ':') {
            return
        }

        val colonIndex = line.indexOf(':')
        if (colonIndex == -1 && lineTruncated) {
            return
        }
        val field: String
        val value: String
        if (colonIndex == -1) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIndex)
            val rawValue = line.substring(colonIndex + 1)
            value = if (rawValue.startsWith(' ')) rawValue.substring(1) else rawValue
        }

        when (field) {
            FIELD_EVENT -> eventTypeBuffer = value.take(MAX_EVENT_TYPE_LENGTH)
            FIELD_DATA -> appendData(value, forceTruncate = lineTruncated)
            FIELD_ID -> updateLastEventId(value, lineTruncated)
            FIELD_RETRY -> updateLastRetry(value, lineTruncated)
        }
    }

    private fun updateLastEventId(
        value: String,
        lineTruncated: Boolean,
    ) {
        if (!lineTruncated && value.length <= MAX_EVENT_ID_LENGTH && !value.contains('\u0000')) {
            lastEventId = value
        }
    }

    private fun updateLastRetry(
        value: String,
        lineTruncated: Boolean,
    ) {
        if (!lineTruncated && value.length in 1..MAX_RETRY_LENGTH && value.all { it in '0'..'9' }) {
            value.toLongOrNull()?.let { lastRetryMs = it }
        }
    }

    private fun appendData(
        value: String,
        forceTruncate: Boolean,
    ) {
        hasData = true
        if (isDataTruncated) return

        if (!forceTruncate && dataBuffer.length + value.length <= MAX_EVENT_DATA_LENGTH) {
            dataBuffer.append(value).append('\n')
        } else {
            val contentLimit = MAX_EVENT_DATA_LENGTH - DATA_TRUNCATED_SUFFIX.length
            if (dataBuffer.length < contentLimit) {
                val remaining = contentLimit - dataBuffer.length
                dataBuffer.append(value, 0, remaining.coerceAtMost(value.length))
            } else if (dataBuffer.length > contentLimit) {
                dataBuffer.setLength(contentLimit)
            }
            dataBuffer.append(DATA_TRUNCATED_SUFFIX)
            isDataTruncated = true
        }
    }

    private fun dispatchEvent(receivedAtMillis: Long): SseEvent? {
        if (!hasData) {
            resetEventState()
            return null
        }

        val payload =
            if (!isDataTruncated && dataBuffer.isNotEmpty() && dataBuffer[dataBuffer.length - 1] == '\n') {
                dataBuffer.substring(0, dataBuffer.length - 1)
            } else {
                dataBuffer.toString()
            }
        val event =
            SseEvent(
                sequenceNumber = nextSequenceNumber++,
                eventType = eventTypeBuffer.ifEmpty { DEFAULT_EVENT_TYPE },
                eventId = lastEventId,
                data = payload,
                retryMs = lastRetryMs,
                receivedAtMillis = receivedAtMillis,
                offsetMs =
                    if (receivedAtMillis == SseEvent.TIMING_UNAVAILABLE) {
                        SseEvent.TIMING_UNAVAILABLE
                    } else {
                        (receivedAtMillis - streamStartMillis).coerceAtLeast(0L)
                    },
            )
        resetEventState()
        return event
    }

    private fun resetEventState() {
        eventTypeBuffer = ""
        dataBuffer.setLength(0)
        hasData = false
        isDataTruncated = false
    }

    companion object {
        const val MAX_EVENT_DATA_LENGTH = 32_768
        const val MAX_LINE_LENGTH = MAX_EVENT_DATA_LENGTH + 32
        const val MAX_EVENT_TYPE_LENGTH = 1_024
        const val MAX_EVENT_ID_LENGTH = 1_024
        private const val MAX_RETRY_LENGTH = 32
        private const val DATA_TRUNCATED_SUFFIX = "\n--- Content truncated ---"
        private const val DEFAULT_EVENT_TYPE = "message"
        private const val FIELD_EVENT = "event"
        private const val FIELD_DATA = "data"
        private const val FIELD_ID = "id"
        private const val FIELD_RETRY = "retry"
        private const val MAX_UTF8_BYTES = 4
        private const val DECODE_CHAR_BUFFER_SIZE = 1024
        private const val UTF8_BOM = '\uFEFF'
    }
}
