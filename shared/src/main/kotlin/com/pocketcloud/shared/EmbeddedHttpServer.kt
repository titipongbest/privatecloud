package com.pocketcloud.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Lightweight, zero-dependency HTTP/1.1 & HTTPS (TLS 1.3/1.2) streaming server designed for Android & JVM.
 * Supports dual-stack IPv4/IPv6 binding, Content-Length streaming, Transfer-Encoding: chunked uploads,
 * and unknown-length streaming downloads without buffering files in memory.
 */
class EmbeddedHttpServer(
    private val port: Int,
    private val handler: CloudRequestHandler,
    private val sslContext: SSLContext? = null,
    private val onActiveConnectionsChanged: (Int) -> Unit = {}
) {
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private val activeConnections = AtomicInteger(0)

    val isTlsEnabled: Boolean
        get() = sslContext != null

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    val isRunning: Boolean
        get() = serverSocket?.isClosed == false

    fun start() {
        if (isRunning) return
        val candidates = if (port == 0) {
            listOf(0)
        } else {
            (listOf(port) + ((port + 1)..(port + 10)) + listOf(0)).distinct()
        }
        var boundSocket: ServerSocket? = null
        var lastError: Exception? = null
        for (candidatePort in candidates) {
            try {
                val candidate = if (sslContext != null) {
                    (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                        reuseAddress = true
                        // Enforce modern TLS 1.3 / TLS 1.2 only
                        val modern = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                        if (modern.isNotEmpty()) {
                            enabledProtocols = modern
                        }
                        bind(InetSocketAddress(candidatePort), 128)
                    }
                } else {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(candidatePort), 128)
                    }
                }
                boundSocket = candidate
                break
            } catch (e: Exception) {
                lastError = e
            }
        }
        val ss = boundSocket ?: throw (lastError ?: IOException("ไม่สามารถเปิดพอร์ต $port ได้"))
        serverSocket = ss
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope

        acceptJob = serverScope.launch {
            while (isActive && !ss.isClosed) {
                val clientSocket = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                serverScope.launch {
                    handleClient(clientSocket)
                }
            }
        }
    }

    fun stop() {
        val notified = runCatching { handler.notifyShutdown() }.getOrDefault(0)
        if (notified > 0) {
            runCatching { Thread.sleep(150L) }
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        activeConnections.set(0)
        onActiveConnectionsChanged(0)
    }

    private fun handleClient(socket: Socket) {
        onActiveConnectionsChanged(activeConnections.incrementAndGet())
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            val requestLine = readAsciiLine(input, 16 * 1024) ?: return
            if (requestLine.isBlank()) return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return

            val method = parts[0].trim()
            val rawTarget = parts[1].trim()
            val fullTarget = if (rawTarget.startsWith("http://", ignoreCase = true) ||
                rawTarget.startsWith("https://", ignoreCase = true)
            ) {
                val afterScheme = rawTarget.substringAfter("://")
                val slashIdx = afterScheme.indexOf('/')
                if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
            } else {
                rawTarget
            }
            val path = fullTarget.substringBefore('?')
            val query = fullTarget.substringAfter('?', "")

            val headers = linkedMapOf<String, String>()
            var headerCount = 0
            while (headerCount < 128) {
                val line = readAsciiLine(input, 16 * 1024) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }

            // Extend socket timeout during body streaming
            socket.soTimeout = 120_000

            val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val contentLength = if (isChunked) {
                -1L
            } else {
                headers["content-length"]?.toLongOrNull() ?: 0L
            }
            val bodyStream: InputStream = if (isChunked) {
                ChunkedInputStream(input)
            } else {
                LimitedInputStream(input, contentLength)
            }

            val request = CloudHttpRequest(
                method = method,
                path = path,
                query = query,
                headers = headers,
                contentLength = contentLength,
                body = bodyStream,
                remoteAddress = socket.inetAddress?.hostAddress ?: ""
            )

            handler.handle(request).use { response ->
                val isEventStream = response.contentLength < 0L
                if (isEventStream) {
                    runCatching { socket.soTimeout = 0 }
                }
                val statusHeader = buildString {
                    append("HTTP/1.1 ${response.status} ${response.statusText}\r\n")
                    append("Connection: close\r\n")
                    if (response.contentLength >= 0) {
                        append("Content-Length: ${response.contentLength}\r\n")
                    }
                    for ((k, v) in response.headers) {
                        append("$k: $v\r\n")
                    }
                    append("\r\n")
                }
                output.write(statusHeader.toByteArray(StandardCharsets.US_ASCII))
                if (isEventStream) {
                    output.flush()
                }

                val stream = response.bodyStream
                if (stream != null && !method.equals("HEAD", ignoreCase = true)) {
                    val buf = ByteArray(if (isEventStream) 4096 else 64 * 1024)
                    var remaining = if (response.bytesToSend >= 0) response.bytesToSend else Long.MAX_VALUE
                    while (remaining > 0) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = stream.read(buf, 0, toRead)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        if (isEventStream) {
                            output.flush()
                        }
                        if (remaining != Long.MAX_VALUE) {
                            remaining -= read
                        }
                    }
                }
                output.flush()
                runCatching { socket.shutdownOutput() }
            }
        } catch (_: Exception) {
            // Client disconnected or network interrupted
        } finally {
            runCatching { socket.close() }
            onActiveConnectionsChanged(activeConnections.decrementAndGet().coerceAtLeast(0))
        }
    }

    companion object {
        internal fun readAsciiLine(input: InputStream, maxBytes: Int = 16 * 1024): String? {
            val baos = ByteArrayOutputStream(128)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (baos.size() == 0) null else baos.toString(StandardCharsets.UTF_8.name())
                }
                if (b == '\n'.code) {
                    val bytes = baos.toByteArray()
                    val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, len, StandardCharsets.UTF_8)
                }
                if (baos.size() >= maxBytes) {
                    throw IOException("HTTP line too long")
                }
                baos.write(b)
                prev = b
            }
        }
    }

    private class LimitedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }
    }

    /**
     * Decodes HTTP/1.1 Transfer-Encoding: chunked request bodies accurately.
     * Throws EOFException if the connection drops before the terminal 0-size chunk.
     */
    private class ChunkedInputStream(
        private val delegate: InputStream
    ) : InputStream() {
        private var chunkRemaining = 0L
        private var eof = false
        private var initializedChunk = false

        private fun nextChunk(): Boolean {
            if (eof) return false
            if (initializedChunk) {
                // Consume trailing CRLF after previous chunk payload
                readAsciiLine(delegate, 64) ?: throw EOFException("Unexpected EOF after chunk data")
            }
            initializedChunk = true
            val sizeLine = readAsciiLine(delegate, 1024)
                ?: throw EOFException("Unexpected EOF reading chunk size")
            val hexPart = sizeLine.substringBefore(';').trim()
            val size = hexPart.toLongOrNull(16)
                ?: throw IOException("Invalid chunk size: $hexPart")
            if (size == 0L) {
                eof = true
                // Consume optional trailer lines until empty line
                while (true) {
                    val trailer = readAsciiLine(delegate, 4096) ?: break
                    if (trailer.isEmpty()) break
                }
                return false
            }
            chunkRemaining = size
            return true
        }

        override fun read(): Int {
            val buf = ByteArray(1)
            val n = read(buf, 0, 1)
            return if (n <= 0) -1 else (buf[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (eof) return -1
            if (chunkRemaining <= 0L && !nextChunk()) {
                return -1
            }
            val toRead = minOf(len.toLong(), chunkRemaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n <= 0) {
                throw EOFException("Truncated chunked upload stream")
            }
            chunkRemaining -= n
            return n
        }
    }
}
