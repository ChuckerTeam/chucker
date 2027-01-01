package com.chuckerteam.chucker.internal.support

import android.content.Context
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import okhttp3.Request
import okio.Buffer
import okio.ByteString
import okio.IOException
import okio.buffer

internal class RequestProcessor(
    private val context: Context,
    private val collector: ChuckerCollector,
    private val maxContentLength: Long,
    private val headersToRedact: Set<String>,
    private val bodyDecoders: List<BodyDecoder>,
) {
    fun process(
        request: Request,
        transaction: HttpTransaction,
    ): Boolean {
        processMetadata(request, transaction)
        processPayload(request, transaction)
        return collector.onRequestSent(transaction)
    }

    private fun processMetadata(
        request: Request,
        transaction: HttpTransaction,
    ) {
        transaction.apply {
            requestHeadersSize = request.headers.byteCount()
            request.headers.redact(headersToRedact).let {
                setRequestHeaders(it)
                setGraphQlOperationName(it)
            }
            populateUrl(request.url)
            graphQlDetected = isGraphQLRequest(this.graphQlOperationName, request)

            requestDate = System.currentTimeMillis()
            method = request.method
            requestContentType = request.body?.contentType()?.toString()
            requestPayloadSize = request.body?.contentLength()
        }
    }

    private fun processPayload(
        request: Request,
        transaction: HttpTransaction,
    ) {
        val body = request.body ?: return
        if (body.isOneShot()) {
            Logger.info("Skipping one shot request body")
            return
        }
        if (body.isDuplex()) {
            Logger.info("Skipping duplex request body")
            return
        }

        val requestSource = Buffer()
        val limitingSink = LimitingSink(requestSource, maxContentLength)
        try {
            limitingSink.buffer().use { body.writeTo(it) }
        } catch (e: IOException) {
            Logger.error("Failed to read request payload", e)
            return
        }

        val contentBuffer = Buffer()
        val isTruncated = readContent(request, requestSource, limitingSink, contentBuffer)

        val decodedContent = decodePayload(request, contentBuffer.readByteString())
        transaction.requestBody = decodedContent
        transaction.isRequestBodyEncoded = decodedContent == null
        if (decodedContent != null && isTruncated) {
            transaction.requestBody += context.getString(R.string.chucker_body_content_truncated)
        }
    }

    /**
     * Decompresses [requestSource] into [contentBuffer], up to [maxContentLength] bytes.
     * Returns true when the content was cut short.
     */
    private fun readContent(
        request: Request,
        requestSource: Buffer,
        limitingSink: LimitingSink,
        contentBuffer: Buffer,
    ): Boolean =
        try {
            val limitingSource = LimitingSource(requestSource.uncompress(request.headers), maxContentLength)
            limitingSource.use { contentBuffer.writeAll(it) }
            limitingSource.isThresholdReached || limitingSink.isThresholdExceeded
        } catch (e: IOException) {
            // A compressed body cut at maxContentLength ends early. Keep what was decoded before that.
            if (!limitingSink.isThresholdExceeded) throw e
            Logger.info("Request payload was cut before it could be fully decompressed", e)
            true
        }

    private fun decodePayload(
        request: Request,
        body: ByteString,
    ) = bodyDecoders
        .asSequence()
        .mapNotNull { decoder ->
            try {
                Logger.info("Decoding with: $decoder")
                decoder.decodeRequest(request, body)
            } catch (e: IOException) {
                Logger.warn("Decoder $decoder failed to process request payload", e)
                null
            }
        }.firstOrNull()

    private fun isGraphQLRequest(
        graphQLOperationName: String?,
        request: Request,
    ) = graphQLOperationName != null ||
        request.url.pathSegments.contains("graphql") ||
        request.url.host.contains("graphql")
}
