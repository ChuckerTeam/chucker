package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent

// Allow for the operation, snapshot, callbacks, boxed fields, string headers and array storage.
// Count shared strings again across writes rather than keeping an identity table of payloads.
private const val WRITE_OVERHEAD = 2_048L
private const val EVENT_OVERHEAD = 256L

private fun String?.estimatedBytes(): Long = (this?.length ?: 0).toLong() * Char.SIZE_BYTES

internal fun HttpTransaction.estimatedWriteBytes(): Long =
    WRITE_OVERHEAD +
        method.estimatedBytes() + protocol.estimatedBytes() + url.estimatedBytes() +
        host.estimatedBytes() + hostIp.estimatedBytes() + path.estimatedBytes() + scheme.estimatedBytes() +
        responseTlsVersion.estimatedBytes() + responseCipherSuite.estimatedBytes() +
        requestHeaders.estimatedBytes() + requestContentType.estimatedBytes() + requestBody.estimatedBytes() +
        responseHeaders.estimatedBytes() + responseContentType.estimatedBytes() + responseBody.estimatedBytes() +
        responseMessage.estimatedBytes() + error.estimatedBytes() + graphQlOperationName.estimatedBytes() +
        (responseImageData?.size ?: 0)

internal fun SseEvent.estimatedBytes(): Long =
    EVENT_OVERHEAD + eventType.estimatedBytes() + eventId.estimatedBytes() + data.estimatedBytes()
