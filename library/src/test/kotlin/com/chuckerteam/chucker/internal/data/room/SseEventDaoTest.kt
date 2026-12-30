package com.chuckerteam.chucker.internal.data.room

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.entity.createRequest
import com.chuckerteam.chucker.internal.data.entity.withResponseData
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionDatabaseRepository
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class SseEventDaoTest {
    @Rule
    @JvmField
    val instantExecutorRule = InstantTaskExecutorRule()

    private lateinit var db: ChuckerDatabase
    private lateinit var repository: HttpTransactionDatabaseRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db =
            Room
                .inMemoryDatabaseBuilder(context, ChuckerDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        repository = HttpTransactionDatabaseRepository(db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `insert and query sse events ordered by sequenceNumber`() =
        runBlocking {
            val transaction = createSseTransaction(requestDate = 100L)
            repository.insertTransaction(transaction)

            val events =
                listOf(
                    createEvent(transactionId = transaction.id, sequenceNumber = 2, data = "second"),
                    createEvent(transactionId = transaction.id, sequenceNumber = 0, data = "first"),
                    createEvent(transactionId = transaction.id, sequenceNumber = 1, data = "middle").copy(
                        receivedAtMillis = SseEvent.TIMING_UNAVAILABLE,
                        offsetMs = SseEvent.TIMING_UNAVAILABLE,
                    ),
                )
            repository.updateTransactionAndInsertSseEvents(transaction, events)

            var observed: List<SseEvent>? = null
            repository.getSseEvents(transaction.id).observeForever { observed = it }

            assertThat(observed).hasSize(3)
            assertThat(observed?.map { it.sequenceNumber }).containsExactly(0, 1, 2).inOrder()
            assertThat(observed?.map { it.data }).containsExactly("first", "middle", "second").inOrder()
            assertThat(observed?.map { it.hasTiming }).containsExactly(true, false, true).inOrder()
            assertThat(observed?.get(1)?.receivedAtMillis).isEqualTo(SseEvent.TIMING_UNAVAILABLE)
        }

    @Test
    fun `rolling window prunes only older events of the updated stream`() =
        runBlocking {
            val first = createSseTransaction(100L)
            val second = createSseTransaction(200L)
            repository.insertTransaction(first)
            repository.insertTransaction(second)
            repository.updateTransactionAndInsertSseEvents(second, listOf(createEvent(second.id, 0)))
            repeat(3) { batch ->
                val events = List(2) { createEvent(first.id, batch * 2 + it) }
                first.sseEventCount = events.last().sequenceNumber + 1
                repository.updateTransactionAndInsertSseEvents(first, events, maxSseEvents = 3)
            }
            var observed: List<SseEvent>? = null
            repository.getSseEvents(first.id).observeForever { observed = it }
            assertThat(observed?.map { it.sequenceNumber }).containsExactly(3, 4, 5).inOrder()
            assertThat(db.sseEventDao().countByTransactionId(second.id)).isEqualTo(1)
        }

    @Test
    fun `deleteAll cascades to sse events`() =
        runBlocking {
            val transaction = createSseTransaction(requestDate = 100L)
            repository.insertTransaction(transaction)
            repository.updateTransactionAndInsertSseEvents(
                transaction,
                listOf(createEvent(transactionId = transaction.id, sequenceNumber = 0)),
            )

            assertThat(db.sseEventDao().countByTransactionId(transaction.id)).isEqualTo(1)

            repository.deleteAllTransactions()

            assertThat(db.sseEventDao().countByTransactionId(transaction.id)).isEqualTo(0)
        }

    @Test
    fun `deleteBefore cascades to sse events of deleted transactions only`() =
        runBlocking {
            val oldTx = createSseTransaction(requestDate = 100L)
            val newTx = createSseTransaction(requestDate = 300L)
            repository.insertTransaction(oldTx)
            repository.insertTransaction(newTx)
            repository.updateTransactionAndInsertSseEvents(
                oldTx,
                listOf(createEvent(transactionId = oldTx.id, sequenceNumber = 0)),
            )
            repository.updateTransactionAndInsertSseEvents(
                newTx,
                listOf(createEvent(transactionId = newTx.id, sequenceNumber = 0)),
            )

            repository.deleteOldTransactions(200L)

            assertThat(db.sseEventDao().countByTransactionId(oldTx.id)).isEqualTo(0)
            assertThat(db.sseEventDao().countByTransactionId(newTx.id)).isEqualTo(1)
        }

    @Test
    fun `deleteSelected cascades to sse events of selected transactions`() =
        runBlocking {
            val txOne = createSseTransaction(requestDate = 100L)
            val txTwo = createSseTransaction(requestDate = 200L)
            repository.insertTransaction(txOne)
            repository.insertTransaction(txTwo)
            repository.updateTransactionAndInsertSseEvents(
                txOne,
                listOf(createEvent(transactionId = txOne.id, sequenceNumber = 0)),
            )
            repository.updateTransactionAndInsertSseEvents(
                txTwo,
                listOf(createEvent(transactionId = txTwo.id, sequenceNumber = 0)),
            )

            repository.deleteSelectedTransactions(listOf(txOne.id))

            assertThat(db.sseEventDao().countByTransactionId(txOne.id)).isEqualTo(0)
            assertThat(db.sseEventDao().countByTransactionId(txTwo.id)).isEqualTo(1)
        }

    @Test
    fun `tuple queries project sse metadata columns`() =
        runBlocking {
            val sseTx =
                createSseTransaction(requestDate = 100L).apply {
                    sseEventCount = 42
                    sseStreamClosed = true
                    sseEventsTruncated = true
                }
            repository.insertTransaction(sseTx)

            var tuples = emptyList<com.chuckerteam.chucker.internal.data.entity.HttpTransactionTuple>()
            repository.getSortedTransactionTuples().observeForever { tuples = it }

            assertThat(tuples).hasSize(1)
            assertThat(tuples.first().isSse).isTrue()
            assertThat(tuples.first().sseEventCount).isEqualTo(42)
            assertThat(tuples.first().sseStreamClosed).isTrue()
            assertThat(tuples.first().sseEventsTruncated).isTrue()
        }

    @Test
    fun `concurrent clear during atomic sse updates never triggers foreign key crash or resurrects transaction`() =
        runBlocking {
            repeat(15) { round ->
                val tx = createSseTransaction(requestDate = 100L + round)
                repository.insertTransaction(tx)
                val event = createEvent(transactionId = tx.id, sequenceNumber = 0)
                val snapshot =
                    tx.copyForUpdate().apply {
                        sseEventCount = 1
                        sseStreamClosed = true
                    }

                val updateJob =
                    async(Dispatchers.IO) {
                        repository.updateTransactionAndInsertSseEvents(snapshot, listOf(event))
                    }
                val clearJob = async(Dispatchers.IO) { repository.deleteAllTransactions() }
                updateJob.await()
                clearJob.await()

                assertThat(repository.getAllTransactions()).isEmpty()
                assertThat(db.sseEventDao().countByTransactionId(tx.id)).isEqualTo(0)
            }
        }

    private fun createSseTransaction(requestDate: Long) =
        createRequest("events").withResponseData().apply {
            this.requestDate = requestDate
            isSse = true
            sseEventCount = 1
            sseStreamClosed = false
            sseEventsTruncated = false
        }

    private fun createEvent(
        transactionId: Long,
        sequenceNumber: Int,
        data: String = "payload",
    ) = SseEvent(
        transactionId = transactionId,
        sequenceNumber = sequenceNumber,
        eventType = "message",
        eventId = sequenceNumber.toString(),
        data = data,
        retryMs = null,
        receivedAtMillis = 1000L + sequenceNumber,
        offsetMs = sequenceNumber.toLong(),
    )
}
