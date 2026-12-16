package com.chuckerteam.chucker.internal.data.entity

import com.google.common.truth.Truth.assertThat
import org.junit.Test

internal class HttpTransactionTest {
    @Test
    fun `copy for update keeps the Map Remote fields`() {
        val transaction =
            createRequest().apply {
                mappedUrl = "https://mock.example.com/"
                isMapRemoteIgnored = true
                isNetworkInterceptor = true
            }

        val copy = transaction.copyForUpdate()

        assertThat(copy.mappedUrl).isEqualTo("https://mock.example.com/")
        assertThat(copy.isMapRemoteIgnored).isTrue()
        assertThat(copy.encodedUrl).isEqualTo(transaction.encodedUrl)
        assertThat(copy.isNetworkInterceptor).isTrue()
    }
}
