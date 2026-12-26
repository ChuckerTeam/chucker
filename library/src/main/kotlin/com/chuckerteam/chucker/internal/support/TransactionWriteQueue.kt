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

/**
 * Serializes writes in enqueue order, except that pending maintenance and snapshots of the same
 * stream coalesce in place. After insertion a request follows either the HTTP update path or
 * the SSE path, so a full HTTP update cannot overwrite a coalesced snapshot of the same request.
 *
 * At most [maxPendingOps] writes wait behind the active write. This bounds the operation count,
 * not payload bytes. HTTP writes and final SSE snapshots can displace maintenance and live SSE
 * updates. If no slot can be reclaimed, drop the incoming write rather than waiting for Room.
 * A lost final write can leave an incomplete transaction in history.
 */
internal class TransactionWriteQueue(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val repositoryProvider: () -> HttpTransactionRepository,
    private val maxPendingOps: Int = DEFAULT_MAX_PENDING_OPS,
) {
    private val lock = Any()
    private val pending = ArrayDeque<WriteOp>()
    private var droppedWrites = 0L
    private var workerStarted = false

    init {
        require(maxPendingOps > 0)
    }

    fun enqueueInsert(
        transaction: HttpTransaction,
        onInserted: (HttpTransaction) -> Unit = {},
    ): Boolean = enqueue { WriteOp.Insert(transaction, onInserted) }

    fun enqueueUpdate(
        transaction: HttpTransaction,
        onUpdated: (Int) -> Unit = {},
    ) {
        enqueue {
            // A queued insert still holds this live object and will write the complete response
            // and notify once. Once polled, the insert may already have read the request fields.
            if (pending.any { it is WriteOp.Insert && it.transaction === transaction }) return
            WriteOp.Update(transaction, onUpdated)
        }
    }

    fun enqueueSseUpdate(
        liveTransaction: HttpTransaction,
        snapshot: HttpTransaction,
        events: List<SseEvent>,
        showNotification: Boolean = false,
        maxSseEvents: Int = SseParser.MAX_SSE_EVENTS,
        onUpdated: (HttpTransaction, Int, Boolean) -> Unit = { _, _, _ -> },
    ) {
        enqueue {
            val existing = pending.firstOrNull { it is WriteOp.SseUpdate && it.liveTransaction === liveTransaction }
            val op =
                existing as? WriteOp.SseUpdate
                    ?: WriteOp.SseUpdate(liveTransaction, snapshot, maxSseEvents, showNotification, onUpdated)
            op.snapshot = snapshot
            op.showNotification = op.showNotification || showNotification
            op.onUpdated = onUpdated
            for (event in events) {
                if (op.events.addLatest(event, op.maxSseEvents)) {
                    liveTransaction.sseEventsTruncated = true
                }
            }
            if (liveTransaction.sseEventsTruncated) snapshot.sseEventsTruncated = true
            if (existing != null) return
            op
        }
    }

    fun enqueueMaintenance(action: suspend () -> Unit) {
        enqueue {
            if (pending.any { it is WriteOp.Maintenance }) return
            WriteOp.Maintenance(action)
        }
    }

    // Coalesce and admit under the same lock so a worker cannot poll an entry mid-merge.
    private inline fun enqueue(create: () -> WriteOp): Boolean {
        val accepted: Boolean
        val losses: Long
        synchronized(lock) {
            val op = create()
            val dropped = if (pending.size < maxPendingOps) null else evictFor(op)
            accepted = dropped !== op
            if (accepted) {
                pending.addLast(op)
                ensureWorkerStartedLocked()
            }
            if (dropped == null || dropped is WriteOp.Maintenance) return accepted
            if (dropped is WriteOp.SseUpdate && dropped.events.isNotEmpty()) {
                dropped.liveTransaction.sseEventsTruncated = true
            }
            losses = ++droppedWrites
        }
        if (losses == 1L || losses % LOG_INTERVAL == 0L) {
            Logger.warn("Chucker write queue full ($maxPendingOps). Capture writes dropped: $losses")
        }
        return accepted
    }

    // Return the displaced write, or the incoming write when all slots are protected.
    private fun evictFor(incoming: WriteOp): WriteOp {
        val lowest = pending.minByOrNull { it.priority } ?: return incoming
        if (lowest.priority >= incoming.priority) return incoming
        pending.remove(lowest)
        return lowest
    }

    private enum class Priority { MAINTENANCE, LIVE_COUNT, LIVE_EVENTS, TRANSACTION }

    private val WriteOp.priority: Priority
        get() =
            when (this) {
                is WriteOp.Maintenance -> Priority.MAINTENANCE
                is WriteOp.Insert, is WriteOp.Update -> Priority.TRANSACTION
                is WriteOp.SseUpdate ->
                    when {
                        snapshot.sseStreamClosed -> Priority.TRANSACTION
                        events.isEmpty() -> Priority.LIVE_COUNT
                        else -> Priority.LIVE_EVENTS
                    }
            }

    private fun ensureWorkerStartedLocked() {
        if (workerStarted || !scope.isActive) return
        workerStarted = true
        scope.launch(ioDispatcher) {
            try {
                while (isActive) {
                    val op = synchronized(lock) { pending.removeFirstOrNull() } ?: break
                    executeOpSafely(op)
                }
            } finally {
                val losses =
                    synchronized(lock) {
                        workerStarted = false
                        // An enqueue may have raced with the empty poll.
                        if (pending.isNotEmpty()) ensureWorkerStartedLocked()
                        droppedWrites.also { droppedWrites = 0L }
                    }
                if (losses > 1L) Logger.warn("Dropped $losses capture writes during queue overload.")
            }
        }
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
            val action: suspend () -> Unit,
        ) : WriteOp()
    }

    private companion object {
        const val DEFAULT_MAX_PENDING_OPS = 128
        const val LOG_INTERVAL = 100L
    }
}
