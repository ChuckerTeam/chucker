package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.ForwardingSource
import okio.IOException
import okio.Source
import okio.buffer
import okio.source
import java.io.File

internal class ResponseProcessor(
    private val collector: ChuckerCollector,
    private val cacheDirectoryProvider: CacheDirectoryProvider,
    private val maxContentLength: Long,
    private val headersToRedact: Set<String>,
    private val alwaysReadResponseBody: Boolean,
    private val bodyDecoders: List<BodyDecoder>,
    private val maxSseEvents: Int,
) {
    fun process(
        response: Response,
        transaction: HttpTransaction,
    ): Response {
        processResponseMetadata(response, transaction)
        return multiCastResponse(response, transaction)
    }

    private fun processResponseMetadata(
        response: Response,
        transaction: HttpTransaction,
    ) {
        transaction.apply {
            // includes headers added later in the chain
            requestHeadersSize = response.request.headers.byteCount()
            setRequestHeaders(response.request.headers.redact(headersToRedact))
            responseHeadersSize = response.headers.byteCount()
            setResponseHeaders(response.headers.redact(headersToRedact))

            // Fallback to requestDate from RequestProcessor if sentRequestAtMillis is invalid
            if (response.sentRequestAtMillis > 0) {
                requestDate = response.sentRequestAtMillis
            }

            /**
             * For requests made via cronet okhttp bridge sentRequestAtMillis &
             * receivedResponseAtMillis params are not available
             * https://github.com/google/cronet-transport-for-okhttp (Common incompatibilities)
             */
            responseDate =
                if (response.receivedResponseAtMillis > 0) {
                    response.receivedResponseAtMillis
                } else {
                    System.currentTimeMillis()
                }

            protocol = response.protocol.toString()
            responseCode = response.code
            responseMessage = response.message

            response.handshake?.let { handshake ->
                responseTlsVersion = handshake.tlsVersion.javaName
                responseCipherSuite = handshake.cipherSuite.javaName
            }

            responseContentType = response.contentType

            tookMs =
                if (response.sentRequestAtMillis > 0 && response.receivedResponseAtMillis > 0) {
                    response.receivedResponseAtMillis - response.sentRequestAtMillis
                } else if (requestDate != null && responseDate != null) {
                    responseDate!! - requestDate!!
                } else {
                    null
                }
        }
    }

    private fun multiCastResponse(
        response: Response,
        transaction: HttpTransaction,
    ): Response {
        val responseBody = response.body
        if (!response.hasBody() || responseBody == null) {
            collector.onResponseReceived(transaction)
            return response
        }

        val contentType = responseBody.contentType()
        val contentLength = responseBody.contentLength()

        if (response.isEventStream) {
            return multiCastSseResponse(response, responseBody.source(), contentType, contentLength, transaction)
        }

        val sideStream =
            ReportingSink(
                createTempTransactionFile(),
                ResponseReportingSinkCallback(response, transaction),
                maxContentLength,
            )
        var upstream: Source = TeeSource(responseBody.source(), sideStream)
        if (alwaysReadResponseBody) upstream = DepletingSource(upstream)

        return response
            .newBuilder()
            .body(upstream.buffer().asResponseBody(contentType, contentLength))
            .build()
    }

    private fun multiCastSseResponse(
        response: Response,
        bodySource: Source,
        contentType: okhttp3.MediaType?,
        contentLength: Long,
        transaction: HttpTransaction,
    ): Response {
        val streamStartMillis = transaction.responseDate ?: System.currentTimeMillis()
        val sideStream =
            if (!response.headers.isCompressed) {
                transaction.isSse = true
                transaction.sseEventCount = 0
                transaction.sseStreamClosed = false
                transaction.sseEventsTruncated = false
                collector.onSseEvents(
                    liveTransaction = transaction,
                    snapshot = transaction.copyForUpdate(),
                    maxSseEvents = maxSseEvents,
                    events = emptyList(),
                    showNotification = true,
                )
                SseReportingSink(
                    maxSseEvents = maxSseEvents,
                    maxContentLength = maxContentLength,
                    callback = SseReportingSinkCallback(response, transaction),
                    streamStartMillis = streamStartMillis,
                    scheduleFlush = { delayMs, action ->
                        val job = collector.scheduleSseFlush(delayMs, action)
                        val cancel: () -> Unit = { job.cancel() }
                        cancel
                    },
                )
            } else {
                // Compressed SSE (gzip/br) is buffered and parsed in bounded chunks on close
                // rather than marked live upfront on headers.
                ReportingSink(
                    createTempTransactionFile(),
                    ResponseReportingSinkCallback(response, transaction),
                    maxContentLength,
                )
            }

        // Never wrap SSE streams in DepletingSource: depleting an open stream on close would hang.
        // Finalize the side stream if upstream.read() throws so the transaction never remains live forever.
        val teeSource = TeeSource(bodySource, sideStream)
        val upstream: Source =
            SseFailureAwareSource(teeSource) { exception ->
                if (transaction.error == null) {
                    transaction.error = exception.toString()
                }
                runCatching { sideStream.close() }
            }
        return response
            .newBuilder()
            .body(upstream.buffer().asResponseBody(contentType, contentLength))
            .build()
    }

    private fun createTempTransactionFile(): File? {
        val cache = cacheDirectoryProvider.provide()
        return if (cache == null) {
            Logger.warn("Failed to obtain a valid cache directory for transaction files")
            null
        } else {
            FileFactory.create(cache)
        }
    }

    private fun processPayload(
        response: Response,
        payload: Buffer,
        transaction: HttpTransaction,
    ) {
        val responseBody = response.body ?: return

        val contentType = responseBody.contentType()

        val isImageContentType = contentType?.toString()?.contains(CONTENT_TYPE_IMAGE, ignoreCase = true) == true
        if (isImageContentType) {
            if (payload.size < MAX_BLOB_SIZE) {
                transaction.responseImageData = payload.readByteArray()
            }
        } else if (payload.size != 0L) {
            val decodedContent = decodePayload(response, payload.readByteString())
            transaction.responseBody = decodedContent
            transaction.isResponseBodyEncoded = decodedContent == null
        }
    }

    private fun safeProcessPayload(
        response: Response,
        payload: Buffer,
        transaction: HttpTransaction,
    ) {
        try {
            processPayload(response, payload, transaction)
        } catch (e: IOException) {
            Logger.warn("Failed to process SSE response payload", e)
            transaction.isResponseBodyEncoded = true
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: RuntimeException,
        ) {
            // Isolate third-party BodyDecoder failures so they never break the host stream.
            Logger.warn("Failed to decode SSE response payload", e)
            transaction.isResponseBodyEncoded = true
        }
    }

    private fun decodePayload(
        response: Response,
        body: ByteString,
    ) = bodyDecoders
        .asSequence()
        .mapNotNull { decoder ->
            try {
                decoder.decodeResponse(response, body)
            } catch (e: IOException) {
                Logger.warn("Decoder $decoder failed to process response payload", e)
                null
            }
        }.firstOrNull()

    private fun computeTookMs(
        transaction: HttpTransaction,
        nowMillis: Long,
    ): Long? {
        val startMillis = transaction.requestDate ?: return transaction.tookMs
        val elapsed = (nowMillis - startMillis).coerceAtLeast(0L)
        return maxOf(elapsed, transaction.tookMs ?: 0L)
    }

    private inner class SseReportingSinkCallback(
        private val response: Response,
        private val transaction: HttpTransaction,
    ) : SseReportingSink.Callback {
        override fun onEventsBatch(
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        ) {
            transaction.sseEventCount = totalEventCount
            if (isTruncated) transaction.sseEventsTruncated = true
            transaction.responsePayloadSize = totalByteCount
            transaction.tookMs = computeTookMs(transaction, nowMillis)
            collector.onSseEvents(
                liveTransaction = transaction,
                snapshot = transaction.copyForUpdate(),
                maxSseEvents = maxSseEvents,
                events = events,
                showNotification = false,
            )
        }

        override fun onStreamClosed(
            rawPayload: ByteString,
            events: List<SseEvent>,
            totalEventCount: Int,
            totalByteCount: Long,
            isTruncated: Boolean,
            nowMillis: Long,
        ) {
            try {
                if (rawPayload.size > 0) {
                    safeProcessPayload(response, Buffer().write(rawPayload), transaction)
                }
            } finally {
                transaction.sseStreamClosed = true
                transaction.sseEventCount = totalEventCount
                if (isTruncated) transaction.sseEventsTruncated = true
                transaction.responsePayloadSize = totalByteCount
                transaction.tookMs = computeTookMs(transaction, nowMillis)
                collector.onSseEvents(
                    liveTransaction = transaction,
                    snapshot = transaction.copyForUpdate(),
                    maxSseEvents = maxSseEvents,
                    events = events,
                    showNotification = true,
                )
            }
        }
    }

    private class SseFailureAwareSource(
        delegate: Source,
        private val onReadFailure: (java.io.IOException) -> Unit,
    ) : ForwardingSource(delegate) {
        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long =
            try {
                super.read(sink, byteCount)
            } catch (e: java.io.IOException) {
                onReadFailure(e)
                throw e
            }
    }

    private inner class ResponseReportingSinkCallback(
        private val response: Response,
        private val transaction: HttpTransaction,
    ) : ReportingSink.Callback {
        override fun onClosed(
            file: File?,
            sourceByteCount: Long,
        ) {
            try {
                if (response.isEventStream) {
                    onSseCompressedClosed(file, sourceByteCount)
                } else {
                    val payload = file?.readResponsePayload()
                    payload?.let { processPayload(response, it, transaction) }
                    transaction.responsePayloadSize = sourceByteCount
                    collector.onResponseReceived(transaction)
                }
            } finally {
                file?.delete()
            }
        }

        private fun onSseCompressedClosed(
            file: File?,
            sourceByteCount: Long,
        ) {
            val now = System.currentTimeMillis()
            val rawBuffer = Buffer()
            val capture = parseCompressedSseFile(file, rawBuffer, now)

            if (rawBuffer.size > 0L) {
                safeProcessPayload(response, rawBuffer, transaction)
            }
            if (capture.decodeFailed) {
                transaction.isResponseBodyEncoded = true
            }
            transaction.isSse = true
            transaction.sseStreamClosed = true
            transaction.sseEventCount = capture.totalEventCount
            transaction.sseEventsTruncated = capture.window.truncated
            transaction.responsePayloadSize = sourceByteCount
            transaction.tookMs = computeTookMs(transaction, now)
            collector.onSseEvents(
                liveTransaction = transaction,
                snapshot = transaction.copyForUpdate(),
                maxSseEvents = maxSseEvents,
                events = capture.window.events,
                showNotification = true,
            )
        }

        private fun parseCompressedSseFile(
            file: File?,
            rawBuffer: Buffer,
            nowMillis: Long,
        ): CompressedSseCapture {
            val capture = CompressedSseCapture()
            if (file == null) return capture
            val streamStartMillis = transaction.responseDate ?: nowMillis
            try {
                file.source().uncompress(response.headers).buffer().use { source ->
                    parseCompressedSseStream(
                        source = source,
                        maxContentLength = maxContentLength,
                        streamStartMillis = streamStartMillis,
                        nowMillis = nowMillis,
                        rawBuffer = rawBuffer,
                        maxSseEvents = maxSseEvents,
                        capture = capture,
                    )
                }
            } catch (e: java.io.IOException) {
                Logger.warn("Failed to decompress compressed SSE payload completely", e)
                capture.decodeFailed = true
            }
            return capture
        }

        override fun onFailure(
            file: File?,
            exception: java.io.IOException,
        ) {
            Logger.error("Failed to read response payload", exception)
        }

        private fun File.readResponsePayload() =
            try {
                source().uncompress(response.headers).use { source ->
                    Buffer().apply { writeAll(source) }
                }
            } catch (e: java.io.IOException) {
                Logger.error("Response payload couldn't be processed", e)
                null
            }
    }

    private class CompressedSseCapture {
        val window = SseEventWindow()
        var totalEventCount = 0
        var decodeFailed = false
    }

    internal companion object {
        const val MAX_BLOB_SIZE = 1_000_000L
        const val COMPRESSED_SSE_CHUNK_SIZE = 8_192

        // The compressed input limit does not bound decoded events waiting for queue admission.
        private const val MAX_COMPRESSED_SSE_EVENT_BYTES = 2L * 1024 * 1024

        const val CONTENT_TYPE_IMAGE = "image"

        private fun parseCompressedSseStream(
            source: BufferedSource,
            maxContentLength: Long,
            streamStartMillis: Long,
            nowMillis: Long,
            rawBuffer: Buffer,
            capture: CompressedSseCapture,
            maxSseEvents: Int,
        ) {
            val parser = SseParser(streamStartMillis)
            val chunk = ByteArray(COMPRESSED_SSE_CHUNK_SIZE)
            while (true) {
                val read = source.read(chunk)
                if (read == -1) break
                val remainingRaw = (maxContentLength - rawBuffer.size).coerceAtLeast(0L)
                if (remainingRaw > 0L) {
                    rawBuffer.write(chunk, 0, minOf(remainingRaw, read.toLong()).toInt())
                }
                val events = parser.feed(chunk, read, nowMillis)
                if (events.isNotEmpty()) {
                    capture.totalEventCount += events.size
                    capture.window.append(
                        incoming = events,
                        firstSequence = capture.totalEventCount - maxSseEvents,
                        availableBytes = MAX_COMPRESSED_SSE_EVENT_BYTES,
                    )
                }
            }
        }
    }
}
