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
import java.lang.ref.WeakReference

/**
 * Serializes writes in enqueue order. A response can fold into its pending insert. Maintenance
 * and snapshots of the same stream also coalesce in place. A request takes either the HTTP
 * update path or the SSE path, so a full HTTP update cannot overwrite a coalesced snapshot.
 *
 * [maxPendingOps] limits waiting writes. [maxPayloadBytes] covers both waiting and active
 * writes, including estimated object overhead. A larger snapshot must pass admission again.
 * Lower-priority work can be evicted for a snapshot. Only the newest events that fit are kept.
 * If the snapshot itself cannot fit, drop the incoming write without waiting for Room. Losing
 * a final write can leave an incomplete transaction in history.
 */
internal class TransactionWriteQueue(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val repositoryProvider: () -> HttpTransactionRepository,
    private val maxPendingOps: Int = DEFAULT_MAX_PENDING_OPS,
    private val maxPayloadBytes: Long = DEFAULT_MAX_PAYLOAD_BYTES,
) {
    private val lock = Any()
    private val pending = ArrayDeque<WriteOp>()
    private var droppedWrites = 0L
    private var workerStarted = false
    private var active: WriteOp? = null

    init {
        require(maxPendingOps > 0 && maxPayloadBytes > 0)
    }

    fun enqueueInsert(
        transaction: HttpTransaction,
        onInserted: (HttpTransaction) -> Unit = {},
    ): Boolean =
        enqueue {
            admit(WriteOp.Insert(Target(transaction), transaction.copyForUpdate(), onInserted))
        }

    fun enqueueUpdate(
        transaction: HttpTransaction,
        onUpdated: (HttpTransaction, Int) -> Unit = { _, _ -> },
    ) {
        enqueue {
            val insert = pendingInsert(transaction)
            val snapshot = transaction.copyForUpdate()
            if (insert != null) {
                admit(WriteOp.Insert(insert.target, snapshot, insert.onInserted), insert)
            } else {
                admit(WriteOp.Update(targetFor(transaction), snapshot, onUpdated))
            }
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
            val existing =
                pending.firstOrNull { it is WriteOp.SseUpdate && it.target.live.get() === liveTransaction }
                    as? WriteOp.SseUpdate
            val op =
                WriteOp.SseUpdate(
                    existing?.target ?: targetFor(liveTransaction),
                    snapshot,
                    maxSseEvents,
                    showNotification || existing?.showNotification == true,
                    onUpdated,
                    existing?.batch ?: SseEventWindow(),
                )
            if (liveTransaction.sseEventsTruncated || existing?.snapshot?.sseEventsTruncated == true) {
                snapshot.sseEventsTruncated = true
            }
            admit(op, existing, events)
        }
    }

    fun enqueueMaintenance(action: suspend () -> Unit) {
        enqueue {
            if (pending.any { it is WriteOp.Maintenance }) return
            admit(WriteOp.Maintenance(action))
        }
    }

    private fun pendingInsert(transaction: HttpTransaction): WriteOp.Insert? =
        pending.firstOrNull { it is WriteOp.Insert && it.target.live.get() === transaction } as? WriteOp.Insert

    private fun targetFor(transaction: HttpTransaction): Target {
        val inserting = active as? WriteOp.Insert
        if (inserting?.target?.live?.get() === transaction) return inserting.target
        return pendingInsert(transaction)?.target ?: Target(transaction)
    }

    private inline fun enqueue(block: () -> Boolean): Boolean {
        val accepted: Boolean
        val losses: Long
        synchronized(lock) {
            val before = droppedWrites
            accepted = block()
            if (droppedWrites == before) return accepted
            losses = droppedWrites
            if (before != 0L && before / LOG_INTERVAL == losses / LOG_INTERVAL) return accepted
        }
        Logger.warn("Chucker queue limit reached ($maxPendingOps writes, $maxPayloadBytes bytes). Losses: $losses")
        return accepted
    }

    // Under lock. Check the protected minimum before evicting anything. A rejected merge leaves
    // the old snapshot and its batch intact. Never charge a replacement twice.
    private fun admit(
        op: WriteOp,
        previous: WriteOp? = null,
        events: List<SseEvent> = emptyList(),
    ): Boolean {
        val priority =
            if (op.priority == Priority.LIVE_COUNT && events.isNotEmpty()) Priority.LIVE_EVENTS else op.priority
        val free = makeRoom(op.baseBytes, priority, previous)
        if (free == null) {
            if (op !is WriteOp.Maintenance) droppedWrites++
            if (op is WriteOp.SseUpdate && events.isNotEmpty()) op.markTruncated()
            return false
        }
        if (op is WriteOp.SseUpdate) {
            // Only mutate the shared batch once the replacement snapshot has been admitted.
            // Match Room's cutoff even when skipped events leave gaps in the pending batch.
            val firstSequence = op.snapshot.sseEventCount - op.maxSseEvents
            val lost = op.batch.append(events, firstSequence, free - op.baseBytes)
            if (op.batch.truncated) op.markTruncated()
            if (lost) droppedWrites++
        }
        if (previous == null) pending.addLast(op) else pending[pending.indexOf(previous)] = op
        ensureWorkerStartedLocked()
        return true
    }

    private fun makeRoom(
        required: Long,
        priority: Priority,
        previous: WriteOp?,
    ): Long? {
        var free = maxPayloadBytes - (active?.bytes ?: 0L) - pending.sumOf { it.bytes } + (previous?.bytes ?: 0L)
        if (free >= required && (previous != null || pending.size < maxPendingOps)) return free

        val candidates = pending.filter { it !== previous && it.priority < priority }.sortedBy { it.priority }
        if (candidates.isEmpty() || free + candidates.sumOf { it.bytes } < required) return null
        for (victim in candidates) {
            pending.remove(victim)
            free += victim.bytes
            if (victim is WriteOp.SseUpdate) {
                if (victim.batch.events.isNotEmpty()) victim.markTruncated()
                droppedWrites++
            }
            if (free >= required) break
        }
        return free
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
                        batch.events.isEmpty() -> Priority.LIVE_COUNT
                        else -> Priority.LIVE_EVENTS
                    }
            }

    private fun ensureWorkerStartedLocked() {
        if (workerStarted || !scope.isActive) return
        workerStarted = true
        scope.launch(ioDispatcher) {
            try {
                while (isActive) {
                    val op = synchronized(lock) { pending.removeFirstOrNull().also { active = it } } ?: break
                    executeOpSafely(op)
                }
            } finally {
                val losses =
                    synchronized(lock) {
                        active = null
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
                    synchronized(lock) {
                        op.target.id = op.transaction.id
                        op.target.live
                            .get()
                            ?.id = op.transaction.id
                    }
                    op.onInserted(op.transaction)
                }
                is WriteOp.Update -> {
                    op.transaction.id = op.target.id
                    val updated = repositoryProvider().updateTransaction(op.transaction)
                    op.onUpdated(op.transaction, updated)
                }
                is WriteOp.SseUpdate -> {
                    val transactionId = op.target.id
                    if (transactionId <= 0L) {
                        op.onUpdated(op.snapshot, 0, op.showNotification)
                        return
                    }
                    op.snapshot.id = transactionId
                    val updatedRows =
                        repositoryProvider().updateTransactionAndInsertSseEvents(
                            transaction = op.snapshot,
                            events = op.batch.events,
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

    // Share only the assigned id with subsequent writes. A strong reference to the live request
    // would let a response growing outside the queue bypass the budget, even after rejection.
    private class Target(
        transaction: HttpTransaction,
    ) {
        val live = WeakReference(transaction)
        var id = transaction.id
    }

    private sealed class WriteOp(
        val baseBytes: Long,
    ) {
        open val bytes: Long get() = baseBytes

        class Insert(
            val target: Target,
            val transaction: HttpTransaction,
            val onInserted: (HttpTransaction) -> Unit,
        ) : WriteOp(transaction.estimatedWriteBytes())

        class Update(
            val target: Target,
            val transaction: HttpTransaction,
            val onUpdated: (HttpTransaction, Int) -> Unit,
        ) : WriteOp(transaction.estimatedWriteBytes())

        class SseUpdate(
            val target: Target,
            val snapshot: HttpTransaction,
            val maxSseEvents: Int,
            val showNotification: Boolean,
            val onUpdated: (HttpTransaction, Int, Boolean) -> Unit,
            val batch: SseEventWindow,
        ) : WriteOp(snapshot.estimatedWriteBytes()) {
            override val bytes: Long get() = baseBytes + batch.bytes

            fun markTruncated() {
                target.live.get()?.sseEventsTruncated = true
                snapshot.sseEventsTruncated = true
            }
        }

        class Maintenance(
            val action: suspend () -> Unit,
        ) : WriteOp(MAINTENANCE_BYTES)
    }

    private companion object {
        const val DEFAULT_MAX_PENDING_OPS = 128
        const val DEFAULT_MAX_PAYLOAD_BYTES = 8L * 1024 * 1024
        const val MAINTENANCE_BYTES = 256L
        const val LOG_INTERVAL = 100L
    }
}
