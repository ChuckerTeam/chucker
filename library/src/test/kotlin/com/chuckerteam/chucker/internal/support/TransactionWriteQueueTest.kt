package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import com.chuckerteam.chucker.util.NoLoggerRule
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(NoLoggerRule::class)
internal class TransactionWriteQueueTest {
    @Test
    fun `enforces parent insert before coalesced sse batches and final closed snapshot`() =
        runTest {
            val workerScope = TestScope(StandardTestDispatcher(testScheduler))
            val insertGate = CompletableDeferred<Unit>()
            val repo = FakeWriteRepository(insertGate = insertGate)
            val queue = TransactionWriteQueue(workerScope, StandardTestDispatcher(testScheduler), { repo })

            val liveTx = HttpTransaction().apply { url = "https://example.com/sse" }
            queue.enqueueInsert(liveTx)

            repeat(50) { idx ->
                val snapshot =
                    liveTx.copyForUpdate().apply {
                        isSse = true
                        sseEventCount = idx + 1
                    }
                queue.enqueueSseUpdate(liveTx, snapshot, listOf(event(idx)), showNotification = idx == 0)
            }
            val closedSnapshot =
                liveTx.copyForUpdate().apply {
                    isSse = true
                    sseEventCount = 50
                    sseStreamClosed = true
                }
            queue.enqueueSseUpdate(liveTx, closedSnapshot, emptyList(), showNotification = false)

            testScheduler.runCurrent()
            assertThat(repo.sseUpdateCalls.get()).isEqualTo(0)

            insertGate.complete(Unit)
            testScheduler.advanceUntilIdle()

            assertThat(repo.log).containsExactly("insert:1", "sse:1:events=50:closed=true")
            assertThat(repo.sseUpdateCalls.get()).isEqualTo(1)
            assertThat(repo.storedTx[1L]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[1L]).hasSize(50)
            workerScope.cancel()
        }

    @Test
    fun `isolates single database failure and preserves multi-connection ordering`() =
        runTest {
            val workerScope = TestScope(StandardTestDispatcher(testScheduler))
            val repo = FakeWriteRepository(updateFailure = IllegalStateException("DB error"))
            val queue = TransactionWriteQueue(workerScope, StandardTestDispatcher(testScheduler), { repo })

            val broken = HttpTransaction().apply { url = "https://example.com/fail" }
            val healthy = HttpTransaction().apply { url = "https://example.com/ok" }

            queue.enqueueUpdate(broken) // throws
            queue.enqueueInsert(healthy)
            queue.enqueueSseUpdate(
                healthy,
                healthy.copyForUpdate().apply {
                    isSse = true
                    sseStreamClosed = true
                    sseEventCount = 1
                },
                listOf(event(0)),
            )

            testScheduler.advanceUntilIdle()

            assertThat(repo.log).containsExactly("update:0", "insert:1", "sse:1:events=1:closed=true").inOrder()
            assertThat(healthy.id).isGreaterThan(0L)
            assertThat(repo.storedTx[healthy.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[healthy.id]).hasSize(1)
            workerScope.cancel()
        }

    @Test
    fun `slow database preserves every insert response and close across a burst`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repo = FakeWriteRepository(insertGate = gate)
            val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo })
            val stream = HttpTransaction()
            queue.enqueueInsert(stream)
            testScheduler.runCurrent()
            var maintenanceRuns = 0
            var updates = 0
            repeat(200) {
                val tx = HttpTransaction()
                queue.enqueueInsert(tx)
                queue.enqueueUpdate(tx) { updates += it }
                queue.enqueueMaintenance { maintenanceRuns++ }
            }
            queue.enqueueSseUpdate(stream, stream.copyForUpdate().apply { sseStreamClosed = true }, listOf(event(0)))
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()

            assertThat(repo.storedTx).hasSize(201)
            assertThat(updates).isEqualTo(200)
            assertThat(maintenanceRuns).isEqualTo(1)
            assertThat(repo.storedTx[stream.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[stream.id]).hasSize(1)
        }

    @Test
    fun `coalescing keeps newest events and propagates truncation to the final snapshot`() =
        runTest {
            for (firstBatchSize in listOf(2, 4)) {
                val repo = FakeWriteRepository()
                val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo })
                val stream = HttpTransaction()
                queue.enqueueInsert(stream)
                queue.enqueueSseUpdate(stream, stream.copyForUpdate(), List(firstBatchSize, ::event), maxSseEvents = 3)
                assertThat(stream.sseEventsTruncated).isEqualTo(firstBatchSize > 3)
                queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(4), event(5)), maxSseEvents = 3)
                queue.enqueueSseUpdate(stream, stream.copyForUpdate(), emptyList(), maxSseEvents = 3)
                testScheduler.advanceUntilIdle()
                assertThat(stream.sseEventsTruncated).isTrue()
                assertThat(repo.storedTx[stream.id]?.sseEventsTruncated).isTrue()
                assertThat(repo.storedEvents[stream.id]?.map { it.sequenceNumber })
                    .containsExactly(firstBatchSize - 1, 4, 5)
                    .inOrder()
            }
        }

    @Test
    fun `local cancellation and repository errors do not strand pending or future writes`() =
        runTest {
            for (failure in listOf(CancellationException(), AssertionError())) {
                val repo = FakeWriteRepository(updateFailure = failure)
                val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo })
                queue.enqueueUpdate(HttpTransaction())
                queue.enqueueInsert(HttpTransaction())
                testScheduler.advanceUntilIdle()
                queue.enqueueInsert(HttpTransaction())
                testScheduler.advanceUntilIdle()
                assertThat(repo.log).containsExactly("update:0", "insert:1", "insert:2").inOrder()
            }
        }

    @Test
    fun `cancelling the scope stops an active worker`() =
        runTest {
            val workerScope = TestScope(StandardTestDispatcher(testScheduler))
            val repo = FakeWriteRepository(insertGate = CompletableDeferred())
            val queue = TransactionWriteQueue(workerScope, StandardTestDispatcher(testScheduler), { repo })
            queue.enqueueInsert(HttpTransaction())
            queue.enqueueUpdate(HttpTransaction())
            testScheduler.runCurrent()
            workerScope.cancel()
            testScheduler.advanceUntilIdle()
            assertThat(repo.log).isEmpty()
        }

    private fun event(seq: Int) =
        SseEvent(
            sequenceNumber = seq,
            eventType = "message",
            eventId = null,
            data = "m-$seq",
            retryMs = null,
            receivedAtMillis = seq.toLong(),
            offsetMs = seq.toLong(),
        )

    private class FakeWriteRepository(
        private val insertGate: CompletableDeferred<Unit>? = null,
        private val updateFailure: Throwable? = null,
    ) : HttpTransactionRepository {
        private val nextId = AtomicLong(0L)
        val storedTx = ConcurrentHashMap<Long, HttpTransaction>()
        val storedEvents = ConcurrentHashMap<Long, MutableList<SseEvent>>()
        val log = CopyOnWriteArrayList<String>()
        val sseUpdateCalls = AtomicInteger(0)

        override suspend fun insertTransaction(transaction: HttpTransaction) {
            insertGate?.await()
            val id = nextId.incrementAndGet()
            transaction.id = id
            storedTx[id] = transaction
            log.add("insert:$id")
        }

        override suspend fun updateTransaction(transaction: HttpTransaction): Int {
            log.add("update:${transaction.id}")
            updateFailure?.let { throw it }
            delay(1)
            return if (storedTx.containsKey(transaction.id)) 1.also { storedTx[transaction.id] = transaction } else 0
        }

        override suspend fun updateTransactionAndInsertSseEvents(
            transaction: HttpTransaction,
            events: List<SseEvent>,
            maxSseEvents: Int,
        ): Int {
            sseUpdateCalls.incrementAndGet()
            val rows = if (storedTx.containsKey(transaction.id)) 1 else 0
            if (rows > 0) {
                storedTx[transaction.id] = transaction
                val target = storedEvents.getOrPut(transaction.id) { mutableListOf() }
                target.addAll(events.map { it.copy(transactionId = transaction.id) })
                log.add("sse:${transaction.id}:events=${events.size}:closed=${transaction.sseStreamClosed}")
            }
            return rows
        }

        override suspend fun deleteOldTransactions(threshold: Long) = Unit

        override suspend fun deleteAllTransactions() = Unit

        override fun getSortedTransactionTuples() = error("Unused")

        override fun getFilteredTransactionTuples(
            code: String,
            path: String,
        ) = error("Unused")

        override fun getTransaction(transactionId: Long) = error("Unused")

        override suspend fun getAllTransactions() = emptyList<HttpTransaction>()

        override fun getTransactionsInTimeRange(minTimestamp: Long?) = emptyList<HttpTransaction>()

        override suspend fun deleteSelectedTransactions(selectedTransactions: List<Long>) = Unit

        override suspend fun getSelectedTransactions(selectedTransactions: List<Long>) = emptyList<HttpTransaction>()

        override fun getSseEvents(transactionId: Long) = error("Unused")
    }
}
