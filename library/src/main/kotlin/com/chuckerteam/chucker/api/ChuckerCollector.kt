package com.chuckerteam.chucker.api

import android.content.Context
import android.net.Uri
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.har.log.Creator
import com.chuckerteam.chucker.internal.data.repository.RepositoryProvider
import com.chuckerteam.chucker.internal.support.DEFAULT_MAX_SSE_EVENTS
import com.chuckerteam.chucker.internal.support.HarUtils
import com.chuckerteam.chucker.internal.support.JsonConverter
import com.chuckerteam.chucker.internal.support.NotificationHelper
import com.chuckerteam.chucker.internal.support.TransactionDetailsHarSharable
import com.chuckerteam.chucker.internal.support.TransactionListDetailsSharable
import com.chuckerteam.chucker.internal.support.TransactionWriteQueue
import com.chuckerteam.chucker.internal.support.writeToFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The collector responsible of collecting data from a [ChuckerInterceptor] and
 * storing it/displaying push notification. You need to instantiate one of those and
 * provide it to
 *
 * @param context An Android Context
 * @param showNotification Control whether a notification is shown while HTTP activity
 * is recorded.
 * @param retentionPeriod Set the retention period for HTTP transaction data captured
 * by this collector. The default is one week.
 */
public class ChuckerCollector
    @JvmOverloads
    constructor(
        context: Context,
        public var showNotification: Boolean = true,
        retentionPeriod: RetentionManager.Period = RetentionManager.Period.ONE_WEEK,
    ) {
        private val retentionManager: RetentionManager = RetentionManager(context, retentionPeriod)
        private val notificationHelper: NotificationHelper = NotificationHelper(context)
        private val scope = MainScope()
        private val writeQueue =
            TransactionWriteQueue(
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                repositoryProvider = { RepositoryProvider.transaction() },
            )

        init {
            RepositoryProvider.initialize(context)
            Chucker.showNotifications = showNotification
        }

        /**
         * Returns false when the queue cannot accept this request. Skip capturing its response in that case.
         * @param transaction The HTTP transaction sent
         */
        internal fun onRequestSent(transaction: HttpTransaction): Boolean {
            val accepted =
                writeQueue.enqueueInsert(transaction) { inserted ->
                    if (showNotification) {
                        scope.launch {
                            notificationHelper.show(inserted)
                        }
                    }
                }
            if (accepted) writeQueue.enqueueMaintenance { retentionManager.doMaintenance() }
            return accepted
        }

        /**
         * Call this method when you received the response of an HTTP request.
         * It must be called after [ChuckerCollector.onRequestSent].
         * @param transaction The sent HTTP transaction completed with the response
         */
        internal fun onResponseReceived(transaction: HttpTransaction) {
            writeQueue.enqueueUpdate(transaction) { snapshot, updated ->
                if (showNotification && updated > 0) {
                    scope.launch {
                        notificationHelper.show(snapshot)
                    }
                }
            }
        }

        /**
         * Persists incremental SSE events and a point-in-time [snapshot] of [liveTransaction].
         * Enqueued synchronously onto [writeQueue] so [liveTransaction].id from [onRequestSent]
         * is assigned before updates run and pending updates are coalesced per transaction.
         */
        internal fun onSseEvents(
            liveTransaction: HttpTransaction,
            snapshot: HttpTransaction,
            events: List<SseEvent>,
            showNotification: Boolean = false,
            maxSseEvents: Int = DEFAULT_MAX_SSE_EVENTS,
        ) {
            writeQueue.enqueueSseUpdate(
                liveTransaction = liveTransaction,
                snapshot = snapshot,
                events = events,
                maxSseEvents = maxSseEvents,
                showNotification = showNotification,
            ) { persistedSnapshot, updatedRows, shouldNotify ->
                if (shouldNotify && this@ChuckerCollector.showNotification && updatedRows > 0) {
                    scope.launch {
                        notificationHelper.show(persistedSnapshot)
                    }
                }
            }
        }

        internal fun scheduleSseFlush(
            delayMs: Long,
            action: () -> Unit,
        ): Job =
            scope.launch(Dispatchers.Default) {
                delay(delayMs)
                action()
            }

        /**
         * Export the Chucker transactions to a file. Please note that this function is blocking
         * and performs Disk I/O. Make sure you run it on a separate thread or coroutine.
         *
         * @param context Application context
         * @param startTimestamp The timestamp to read transactions from. Passing null means
         * transactions will not be limited by timestamp
         * @param exportFormat The export format: LOG or HAR
         * @return The content uri of a file with the transactions in or null if the export failed.
         */
        public fun writeTransactions(
            context: Context,
            startTimestamp: Long?,
            exportFormat: ExportFormat = ExportFormat.LOG,
        ): Uri? {
            val transactions =
                RepositoryProvider.transaction().getTransactionsInTimeRange(startTimestamp)
            if (transactions.isEmpty()) {
                return null
            }

            val sharableTransactions =
                when (exportFormat) {
                    ExportFormat.LOG -> {
                        TransactionListDetailsSharable(transactions, encodeUrls = false)
                    }
                    ExportFormat.HAR -> {
                        TransactionDetailsHarSharable(
                            JsonConverter.nonNullSerializerInstance
                                .toJson(
                                    HarUtils.fromHttpTransactions(
                                        transactions,
                                        Creator(
                                            context.getString(R.string.chucker_name),
                                            context.getString(R.string.chucker_version),
                                        ),
                                    ),
                                ),
                        )
                    }
                }
            return sharableTransactions.writeToFile(
                context = context,
                fileName = "api_transactions.${exportFormat.extension}",
            )
        }
    }
