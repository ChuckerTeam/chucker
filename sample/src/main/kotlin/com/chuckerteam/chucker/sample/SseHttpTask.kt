package com.chuckerteam.chucker.sample

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

internal class SseHttpTask(
    baseClient: OkHttpClient,
) : HttpTask {
    private val ipv4Loopback: InetAddress =
        InetAddress.getByAddress(
            LOCALHOST,
            byteArrayOf(LOOPBACK_OCTET_1.toByte(), 0, 0, LOOPBACK_OCTET_4.toByte()),
        )

    private val streamingClient: OkHttpClient =
        baseClient
            .newBuilder()
            .dns(Dns { listOf(ipv4Loopback) })
            .apply {
                // HttpLoggingInterceptor at Level.BODY buffers the full response before returning.
                interceptors().removeAll { it is HttpLoggingInterceptor }
            }.build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun run() {
        scope.launch {
            runCatching {
                executeLocalSseStream()
            }.onFailure { error ->
                Log.w(TAG, "Local SSE demo failed", error)
            }
        }
    }

    private suspend fun executeLocalSseStream() {
        ServerSocket(0, BACKLOG, ipv4Loopback).use { serverSocket ->
            serverSocket.soTimeout = SERVER_ACCEPT_TIMEOUT_MS
            val serverJob =
                scope.launch {
                    runCatching {
                        serverSocket.accept().use { clientSocket ->
                            serveSseResponse(clientSocket)
                        }
                    }
                }

            val request =
                Request
                    .Builder()
                    .url("http://$LOCALHOST:${serverSocket.localPort}/v1/chat/completions")
                    .post(REQUEST_BODY.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

            streamingClient.newCall(request).execute().use { response ->
                val source = response.body.source()
                while (source.readUtf8Line() != null) {
                    // Consume events incrementally until stream closes.
                }
            }
            serverJob.join()
        }
    }

    private suspend fun serveSseResponse(socket: Socket) {
        drainHttpRequest(socket)
        socket.getOutputStream().use { output ->
            val headers =
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()

            writeSampleEvents(output)
        }
    }

    private suspend fun writeSampleEvents(output: OutputStream) {
        output.write("retry: 3000\n\n".toByteArray(Charsets.UTF_8))
        SAMPLE_TOKENS.forEachIndexed { index, token ->
            val payload =
                "event: message\n" +
                    "id: ${index + 1}\n" +
                    "data: {\"delta\":\"$token\"}\n\n"
            output.write(payload.toByteArray(Charsets.UTF_8))
            output.flush()
            delay(EVENT_INTERVAL_MS)
        }
        // Send one multi-line event that exceeds the collapsed preview.
        val summary =
            buildString {
                append("event: summary\n")
                append("data: Tokens received:\n")
                SAMPLE_TOKENS.forEachIndexed { index, token -> append("data: ${index + 1}. $token\n") }
                append("data: Full message: ${SAMPLE_TOKENS.joinToString("")}\n\n")
            }
        output.write(summary.toByteArray(Charsets.UTF_8))
        val doneEvent = "event: done\ndata: [DONE]\n\n"
        output.write(doneEvent.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun drainHttpRequest(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        var contentLength = 0
        var line = readHeaderLine(input)
        while (!line.isNullOrEmpty()) {
            if (line.startsWith(CONTENT_LENGTH_PREFIX, ignoreCase = true)) {
                contentLength = line.substring(CONTENT_LENGTH_PREFIX.length).trim().toIntOrNull() ?: 0
            }
            line = readHeaderLine(input)
        }
        var remaining = contentLength
        val scratch = ByteArray(DRAIN_BUFFER_SIZE)
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (read <= 0) break
            remaining -= read
        }
    }

    private fun readHeaderLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var current = input.read()
        if (current == -1) return null
        while (current != -1) {
            if (current == '\n'.code) break
            if (current != '\r'.code) {
                sb.append(current.toChar())
            }
            current = input.read()
        }
        return sb.toString()
    }

    private companion object {
        private const val TAG = "SseHttpTask"
        private const val LOCALHOST = "localhost"
        private const val LOOPBACK_OCTET_1 = 127
        private const val LOOPBACK_OCTET_4 = 1
        private const val BACKLOG = 1
        private const val SERVER_ACCEPT_TIMEOUT_MS = 10_000
        private const val EVENT_INTERVAL_MS = 400L
        private const val DRAIN_BUFFER_SIZE = 1024
        private const val CONTENT_LENGTH_PREFIX = "Content-Length:"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val REQUEST_BODY = """{"model":"demo","stream":true}"""
        private val SAMPLE_TOKENS =
            listOf(
                "Hello",
                " from",
                " Chucker",
                " live",
                " SSE",
                " stream",
                " inspector",
                " with",
                " incremental",
                " Room",
                " updates!",
            )
    }
}
