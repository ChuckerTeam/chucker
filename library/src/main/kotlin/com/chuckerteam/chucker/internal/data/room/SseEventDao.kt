package com.chuckerteam.chucker.internal.data.room

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.chuckerteam.chucker.internal.data.entity.SseEvent

@Dao
internal interface SseEventDao {
    @Insert
    suspend fun insertAll(events: List<SseEvent>)

    @Query("SELECT * FROM sse_events WHERE transactionId = :transactionId ORDER BY sequenceNumber ASC")
    fun getByTransactionId(transactionId: Long): LiveData<List<SseEvent>>

    @Query("SELECT * FROM sse_events WHERE transactionId = :transactionId ORDER BY sequenceNumber ASC")
    suspend fun getByTransactionIdSync(transactionId: Long): List<SseEvent>

    @Query("SELECT COUNT(*) FROM sse_events WHERE transactionId = :transactionId")
    suspend fun countByTransactionId(transactionId: Long): Int
}
