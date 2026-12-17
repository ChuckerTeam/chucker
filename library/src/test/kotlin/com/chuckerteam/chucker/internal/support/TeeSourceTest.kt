package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.util.SEGMENT_SIZE
import com.google.common.truth.Truth.assertThat
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.random.Random

internal class TeeSourceTest {
    @Test
    fun `upstream bytes are forwarded`() {
        val testSource = TestSource()

        val teeSource = TeeSource(testSource, sideStream = Buffer())
        val downstream = teeSource.buffer().use(BufferedSource::readByteString)

        assertThat(downstream).isEqualTo(testSource.content)
    }

    @Test
    fun `upstream bytes are side streamed`() {
        val testSource = TestSource()
        val sideStream = Buffer()

        val teeSource = TeeSource(testSource, sideStream)
        teeSource.buffer().use(BufferedSource::readByteString)

        assertThat(sideStream.snapshot()).isEqualTo(testSource.content)
    }

    @Test
    fun `upstream bytes are available in side strean while being pulled`() {
        val repetitions = Random.nextInt(1, 100)
        val testSource = TestSource(repetitions * SEGMENT_SIZE.toInt())
        val sideStream = Buffer()

        val teeSource = TeeSource(testSource, sideStream)
        teeSource.buffer().use { source ->
            repeat(repetitions) { index ->
                source.readByteString(SEGMENT_SIZE)

                val subContent = testSource.content.substring(0, (index + 1) * SEGMENT_SIZE.toInt())
                assertThat(sideStream.snapshot()).isEqualTo(subContent)
            }
        }
    }

    @Test
    fun `side stream failing to write does not affect downstream`() {
        val testSource = TestSource()

        val teeSource = TeeSource(testSource, sideStream = ThrowingSink(throwForWrite = true))
        val downstream = teeSource.buffer().use(BufferedSource::readByteString)

        assertThat(downstream).isEqualTo(testSource.content)
    }

    @Test
    fun `side stream failing to flush does not affect downstream`() {
        val testSource = TestSource()

        val teeSource = TeeSource(testSource, sideStream = ThrowingSink(throwForFlush = true))
        val downstream = teeSource.buffer().use(BufferedSource::readByteString)

        assertThat(downstream).isEqualTo(testSource.content)
    }

    @Test
    fun `side stream failing to close does not affect downstream`() {
        val testSource = TestSource()

        val teeSource = TeeSource(testSource, sideStream = ThrowingSink(throwForClose = true))
        val downstream = teeSource.buffer().use(BufferedSource::readByteString)

        assertThat(downstream).isEqualTo(testSource.content)
    }

    @Test
    fun `tempBuffer does not accumulate unconsumed bytes across reads`(
        @TempDir tempDir: File,
    ) {
        val observedBufferSizes = mutableListOf<Long>()
        val reporting =
            ReportingSink(
                downstreamFile = File(tempDir, "cap"),
                callback =
                    object : ReportingSink.Callback {
                        override fun onClosed(
                            file: File?,
                            sourceByteCount: Long,
                        ) = Unit

                        override fun onFailure(
                            file: File?,
                            exception: IOException,
                        ) = Unit
                    },
                writeByteLimit = 100L,
            )
        val observingSink =
            object : Sink by reporting {
                override fun write(
                    source: Buffer,
                    byteCount: Long,
                ) {
                    observedBufferSizes.add(source.size)
                    reporting.write(source, byteCount)
                }
            }
        val source = TestSource(500)
        val teeSource = TeeSource(source, observingSink)
        val sinkBuffer = Buffer()
        repeat(5) {
            teeSource.read(sinkBuffer, 100L)
        }
        teeSource.close()

        assertThat(observedBufferSizes).containsExactly(100L, 100L, 100L, 100L, 100L)
    }

    @Test
    fun `upstream is closed even when sideStream throws non-IOException on close`() {
        var upstreamClosed = false
        val upstream =
            object : Source {
                private val data = Buffer().writeUtf8("hello")

                override fun read(
                    sink: Buffer,
                    byteCount: Long,
                ): Long = data.read(sink, byteCount)

                override fun close() {
                    upstreamClosed = true
                }

                override fun timeout(): Timeout = Timeout.NONE
            }
        val explodingSink =
            object : Sink {
                override fun write(
                    source: Buffer,
                    byteCount: Long,
                ) = source.skip(byteCount)

                override fun flush() = Unit

                override fun close() {
                    error("non-io close failure")
                }

                override fun timeout(): Timeout = Timeout.NONE
            }

        val teeSource = TeeSource(upstream, explodingSink)
        assertThrows<IllegalStateException> {
            teeSource.close()
        }
        assertThat(upstreamClosed).isTrue()
    }

    private class TestSource(
        contentLength: Int = 1_000,
    ) : Source {
        val content: ByteString = ByteString.of(*Random.nextBytes(contentLength))
        private val buffer = Buffer().write(content)

        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long = buffer.read(sink, byteCount)

        override fun close() = buffer.close()

        override fun timeout(): Timeout = buffer.timeout()
    }

    private class ThrowingSink(
        private val throwForWrite: Boolean = false,
        private val throwForFlush: Boolean = false,
        private val throwForClose: Boolean = false,
    ) : Sink {
        override fun write(
            source: Buffer,
            byteCount: Long,
        ) {
            if (throwForWrite) throw IOException("Hello there!")
        }

        override fun flush() {
            if (throwForFlush) throw IOException("Hello there!")
        }

        override fun close() {
            if (throwForClose) throw IOException("Hello there!")
        }

        override fun timeout(): Timeout = Timeout.NONE
    }
}
