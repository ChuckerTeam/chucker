package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import com.chuckerteam.chucker.util.NoLoggerRule
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
            queue.drain()

            assertThat(repo.log).containsExactly("insert:1", "sse:1:events=50:closed=true")
            assertThat(repo.sseUpdateCalls.get()).isEqualTo(1)
            assertThat(repo.storedTx[1L]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[1L]).hasSize(50)
            workerScope.cancel()
        }

    @Test
    fun `isolates single database failure and preserves multi-connection ordering`() =
        runBlocking {
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val repo = FakeWriteRepository(failNextUpdate = AtomicBoolean(true))
            val queue = TransactionWriteQueue(workerScope, Dispatchers.Default, { repo })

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

            queue.drain()

            assertThat(healthy.id).isGreaterThan(0L)
            assertThat(repo.storedTx[healthy.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedEvents[healthy.id]).hasSize(1)
            workerScope.cancel()
        }

    @Test
    fun `overload evicts lower-priority ops, keeps tracking maps consistent, and degrades safely when full`() =
        runTest {
            val workerScope = TestScope(StandardTestDispatcher(testScheduler))
            val blockGate = CompletableDeferred<Unit>()
            val repo = FakeWriteRepository(insertGate = blockGate)
            val queue =
                TransactionWriteQueue(
                    scope = workerScope,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    repositoryProvider = { repo },
                    maxPendingOps = 3,
                )

            val txA = HttpTransaction().apply { id = 10L }
            val txB = HttpTransaction().apply { id = 11L }
            val txC = HttpTransaction().apply { id = 12L }
            val txD = HttpTransaction().apply { id = 13L }
            repo.storedTx[10L] = txA
            repo.storedTx[11L] = txB
            repo.storedTx[12L] = txC
            repo.storedTx[13L] = txD

            // Fill capacity (3): blocking insert, count-only SSE, maintenance
            val txBlocking = HttpTransaction()
            var maintenanceRuns = 0
            queue.enqueueInsert(txBlocking)
            queue.enqueueSseUpdate(txA, txA.copyForUpdate().apply { sseStreamClosed = false }, emptyList())
            queue.enqueueMaintenance { maintenanceRuns++ }
            testScheduler.runCurrent()

            // First op is now executing; queue has 2 pending slots left: [count-only txA, maintenance].
            // Add event-bearing txB -> fills capacity (3) together with a new HTTP Insert.
            val httpTx = HttpTransaction().apply { url = "https://example.com/http" }
            queue.enqueueSseUpdate(txB, txB.copyForUpdate().apply { sseStreamClosed = false }, listOf(event(0)))

            // Queue is full (txA count-only, maintenance, txB event-bearing).
            // Incoming final closed txC evicts maintenance first.
            queue.enqueueSseUpdate(txC, txC.copyForUpdate().apply { sseStreamClosed = true }, emptyList())
            // Next final closed txD prefers evicting count-only txA (not event-bearing txB) and cleans index.
            queue.enqueueSseUpdate(txD, txD.copyForUpdate().apply { sseStreamClosed = true }, emptyList())

            // Re-enqueueing txA works cleanly because its pendingSseByTx index was cleaned upon eviction,
            // evicting event-bearing txB and flagging txB.sseEventsTruncated = true.
            queue.enqueueSseUpdate(txA, txA.copyForUpdate().apply { sseStreamClosed = true }, emptyList())

            // Non-evictable full queue (all remaining are closed SSE): overflow closed SSE drops cleanly;
            // normal HTTP Insert waits until after drain? Let's verify non-blocking drop + HTTP insert after unblock.
            val overflowTx = HttpTransaction().apply { id = 14L }
            repo.storedTx[14L] = overflowTx
            queue.enqueueSseUpdate(overflowTx, overflowTx.copyForUpdate().apply { sseStreamClosed = true }, emptyList())

            blockGate.complete(Unit)
            queue.drain()
            queue.enqueueInsert(httpTx)
            queue.drain()

            assertThat(maintenanceRuns).isEqualTo(0)
            assertThat(txB.sseEventsTruncated).isTrue()
            assertThat(repo.storedTx[txA.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedTx[txC.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedTx[txD.id]?.sseStreamClosed).isTrue()
            assertThat(repo.storedTx[overflowTx.id]?.sseStreamClosed).isFalse()
            assertThat(httpTx.id).isGreaterThan(0L)
            workerScope.cancel()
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
        private val failNextUpdate: AtomicBoolean = AtomicBoolean(false),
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
            if (failNextUpdate.compareAndSet(true, false)) error("Simulated DB error")
            delay(1)
            return if (storedTx.containsKey(transaction.id)) 1.also { storedTx[transaction.id] = transaction } else 0
        }

        override suspend fun updateTransactionAndInsertSseEvents(
            transaction: HttpTransaction,
            events: List<SseEvent>,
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
