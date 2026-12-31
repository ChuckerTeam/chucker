package com.chuckerteam.chucker.internal.data.har

import com.chuckerteam.chucker.internal.data.har.log.entry.Request
import com.chuckerteam.chucker.internal.data.har.log.entry.request.PostData
import com.chuckerteam.chucker.internal.data.har.log.entry.request.QueryString
import com.chuckerteam.chucker.util.HarTestUtils
import com.chuckerteam.chucker.util.TestTransactionFactory
import com.google.common.truth.Truth.assertThat
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test

internal class RequestTest {
    @Test
    fun `request is created correctly with method`() {
        val request = HarTestUtils.createRequest("GET")

        assertThat(request?.method).isEqualTo("GET")
    }

    @Test
    fun `request is created correctly with url`() {
        val request = HarTestUtils.createRequest("GET")

        assertThat(request?.url).isEqualTo("http://localhost:80/getUsers")
    }

    @Test
    fun `request keeps encoded characters of the url`() {
        val requestUrl = "https://example.com/search?brand=H%26M&tag=%23one"
        val transaction = TestTransactionFactory.createTransaction("GET").populateUrl(requestUrl.toHttpUrl())

        val request = Request(transaction)

        assertThat(request.url).isEqualTo(requestUrl)
        assertThat(request.queryString)
            .containsExactly(QueryString("brand", "H&M"), QueryString("tag", "#one"))
            .inOrder()
    }

    @Test
    fun `request is created correctly with http version`() {
        val request = HarTestUtils.createRequest("GET")

        assertThat(request?.httpVersion).isEqualTo("HTTP")
    }

    @Test
    fun `request is created correctly with post data`() {
        val request = HarTestUtils.createRequest("POST")

        assertThat(request?.postData)
            .isEqualTo(PostData(mimeType = "application/json", params = null, text = null))
    }

    @Test
    fun `request is created correctly with body size`() {
        val request = HarTestUtils.createRequest("POST")

        assertThat(request?.bodySize).isEqualTo(1000)
    }
}
