package com.chuckerteam.chucker.internal.data.entity

import androidx.room.ColumnInfo
import com.chuckerteam.chucker.internal.support.FormatUtils
import com.chuckerteam.chucker.internal.support.FormattedUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A subset of [HttpTransaction] to perform faster Read operations on the Repository.
 * This Tuple is good to be used on List or Preview interfaces.
 */
@Suppress("LongParameterList")
internal data class HttpTransactionTuple(
    @ColumnInfo(name = "id") var id: Long,
    @ColumnInfo(name = "requestDate") var requestDate: Long?,
    @ColumnInfo(name = "tookMs") var tookMs: Long?,
    @ColumnInfo(name = "protocol") var protocol: String?,
    @ColumnInfo(name = "method") var method: String?,
    @ColumnInfo(name = "host") var host: String?,
    @ColumnInfo(name = "path") var path: String?,
    @ColumnInfo(name = "scheme") var scheme: String?,
    @ColumnInfo(name = "responseCode") var responseCode: Int?,
    @ColumnInfo(name = "requestPayloadSize") var requestPayloadSize: Long?,
    @ColumnInfo(name = "responsePayloadSize") var responsePayloadSize: Long?,
    @ColumnInfo(name = "error") var error: String?,
    @ColumnInfo(name = "graphQlDetected") var graphQlDetected: Boolean = false,
    @ColumnInfo(name = "graphQlOperationName") var graphQlOperationName: String?,
    @ColumnInfo(name = "isSse") var isSse: Boolean = false,
    @ColumnInfo(name = "sseEventCount") var sseEventCount: Int = 0,
    @ColumnInfo(name = "sseStreamClosed") var sseStreamClosed: Boolean = false,
    @ColumnInfo(name = "sseEventsTruncated") var sseEventsTruncated: Boolean = false,
    @ColumnInfo(name = "mappedUrl") var mappedUrl: String? = null,
) {
    /** Whether the call went over HTTPS, to the target of its Map Remote rule if it was mapped. */
    val isSsl: Boolean
        get() = mappedUrl?.startsWith("https://", ignoreCase = true) ?: scheme.equals("https", ignoreCase = true)

    val status: HttpTransaction.Status
        get() =
            when {
                error != null -> HttpTransaction.Status.Failed
                responseCode == null -> HttpTransaction.Status.Requested
                else -> HttpTransaction.Status.Complete
            }

    val durationString: String? get() = tookMs?.let { "$it ms" }

    val totalSizeString: String
        get() {
            val reqBytes = requestPayloadSize ?: 0
            val resBytes = responsePayloadSize ?: 0
            return formatBytes(reqBytes + resBytes)
        }

    private fun formatBytes(bytes: Long): String = FormatUtils.formatByteCount(bytes, true)

    fun getFormattedPath(encode: Boolean): String {
        val path = this.path ?: return ""

        // Create dummy URL since there is no data in this class to get it from
        // and we are only interested in a formatted path with query.
        val dummyUrl = "https://www.example.com$path"

        val httpUrl = dummyUrl.toHttpUrlOrNull() ?: return ""
        return FormattedUrl.fromHttpUrl(httpUrl, encode).pathWithQuery
    }
}
