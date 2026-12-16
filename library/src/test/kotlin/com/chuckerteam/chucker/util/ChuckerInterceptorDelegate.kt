package com.chuckerteam.chucker.util

import android.content.Context
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.api.ChuckerInterceptor
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.SseEvent
import com.chuckerteam.chucker.internal.data.repository.MapRemoteTargetResolver
import com.chuckerteam.chucker.internal.support.CacheDirectoryProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

internal class ChuckerInterceptorDelegate(
    maxContentLength: Long = 250000L,
    maxSseEvents: Int? = null,
    headersToRedact: Set<String> = emptySet(),
    alwaysReadResponseBody: Boolean = false,
    cacheDirectoryProvider: CacheDirectoryProvider,
    decoders: List<BodyDecoder> = emptyList(),
    skipPaths: List<String> = emptyList(),
    skipPathsRegex: List<Regex> = emptyList(),
    skipDomains: List<String> = emptyList(),
    skipDomainsRegex: List<Regex> = emptyList(),
    mapRemoteTargetResolver: MapRemoteTargetResolver = MapRemoteTargetResolver { _, _ -> null },
    acceptsRequests: Boolean = true,
) : Interceptor {
    private val idGenerator = AtomicLong()
    private val transactions = CopyOnWriteArrayList<HttpTransaction>()
    private val latestById = ConcurrentHashMap<Long, HttpTransaction>()
    private val sseUpdates = CopyOnWriteArrayList<HttpTransaction>()
    private val sseEventsById = ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEvent>>()

    private val mockContext =
        mockk<Context> {
            every { getString(R.string.chucker_body_content_truncated) } returns "\n\n--- Content truncated ---"
        }
    private val mockCollector =
        mockk<ChuckerCollector> {
            every { onRequestSent(any()) } answers {
                val transaction = args[0] as HttpTransaction
                transaction.id = idGenerator.incrementAndGet()
                acceptsRequests
            }
            every { onResponseReceived(any()) } answers {
                val transaction = (args[0] as HttpTransaction)
                if (transaction.id == 0L) {
                    transaction.id = idGenerator.incrementAndGet()
                }
                latestById[transaction.id] = transaction
                transactions.add(transaction)
            }
            every { onSseEvents(any(), any(), any(), any(), any()) } answers {
                val live = args[0] as HttpTransaction
                val snapshot = args[1] as HttpTransaction

                @Suppress("UNCHECKED_CAST")
                val events = args[2] as List<SseEvent>
                if (live.id == 0L) {
                    live.id = idGenerator.incrementAndGet()
                }
                snapshot.id = live.id
                if (transactions.none { it.id == live.id }) {
                    transactions.add(snapshot)
                }
                latestById[live.id] = snapshot
                sseUpdates.add(snapshot)
                if (events.isNotEmpty()) {
                    val attached = events.map { it.copy(transactionId = live.id) }
                    val window = sseEventsById.getOrPut(live.id) { CopyOnWriteArrayList() }
                    window.addAll(attached)
                    val excess = window.size - (args[4] as Int)
                    if (excess > 0) window.subList(0, excess).clear()
                }
            }
            every { scheduleSseFlush(any(), any()) } answers { Job() }
        }

    private val chucker =
        ChuckerInterceptor
            .Builder(context = mockContext)
            .collector(mockCollector)
            .maxContentLength(maxContentLength)
            .also { builder -> maxSseEvents?.let(builder::maxSseEvents) }
            .redactHeaders(headersToRedact)
            .alwaysReadResponseBody(alwaysReadResponseBody)
            .cacheDirectorProvider(cacheDirectoryProvider)
            .mapRemoteTargetResolver(mapRemoteTargetResolver)
            .skipPaths(paths = skipPaths.toTypedArray())
            .skipDomains(domains = skipDomains.toTypedArray())
            .apply { skipPathsRegex.forEach(::skipPaths) }
            .apply { skipDomainsRegex.forEach(::skipDomains) }
            .apply { decoders.forEach(::addBodyDecoder) }
            .build()

    internal fun expectTransaction(): HttpTransaction {
        if (transactions.isEmpty()) {
            throw AssertionError("Expected transaction but was empty")
        }
        return transactions.removeAt(0)
    }

    internal fun expectNoTransactions() {
        if (transactions.isNotEmpty()) {
            throw AssertionError("Expected no transactions but found ${transactions.size}")
        }
    }

    internal fun latestTransaction(id: Long): HttpTransaction = checkNotNull(latestById[id]) { "Missing tx $id" }

    internal fun sseEventsFor(id: Long): List<SseEvent> = sseEventsById[id]?.toList().orEmpty()

    internal fun sseUpdates(): List<HttpTransaction> = sseUpdates.toList()

    override fun intercept(chain: Interceptor.Chain): Response = chucker.intercept(chain)
}
