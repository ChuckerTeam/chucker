package com.chuckerteam.chucker.internal.data.repository

import androidx.lifecycle.LiveData
import androidx.room.withTransaction
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.HttpTransactionTuple
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.room.ChuckerDatabase
import com.chuckerteam.chucker.internal.support.distinctUntilChanged

internal class HttpTransactionDatabaseRepository(
    private val database: ChuckerDatabase,
) : HttpTransactionRepository {
    private val transactionDao get() = database.transactionDao()
    private val sseEventDao get() = database.sseEventDao()

    override fun getFilteredTransactionTuples(
        code: String,
        path: String,
    ): LiveData<List<HttpTransactionTuple>> {
        val pathQuery = if (path.isNotEmpty()) "%$path%" else "%"
        return transactionDao.getFilteredTuples(
            "$code%",
            pathQuery = pathQuery,
            /*
             * Refer <a href='https://github.com/ChuckerTeam/chucker/issues/847">Issue #847</a> for
             * more context
             */
            graphQlQuery = pathQuery,
        )
    }

    override fun getTransaction(transactionId: Long): LiveData<HttpTransaction?> =
        transactionDao
            .getById(transactionId)
            .distinctUntilChanged { old, new -> old?.hasTheSameContent(new) != false }

    override fun getSortedTransactionTuples(): LiveData<List<HttpTransactionTuple>> = transactionDao.getSortedTuples()

    override suspend fun deleteAllTransactions() {
        transactionDao.deleteAll()
    }

    override suspend fun insertTransaction(transaction: HttpTransaction) {
        val id = transactionDao.insert(transaction)
        transaction.id = id ?: 0
    }

    override suspend fun updateTransaction(transaction: HttpTransaction): Int = transactionDao.update(transaction)

    override suspend fun deleteOldTransactions(threshold: Long) {
        transactionDao.deleteBefore(threshold)
    }

    override suspend fun getAllTransactions(): List<HttpTransaction> = transactionDao.getAll()

    override fun getTransactionsInTimeRange(minTimestamp: Long?): List<HttpTransaction> {
        val timestamp = minTimestamp ?: 0L
        return transactionDao.getTransactionsInTimeRange(timestamp)
    }

    override suspend fun deleteSelectedTransactions(selectedTransactions: List<Long>) {
        transactionDao.deleteSelected(selectedTransactions)
    }

    override suspend fun getSelectedTransactions(selectedTransactions: List<Long>): List<HttpTransaction> =
        transactionDao.getSelectedTransactions(selectedTransactions)

    override suspend fun updateTransactionAndInsertSseEvents(
        transaction: HttpTransaction,
        events: List<SseEvent>,
        maxSseEvents: Int,
    ): Int =
        database.withTransaction {
            val updatedRows = transactionDao.update(transaction)
            if (updatedRows > 0 && transaction.sseEventCount > maxSseEvents) {
                // Sequence numbers start at zero and continue across batches.
                sseEventDao.deleteBefore(transaction.id, transaction.sseEventCount - maxSseEvents)
            }
            if (updatedRows > 0 && events.isNotEmpty()) {
                val attachedEvents = events.map { it.copy(transactionId = transaction.id) }
                sseEventDao.insertAll(attachedEvents)
            }
            updatedRows
        }

    override fun getSseEvents(transactionId: Long): LiveData<List<SseEvent>> =
        sseEventDao.getByTransactionId(transactionId).distinctUntilChanged()
}
