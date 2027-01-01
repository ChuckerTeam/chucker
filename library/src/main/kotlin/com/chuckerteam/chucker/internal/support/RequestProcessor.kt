package com.chuckerteam.chucker.internal.support

import android.content.Context
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.Request
import okio.Buffer
import okio.ByteString
import okio.IOException
import java.io.StringReader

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
        processGraphQlOperationName(request, transaction)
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

        val requestSource =
            try {
                Buffer().apply { body.writeTo(this) }
            } catch (e: IOException) {
                Logger.error("Failed to read request payload", e)
                return
            }
        val limitingSource = LimitingSource(requestSource.uncompress(request.headers), maxContentLength)

        val contentBuffer = Buffer().apply { limitingSource.use { writeAll(it) } }

        val decodedContent = decodePayload(request, contentBuffer.readByteString())
        transaction.requestBody = decodedContent
        transaction.isRequestBodyEncoded = decodedContent == null
        if (decodedContent != null && limitingSource.isThresholdReached) {
            transaction.requestBody += context.getString(R.string.chucker_body_content_truncated)
        }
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

    /**
     * Apollo Kotlin 4 and later don't send the operation name in a header by default. For a GraphQL request
     * without that header, the name comes from its `operationName` parameter: in the URL or in the JSON body.
     */
    private fun processGraphQlOperationName(
        request: Request,
        transaction: HttpTransaction,
    ) {
        if (!transaction.graphQlDetected || transaction.graphQlOperationName != null) {
            return
        }
        transaction.graphQlOperationName =
            request.url.queryParameter(OPERATION_NAME)
                ?: transaction.requestBody?.let(::operationNameOf)
    }

    private fun operationNameOf(body: String): String? =
        try {
            JsonReader(StringReader(body)).use { it.readOperationName() }
        } catch (_: IOException) {
            // The body isn't JSON, or it was truncated before the operation name
            null
        }

    private fun JsonReader.readOperationName(): String? {
        if (peek() != JsonToken.BEGIN_OBJECT) {
            return null
        }
        beginObject()
        while (hasNext()) {
            if (nextName() == OPERATION_NAME && peek() == JsonToken.STRING) {
                return nextString()
            }
            skipValue()
        }
        return null
    }

    private companion object {
        const val OPERATION_NAME = "operationName"
    }
}
