package com.chuckerteam.chucker.api

import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.support.DEFAULT_MAX_SSE_EVENTS
import com.chuckerteam.chucker.internal.support.ResponseProcessor
import com.chuckerteam.chucker.util.ChuckerInterceptorDelegate
import com.chuckerteam.chucker.util.ClientFactory
import com.chuckerteam.chucker.util.NoLoggerRule
import com.chuckerteam.chucker.util.readByteStringBody
import com.google.common.truth.Truth.assertThat
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.ByteString
import okio.ForwardingSource
import okio.buffer
import org.junit.Rule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@ExtendWith(NoLoggerRule::class)
internal class ChuckerInterceptorSseTest {
    @get:Rule
    val server = MockWebServer()

    private val serverUrl = server.url("/sse")

    @TempDir
    lateinit var tempDir: File

    private val chuckerInterceptor = ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir })

    @ParameterizedTest
    @EnumSource(value = ClientFactory::class)
    fun `sse events are captured incrementally while stream stays open and finalized on close`(factory: ClientFactory) {
        val body =
            "event: message\nid: 1\ndata: {\"delta\":\"Hello\"}\n\n" +
                "event: message\nid: 2\ndata: {\"delta\":\" world\"}\n\n" +
                "event: done\ndata: [DONE]\n\n"
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody(body)
                .throttleBody(48, 25, TimeUnit.MILLISECONDS),
        )

        val response = executeCall(factory)
        val initialTx = chuckerInterceptor.expectTransaction()
        assertThat(initialTx.isSse).isTrue()
        assertThat(initialTx.sseStreamClosed).isFalse()

        val source = response.body.source()
        assertThat(source.readUtf8LineStrict()).isEqualTo("event: message")
        assertThat(source.readUtf8LineStrict()).isEqualTo("id: 1")
        assertThat(source.readUtf8LineStrict()).isEqualTo("data: {\"delta\":\"Hello\"}")
        assertThat(source.readUtf8LineStrict()).isEmpty()

        assertThat(chuckerInterceptor.latestTransaction(initialTx.id).sseStreamClosed).isFalse()
        assertThat(chuckerInterceptor.sseEventsFor(initialTx.id).size).isAtLeast(1)

        source.readUtf8()
        response.close()

        val finalTx = chuckerInterceptor.latestTransaction(initialTx.id)
        val events = chuckerInterceptor.sseEventsFor(initialTx.id)
        assertThat(finalTx.isSse).isTrue()
        assertThat(finalTx.sseStreamClosed).isTrue()
        assertThat(finalTx.sseEventCount).isEqualTo(3)
        assertThat(finalTx.sseEventsTruncated).isFalse()
        assertThat(finalTx.responseBody).contains("Hello")
        assertThat(events).hasSize(3)
        assertThat(events[0].eventType).isEqualTo("message")
        assertThat(events[0].eventId).isEqualTo("1")
        assertThat(events[0].data).isEqualTo("{\"delta\":\"Hello\"}")
        assertThat(events[1].eventId).isEqualTo("2")
        assertThat(events[2].eventType).isEqualTo("done")
        assertThat(events[2].eventId).isEqualTo("2")
        assertThat(events[2].data).isEqualTo("[DONE]")
    }

    @Test
    fun `custom window keeps the latest events for plain and compressed streams`() {
        val delegate = ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir }, maxSseEvents = 2)
        val body = (1..5).joinToString("") { "data: $it\n\n" }
        enqueueSse(body)
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/event-stream")
                .addHeader("Content-Encoding", "br")
                .setBody(Buffer().write(encodeUncompressedBrotli(body.toByteArray()))),
        )
        repeat(2) {
            executeCall(ClientFactory.NETWORK, delegate).readByteStringBody()
            val tx = delegate.expectTransaction()
            val closed = delegate.latestTransaction(tx.id)
            assertThat(closed.sseEventCount).isEqualTo(5)
            assertThat(closed.sseEventsTruncated).isTrue()
            assertThat(delegate.sseEventsFor(tx.id).map { it.data }).containsExactly("4", "5").inOrder()
        }
    }

    @Test
    fun `configured window can exceed the default`() {
        val delegate = ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir }, maxSseEvents = 600)
        enqueueSse(buildString { repeat(550) { append("data: $it\n\n") } })
        executeCall(delegate = delegate).readByteStringBody()
        val tx = delegate.expectTransaction()
        assertThat(delegate.sseEventsFor(tx.id)).hasSize(550)
        assertThat(delegate.latestTransaction(tx.id).sseEventsTruncated).isFalse()
    }

    @Test
    fun `rejects non-positive event limits`() {
        for (limit in listOf(0, -1)) {
            assertThrows<IllegalArgumentException> {
                ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir }, maxSseEvents = limit)
            }
        }
    }

    @Test
    fun `sse events are capped at 500 while counting total events`() {
        val body = buildString { repeat(550) { append("id: $it\ndata: msg-$it\n\n") } }
        enqueueSse(body)

        executeCall().readByteStringBody()

        val initialTx = chuckerInterceptor.expectTransaction()
        val finalTx = chuckerInterceptor.latestTransaction(initialTx.id)
        val events = chuckerInterceptor.sseEventsFor(initialTx.id)
        assertThat(finalTx.isSse).isTrue()
        assertThat(finalTx.sseStreamClosed).isTrue()
        assertThat(finalTx.sseEventCount).isEqualTo(550)
        assertThat(finalTx.sseEventsTruncated).isTrue()
        assertThat(events).hasSize(DEFAULT_MAX_SSE_EVENTS)
        assertThat(events.first().sequenceNumber).isEqualTo(50)
        assertThat(events.last().sequenceNumber).isEqualTo(549)
    }

    @Test
    fun `alwaysReadResponseBody does not deplete or block when sse stream is closed early`() {
        val alwaysReadDelegate =
            ChuckerInterceptorDelegate(alwaysReadResponseBody = true, cacheDirectoryProvider = { tempDir })
        val padding = "x".repeat(40)
        enqueueSse((1..1000).joinToString("") { "data: chunk-$it-$padding\n\n" })

        val response = executeCall(delegate = alwaysReadDelegate)
        val initialTx = alwaysReadDelegate.expectTransaction()

        assertThat(response.body.source().readUtf8LineStrict()).startsWith("data: chunk-1-")
        response.close()

        val finalTx = alwaysReadDelegate.latestTransaction(initialTx.id)
        assertThat(finalTx.isSse).isTrue()
        assertThat(finalTx.sseStreamClosed).isTrue()
        assertThat(finalTx.sseEventCount).isLessThan(1000)
    }

    @Test
    fun `upstream read failure mid-stream finalizes sse transaction even without response close`() {
        // DISCONNECT_DURING_RESPONSE_BODY drops halfway through, so pad the trailing incomplete event.
        val firstEvent = "event: message\nid: 1\ndata: before-drop\n\n"
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/event-stream")
                .setBody(firstEvent + "data: " + "x".repeat(firstEvent.length * 2))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val response = executeCall()
        val initialTx = chuckerInterceptor.expectTransaction()
        assertThat(initialTx.sseStreamClosed).isFalse()

        // Intentionally do NOT call response.close() when read throws IOException
        assertThrows<IOException> { response.body.source().readUtf8() }

        val finalTx = chuckerInterceptor.latestTransaction(initialTx.id)
        assertThat(finalTx.isSse).isTrue()
        assertThat(finalTx.sseStreamClosed).isTrue()
        assertThat(finalTx.error).isNotNull()
        assertThat(chuckerInterceptor.sseEventsFor(initialTx.id).map { it.data }).containsExactly("before-drop")
    }

    @Test
    fun `compressed sse responses wait for close and parse events via native uncompress`() {
        val gzipOut = ByteArrayOutputStream()
        GZIPOutputStream(gzipOut).use { it.write("event: message\nid: 1\ndata: gzip-ok\n\n".toByteArray()) }
        val brBytes = encodeUncompressedBrotli("event: ping\ndata: brotli-ok\n\n".toByteArray())

        listOf("gzip" to gzipOut.toByteArray(), "br" to brBytes).forEach { (encoding, wireBytes) ->
            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .addHeader("Content-Encoding", encoding)
                    .setBody(Buffer().write(wireBytes)),
            )
            val response = executeCall(ClientFactory.NETWORK)
            chuckerInterceptor.expectNoTransactions()
            response.readByteStringBody()

            val tx = chuckerInterceptor.expectTransaction()
            val events = chuckerInterceptor.sseEventsFor(tx.id)
            assertThat(tx.isSse).isTrue()
            assertThat(tx.sseStreamClosed).isTrue()
            assertThat(tx.sseEventCount).isEqualTo(1)
            assertThat(tx.responsePayloadSize).isEqualTo(wireBytes.size.toLong())
            assertThat(events).hasSize(1)
            assertThat(events.first().data).isEqualTo(if (encoding == "gzip") "gzip-ok" else "brotli-ok")
        }
    }

    @Test
    fun `compressed sse caps events cleanly and recovers from maxContentLength truncation`() {
        val cappedRaw = buildString { repeat(520) { append("data: b-$it\n\n") } }.toByteArray()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/event-stream")
                .addHeader("Content-Encoding", "br")
                .setBody(Buffer().write(encodeUncompressedBrotli(cappedRaw))),
        )
        executeCall(ClientFactory.NETWORK).readByteStringBody()
        val cappedTx = chuckerInterceptor.expectTransaction()
        assertThat(cappedTx.sseEventCount).isEqualTo(520)
        assertThat(cappedTx.sseEventsTruncated).isTrue()
        assertThat(chuckerInterceptor.sseEventsFor(cappedTx.id)).hasSize(DEFAULT_MAX_SSE_EVENTS)

        val largeWire =
            encodeUncompressedBrotli(buildString { repeat(20) { append("data: br-$it\n\n") } }.toByteArray())
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "text/event-stream")
                .addHeader("Content-Encoding", "br")
                .setBody(Buffer().write(largeWire)),
        )
        val smallDelegate =
            ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir }, maxContentLength = 80L)
        executeCall(ClientFactory.NETWORK, smallDelegate).readByteStringBody()
        val limitedTx = smallDelegate.expectTransaction()
        assertThat(limitedTx.isSse).isTrue()
        assertThat(limitedTx.sseStreamClosed).isTrue()
        assertThat(limitedTx.isResponseBodyEncoded).isTrue()
        assertThat(limitedTx.error).isNull()
        assertThat(limitedTx.responsePayloadSize).isEqualTo(largeWire.size.toLong())
    }

    @Test
    fun `compressed sse streaming preserves counts and truncation when decompression fails mid-stream`() {
        fun parseWithOptionalFailure(
            eventCount: Int,
            failAtEof: Boolean,
        ): Pair<ResponseProcessor.CompressedSseStats, List<SseEvent>> {
            val payload = Buffer().writeUtf8((0 until eventCount).joinToString("") { "data: e-$it\n\n" })
            val source =
                if (failAtEof) {
                    object : ForwardingSource(payload) {
                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long =
                            super.read(sink, byteCount).also {
                                if (it == -1L) throw IOException("Truncated stream")
                            }
                    }.buffer()
                } else {
                    payload
                }
            val stats = ResponseProcessor.CompressedSseStats()
            val captured = ArrayDeque<SseEvent>()
            try {
                ResponseProcessor.parseCompressedSseStream(
                    source = source,
                    maxContentLength = 64L,
                    streamStartMillis = 0L,
                    nowMillis = 10L,
                    rawBuffer = Buffer(),
                    capturedEvents = captured,
                    stats = stats,
                )
            } catch (_: IOException) {
                stats.decodeFailed = true
            }
            return stats to captured
        }

        val (okStats, okEvents) = parseWithOptionalFailure(100, failAtEof = false)
        assertThat(okStats)
            .isEqualTo(ResponseProcessor.CompressedSseStats(100, isTruncated = false, decodeFailed = false))
        assertThat(okEvents).hasSize(100)

        val (partialStats, partialEvents) = parseWithOptionalFailure(100, failAtEof = true)
        assertThat(partialStats)
            .isEqualTo(ResponseProcessor.CompressedSseStats(100, isTruncated = false, decodeFailed = true))
        assertThat(partialEvents).hasSize(100)

        val (cappedFailStats, cappedFailEvents) = parseWithOptionalFailure(600, failAtEof = true)
        assertThat(cappedFailStats)
            .isEqualTo(ResponseProcessor.CompressedSseStats(600, isTruncated = true, decodeFailed = true))
        assertThat(cappedFailEvents).hasSize(DEFAULT_MAX_SSE_EVENTS)
        assertThat(cappedFailEvents.first().sequenceNumber).isEqualTo(100)
        assertThat(cappedFailEvents.last().sequenceNumber).isEqualTo(599)
    }

    @Test
    fun `body decoder exception on sse close is isolated from host and preserves events`() {
        val throwingDecoder =
            object : BodyDecoder {
                override fun decodeRequest(
                    request: Request,
                    body: ByteString,
                ): String? = null

                override fun decodeResponse(
                    response: Response,
                    body: ByteString,
                ): String? = error("Decoder boom")
            }
        val isolated =
            ChuckerInterceptorDelegate(cacheDirectoryProvider = { tempDir }, decoders = listOf(throwingDecoder))
        enqueueSse("data: survived\n\n")

        val body = executeCall(delegate = isolated).readByteStringBody()

        assertThat(body?.utf8()).isEqualTo("data: survived\n\n")
        val initialTx = isolated.expectTransaction()
        val finalTx = isolated.latestTransaction(initialTx.id)
        assertThat(finalTx.sseStreamClosed).isTrue()
        assertThat(finalTx.isResponseBodyEncoded).isTrue()
        assertThat(finalTx.error).isNull()
        assertThat(isolated.sseEventsFor(initialTx.id).map { it.data }).containsExactly("survived")
    }

    @Test
    fun `non-sse json response leaves sse metadata false`() {
        server.enqueue(MockResponse().addHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))

        executeCall().readByteStringBody()

        val tx = chuckerInterceptor.expectTransaction()
        assertThat(tx.isSse).isFalse()
        assertThat(tx.sseEventCount).isEqualTo(0)
        assertThat(tx.sseStreamClosed).isFalse()
        assertThat(tx.responseBody).isEqualTo("""{"ok":true}""")
        assertThat(chuckerInterceptor.sseEventsFor(tx.id)).isEmpty()
    }

    private fun enqueueSse(body: String) {
        server.enqueue(MockResponse().addHeader("Content-Type", "text/event-stream").setBody(body))
    }

    private fun executeCall(
        factory: ClientFactory = ClientFactory.APPLICATION,
        delegate: ChuckerInterceptorDelegate = chuckerInterceptor,
    ): Response = factory.create(delegate).newCall(Request.Builder().url(serverUrl).build()).execute()

    private fun encodeUncompressedBrotli(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var isFirst = true
        var offset = 0
        while (offset < payload.size) {
            val chunkSize = minOf(48, payload.size - offset)
            val mlenMinusOne = chunkSize - 1
            val bits = if (isFirst) (mlenMinusOne shl 4) or (1 shl 20) else (mlenMinusOne shl 3) or (1 shl 19)
            out.write(bits and 0xff)
            out.write((bits ushr 8) and 0xff)
            out.write((bits ushr 16) and 0xff)
            out.write(payload, offset, chunkSize)
            isFirst = false
            offset += chunkSize
        }
        out.write(0x03)
        return out.toByteArray()
    }
}
