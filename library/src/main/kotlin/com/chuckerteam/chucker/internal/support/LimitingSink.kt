package com.chuckerteam.chucker.internal.support

import okio.Buffer
import okio.Sink
import okio.Timeout

/**
 * A sink that passes at most [bytesCountThreshold] bytes to [delegate] and drops the rest.
 * Every byte written to it is still consumed from the source, so a writer can write
 * a payload of any size without all of it being kept in memory.
 */
internal class LimitingSink(
    private val delegate: Sink,
    private val bytesCountThreshold: Long,
) : Sink {
    private var bytesWritten = 0L
    val isThresholdExceeded get() = bytesWritten > bytesCountThreshold

    override fun write(
        source: Buffer,
        byteCount: Long,
    ) {
        require(byteCount in 0..source.size) { "size=${source.size} byteCount=$byteCount" }
        val bytesToKeep = minOf((bytesCountThreshold - bytesWritten).coerceAtLeast(0L), byteCount)
        if (bytesToKeep > 0L) {
            delegate.write(source, bytesToKeep)
        }
        val bytesToDrop = byteCount - bytesToKeep
        if (bytesToDrop > 0L) {
            source.skip(bytesToDrop)
        }
        bytesWritten += byteCount
    }

    override fun flush() = delegate.flush()

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() = delegate.close()
}
