package com.chuckerteam.chucker.internal.data.entity

import com.google.common.truth.Truth.assertThat
import org.junit.Test

internal class HttpTransactionTest {
    @Test
    fun `copy for update keeps the Map Remote fields`() {
        val transaction =
            createRequest().apply { mappedUrl = "https://mock.example.com/" }

        val copy = transaction.copyForUpdate()

        assertThat(copy.mappedUrl).isEqualTo("https://mock.example.com/")
        assertThat(copy.encodedUrl).isEqualTo(transaction.encodedUrl)
    }

    @Test
    fun `SSL follows the scheme of the mapped target`() {
        val https = createRequest() // https://www.example.com/
        val http = createRequest().apply { scheme = "http" }

        assertThat(https.apply { mappedUrl = "http://mock.example.com/" }.isSsl).isFalse()
        assertThat(http.apply { mappedUrl = "HTTPS://mock.example.com/" }.isSsl).isTrue()
        assertThat(createRequest().isSsl).isTrue()
    }
}
