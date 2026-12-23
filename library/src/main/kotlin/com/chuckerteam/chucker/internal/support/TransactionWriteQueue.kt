package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.HttpTransactionRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.IdentityHashMap

/**
 * Serializes writes in enqueue order, except that pending maintenance and snapshots of the same
 * stream coalesce in place. After insertion a request follows either the HTTP update path or
 * the SSE path, so a full HTTP update cannot overwrite a coalesced snapshot of the same request.
 *
 * A slow database can accumulate distinct requests. Never drop inserts, responses or stream
 * closes to make room. Each stream retains at most one pending batch of its latest events.
 */
internal class TransactionWriteQueue(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val repositoryProvider: () -> HttpTransactionRepository,
) {
    private val lock = Any()
    private val pending = ArrayDeque<WriteOp>()
    private val pendingSseByTx = IdentityHashMap<HttpTransaction, WriteOp.SseUpdate>()
    private var pendingMaintenance: WriteOp.Maintenance? = null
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
        maxSseEvents: Int = SseParser.MAX_SSE_EVENTS,
        onUpdated: (HttpTransaction, Int, Boolean) -> Unit = { _, _, _ -> },
    ) {
        synchronized(lock) {
            val op =
                pendingSseByTx.getOrPut(liveTransaction) {
                    WriteOp
                        .SseUpdate(liveTransaction, snapshot, maxSseEvents, showNotification, onUpdated)
                        .also { pending.addLast(it) }
                }
            op.snapshot = snapshot
            op.showNotification = op.showNotification || showNotification
            op.onUpdated = onUpdated
            for (event in events) {
                if (op.events.addLatest(event, op.maxSseEvents)) {
                    liveTransaction.sseEventsTruncated = true
                }
            }
            if (liveTransaction.sseEventsTruncated) snapshot.sseEventsTruncated = true
            ensureWorkerStartedLocked()
        }
    }

    fun enqueueMaintenance(action: suspend () -> Unit) {
        synchronized(lock) {
            val existing = pendingMaintenance
            if (existing != null) {
                existing.action = action
            } else {
                val op = WriteOp.Maintenance(action)
                pendingMaintenance = op
                pending.addLast(op)
            }
            ensureWorkerStartedLocked()
        }
    }

    private fun enqueueOp(op: WriteOp) {
        synchronized(lock) {
            pending.addLast(op)
            ensureWorkerStartedLocked()
        }
    }

    private fun ensureWorkerStartedLocked() {
        if (workerStarted || !scope.isActive) return
        workerStarted = true
        scope.launch(ioDispatcher) {
            try {
                while (isActive) {
                    val op = pollNextOpLocked() ?: break
                    executeOpSafely(op)
                }
            } finally {
                synchronized(lock) {
                    workerStarted = false
                    // An enqueue may have raced with the empty poll.
                    if (pending.isNotEmpty()) ensureWorkerStartedLocked()
                }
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
                    val updatedRows =
                        repositoryProvider().updateTransactionAndInsertSseEvents(
                            transaction = op.snapshot,
                            events = op.events,
                            maxSseEvents = op.maxSseEvents,
                        )
                    op.onUpdated(op.snapshot, updatedRows, op.showNotification)
                }
                is WriteOp.Maintenance -> op.action()
            }
        } catch (
            @Suppress("TooGenericExceptionCaught")
            failure: Throwable,
        ) {
            currentCoroutineContext().ensureActive()
            failure.rethrowIfFatal()
            Logger.error("Failed to execute queued database write", failure)
        }
    }

    private fun Throwable.rethrowIfFatal() {
        if (this is VirtualMachineError || this is ThreadDeath || this is LinkageError) throw this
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
            val maxSseEvents: Int,
            var showNotification: Boolean,
            var onUpdated: (HttpTransaction, Int, Boolean) -> Unit,
        ) : WriteOp() {
            val events = ArrayDeque<SseEvent>()
        }

        class Maintenance(
            var action: suspend () -> Unit,
        ) : WriteOp()
    }
}
