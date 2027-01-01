package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.util.SEGMENT_SIZE
import com.google.common.truth.Truth.assertThat
import okio.Buffer
import okio.buffer
import org.junit.jupiter.api.Test

internal class LimitingSinkTest {
    @Test
    fun `downstream bytes do not exceed a limit`() {
        val downstream = Buffer()
        val limitingSink = LimitingSink(downstream, 2 * SEGMENT_SIZE)

        limitingSink.buffer().use { it.writeUtf8("!".repeat(10 * SEGMENT_SIZE.toInt())) }

        assertThat(downstream.readUtf8()).isEqualTo("!".repeat(2 * SEGMENT_SIZE.toInt()))
    }

    @Test
    fun `bytes over a limit are consumed from the source`() {
        val source = Buffer().writeUtf8("!".repeat(10 * SEGMENT_SIZE.toInt()))
        val limitingSink = LimitingSink(Buffer(), 2 * SEGMENT_SIZE)

        limitingSink.write(source, source.size)

        assertThat(source.size).isEqualTo(0L)
    }

    @Test
    fun `bytes past byte count are left in the source`() {
        val source = Buffer().writeUtf8("!".repeat(3 * SEGMENT_SIZE.toInt()))
        val limitingSink = LimitingSink(Buffer(), SEGMENT_SIZE)

        limitingSink.write(source, 2 * SEGMENT_SIZE)

        assertThat(source.size).isEqualTo(SEGMENT_SIZE)
    }

    @Test
    fun `threshold is not exceeded with exact byte count`() {
        val limitingSink = LimitingSink(Buffer(), 3 * SEGMENT_SIZE)

        limitingSink.buffer().use { it.writeUtf8("!".repeat(3 * SEGMENT_SIZE.toInt())) }

        assertThat(limitingSink.isThresholdExceeded).isFalse()
    }

    @Test
    fun `threshold is exceeded with byte count over limit`() {
        val limitingSink = LimitingSink(Buffer(), 3 * SEGMENT_SIZE)

        limitingSink.buffer().use { it.writeUtf8("!".repeat(3 * SEGMENT_SIZE.toInt() + 1)) }

        assertThat(limitingSink.isThresholdExceeded).isTrue()
    }

    @Test
    fun `writes in several pieces across the limit keep only the limit`() {
        val downstream = Buffer()
        val limitingSink = LimitingSink(downstream, SEGMENT_SIZE + 10)

        repeat(3) {
            val piece = Buffer().writeUtf8("!".repeat(SEGMENT_SIZE.toInt()))
            limitingSink.write(piece, piece.size)
        }

        assertThat(downstream.size).isEqualTo(SEGMENT_SIZE + 10)
        assertThat(limitingSink.isThresholdExceeded).isTrue()
    }

    @Test
    fun `nothing is kept with a zero limit`() {
        val downstream = Buffer()
        val source = Buffer().writeUtf8("!".repeat(SEGMENT_SIZE.toInt()))
        val limitingSink = LimitingSink(downstream, 0)

        limitingSink.write(source, source.size)

        assertThat(downstream.size).isEqualTo(0L)
        assertThat(source.size).isEqualTo(0L)
        assertThat(limitingSink.isThresholdExceeded).isTrue()
    }
}
