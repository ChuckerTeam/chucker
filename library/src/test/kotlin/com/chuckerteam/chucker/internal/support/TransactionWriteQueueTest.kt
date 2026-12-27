package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.api.Chucker
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import com.chuckerteam.chucker.util.NoLoggerRule
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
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

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(NoLoggerRule::class)
internal class TransactionWriteQueueTest {
    @Test
    fun `response merges into a pending insert even when full but follows an in-flight insert`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repo = FakeWriteRepository(insertGate = gate)
            val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo }, maxPendingOps = 2)
            val active = HttpTransaction()
            val pending = HttpTransaction()
            queue.enqueueInsert(active)
            testScheduler.runCurrent()
            queue.enqueueInsert(pending)
            active.responseCode = 200
            queue.enqueueUpdate(active)
            pending.responseCode = 204
            queue.enqueueUpdate(pending)

            gate.complete(Unit)
            testScheduler.advanceUntilIdle()

            assertThat(repo.log).containsExactly("insert:1", "insert:2", "update:1").inOrder()
            assertThat(repo.storedTx[pending.id]?.responseCode).isEqualTo(204)
        }

    @Test
    fun `a full queue protects accepted writes and admits requests again after draining`() =
        runTest {
            val repo = FakeWriteRepository()
            val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo }, maxPendingOps = 2)
            val stream = HttpTransaction()
            queue.enqueueInsert(stream)
            queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(0)))
            val closed = stream.copyForUpdate().apply { sseStreamClosed = true }
            queue.enqueueSseUpdate(stream, closed, listOf(event(1)))
            val previousLogger = Chucker.logger
            val warnings = mutableListOf<String>()
            try {
                Chucker.logger = mockk { every { warn(capture(warnings), any()) } returns Unit }
                repeat(8) { assertThat(queue.enqueueInsert(HttpTransaction())).isFalse() }
                queue.enqueueUpdate(HttpTransaction().apply { id = 42L })
                val other = HttpTransaction().apply { id = 43L }
                queue.enqueueSseUpdate(other, other.copyForUpdate().apply { sseStreamClosed = true }, emptyList())
                testScheduler.advanceUntilIdle()
            } finally {
                Chucker.logger = previousLogger
            }

            assertThat(warnings).hasSize(2)
            assertThat(warnings.last()).contains("10")

            assertThat(repo.log).containsExactly("insert:1", "sse:1:events=2:closed=true").inOrder()
            assertThat(queue.enqueueInsert(HttpTransaction())).isTrue()
            testScheduler.advanceUntilIdle()
            assertThat(repo.storedTx).hasSize(2)
        }

    @Test
    fun `HTTP and final writes displace maintenance then count updates then event batches`() =
        runTest {
            val repo = FakeWriteRepository()
            val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo }, maxPendingOps = 3)
            val events = HttpTransaction()
            val counts = HttpTransaction()
            repo.insertTransaction(events)
            repo.insertTransaction(counts)
            queue.enqueueSseUpdate(events, events.copyForUpdate(), listOf(event(0)))
            queue.enqueueSseUpdate(counts, counts.copyForUpdate(), emptyList())
            var maintained = false
            queue.enqueueMaintenance { maintained = true }
            assertThat(queue.enqueueInsert(HttpTransaction())).isTrue()
            val http = HttpTransaction()
            repo.insertTransaction(http)
            queue.enqueueUpdate(http)
            assertThat(events.sseEventsTruncated).isFalse()
            queue.enqueueSseUpdate(counts, counts.copyForUpdate().apply { sseStreamClosed = true }, emptyList())
            testScheduler.advanceUntilIdle()

            assertThat(maintained).isFalse()
            assertThat(repo.log).contains("update:${http.id}")
            assertThat(events.sseEventsTruncated).isTrue()
            assertThat(counts.sseEventsTruncated).isFalse()
            assertThat(repo.storedTx[counts.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[events.id]).isNull()
        }

    @Test
    fun `lost live events are reported on the next close without displacing HTTP writes`() =
        runTest {
            val repo = FakeWriteRepository()
            val queue = TransactionWriteQueue(this, StandardTestDispatcher(testScheduler), { repo }, maxPendingOps = 1)
            val stream = HttpTransaction()
            repo.insertTransaction(stream)
            val closed = stream.copyForUpdate().apply { sseStreamClosed = true }
            val request = HttpTransaction()
            queue.enqueueInsert(request)
            queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(0)))
            testScheduler.advanceUntilIdle()
            queue.enqueueSseUpdate(stream, closed, emptyList())
            testScheduler.advanceUntilIdle()

            assertThat(request.id).isGreaterThan(0L)
            assertThat(repo.storedTx[stream.id]?.sseEventsTruncated).isTrue()
            assertThat(repo.storedTx[stream.id]?.sseStreamClosed).isTrue()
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
    fun `the active insert shares the byte budget until it finishes`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repo = FakeWriteRepository(insertGate = gate)
            val first = HttpTransaction().apply { requestBody = "payload" }
            val second = HttpTransaction()
            val budget = first.estimatedWriteBytes() + second.estimatedWriteBytes()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val queue = TransactionWriteQueue(this, dispatcher, { repo }, maxPayloadBytes = budget)
            assertThat(queue.enqueueInsert(first)).isTrue()
            testScheduler.runCurrent()

            val tooLarge = HttpTransaction().apply { responseImageData = byteArrayOf(1) }
            assertThat(queue.enqueueInsert(tooLarge)).isFalse()
            assertThat(queue.enqueueInsert(second)).isTrue()
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertThat(queue.enqueueInsert(tooLarge)).isTrue()
            testScheduler.advanceUntilIdle()
            assertThat(repo.storedTx).hasSize(3)
        }

    @Test
    fun `folded responses pay for growth and an oversized response cannot mutate the queued request`() =
        runTest {
            val repo = FakeWriteRepository()
            val request = HttpTransaction()
            val budget = request.estimatedWriteBytes() * 2
            val dispatcher = StandardTestDispatcher(testScheduler)
            val queue = TransactionWriteQueue(this, dispatcher, { repo }, maxPayloadBytes = budget)
            queue.enqueueInsert(request)
            request.responseBody = "x".repeat(512)
            queue.enqueueUpdate(request)
            assertThat(queue.enqueueInsert(HttpTransaction())).isFalse()
            testScheduler.advanceUntilIdle()
            assertThat(repo.storedTx[request.id]?.responseBody).isEqualTo(request.responseBody)

            val other = HttpTransaction()
            queue.enqueueInsert(other)
            other.responseImageData = ByteArray(budget.toInt())
            queue.enqueueUpdate(other)
            assertThat(queue.enqueueInsert(HttpTransaction())).isTrue()
            testScheduler.advanceUntilIdle()
            assertThat(repo.storedTx[other.id]?.responseImageData).isNull()
        }

    @Test
    fun `coalesced SSE batches share space with HTTP and trim the oldest events as the snapshot grows`() =
        runTest {
            val repo = FakeWriteRepository()
            val stream = HttpTransaction()
            repo.insertTransaction(stream)
            val http = HttpTransaction().apply { requestHeaders = "headers" }
            val budget = http.estimatedWriteBytes() + stream.estimatedWriteBytes() + 2 * event(0).estimatedBytes()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val queue = TransactionWriteQueue(this, dispatcher, { repo }, maxPayloadBytes = budget)
            queue.enqueueInsert(http)
            queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(0), event(1)))
            assertThat(stream.sseEventsTruncated).isFalse()
            queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(2)))
            assertThat(stream.sseEventsTruncated).isTrue()
            val closed =
                stream.copyForUpdate().apply {
                    sseStreamClosed = true
                    responseBody = "end"
                }
            queue.enqueueSseUpdate(stream, closed, emptyList())
            testScheduler.advanceUntilIdle()

            assertThat(repo.storedEvents[stream.id]?.map { it.sequenceNumber }).containsExactly(2)
            assertThat(repo.storedTx[stream.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedTx[stream.id]?.sseEventsTruncated).isTrue()
        }

    @Test
    fun `byte pressure can evict multiple live batches but an impossible insert evicts none`() =
        runTest {
            val repo = FakeWriteRepository()
            val streams = List(2) { HttpTransaction() }
            val budget = 2 * (streams.first().estimatedWriteBytes() + event(0).estimatedBytes())
            val dispatcher = StandardTestDispatcher(testScheduler)
            val queue = TransactionWriteQueue(this, dispatcher, { repo }, maxPayloadBytes = budget)
            for (stream in streams) {
                repo.insertTransaction(stream)
                queue.enqueueSseUpdate(stream, stream.copyForUpdate(), listOf(event(0)))
            }
            val large = HttpTransaction().apply { requestBody = "x".repeat(budget.toInt()) }
            assertThat(queue.enqueueInsert(large)).isFalse()
            assertThat(streams.any { it.sseEventsTruncated }).isFalse()

            large.requestBody = "x".repeat(512)
            assertThat(queue.enqueueInsert(large)).isTrue()
            testScheduler.advanceUntilIdle()
            assertThat(streams.all { it.sseEventsTruncated }).isTrue()
            assertThat(repo.storedEvents).isEmpty()
            assertThat(large.id).isGreaterThan(0L)
        }

    @Test
    fun `a failed write preserves the order of pending and future writes`() =
        runTest {
            for (failure in listOf(IllegalStateException(), CancellationException(), AssertionError())) {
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
        private var nextId = 0L
        val storedTx = mutableMapOf<Long, HttpTransaction>()
        val storedEvents = mutableMapOf<Long, MutableList<SseEvent>>()
        val log = mutableListOf<String>()

        override suspend fun insertTransaction(transaction: HttpTransaction) {
            insertGate?.await()
            val id = ++nextId
            transaction.id = id
            storedTx[id] = transaction.copyForUpdate()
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
