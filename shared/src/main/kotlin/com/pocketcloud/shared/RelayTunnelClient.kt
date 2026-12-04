package com.pocketcloud.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class RelayStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

/**
 * Outbound WebSocket tunnel client that connects the Android Server device to a lightweight Relay Server,
 * allowing clients on different networks (4G/5G behind CGNAT) to reach this phone via standard HTTP.
 */
class RelayTunnelClient(
    private val relayBaseUrl: String,
    private val roomId: String,
    private val handler: CloudRequestHandler,
    private val onStatusChanged: (RelayStatus, String) -> Unit = { _, _ -> }
) {
    private val okHttp = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val running = AtomicBoolean(false)
    private var scope: CoroutineScope? = null
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null

    private val activeStreams = ConcurrentHashMap<String, QueueInputStream>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        connectInternal()
    }

    fun stop() {
        running.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        abortAllStreams("เซิร์ฟเวอร์หยุดทำงาน")
        runCatching { webSocket?.close(1000, "Server stopped") }
        webSocket = null
        scope?.cancel()
        scope = null
        onStatusChanged(RelayStatus.DISCONNECTED, "ปิดการเชื่อมต่อ Relay")
    }

    fun publicClientUrl(): String {
        val raw = relayBaseUrl.trim().trimEnd('/')
        val httpBase = when {
            raw.startsWith("wss://", ignoreCase = true) -> "https://" + raw.substring(6)
            raw.startsWith("ws://", ignoreCase = true) -> "http://" + raw.substring(5)
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            else -> "https://$raw"
        }
        return "$httpBase/r/${CloudProtocol.urlEncode(roomId)}"
    }

    private fun buildHostWsUrl(): String {
        val raw = relayBaseUrl.trim().trimEnd('/')
        val wsBase = when {
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
            raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
            raw.startsWith("ws://", ignoreCase = true) || raw.startsWith("wss://", ignoreCase = true) -> raw
            else -> "wss://$raw"
        }
        return "$wsBase/host/${CloudProtocol.urlEncode(roomId)}"
    }

    private fun connectInternal() {
        if (!running.get()) return
        val req = try {
            val wsUrl = buildHostWsUrl()
            onStatusChanged(RelayStatus.CONNECTING, "กำลังเชื่อมต่อ Relay...")
            Request.Builder().url(wsUrl).build()
        } catch (e: Exception) {
            onStatusChanged(RelayStatus.ERROR, "Relay URL ไม่ถูกต้อง: ${e.message}")
            running.set(false)
            return
        }

        webSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatusChanged(RelayStatus.CONNECTED, "เชื่อมต่อ Relay แล้ว (${publicClientUrl()})")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleControlText(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleBinaryFrame(bytes)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                abortAllStreams("Relay ปิดการเชื่อมต่อ")
                if (running.get()) {
                    scheduleReconnect("Relay ตัดการเชื่อมต่อ ($reason) กำลังลองใหม่...")
                } else {
                    onStatusChanged(RelayStatus.DISCONNECTED, "ปิดการเชื่อมต่อ Relay")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                abortAllStreams("การเชื่อมต่อ Relay ขัดข้อง")
                if (running.get()) {
                    scheduleReconnect("เชื่อมต่อ Relay ไม่สำเร็จ: ${t.message ?: "error"}")
                }
            }
        })
    }

    private fun scheduleReconnect(message: String) {
        onStatusChanged(RelayStatus.ERROR, message)
        reconnectJob?.cancel()
        reconnectJob = scope?.launch {
            delay(4000)
            if (isActive && running.get()) {
                connectInternal()
            }
        }
    }

    private fun abortAllStreams(reason: String) {
        val err = IOException(reason)
        activeStreams.values.forEach { it.abort(err) }
        activeStreams.clear()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
    }

    private fun handleControlText(ws: WebSocket, text: String) {
        val msg = runCatching {
            CloudProtocol.json.decodeFromString<TunnelControlMessage>(text)
        }.getOrNull() ?: return

        when (msg.type) {
            "ping" -> {
                ws.send(CloudProtocol.json.encodeToString(TunnelControlMessage(type = "pong")))
            }

            "req_start" -> {
                val bodyStream = QueueInputStream()
                activeStreams[msg.id] = bodyStream

                val job = scope?.launch {
                    try {
                        val lowerHeaders = msg.headers.entries.associate { (k, v) -> k.lowercase() to v }
                        val contentLength = lowerHeaders["content-length"]?.toLongOrNull() ?: -1L
                        val httpReq = CloudHttpRequest(
                            method = msg.method,
                            path = msg.path,
                            query = msg.query,
                            headers = lowerHeaders,
                            contentLength = contentLength,
                            body = bodyStream,
                            remoteAddress = "relay"
                        )
                        handler.handle(httpReq).use { resp ->
                            val outHeaders = linkedMapOf<String, String>()
                            outHeaders.putAll(resp.headers)
                            if (resp.contentLength >= 0) {
                                outHeaders["Content-Length"] = resp.contentLength.toString()
                            }
                            ws.send(
                                CloudProtocol.json.encodeToString(
                                    TunnelControlMessage(
                                        type = "res_start",
                                        id = msg.id,
                                        status = resp.status,
                                        headers = outHeaders
                                    )
                                )
                            )

                            val stream = resp.bodyStream
                            if (stream != null && !msg.method.equals("HEAD", ignoreCase = true)) {
                                val idBytes = msg.id.toByteArray(StandardCharsets.UTF_8)
                                val buf = ByteArray(48 * 1024)
                                var remaining = if (resp.bytesToSend >= 0) resp.bytesToSend else Long.MAX_VALUE
                                while (isActive && remaining > 0) {
                                    while (ws.queueSize() > 2 * 1024 * 1024 && running.get() && isActive) {
                                        delay(20)
                                    }
                                    if (!isActive) break
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val read = stream.read(buf, 0, toRead)
                                    if (read <= 0) break

                                    val frame = ByteArray(2 + idBytes.size + read)
                                    frame[0] = CloudProtocol.FRAME_RES_CHUNK
                                    frame[1] = idBytes.size.toByte()
                                    System.arraycopy(idBytes, 0, frame, 2, idBytes.size)
                                    System.arraycopy(buf, 0, frame, 2 + idBytes.size, read)
                                    ws.send(frame.toByteString(0, frame.size))

                                    if (remaining != Long.MAX_VALUE) {
                                        remaining -= read
                                    }
                                }
                            }
                            if (isActive) {
                                ws.send(
                                    CloudProtocol.json.encodeToString(
                                        TunnelControlMessage(type = "res_end", id = msg.id)
                                    )
                                )
                            }
                        }
                    } catch (e: Exception) {
                        ws.send(
                            CloudProtocol.json.encodeToString(
                                TunnelControlMessage(
                                    type = "res_error",
                                    id = msg.id,
                                    message = e.message ?: "Handler error"
                                )
                            )
                        )
                    } finally {
                        activeStreams.remove(msg.id)?.finish()
                        activeJobs.remove(msg.id)
                    }
                }
                if (job != null) {
                    activeJobs[msg.id] = job
                }
            }

            "req_end" -> {
                activeStreams.remove(msg.id)?.finish()
            }

            "req_cancel" -> {
                activeStreams.remove(msg.id)?.abort(IOException("Client ยกเลิกคำขอ"))
                activeJobs.remove(msg.id)?.cancel()
            }
        }
    }

    private fun handleBinaryFrame(bytes: ByteString) {
        if (bytes.size < 3) return
        val raw = bytes.toByteArray()
        if (raw[0] != CloudProtocol.FRAME_REQ_CHUNK) return
        val idLen = raw[1].toInt() and 0xFF
        if (raw.size < 2 + idLen) return
        val id = String(raw, 2, idLen, StandardCharsets.UTF_8)
        val stream = activeStreams[id] ?: return
        val payloadOffset = 2 + idLen
        val payloadLen = raw.size - payloadOffset
        if (payloadLen > 0) {
            stream.push(raw.copyOfRange(payloadOffset, raw.size))
        }
    }

    private class QueueInputStream : InputStream() {
        private val eofMarker = ByteArray(0)
        private val queue = LinkedBlockingQueue<ByteArray>(160)
        private val closed = AtomicBoolean(false)
        @Volatile
        private var abortError: IOException? = null
        private var currentChunk: ByteArray? = null
        private var currentOffset = 0

        fun push(chunk: ByteArray) {
            if (chunk.isEmpty() || closed.get()) return
            runCatching { queue.offer(chunk, 30, TimeUnit.SECONDS) }
        }

        fun finish() {
            if (closed.compareAndSet(false, true)) {
                queue.offer(eofMarker)
            }
        }

        fun abort(error: IOException) {
            abortError = error
            if (closed.compareAndSet(false, true)) {
                queue.clear()
                queue.offer(eofMarker)
            }
        }

        override fun close() {
            finish()
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            abortError?.let { throw it }
            if (len == 0) return 0
            while (currentChunk == null || currentOffset >= currentChunk!!.size) {
                val next = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    throw abortError ?: IOException("Stream interrupted")
                }
                abortError?.let { throw it }
                if (next === eofMarker) {
                    queue.offer(eofMarker)
                    return -1
                }
                currentChunk = next
                currentOffset = 0
            }
            val chunk = currentChunk!!
            val available = chunk.size - currentOffset
            val toCopy = minOf(len, available)
            System.arraycopy(chunk, currentOffset, b, off, toCopy)
            currentOffset += toCopy
            return toCopy
        }
    }
}
