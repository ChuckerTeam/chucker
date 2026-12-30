package com.chuckerteam.chucker.internal.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Represents a single Server-Sent Event (SSE) captured for an [HttpTransaction].
 */
@Entity(
    tableName = "sse_events",
    foreignKeys = [
        ForeignKey(
            entity = HttpTransaction::class,
            parentColumns = ["id"],
            childColumns = ["transactionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["transactionId", "sequenceNumber"])],
)
internal data class SseEvent(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "transactionId")
    val transactionId: Long = 0,
    @ColumnInfo(name = "sequenceNumber")
    val sequenceNumber: Int,
    @ColumnInfo(name = "eventType")
    val eventType: String,
    @ColumnInfo(name = "eventId")
    val eventId: String?,
    @ColumnInfo(name = "data")
    val data: String,
    @ColumnInfo(name = "retryMs")
    val retryMs: Long?,
    @ColumnInfo(name = "receivedAtMillis")
    val receivedAtMillis: Long,
    @ColumnInfo(name = "offsetMs")
    val offsetMs: Long,
) {
    val hasTiming: Boolean
        get() = offsetMs != TIMING_UNAVAILABLE

    companion object {
        /** Used for both timing fields when the arrival time was not observed. */
        const val TIMING_UNAVAILABLE = -1L
    }
}
