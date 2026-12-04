package com.pocketcloud.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

interface CloudPubSubBroker {
    val brokerName: String
    val isConnected: Boolean
    suspend fun connect(timeoutMs: Long = 6000L): Boolean
    fun subscribe(topic: String, listener: (topic: String, payload: ByteArray) -> Unit)
    fun unsubscribe(topic: String)
    fun publish(topic: String, payload: ByteArray): Boolean
    fun queueSizeBytes(): Long
    fun close()
}

/**
 * In-memory Pub/Sub broker used for fast deterministic JVM E2E unit tests.
 */
class InMemoryPubSubHub(val name: String = "in-memory") {
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<(String, ByteArray) -> Unit>>()

    fun createClient(): CloudPubSubBroker = object : CloudPubSubBroker {
        private val connected = AtomicBoolean(false)
        private val ownedListeners = ConcurrentHashMap<String, (String, ByteArray) -> Unit>()

        override val brokerName: String get() = name
        override val isConnected: Boolean get() = connected.get()

        override suspend fun connect(timeoutMs: Long): Boolean {
            connected.set(true)
            return true
        }

        override fun subscribe(topic: String, listener: (String, ByteArray) -> Unit) {
            ownedListeners[topic]?.let { prev -> subscribers[topic]?.remove(prev) }
            ownedListeners[topic] = listener
            subscribers.computeIfAbsent(topic) { CopyOnWriteArrayList() }.add(listener)
        }

        override fun unsubscribe(topic: String) {
            val removed = ownedListeners.remove(topic) ?: return
            subscribers[topic]?.remove(removed)
        }

        override fun publish(topic: String, payload: ByteArray): Boolean {
            if (!connected.get()) return false
            val copy = payload.copyOf()
            subscribers[topic]?.forEach { cb ->
                runCatching { cb(topic, copy) }
            }
            return true
        }

        override fun queueSizeBytes(): Long = 0L

        override fun close() {
            connected.set(false)
            for ((topic, cb) in ownedListeners) {
                subscribers[topic]?.remove(cb)
            }
            ownedListeners.clear()
        }
    }
}

/**
 * Pure-Kotlin MQTT 3.1.1 over WebSocket (TLS wss://) client built on OkHttpClient.
 * Zero external dependencies; works identically on Android 8–15 and JVM.
 */
class MqttWsClient(
    private val wsUrl: String,
    private val autoReconnect: Boolean = false,
    private val onConnectionStateChanged: (Boolean) -> Unit = {}
) : CloudPubSubBroker {

    companion object {
        val DEFAULT_BROKERS = listOf(
            "wss://broker.hivemq.com:8884/mqtt",
            "wss://test.mosquitto.org:8081"
        )
    }

    override val brokerName: String = wsUrl

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val mqttConnected = AtomicBoolean(false)
    private val reconnectLoopActive = AtomicBoolean(false)
    private val keepAliveStarted = AtomicBoolean(false)
    private val packetIdGen = AtomicInteger(1)
    private val rxBuffer = ByteArrayOutputStream()
    private val rxLock = Any()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var connAckDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var reconnectAttempt: Int = 0

    private val subscriptions = ConcurrentHashMap<String, (String, ByteArray) -> Unit>()

    override val isConnected: Boolean
        get() = mqttConnected.get() && !closed.get()

    override fun queueSizeBytes(): Long = webSocket?.queueSize() ?: 0L

    override suspend fun connect(timeoutMs: Long): Boolean {
        if (closed.get()) return false
        if (mqttConnected.get()) return true

        val deferred = CompletableDeferred<Boolean>()
        connAckDeferred = deferred
        openSocket()

        val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (ok) {
            startKeepAliveLoop()
        } else if (autoReconnect && !closed.get()) {
            startKeepAliveLoop()
            scheduleReconnectLoop()
        }
        return ok
    }

    private fun openSocket() {
        if (closed.get()) return
        synchronized(rxLock) { rxBuffer.reset() }
        val req = Request.Builder()
            .url(wsUrl)
            .header("Sec-WebSocket-Protocol", "mqtt")
            .build()

        val createdSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket || closed.get()) {
                    runCatching { ws.cancel() }
                    return
                }
                val clientId = "pc-" + UUID.randomUUID().toString().replace("-", "").take(16)
                ws.send(encodeConnectPacket(clientId, keepAliveSec = 30).toByteString())
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (ws !== webSocket || closed.get()) return
                onRawBytes(bytes.toByteArray())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                handleDisconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                connAckDeferred?.complete(false)
                handleDisconnect()
            }
        })
        webSocket = createdSocket
    }

    private fun handleDisconnect() {
        val wasConnected = mqttConnected.getAndSet(false)
        if (wasConnected) {
            onConnectionStateChanged(false)
        }
        if (autoReconnect && !closed.get()) {
            scheduleReconnectLoop()
        }
    }

    private fun scheduleReconnectLoop() {
        if (!autoReconnect || closed.get()) return
        if (!reconnectLoopActive.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive && !closed.get() && !mqttConnected.get()) {
                    val shift = minOf(reconnectAttempt, 3)
                    val backoffMs = minOf(1500L shl shift, 8000L)
                    delay(backoffMs)
                    if (!isActive || closed.get() || mqttConnected.get()) break
                    reconnectAttempt++
                    val prev = webSocket
                    webSocket = null
                    runCatching { prev?.cancel() }
                    val d = CompletableDeferred<Boolean>()
                    connAckDeferred = d
                    openSocket()
                    val ok = withTimeoutOrNull(8000L) { d.await() } ?: false
                    if (ok) {
                        reconnectAttempt = 0
                        break
                    }
                }
            } finally {
                reconnectLoopActive.set(false)
                if (autoReconnect && !closed.get() && !mqttConnected.get()) {
                    scheduleReconnectLoop()
                }
            }
        }
    }

    private fun startKeepAliveLoop() {
        if (!keepAliveStarted.compareAndSet(false, true)) return
        scope.launch {
            while (isActive && !closed.get()) {
                delay(20_000)
                if (mqttConnected.get()) {
                    // MQTT PINGREQ = 0xC0 0x00
                    webSocket?.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString())
                }
            }
        }
    }

    override fun subscribe(topic: String, listener: (String, ByteArray) -> Unit) {
        subscriptions[topic] = listener
        if (mqttConnected.get()) {
            sendSubscribePacket(topic)
        }
    }

    override fun unsubscribe(topic: String) {
        subscriptions.remove(topic)
        if (mqttConnected.get()) {
            val pktId = nextPacketId()
            val topicBytes = encodeUtf8Field(topic)
            val body = ByteArray(2 + topicBytes.size)
            body[0] = ((pktId ushr 8) and 0xFF).toByte()
            body[1] = (pktId and 0xFF).toByte()
            System.arraycopy(topicBytes, 0, body, 2, topicBytes.size)
            webSocket?.send(wrapFixedHeader(0xA2, body).toByteString())
        }
    }

    override fun publish(topic: String, payload: ByteArray): Boolean {
        if (!mqttConnected.get() || closed.get()) return false
        val ws = webSocket ?: return false
        val topicBytes = encodeUtf8Field(topic)
        val bodyLen = topicBytes.size + payload.size
        val header = encodeRemainingLength(bodyLen)
        val frame = ByteArray(1 + header.size + bodyLen)
        frame[0] = 0x30.toByte() // PUBLISH QoS 0
        System.arraycopy(header, 0, frame, 1, header.size)
        System.arraycopy(topicBytes, 0, frame, 1 + header.size, topicBytes.size)
        System.arraycopy(payload, 0, frame, 1 + header.size + topicBytes.size, payload.size)
        return ws.send(frame.toByteString())
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        mqttConnected.set(false)
        subscriptions.clear()
        runCatching {
            // MQTT DISCONNECT = 0xE0 0x00
            webSocket?.send(byteArrayOf(0xE0.toByte(), 0x00).toByteString())
            webSocket?.close(1000, "closed")
        }
        webSocket = null
        scope.cancel()
        okHttp.dispatcher.executorService.shutdown()
        okHttp.connectionPool.evictAll()
    }

    private fun sendSubscribePacket(topic: String) {
        val pktId = nextPacketId()
        val topicBytes = encodeUtf8Field(topic)
        val body = ByteArray(2 + topicBytes.size + 1)
        body[0] = ((pktId ushr 8) and 0xFF).toByte()
        body[1] = (pktId and 0xFF).toByte()
        System.arraycopy(topicBytes, 0, body, 2, topicBytes.size)
        body[body.lastIndex] = 0x00 // QoS 0
        webSocket?.send(wrapFixedHeader(0x82, body).toByteString())
    }

    private fun onRawBytes(chunk: ByteArray) {
        val packets = mutableListOf<Pair<Int, ByteArray>>()
        synchronized(rxLock) {
            rxBuffer.write(chunk)
            val all = rxBuffer.toByteArray()
            var offset = 0
            while (offset < all.size) {
                val firstByte = all[offset].toInt() and 0xFF
                var multiplier = 1
                var remLen = 0
                var idx = offset + 1
                var completeLen = false
                while (idx < all.size) {
                    val encoded = all[idx].toInt() and 0xFF
                    remLen += (encoded and 127) * multiplier
                    idx++
                    if ((encoded and 128) == 0) {
                        completeLen = true
                        break
                    }
                    multiplier *= 128
                    if (multiplier > 128 * 128 * 128) {
                        rxBuffer.reset()
                        return
                    }
                }
                if (!completeLen || idx + remLen > all.size) {
                    break
                }
                val payload = all.copyOfRange(idx, idx + remLen)
                packets.add(firstByte to payload)
                offset = idx + remLen
            }
            rxBuffer.reset()
            if (offset < all.size) {
                rxBuffer.write(all, offset, all.size - offset)
            }
        }

        for ((headerByte, body) in packets) {
            val packetType = (headerByte ushr 4) and 0x0F
            when (packetType) {
                2 -> { // CONNACK
                    val rc = if (body.size >= 2) (body[1].toInt() and 0xFF) else 1
                    if (rc == 0) {
                        mqttConnected.set(true)
                        for (topic in subscriptions.keys) {
                            sendSubscribePacket(topic)
                        }
                        connAckDeferred?.complete(true)
                        onConnectionStateChanged(true)
                    } else {
                        connAckDeferred?.complete(false)
                    }
                }

                3 -> { // PUBLISH
                    if (body.size < 2) continue
                    val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                    if (body.size < 2 + topicLen) continue
                    val topic = String(body, 2, topicLen, StandardCharsets.UTF_8)
                    val qos = (headerByte ushr 1) and 0x03
                    val payloadOffset = if (qos > 0) 2 + topicLen + 2 else 2 + topicLen
                    if (body.size < payloadOffset) continue
                    val msgBytes = body.copyOfRange(payloadOffset, body.size)
                    val listener = subscriptions[topic]
                    if (listener != null) {
                        runCatching { listener(topic, msgBytes) }
                    }
                }
            }
        }
    }

    private fun nextPacketId(): Int {
        while (true) {
            val cur = packetIdGen.get()
            val next = if (cur >= 65535) 1 else cur + 1
            if (packetIdGen.compareAndSet(cur, next)) return cur
        }
    }

    private fun encodeConnectPacket(clientId: String, keepAliveSec: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeUtf8Field("MQTT")) // Protocol Name
        out.write(0x04) // Protocol Level 4 (MQTT 3.1.1)
        out.write(0x02) // Connect Flags: Clean Session
        out.write((keepAliveSec ushr 8) and 0xFF)
        out.write(keepAliveSec and 0xFF)
        out.write(encodeUtf8Field(clientId))
        return wrapFixedHeader(0x10, out.toByteArray())
    }

    private fun encodeUtf8Field(text: String): ByteArray {
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        val res = ByteArray(2 + utf8.size)
        res[0] = ((utf8.size ushr 8) and 0xFF).toByte()
        res[1] = (utf8.size and 0xFF).toByte()
        System.arraycopy(utf8, 0, res, 2, utf8.size)
        return res
    }

    private fun wrapFixedHeader(firstByte: Int, body: ByteArray): ByteArray {
        val rem = encodeRemainingLength(body.size)
        val out = ByteArray(1 + rem.size + body.size)
        out[0] = firstByte.toByte()
        System.arraycopy(rem, 0, out, 1, rem.size)
        System.arraycopy(body, 0, out, 1 + rem.size, body.size)
        return out
    }

    private fun encodeRemainingLength(length: Int): ByteArray {
        val out = ByteArrayOutputStream(4)
        var x = length
        do {
            var encodedByte = x % 128
            x /= 128
            if (x > 0) {
                encodedByte = encodedByte or 128
            }
            out.write(encodedByte)
        } while (x > 0)
        return out.toByteArray()
    }
}
