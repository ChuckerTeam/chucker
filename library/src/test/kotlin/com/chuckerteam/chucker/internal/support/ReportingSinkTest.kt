package com.chuckerteam.chucker.internal.support

import com.chuckerteam.chucker.util.SEGMENT_SIZE
import com.google.common.truth.Truth.assertThat
import okio.Buffer
import okio.ByteString
import okio.Source
import okio.Timeout
import okio.buffer
import okio.source
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.random.Random

internal class ReportingSinkTest {
    private val reportingCallback = TestReportingCallback()

    @Test
    fun `downstream bytes are reported`(
        @TempDir tempDir: File,
    ) {
        val testFile = File(tempDir, "testFile")
        val repetitions = Random.nextInt(1, 100)
        val testSource = TestSource(repetitions * SEGMENT_SIZE.toInt())
        val reportingSink = ReportingSink(testFile, reportingCallback)

        reportingSink.buffer().use { it.writeAll(testSource) }

        assertThat(reportingCallback.fileContent).isEqualTo(testSource.content)
    }

    @Test
    fun `downstream bytes can be limited`(
        @TempDir tempDir: File,
    ) {
        val testFile = File(tempDir, "testFile")
        val testSource = TestSource(10_000)
        val reportingSink = ReportingSink(testFile, reportingCallback, writeByteLimit = 9_999)

        reportingSink.buffer().use { it.writeAll(testSource) }

        val expectedContent = testSource.content.substring(0, 9_999)
        assertThat(reportingCallback.fileContent).isEqualTo(expectedContent)
    }

    @Test
    fun `partially consumed upstream bytes are reported`(
        @TempDir tempDir: File,
    ) {
        val testFile = File(tempDir, "testFile")
        val testSource = TestSource(2 * SEGMENT_SIZE.toInt())
        val reportingSink = ReportingSink(testFile, reportingCallback)

        reportingSink.buffer().use { it.write(testSource, SEGMENT_SIZE) }

        val expectedContent = testSource.content.substring(0, SEGMENT_SIZE.toInt())
        assertThat(reportingCallback.fileContent).isEqualTo(expectedContent)
    }

    @Test
    fun `exception while creating downstream is reported`(
        @TempDir tempDir: File,
    ) {
        assertThat(tempDir.deleteRecursively()).isTrue()

        val testFile = File(tempDir, "testFile")

        ReportingSink(testFile, reportingCallback)

        assertThat(reportingCallback.exception).apply {
            isInstanceOf(IOException::class.java)
            hasMessageThat().isEqualTo("Failed to use file $testFile by Chucker")
            hasCauseThat().isInstanceOf(FileNotFoundException::class.java)
        }
    }

    @Test
    fun `write consumes exact byteCount past writeByteLimit and on failure while preserving trailing bytes`(
        @TempDir tempDir: File,
    ) {
        val reportingSink = ReportingSink(File(tempDir, "limited"), reportingCallback, writeByteLimit = 5L)
        val buffer = Buffer().writeUtf8("0123456789TRAILING")

        reportingSink.write(buffer, 10L)
        assertThat(buffer.snapshot().utf8()).isEqualTo("TRAILING")

        reportingSink.write(Buffer().writeUtf8("EXTRA"), 5L)
        reportingSink.close()

        val tail = Buffer().writeUtf8("KEEP_ME")
        assertThat(buffer.readUtf8()).isEqualTo("TRAILING")
        val failedDir = File(tempDir, "missing").apply { assertThat(tempDir.deleteRecursively()).isTrue() }
        val failedSink = ReportingSink(failedDir, reportingCallback, writeByteLimit = 50L)
        val failInput = Buffer().writeUtf8("12345KEEP_ME")
        failedSink.write(failInput, 5L)
        assertThat(failInput.readUtf8()).isEqualTo(tail.readUtf8())
    }

    @Test
    fun `write rejects oversized or negative byteCount without draining source or updating totalByteCount`(
        @TempDir tempDir: File,
    ) {
        val reportingSink = ReportingSink(File(tempDir, "limited"), reportingCallback, writeByteLimit = 5L)
        val initial = Buffer().writeUtf8("0123456789")
        reportingSink.write(initial, 10L)

        // Past writeByteLimit: oversized and negative counts must throw and leave source untouched
        val extra = Buffer().writeUtf8("abc")
        assertThrows<ArrayIndexOutOfBoundsException> { reportingSink.write(extra, 10L) }
        assertThrows<ArrayIndexOutOfBoundsException> { reportingSink.write(extra, -1L) }
        assertThat(extra.readUtf8()).isEqualTo("abc")

        // Failed sink: oversized count must also throw without draining source
        val missingDir = File(tempDir, "missing").apply { assertThat(tempDir.deleteRecursively()).isTrue() }
        val failedCallback = TestReportingCallback()
        val failedSink = ReportingSink(missingDir, failedCallback)
        val failBuf = Buffer().writeUtf8("keep")
        assertThrows<ArrayIndexOutOfBoundsException> { failedSink.write(failBuf, 99L) }
        assertThat(failBuf.readUtf8()).isEqualTo("keep")

        reportingSink.close()
        assertThat(reportingCallback.closedByteCount).isEqualTo(10L)
        failedSink.close()
        assertThat(failedCallback.closedByteCount).isEqualTo(0L)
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

    private class TestReportingCallback : ReportingSink.Callback {
        private var file: File? = null
        val fileContent get() = file?.source()?.buffer()?.readByteString()
        var exception: IOException? = null
        var isSuccess = false
            private set
        var closedByteCount = -1L
            private set

        override fun onClosed(
            file: File?,
            sourceByteCount: Long,
        ) {
            isSuccess = true
            this.file = file
            closedByteCount = sourceByteCount
        }

        override fun onFailure(
            file: File?,
            exception: IOException,
        ) {
            this.exception = exception
            this.file = file
        }
    }
}
