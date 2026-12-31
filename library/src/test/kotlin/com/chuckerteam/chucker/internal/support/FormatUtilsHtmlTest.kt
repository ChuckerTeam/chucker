package com.chuckerteam.chucker.internal.support

import androidx.core.text.HtmlCompat
import com.chuckerteam.chucker.internal.data.entity.HttpHeader
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// The payload screen shows the headers with HtmlCompat.fromHtml, so the markup has to keep their values intact
@RunWith(RobolectricTestRunner::class)
internal class FormatUtilsHtmlTest {
    @Test
    fun `header values with angle brackets are shown`() {
        val headers = listOf(HttpHeader("Link", "<https://api.github.com/user/repos?page=2>; rel=\"next\""))

        assertThat(render(headers)).isEqualTo("Link: <https://api.github.com/user/repos?page=2>; rel=\"next\"")
    }

    @Test
    fun `header values with ampersands are shown`() {
        val headers = listOf(HttpHeader("Location", "https://example.com/?a=1&region=eu&lt=2"))

        assertThat(render(headers)).isEqualTo("Location: https://example.com/?a=1&region=eu&lt=2")
    }

    private fun render(headers: List<HttpHeader>): String =
        HtmlCompat
            .fromHtml(FormatUtils.formatHeaders(headers, withMarkup = true), HtmlCompat.FROM_HTML_MODE_LEGACY)
            .toString()
            .trim()
}
