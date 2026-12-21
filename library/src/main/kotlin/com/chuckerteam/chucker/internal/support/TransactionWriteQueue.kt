package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.IdentityHashMap

/**
 * Bounded, strict-FIFO serial write queue for transaction and SSE persistence.
 *
 * Enqueueing happens synchronously in caller order, coalescing repeated pending updates for the
 * same live SSE transaction in place. Under overload, final `sseStreamClosed` snapshots evict a
 * lower-priority pending task (`Maintenance` -> count-only SSE update -> event-bearing live SSE
 * update) while synchronizing tracking maps. If all slots hold non-evictable operations
 * (`Insert`, `Update`, or already-closed SSE updates), new operations are dropped with a warning
 * rather than blocking caller threads or growing unboundedly.
 */
internal class TransactionWriteQueue(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val repositoryProvider: () -> HttpTransactionRepository,
    private val maxPendingOps: Int = DEFAULT_MAX_PENDING_OPS,
) {
    private val lock = Any()
    private val pending = ArrayDeque<WriteOp>()
    private val pendingSseByTx = IdentityHashMap<HttpTransaction, WriteOp.SseUpdate>()
    private var pendingMaintenance: WriteOp.Maintenance? = null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var workerStarted = false

    fun enqueueInsert(
        transaction: HttpTransaction,
        onInserted: (HttpTransaction) -> Unit = {},
    ) {
        enqueueOp(WriteOp.Insert(transaction, onInserted))
    }

    fun enqueueUpdate(
        transaction: HttpTransaction,
        onUpdated: (Int) -> Unit = {},
    ) {
        enqueueOp(WriteOp.Update(transaction, onUpdated))
    }

    fun enqueueSseUpdate(
        liveTransaction: HttpTransaction,
        snapshot: HttpTransaction,
        events: List<SseEvent>,
        showNotification: Boolean = false,
        onUpdated: (HttpTransaction, Int, Boolean) -> Unit = { _, _, _ -> },
    ) {
        synchronized(lock) {
            val existing = pendingSseByTx[liveTransaction]
            if (existing != null) {
                existing.snapshot = snapshot
                if (events.isNotEmpty()) {
                    val remaining = (SseParser.MAX_SSE_EVENTS - existing.events.size).coerceAtLeast(0)
                    if (remaining > 0) {
                        existing.events.addAll(events.take(remaining))
                    }
                }
                existing.showNotification = existing.showNotification || showNotification
                existing.onUpdated = onUpdated
            } else {
                if (pending.size >= maxPendingOps && !makeRoomForSseUpdateLocked(liveTransaction, snapshot, events)) {
                    return
                }
                val op =
                    WriteOp.SseUpdate(
                        liveTransaction = liveTransaction,
                        snapshot = snapshot,
                        events = events.take(SseParser.MAX_SSE_EVENTS).toMutableList(),
                        showNotification = showNotification,
                        onUpdated = onUpdated,
                    )
                pendingSseByTx[liveTransaction] = op
                pending.addLast(op)
            }
            ensureWorkerStartedLocked()
        }
        wakeSignal.trySend(Unit)
    }

    private fun makeRoomForSseUpdateLocked(
        liveTransaction: HttpTransaction,
        snapshot: HttpTransaction,
        events: List<SseEvent>,
    ): Boolean {
        if (snapshot.sseStreamClosed && evictOneLowPriorityOpLocked()) {
            return true
        }
        if (events.isNotEmpty()) {
            liveTransaction.sseEventsTruncated = true
        }
        val reason = if (snapshot.sseStreamClosed) "queue is full of non-evictable ops" else "write queue is full"
        Logger.warn("Dropping SSE update because $reason ($maxPendingOps)")
        return false
    }

    private fun evictOneLowPriorityOpLocked(): Boolean {
        pendingMaintenance?.let { maintenance ->
            pending.remove(maintenance)
            pendingMaintenance = null
            return true
        }
        var eventBearingLive: WriteOp.SseUpdate? = null
        for (op in pending) {
            if (op !is WriteOp.SseUpdate || op.snapshot.sseStreamClosed) continue
            if (op.events.isEmpty()) {
                removeSseOpLocked(op)
                return true
            }
            if (eventBearingLive == null) {
                eventBearingLive = op
            }
        }
        eventBearingLive?.let { op ->
            removeSseOpLocked(op)
            op.liveTransaction.sseEventsTruncated = true
            return true
        }
        return false
    }

    private fun removeSseOpLocked(op: WriteOp.SseUpdate) {
        pending.remove(op)
        pendingSseByTx.remove(op.liveTransaction)
    }

    fun enqueueMaintenance(action: suspend () -> Unit) {
        synchronized(lock) {
            val existing = pendingMaintenance
            if (existing != null) {
                existing.action = action
            } else {
                if (pending.size >= maxPendingOps) {
                    Logger.warn("Dropping maintenance task because write queue is full ($maxPendingOps)")
                    return
                }
                val op = WriteOp.Maintenance(action)
                pendingMaintenance = op
                pending.addLast(op)
            }
            ensureWorkerStartedLocked()
        }
        wakeSignal.trySend(Unit)
    }

    private fun enqueueOp(op: WriteOp) {
        synchronized(lock) {
            if (pending.size >= maxPendingOps) {
                Logger.warn("Dropping database write operation because queue is full ($maxPendingOps)")
                return
            }
            pending.addLast(op)
            ensureWorkerStartedLocked()
        }
        wakeSignal.trySend(Unit)
    }

    private fun ensureWorkerStartedLocked() {
        if (workerStarted) return
        workerStarted = true
        scope.launch(ioDispatcher) {
            while (true) {
                val op = pollNextOpLocked()
                if (op == null) {
                    wakeSignal.receive()
                    continue
                }
                executeOpSafely(op)
            }
        }
    }

    private fun pollNextOpLocked(): WriteOp? =
        synchronized(lock) {
            val op = pending.removeFirstOrNull() ?: return@synchronized null
            when (op) {
                is WriteOp.SseUpdate -> pendingSseByTx.remove(op.liveTransaction)
                is WriteOp.Maintenance -> pendingMaintenance = null
                is WriteOp.Insert, is WriteOp.Update -> Unit
            }
            op
        }

    private suspend fun executeOpSafely(op: WriteOp) {
        try {
            when (op) {
                is WriteOp.Insert -> {
                    repositoryProvider().insertTransaction(op.transaction)
                    op.onInserted(op.transaction)
                }
                is WriteOp.Update -> {
                    val updated = repositoryProvider().updateTransaction(op.transaction)
                    op.onUpdated(updated)
                }
                is WriteOp.SseUpdate -> {
                    val transactionId = op.liveTransaction.id
                    if (transactionId <= 0L) {
                        op.onUpdated(op.snapshot, 0, op.showNotification)
                        return
                    }
                    op.snapshot.id = transactionId
                    if (op.liveTransaction.sseEventsTruncated) {
                        op.snapshot.sseEventsTruncated = true
                    }
                    val updatedRows =
                        repositoryProvider().updateTransactionAndInsertSseEvents(
                            transaction = op.snapshot,
                            events = op.events,
                        )
                    op.onUpdated(op.snapshot, updatedRows, op.showNotification)
                }
                is WriteOp.Maintenance -> op.action()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: Exception,
        ) {
            // Isolate persistence failures so one broken DB write never terminates the queue consumer.
            Logger.error("Failed to execute queued database write", e)
        }
    }

    private sealed class WriteOp {
        class Insert(
            val transaction: HttpTransaction,
            val onInserted: (HttpTransaction) -> Unit,
        ) : WriteOp()

        class Update(
            val transaction: HttpTransaction,
            val onUpdated: (Int) -> Unit,
        ) : WriteOp()

        class SseUpdate(
            val liveTransaction: HttpTransaction,
            var snapshot: HttpTransaction,
            val events: MutableList<SseEvent>,
            var showNotification: Boolean,
            var onUpdated: (HttpTransaction, Int, Boolean) -> Unit,
        ) : WriteOp()

        class Maintenance(
            var action: suspend () -> Unit,
        ) : WriteOp()
    }

    companion object {
        const val DEFAULT_MAX_PENDING_OPS = 128
    }
}
