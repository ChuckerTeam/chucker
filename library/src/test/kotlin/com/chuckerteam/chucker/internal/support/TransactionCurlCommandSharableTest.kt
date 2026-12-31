package com.chuckerteam.chucker.internal.support

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.chuckerteam.chucker.internal.data.entity.HttpHeader
import com.chuckerteam.chucker.util.TestTransactionFactory
import com.google.common.truth.Truth.assertThat
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class TransactionCurlCommandSharableTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val requestMethods = listOf("GET", "POST", "PUT", "DELETE")

    @Test
    fun `create cURL command without headers`() {
        requestMethods.forEach { method ->
            val transaction = TestTransactionFactory.createTransaction(method)
            val sharableTransaction = TransactionCurlCommandSharable(transaction)

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo("curl -X $method \"http://localhost/getUsers\"")
        }
    }

    @Test
    fun `create cURL command with headers`() {
        val headers = List(5) { index -> HttpHeader("name$index", "value$index") }
        val convertedHeaders = JsonConverter.instance.toJson(headers)

        requestMethods.forEach { method ->
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestHeaders = convertedHeaders
                }
            val sharableTransaction = TransactionCurlCommandSharable(transaction)
            val expectedCurlCommand =
                buildString {
                    append("curl -X $method")
                    for (header in headers) {
                        append(" -H \"${header.name}: ${header.value}\"")
                    }
                    append(" \"http://localhost/getUsers\"")
                }

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo(expectedCurlCommand)
        }
    }

    @Test
    fun `create cURL command with quote value in header`() {
        val headers =
            listOf(
                HttpHeader("X-JSON-Object", "{\"name\": \"value\"}"),
                HttpHeader("Etag", "W/\"0815\""),
            )
        val convertedHeaders = JsonConverter.instance.toJson(headers)

        requestMethods.forEach { method ->
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestHeaders = convertedHeaders
                }
            val sharableTransaction = TransactionCurlCommandSharable(transaction)
            val expectedCurlCommand =
                """
                curl -X $method -H "X-JSON-Object: {\"name\": \"value\"}" -H "Etag: W/\"0815\"" "http://localhost/getUsers"
                """.trimIndent()

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo(expectedCurlCommand)
        }
    }

    @Test
    fun `create cURL command with request bodies for PUT and POST methods`() {
        requestMethods.filter { it in listOf("POST", "PUT") }.forEach { method ->
            val dummyRequestBody = "{thing:put}"
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestBody = dummyRequestBody
                }
            val shareableTransaction = TransactionCurlCommandSharable(transaction)
            val expectedCurlCommand =
                "curl -X $method --data $'$dummyRequestBody' \"http://localhost/getUsers\""

            val sharedContent = shareableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo(expectedCurlCommand)
        }
    }

    @Test
    fun `create cURL command with backslash and single quote in request body`() {
        requestMethods.filter { it in listOf("POST", "PUT") }.forEach { method ->
            val requestBody = """{"title":"It's a café","meta":"{\"k\":\"v\"}"}"""
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    this.requestBody = requestBody
                }
            val shareableTransaction = TransactionCurlCommandSharable(transaction)
            val expectedCurlCommand =
                """
                curl -X $method --data $'{"title":"It\'s a café","meta":"{\\"k\\":\\"v\\"}"}' "http://localhost/getUsers"
                """.trimIndent()

            val sharedContent = shareableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo(expectedCurlCommand)
        }
    }

    @Test
    fun `create cURL command with shell special characters in header value`() {
        val headers = listOf(HttpHeader("X-Note", """It's "café" ${'$'}HOME `id` C:\tmp"""))
        val convertedHeaders = JsonConverter.instance.toJson(headers)

        requestMethods.forEach { method ->
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestHeaders = convertedHeaders
                }
            val sharableTransaction = TransactionCurlCommandSharable(transaction)
            val expectedCurlCommand =
                """curl -X $method -H "X-Note: It's \"café\" \${'$'}HOME \`id\` C:\\tmp" "http://localhost/getUsers""""

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            assertThat(sharedContent).isEqualTo(expectedCurlCommand)
        }
    }

    @Test
    fun `create cURL command with gzip header`() {
        val headers = listOf(HttpHeader("Accept-Encoding", "gzip"))
        val convertedHeader = JsonConverter.instance.toJson(headers)

        requestMethods.forEach { method ->
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestHeaders = convertedHeader
                }
            val sharableTransaction = TransactionCurlCommandSharable(transaction)

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            val expected =
                "curl -X $method -H \"Accept-Encoding: gzip\" --compressed \"http://localhost/getUsers\""

            assertThat(sharedContent).isEqualTo(expected)
        }
    }

    @Test
    fun `create cURL command with brotli header`() {
        val headers = listOf(HttpHeader("Accept-Encoding", "br"))
        val convertedHeader = JsonConverter.instance.toJson(headers)

        requestMethods.forEach { method ->
            val transaction =
                TestTransactionFactory.createTransaction(method).apply {
                    requestHeaders = convertedHeader
                }
            val sharableTransaction = TransactionCurlCommandSharable(transaction)

            val sharedContent = sharableTransaction.toSharableUtf8Content(context)

            val expected = "curl -X $method -H \"Accept-Encoding: br\" --compressed \"http://localhost/getUsers\""

            assertThat(sharedContent).isEqualTo(expected)
        }
    }

    @Test
    fun `create cURL command with space in URL`() {
        val transaction =
            TestTransactionFactory
                .createTransaction("GET")
                .apply { url = "http://localhost/get Users" }
        val sharableTransaction = TransactionCurlCommandSharable(transaction)

        val sharedContent = sharableTransaction.toSharableUtf8Content(context)

        assertThat(sharedContent).isEqualTo("curl -X GET \"http://localhost/get%20Users\"")
    }

    @Test
    fun `create cURL command with several query parameters in URL`() {
        val transaction =
            TestTransactionFactory
                .createTransaction("GET")
                .apply { url = "https://api.github.com/search/repositories?q=chucker&sort=stars&per_page=1" }
        val sharableTransaction = TransactionCurlCommandSharable(transaction)

        val sharedContent = sharableTransaction.toSharableUtf8Content(context)

        assertThat(sharedContent).isEqualTo(
            """curl -X GET "https://api.github.com/search/repositories?q=chucker&sort=stars&per_page=1"""",
        )
    }

    @Test
    fun `create cURL command with dollar sign in URL`() {
        val transaction =
            TestTransactionFactory
                .createTransaction("GET")
                .apply { url = "https://graph.microsoft.com/v1.0/users?${'$'}select=id&${'$'}top=5" }
        val sharableTransaction = TransactionCurlCommandSharable(transaction)

        val sharedContent = sharableTransaction.toSharableUtf8Content(context)

        assertThat(sharedContent).isEqualTo(
            """curl -X GET "https://graph.microsoft.com/v1.0/users?\${'$'}select=id&\${'$'}top=5"""",
        )
    }

    @Test
    fun `create cURL command with the same encoded characters as in the request`() {
        val requestUrl = "https://example.com/files/a%2Fb?since=10:00%2B02:00&brand=H%26M&tag=%23one&ids%5B%5D=1"
        val transaction =
            TestTransactionFactory
                .createTransaction("GET")
                .apply { populateUrl(requestUrl.toHttpUrl()) }
        val sharableTransaction = TransactionCurlCommandSharable(transaction)

        val sharedContent = sharableTransaction.toSharableUtf8Content(context)

        assertThat(sharedContent).isEqualTo("curl -X GET \"$requestUrl\"")
    }
}
