package com.chuckerteam.chucker.internal.support

import android.content.Context
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import com.chuckerteam.chucker.util.NoLoggerRule
import io.mockk.every
import io.mockk.mockk
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@ExtendWith(NoLoggerRule::class)
internal class RequestProcessorTest {
    private val context: Context = mockk()
    private val chuckerCollector: ChuckerCollector = mockk(relaxed = true)
    private val maxContentLength: Long = 0
    private val headersToRedact: Set<String> = emptySet()
    private val bodyDecoders: List<BodyDecoder> = emptyList()

    private val requestProcessor: RequestProcessor =
        RequestProcessor(
            context = context,
            collector = chuckerCollector,
            maxContentLength = maxContentLength,
            headersToRedact = headersToRedact,
            bodyDecoders = bodyDecoders,
        )

    @Test
    fun `GIVEN graphql headers WHEN process request THEN transaction has graphQlOperationName`() {
        val operationName = "SearchCharacters"
        val transaction = HttpTransaction()
        val headersGraphQl = Headers.Builder().add("X-APOLLO-OPERATION-NAME", operationName).build()
        val request: Request =
            mockk(relaxed = true) {
                every { headers } returns headersGraphQl
            }

        requestProcessor.process(request, transaction)

        assertEquals(operationName, transaction.graphQlOperationName)
        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN an Url containing graphql path WHEN process request THEN transaction isGraphQLRequest`() {
        val transaction = HttpTransaction()
        val request: Request =
            mockk(relaxed = true) {
                every { url } returns "http://some/api/graphql".toHttpUrl()
            }
        requestProcessor.process(request, transaction)

        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN a url with no graphql path WHEN process request THEN transaction !isGraphQLRequest`() {
        val transaction = HttpTransaction()
        val request: Request =
            mockk(relaxed = true) {
                every { url } returns "http://some/random/api".toHttpUrl()
            }
        requestProcessor.process(request, transaction)

        assertFalse(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN a url with graphql host WHEN process request THEN transaction isGraphQLRequest`() {
        val transaction = HttpTransaction()
        val request: Request =
            mockk(relaxed = true) {
                every { url } returns "http://some.graphql.api".toHttpUrl()
            }
        requestProcessor.process(request, transaction)

        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN a graphql body WHEN process request THEN graphQlOperationName is read from the body`() {
        val transaction = HttpTransaction()
        // The order Apollo Kotlin 5 writes the fields in
        val body =
            """{"query":"query SearchCharacters { characters { results { name } } }",""" +
                """"operationName":"SearchCharacters","variables":{}}"""

        processorReadingBodies().process(graphQlPost(body), transaction)

        assertEquals("SearchCharacters", transaction.graphQlOperationName)
        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN a graphql GET request WHEN process request THEN graphQlOperationName is read from the url`() {
        val transaction = HttpTransaction()
        val request =
            Request
                .Builder()
                .url(
                    "http://some/api/graphql"
                        .toHttpUrl()
                        .newBuilder()
                        .addQueryParameter("query", "query SearchCharacters { characters { results { name } } }")
                        .addQueryParameter("operationName", "SearchCharacters")
                        .build(),
                ).build()

        processorReadingBodies().process(request, transaction)

        assertEquals("SearchCharacters", transaction.graphQlOperationName)
        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN graphql headers and a graphql body WHEN process request THEN graphQlOperationName is the header`() {
        val transaction = HttpTransaction()
        val request =
            graphQlPost("""{"operationName":"FromBody","query":"query FromBody { hero }"}""")
                .newBuilder()
                .header("X-APOLLO-OPERATION-NAME", "FromHeader")
                .build()

        processorReadingBodies().process(request, transaction)

        assertEquals("FromHeader", transaction.graphQlOperationName)
    }

    @Test
    fun `GIVEN a body with operationName and no graphql url WHEN process request THEN it is not read`() {
        val transaction = HttpTransaction()
        val request = graphQlPost("""{"operationName":"SearchCharacters"}""", url = "http://some/random/api")

        processorReadingBodies().process(request, transaction)

        assertNull(transaction.graphQlOperationName)
        assertFalse(transaction.graphQlDetected)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"query":"{ characters { info { count } } }"}""",
            """{"operationName":null,"query":"{ characters { info { count } } }"}""",
            """{"operationName":1}""",
            """{"variables":{"operationName":"SearchCharacters"}}""",
            """[{"operationName":"SearchCharacters"}]""",
            """operationName=SearchCharacters""",
            """{"operationName":""",
        ],
    )
    fun `GIVEN no operation name in the body WHEN process request THEN graphQlOperationName is null`(body: String) {
        val transaction = HttpTransaction()

        processorReadingBodies().process(graphQlPost(body), transaction)

        assertNull(transaction.graphQlOperationName)
        assertTrue(transaction.graphQlDetected)
    }

    @Test
    fun `GIVEN a truncated graphql body WHEN process request THEN graphQlOperationName is read from the body`() {
        every { context.getString(R.string.chucker_body_content_truncated) } returns "\n\n--- Content truncated ---"
        val transaction = HttpTransaction()
        val body =
            """{"operationName":"SearchCharacters",""" +
                """"query":"query SearchCharacters { characters { results { name } } }"}"""

        processorReadingBodies(maxContentLength = 64).process(graphQlPost(body), transaction)

        assertTrue(transaction.requestBody!!.endsWith("--- Content truncated ---"))
        assertEquals("SearchCharacters", transaction.graphQlOperationName)
    }

    private fun processorReadingBodies(maxContentLength: Long = 250_000L) =
        RequestProcessor(
            context = context,
            collector = chuckerCollector,
            maxContentLength = maxContentLength,
            headersToRedact = headersToRedact,
            bodyDecoders = listOf(PlainTextDecoder),
        )

    private fun graphQlPost(
        body: String,
        url: String = "http://some/api/graphql",
    ): Request =
        Request
            .Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
}
