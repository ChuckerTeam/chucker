package com.chuckerteam.chucker.api

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.internal.data.entity.toMapRemoteRuleUrl
import com.chuckerteam.chucker.internal.data.repository.MapRemoteTargetResolver
import com.chuckerteam.chucker.internal.data.repository.RepositoryProvider
import com.chuckerteam.chucker.internal.support.CacheDirectoryProvider
import com.chuckerteam.chucker.internal.support.DEFAULT_MAX_SSE_EVENTS
import com.chuckerteam.chucker.internal.support.Logger
import com.chuckerteam.chucker.internal.support.PlainTextDecoder
import com.chuckerteam.chucker.internal.support.RequestProcessor
import com.chuckerteam.chucker.internal.support.ResponseProcessor
import com.chuckerteam.chucker.internal.support.addNonBlankPathSegments
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * An OkHttp Interceptor which persists and displays HTTP activity
 * in your application for later inspection.
 */
public class ChuckerInterceptor private constructor(
    builder: Builder,
) : Interceptor {
    /**
     * An OkHttp Interceptor which persists and displays HTTP activity
     * in your application for later inspection.
     *
     * This constructor  is a shorthand for `ChuckerInterceptor.Builder(context).build()`.
     *
     * @param context An Android [Context]
     * @see ChuckerInterceptor.Builder
     */
    public constructor(context: Context) : this(Builder(context))

    private val headersToRedact = builder.headersToRedact.toMutableSet()

    private val decoders = builder.decoders + BUILT_IN_DECODERS

    private val collector = builder.collector ?: ChuckerCollector(builder.context)

    private val requestProcessor =
        RequestProcessor(
            builder.context,
            collector,
            builder.maxContentLength,
            headersToRedact,
            decoders,
        )

    private val responseProcessor =
        ResponseProcessor(
            collector,
            builder.cacheDirectoryProvider ?: CacheDirectoryProvider { builder.context.filesDir },
            builder.maxContentLength,
            headersToRedact,
            builder.alwaysReadResponseBody,
            decoders,
            builder.maxSseEvents,
        )

    private val skipPaths = builder.skipPaths.toSet()
    private val skipPathsRegex = builder.skipPathsRegex.toSet()
    private val skipDomains = builder.skipDomains.toSet()
    private val skipDomainRegex = builder.skipDomainRegex.toSet()

    private val mapRemoteTargetResolver =
        builder.mapRemoteTargetResolver
            ?: MapRemoteTargetResolver { url, method ->
                RepositoryProvider.mapRemoteRuleOrNull()?.findTarget(url, method)
            }

    init {
        if (builder.createShortcut) {
            Chucker.createShortcut(builder.context)
        }
    }

    /** Adds [headerName] into [headersToRedact] */
    public fun redactHeader(vararg headerName: String) {
        headersToRedact.addAll(headerName)
    }

    @Throws(IOException::class)
    override fun intercept(chain: Interceptor.Chain): Response {
        val transaction = HttpTransaction()
        val request = chain.request()
        val path = request.url.encodedPath
        val host = request.url.host
        val shouldSkipPath = skipPaths.contains(path) || skipPathsRegex.any { it.matches(path) }
        // Skip evaluation of domain if the path is already skipped
        val shouldSkipDomain =
            shouldSkipPath || skipDomains.contains(host) || skipDomainRegex.any { it.matches(host) }
        if (shouldSkipPath || shouldSkipDomain) {
            return chain.proceed(request)
        }
        val mapRemoteTarget = resolveMapRemoteTarget(chain, transaction)
        val sentRequest = if (mapRemoteTarget != null) request.mappedTo(mapRemoteTarget) else request
        transaction.isNetworkInterceptor = chain.connection() != null
        if (!requestProcessor.process(request, transaction)) {
            return chain.proceed(sentRequest)
        }
        val response =
            try {
                chain.proceed(sentRequest)
            } catch (e: IOException) {
                transaction.error = e.toString()
                collector.onResponseReceived(transaction)
                throw e
            }
        transaction.hostIp =
            chain
                .connection()
                ?.route()
                ?.socketAddress
                ?.address
                ?.hostAddress
        return responseProcessor.process(response, transaction)
    }

    private fun resolveMapRemoteTarget(
        chain: Interceptor.Chain,
        transaction: HttpTransaction,
    ): HttpUrl? {
        val request = chain.request()
        val target = mapRemoteTargetResolver.findTarget(request.url, request.method) ?: return null
        // A network interceptor already holds a connection, and OkHttp fails the call if the host changes.
        if (chain.connection() != null) {
            Logger.warn(
                "Ignoring Map Remote rule for ${request.url.toMapRemoteRuleUrl()}: " +
                    "it needs an application interceptor",
            )
            transaction.isMapRemoteIgnored = true
            return null
        }
        transaction.mappedUrl = target.toString()
        return target
    }

    /** A `Host` header set by the app names the original server, so OkHttp has to set the one of the target. */
    private fun Request.mappedTo(target: HttpUrl): Request =
        newBuilder()
            .url(target)
            .removeHeader("Host")
            .build()

    /**
     * Assembles a new [ChuckerInterceptor].
     *
     * @param context An Android [Context].
     */
    @Suppress("TooManyFunctions")
    public class Builder(
        internal var context: Context,
    ) {
        internal var collector: ChuckerCollector? = null
        internal var maxContentLength = MAX_CONTENT_LENGTH
        internal var maxSseEvents = DEFAULT_MAX_SSE_EVENTS
        internal var cacheDirectoryProvider: CacheDirectoryProvider? = null
        internal var alwaysReadResponseBody = false
        internal var headersToRedact = emptySet<String>()
        internal var decoders = emptyList<BodyDecoder>()
        internal var createShortcut = true
        internal val skipPaths = mutableSetOf<String>()
        internal val skipPathsRegex = mutableSetOf<Regex>()
        internal val skipDomains = mutableSetOf<String>()
        internal val skipDomainRegex = mutableSetOf<Regex>()
        internal var mapRemoteTargetResolver: MapRemoteTargetResolver? = null

        /**
         * Sets the [ChuckerCollector] to customize data retention.
         */
        public fun collector(collector: ChuckerCollector): Builder =
            apply {
                this.collector = collector
            }

        /**
         * Sets the maximum length for requests and responses content before their truncation.
         *
         * Warning: setting this value too high may cause unexpected results.
         */
        public fun maxContentLength(length: Long): Builder =
            apply {
                this.maxContentLength = length
            }

        /**
         * Keeps the latest [count] events per SSE stream (default 500). The total count continues
         * to include older events. Larger windows can increase memory and disk usage.
         *
         * @throws IllegalArgumentException if [count] is not positive.
         */
        public fun maxSseEvents(count: Int): Builder =
            apply {
                require(count > 0) { "maxSseEvents must be positive" }
                maxSseEvents = count
            }

        /**
         * Sets headers that will be redacted if their names match.
         * They will be replaced with the `**` symbols in the Chucker UI.
         */
        public fun redactHeaders(headerNames: Iterable<String>): Builder =
            apply {
                this.headersToRedact = headerNames.toSet()
            }

        /**
         * Sets headers that will be redacted if their names match.
         * They will be replaced with the `**` symbols in the Chucker UI.
         */
        public fun redactHeaders(vararg headerNames: String): Builder =
            apply {
                this.headersToRedact = headerNames.toSet()
            }

        /**
         * If set to `true` [ChuckerInterceptor] will read full content of response
         * bodies even in case of parsing errors or closing the response body without reading it.
         *
         * Warning: enabling this feature may potentially cause different behaviour from the
         * production application.
         */
        public fun alwaysReadResponseBody(enable: Boolean): Builder =
            apply {
                this.alwaysReadResponseBody = enable
            }

        /**
         * Adds a [decoder] into Chucker's processing pipeline. Decoders are applied in an order they were added in.
         * Request and response bodies are set to the first non–null value returned by any of the decoders.
         */
        public fun addBodyDecoder(decoder: BodyDecoder): Builder =
            apply {
                this.decoders += decoder
            }

        /**
         * If set to `true`, [ChuckerInterceptor] will create a shortcut for your app
         * to access list of transaction in Chucker.
         */
        public fun createShortcut(enable: Boolean): Builder =
            apply {
                this.createShortcut = enable
            }

        /**
         * Sets provider of a directory where Chucker will save temporary responses
         * before processing them.
         */
        @VisibleForTesting
        internal fun cacheDirectorProvider(provider: CacheDirectoryProvider): Builder =
            apply {
                this.cacheDirectoryProvider = provider
            }

        /**
         * Sets where calls are mapped to, instead of the rules saved from the Chucker UI.
         */
        @VisibleForTesting
        internal fun mapRemoteTargetResolver(resolver: MapRemoteTargetResolver): Builder =
            apply {
                this.mapRemoteTargetResolver = resolver
            }

        /**
         * Sets a list of [String] to skip paths. When any of the [String] matches
         * a request path, the request will be skipped.
         *
         * **Note:** An empty path will be treated as the '/'.
         * '//' will also be treated as the '/' path.
         */
        public fun skipPaths(vararg paths: String): Builder =
            apply {
                paths.forEach { candidatePath ->
                    val httpUrl =
                        HttpUrl
                            .Builder()
                            .scheme("https")
                            .host("example.com")
                            .addNonBlankPathSegments(candidatePath)
                            .build()
                    this@Builder.skipPaths.add(httpUrl.encodedPath)
                }
            }

        /**
         * Sets a list of [Regex] to skip paths. When any of the [Regex] matches a
         * request path, the request will be skipped. Include [RegexOption] where
         * necessary.
         *
         * ```
         * ".*(jpg|jpeg|png|gif|webp|svg|bmp|ico)$".toRegex(), // Ignore all image requests
         *  ".*iGnOrE.*"toRegex(RegexOption.IGNORE_CASE), // Case insensitive
         *  ".*path/to/skip.*".toRegex(),
         *  ".*path/ends/with/dev$".toRegex(),
         * ```
         */
        public fun skipPaths(paths: Regex): Builder =
            apply {
                this.skipPathsRegex.add(paths)
            }

        /**
         * Sets a list of [String] to skip domains. Domain names are evaluated in
         * lowercase format. When any of the [String] matches a request domain, the
         * request will be skipped.
         *
         * ```
         * example.com, subdomain.example.com, exam-ple.com, eXaMpLe.CoM, example.co.uk
         * ```
         */
        public fun skipDomains(vararg domains: String): Builder =
            apply {
                this@Builder.skipDomains.addAll(domains.map { it.lowercase() })
            }

        /**
         * Sets a list of [Regex] to skip domains. Domain names are evaluated in
         * lowercase format. When any of the [Regex] matches a request domain,
         * the request will be skipped. Include [RegexOption] where necessary.
         *
         * ```
         *  ".*iGnOrE.*"toRegex(RegexOption.IGNORE_CASE),
         *  "ignoresubdomain.*".toRegex(),
         *  "domainname.*".toRegex(),
         *  ".*.dev$".toRegex(),
         * ```
         */
        public fun skipDomains(domains: Regex): Builder =
            apply {
                this.skipDomainRegex.add(domains)
            }

        /**
         * Creates a new [ChuckerInterceptor] instance with values defined in this
         * builder.
         */
        public fun build(): ChuckerInterceptor = ChuckerInterceptor(this)
    }

    private companion object {
        private const val MAX_CONTENT_LENGTH = 250_000L

        private val BUILT_IN_DECODERS = listOf(PlainTextDecoder)
    }
}
