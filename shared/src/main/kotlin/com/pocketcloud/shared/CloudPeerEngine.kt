package com.pocketcloud.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

@Serializable
data class WanPresenceBeacon(
    val app: String = "PocketCloud",
    val cloudCode: String,
    val deviceName: String,
    val ts: Long = System.currentTimeMillis()
)

@Serializable
internal data class SignalingEnvelope(
    val type: String,
    val clientId: String = "",
    val payloadB64: String = "",
    val message: String = ""
)

@Serializable
internal data class ClientHelloPayload(
    val clientId: String,
    val ts: Long = System.currentTimeMillis(),
    val clientEcdhPubB64: String = ""
)

@Serializable
internal data class ServerWelcomePayload(
    val sessionId: String,
    val deviceName: String,
    val directUrls: List<String> = emptyList(),
    val serverEcdhPubB64: String = "",
    val tlsCertSha256: String = ""
)

class CloudAuthException(message: String) : IOException(message)

interface CloudBridgeHandle : Closeable {
    val isAlive: Boolean
    fun setOnServerShutdownListener(listener: ((String) -> Unit)?) {}
}

data class CloudResolvedConnection(
    val httpBaseUrl: String,
    val mode: String,
    val deviceName: String = "",
    val bridge: CloudBridgeHandle? = null,
    val tlsCertSha256: String = ""
)

/**
 * Reliable, ordered, AES-256-GCM End-to-End Encrypted sliding-window packet pipe over CloudPubSubBroker.
 * Binds direction topic into AAD to prevent cross-topic reflection/replay attacks.
 */
internal class EncryptedPubSubTunnel(
    private val broker: CloudPubSubBroker,
    private val txTopic: String,
    private val rxTopic: String,
    private val secretKey: SecretKey,
    private val scope: CoroutineScope,
    private val onFrame: suspend (innerType: Byte, innerBytes: ByteArray) -> Unit,
    private val onClosed: () -> Unit = {},
    private val onServerShutdown: (String) -> Unit = {}
) : Closeable {

    companion object {
        private const val PKT_DATA: Byte = 0x01
        private const val PKT_ACK: Byte = 0x02
        private const val PKT_CLOSE: Byte = 0x03
        private const val PKT_SERVER_SHUTDOWN: Byte = 0x04

        const val INNER_CONTROL: Byte = 0x10
        const val INNER_BINARY: Byte = 0x11

        private const val MAX_WINDOW = 8
        private const val MAX_OFFLINE_GRACE_MS = 65_000L
    }

    private val txAad = txTopic.toByteArray(StandardCharsets.UTF_8)
    private val rxAad = rxTopic.toByteArray(StandardCharsets.UTF_8)

    private data class InFlightPacket(
        val seq: Int,
        val encryptedWire: ByteArray,
        @Volatile var sentAtMs: Long,
        @Volatile var retries: Int = 0
    )

    private val closed = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()

    private val nextTxSeq = AtomicInteger(1)
    private val unacked = ConcurrentHashMap<Int, InFlightPacket>()
    private val sendMutex = Mutex()

    private val rxLock = Any()
    private var expectedRxSeq = 1
    private val outOfOrder = HashMap<Int, Pair<Byte, ByteArray>>()
    private val deliveryChannel = Channel<Pair<Byte, ByteArray>>(Channel.UNLIMITED)

    init {
        broker.subscribe(rxTopic) { _, cipherBytes ->
            handleIncomingCipher(cipherBytes)
        }
        scope.launch {
            for ((t, bytes) in deliveryChannel) {
                if (closed.get()) break
                runCatching { onFrame(t, bytes) }
            }
        }
        scope.launch {
            var offlineSinceMs = 0L
            while (isActive && !closed.get()) {
                delay(700)
                val now = System.currentTimeMillis()
                if (!broker.isConnected) {
                    if (offlineSinceMs == 0L) {
                        offlineSinceMs = now
                    } else if (now - offlineSinceMs >= MAX_OFFLINE_GRACE_MS) {
                        close()
                        break
                    }
                    continue
                }

                // Broker just recovered from offline: burst-resend unacked packets without burning retry budget
                val justReconnected = offlineSinceMs != 0L
                if (justReconnected) {
                    offlineSinceMs = 0L
                    for ((_, pkt) in unacked) {
                        pkt.sentAtMs = now
                        broker.publish(txTopic, pkt.encryptedWire)
                    }
                    continue
                }

                for ((_, pkt) in unacked) {
                    if (now - pkt.sentAtMs >= 1400L) {
                        if (pkt.retries >= 25) {
                            close()
                            break
                        }
                        pkt.retries += 1
                        pkt.sentAtMs = now
                        broker.publish(txTopic, pkt.encryptedWire)
                    }
                }
            }
        }
    }

    /**
     * Sends an immediate, out-of-band, AAD-authenticated shutdown packet that bypasses sliding-window
     * sequence ordering so it can never be delayed or dropped by PKT_CLOSE or in-flight transfers.
     */
    fun sendServerShutdown(reason: String = "เซิร์ฟเวอร์ปิดการทำงานแล้ว") {
        if (closed.get()) return
        runCatching {
            val msgBytes = reason.toByteArray(StandardCharsets.UTF_8)
            val plain = ByteArray(1 + msgBytes.size)
            plain[0] = PKT_SERVER_SHUTDOWN
            System.arraycopy(msgBytes, 0, plain, 1, msgBytes.size)
            broker.publish(txTopic, CloudCrypto.encryptAesGcm(secretKey, plain, txAad))
        }
    }

    suspend fun send(innerType: Byte, innerBytes: ByteArray) {
        if (closed.get()) throw IOException("Cloud tunnel closed")
        while (!closed.get() && (unacked.size >= MAX_WINDOW || broker.queueSizeBytes() > 2 * 1024 * 1024)) {
            delay(15)
        }
        if (closed.get()) throw IOException("Cloud tunnel closed")

        sendMutex.withLock {
            val seq = nextTxSeq.getAndIncrement()
            val plain = ByteArray(1 + 4 + 1 + innerBytes.size)
            plain[0] = PKT_DATA
            ByteBuffer.wrap(plain, 1, 4).putInt(seq)
            plain[5] = innerType
            System.arraycopy(innerBytes, 0, plain, 6, innerBytes.size)

            val encrypted = CloudCrypto.encryptAesGcm(secretKey, plain, txAad)
            unacked[seq] = InFlightPacket(seq, encrypted, System.currentTimeMillis())
            broker.publish(txTopic, encrypted)
        }
    }

    private fun sendAck(seq: Int) {
        if (closed.get()) return
        val plain = ByteArray(5)
        plain[0] = PKT_ACK
        ByteBuffer.wrap(plain, 1, 4).putInt(seq)
        runCatching {
            broker.publish(txTopic, CloudCrypto.encryptAesGcm(secretKey, plain, txAad))
        }
    }

    private fun handleIncomingCipher(cipherBytes: ByteArray) {
        if (closed.get()) return
        val plain = try {
            CloudCrypto.decryptAesGcm(secretKey, cipherBytes, rxAad)
        } catch (_: Exception) {
            return
        }
        if (plain.isEmpty()) return

        when (plain[0]) {
            PKT_ACK -> {
                if (plain.size < 5) return
                val ackSeq = ByteBuffer.wrap(plain, 1, 4).int
                // Cumulative ACK: clear all packets <= ackSeq
                val iter = unacked.keys.iterator()
                while (iter.hasNext()) {
                    val k = iter.next()
                    if (k <= ackSeq) {
                        unacked.remove(k)
                    }
                }
            }

            PKT_DATA -> {
                if (plain.size < 6) return
                val seq = ByteBuffer.wrap(plain, 1, 4).int
                val innerType = plain[5]
                val innerBytes = plain.copyOfRange(6, plain.size)

                var highestContiguousAck = -1
                val readyToDeliver = mutableListOf<Pair<Byte, ByteArray>>()

                synchronized(rxLock) {
                    if (seq < expectedRxSeq) {
                        highestContiguousAck = expectedRxSeq - 1
                    } else if (seq == expectedRxSeq) {
                        readyToDeliver.add(innerType to innerBytes)
                        expectedRxSeq++
                        while (true) {
                            val buffered = outOfOrder.remove(expectedRxSeq) ?: break
                            readyToDeliver.add(buffered)
                            expectedRxSeq++
                        }
                        highestContiguousAck = expectedRxSeq - 1
                    } else if (seq - expectedRxSeq <= MAX_WINDOW * 2) {
                        outOfOrder[seq] = innerType to innerBytes
                    }
                }

                if (highestContiguousAck >= 1) {
                    sendAck(highestContiguousAck)
                }
                for (item in readyToDeliver) {
                    deliveryChannel.trySend(item)
                }
            }

            PKT_SERVER_SHUTDOWN -> {
                val reason = if (plain.size > 1) {
                    String(plain, 1, plain.size - 1, StandardCharsets.UTF_8)
                } else {
                    "เซิร์ฟเวอร์ปิดการทำงานแล้ว"
                }
                runCatching { onServerShutdown(reason.ifBlank { "เซิร์ฟเวอร์ปิดการทำงานแล้ว" }) }
                close()
            }

            PKT_CLOSE -> {
                close()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            val plain = byteArrayOf(PKT_CLOSE)
            broker.publish(txTopic, CloudCrypto.encryptAesGcm(secretKey, plain, txAad))
            broker.unsubscribe(rxTopic)
        }
        unacked.clear()
        deliveryChannel.close()
        onClosed()
    }
}

/**
 * Zero-config Cloud ID + Same-WAN Presence Server running automatically inside PocketCloud Server.
 */
class CloudSignalingServer(
    private val cloudCodeProvider: () -> String,
    private val pinProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val directUrlsProvider: () -> List<String>,
    private val handler: CloudRequestHandler,
    private val tlsCertSha256Provider: () -> String = { "" },
    private val brokerFactory: () -> List<CloudPubSubBroker> = {
        MqttWsClient.DEFAULT_BROKERS.map { url -> MqttWsClient(url, autoReconnect = true) }
    },
    private val wanIpProvider: suspend () -> String? = { PublicIpResolver.resolvePublicIpv4() },
    private val onStatusChanged: (Boolean, String) -> Unit = { _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private var scope: CoroutineScope? = null
    private val brokers = mutableListOf<CloudPubSubBroker>()
    private val sessions = ConcurrentHashMap<String, ServerTunnelSession>()

    private data class AuthWindow(var count: Int = 0, var windowStartMs: Long = 0L, var lockedUntilMs: Long = 0L)
    private val signalingAuthFailures = ConcurrentHashMap<String, AuthWindow>()
    private val globalAuthWindow = AuthWindow()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope

        val code = CloudCrypto.normalizeCloudCode(cloudCodeProvider())
        if (code.isBlank()) {
            onStatusChanged(false, "ไม่มีรหัส Cloud ID")
            return
        }

        onStatusChanged(false, "กำลังลงทะเบียนรหัส Cloud ID ${CloudCrypto.formatCloudCodeDisplay(code)}...")

        serverScope.launch {
            val createdBrokers = brokerFactory()
            synchronized(brokers) { brokers.addAll(createdBrokers) }

            val roomTopic = "pc/v1/r/${CloudCrypto.roomTopicHash(code)}/in"
            val connectJobs = createdBrokers.map { broker ->
                launch {
                    broker.subscribe(roomTopic) { _, raw ->
                        handleSignalingMessage(broker, code, raw)
                    }
                    broker.connect(6000L)
                }
            }
            connectJobs.forEach { it.join() }

            val connectedCount = createdBrokers.count { it.isConnected }
            if (connectedCount > 0) {
                onStatusChanged(
                    true,
                    "พร้อมใช้งานข้ามเน็ต (E2EE + PFS) • Cloud ID: ${CloudCrypto.formatCloudCodeDisplay(code)}"
                )
            } else {
                onStatusChanged(false, "ยังไม่สามารถเชื่อมเครือข่าย Cloud ได้ (ใช้งาน Wi-Fi/Hotspot ได้ตามปกติ)")
            }

            // Start Same-WAN Router Presence Beacon (defeats AP Isolation & 2.4G/5G Band Isolation!)
            val wanIp = runCatching { wanIpProvider() }.getOrNull()
            if (!wanIp.isNullOrBlank() && isActive) {
                val wanHash = CloudCrypto.wanTopicHash(wanIp)
                val probeTopic = "pc/v1/wan/$wanHash/probe"
                val announceTopic = "pc/v1/wan/$wanHash/announce"

                for (broker in createdBrokers) {
                    broker.subscribe(probeTopic) { _, _ ->
                        publishWanPresence(listOf(broker), announceTopic, code)
                    }
                }
                while (isActive && running.get()) {
                    publishWanPresence(createdBrokers, announceTopic, code)
                    delay(8000L)
                }
            }
        }
    }

    private fun publishWanPresence(targetBrokers: List<CloudPubSubBroker>, topic: String, code: String) {
        val beacon = WanPresenceBeacon(
            cloudCode = code,
            deviceName = deviceNameProvider()
        )
        val bytes = CloudProtocol.json.encodeToString(beacon).toByteArray(StandardCharsets.UTF_8)
        for (b in targetBrokers) {
            if (b.isConnected) {
                b.publish(topic, bytes)
            }
        }
    }

    private fun isSignalingLocked(clientId: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(globalAuthWindow) {
            if (globalAuthWindow.lockedUntilMs > now) return true
        }
        val win = signalingAuthFailures[clientId] ?: return false
        synchronized(win) {
            return win.lockedUntilMs > now
        }
    }

    private fun recordSignalingFailure(clientId: String) {
        val now = System.currentTimeMillis()
        synchronized(globalAuthWindow) {
            if (now - globalAuthWindow.windowStartMs > 60_000L) {
                globalAuthWindow.count = 0
                globalAuthWindow.windowStartMs = now
            }
            globalAuthWindow.count++
            if (globalAuthWindow.count >= 20) {
                globalAuthWindow.lockedUntilMs = now + 60_000L
            }
        }
        if (signalingAuthFailures.size > 256) {
            signalingAuthFailures.entries.removeIf { now - it.value.windowStartMs > 120_000L }
        }
        val win = signalingAuthFailures.computeIfAbsent(clientId) { AuthWindow(0, now, 0L) }
        synchronized(win) {
            if (now - win.windowStartMs > 60_000L) {
                win.count = 0
                win.windowStartMs = now
            }
            win.count++
            if (win.count >= 5) {
                win.lockedUntilMs = now + 60_000L
            }
        }
    }

    private fun handleSignalingMessage(broker: CloudPubSubBroker, code: String, raw: ByteArray) {
        val env = runCatching {
            CloudProtocol.json.decodeFromString<SignalingEnvelope>(String(raw, StandardCharsets.UTF_8))
        }.getOrNull() ?: return

        if (env.type != "hello" || env.clientId.isBlank() || env.payloadB64.isBlank()) return
        val replyTopic = "pc/v1/c/${env.clientId}/hello"

        if (isSignalingLocked(env.clientId)) {
            val errEnv = SignalingEnvelope(
                type = "auth_error",
                clientId = env.clientId,
                message = "ใส่รหัส PIN ผิดหลายครั้งเกินไป กรุณารอ 60 วินาทีแล้วลองใหม่"
            )
            broker.publish(replyTopic, CloudProtocol.json.encodeToString(errEnv).toByteArray(StandardCharsets.UTF_8))
            return
        }

        val authKey = CloudCrypto.deriveKey(code, pinProvider())

        val hello = try {
            val plain = CloudCrypto.decryptAesGcm(authKey, CloudCrypto.fromBase64(env.payloadB64))
            CloudProtocol.json.decodeFromString<ClientHelloPayload>(String(plain, StandardCharsets.UTF_8))
        } catch (_: GeneralSecurityException) {
            recordSignalingFailure(env.clientId)
            val errEnv = SignalingEnvelope(
                type = "auth_error",
                clientId = env.clientId,
                message = "รหัส PIN ไม่ถูกต้อง"
            )
            broker.publish(replyTopic, CloudProtocol.json.encodeToString(errEnv).toByteArray(StandardCharsets.UTF_8))
            return
        } catch (_: Exception) {
            return
        }

        if (hello.clientId != env.clientId) return
        signalingAuthFailures.remove(env.clientId)

        val serverScope = scope ?: return
        val sessionId = UUID.randomUUID().toString().replace("-", "").take(20)

        // Ephemeral ECDH P-256 Forward Secrecy (PFS): derive a unique per-session AES-256 key
        var serverEcdhPubB64 = ""
        val sessionKey = if (hello.clientEcdhPubB64.isNotBlank()) {
            runCatching {
                val serverEcdh = CloudCrypto.generateEcdhKeyPair()
                serverEcdhPubB64 = CloudCrypto.toBase64(serverEcdh.public.encoded)
                CloudCrypto.deriveEcdhSessionKey(
                    ownPrivateKey = serverEcdh.private,
                    peerPublicKeyDer = CloudCrypto.fromBase64(hello.clientEcdhPubB64),
                    authKey = authKey,
                    sessionId = sessionId
                )
            }.getOrElse {
                serverEcdhPubB64 = ""
                authKey
            }
        } else {
            authKey
        }

        val session = ServerTunnelSession(
            sessionId = sessionId,
            broker = broker,
            secretKey = sessionKey,
            handler = handler,
            parentScope = serverScope,
            onDispose = { sessions.remove(sessionId) }
        )
        sessions[sessionId] = session

        val welcome = ServerWelcomePayload(
            sessionId = sessionId,
            deviceName = deviceNameProvider(),
            directUrls = directUrlsProvider(),
            serverEcdhPubB64 = serverEcdhPubB64,
            tlsCertSha256 = TlsCertManager.normalizeFingerprint(tlsCertSha256Provider())
        )
        val encryptedWelcome = CloudCrypto.encryptAesGcm(
            authKey,
            CloudProtocol.json.encodeToString(welcome).toByteArray(StandardCharsets.UTF_8)
        )
        val welcomeEnv = SignalingEnvelope(
            type = "welcome",
            clientId = env.clientId,
            payloadB64 = CloudCrypto.toBase64(encryptedWelcome)
        )
        broker.publish(
            replyTopic,
            CloudProtocol.json.encodeToString(welcomeEnv).toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val activeSessions = sessions.values.toList()
        if (activeSessions.isNotEmpty()) {
            activeSessions.forEach { it.notifyShutdown("เซิร์ฟเวอร์ปิดการทำงานแล้ว") }
            runCatching { Thread.sleep(350L) }
        }
        activeSessions.forEach { it.close() }
        sessions.clear()
        synchronized(brokers) {
            brokers.forEach { runCatching { it.close() } }
            brokers.clear()
        }
        scope?.cancel()
        scope = null
        onStatusChanged(false, "ปิดระบบ Cloud ID")
    }
}

private class ServerTunnelSession(
    val sessionId: String,
    broker: CloudPubSubBroker,
    secretKey: SecretKey,
    private val handler: CloudRequestHandler,
    private val parentScope: CoroutineScope,
    private val onDispose: () -> Unit
) : Closeable {
    private val activeStreams = ConcurrentHashMap<String, SimpleBodyQueueStream>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val tunnel = EncryptedPubSubTunnel(
        broker = broker,
        txTopic = "pc/v1/s/$sessionId/s2c",
        rxTopic = "pc/v1/s/$sessionId/c2s",
        secretKey = secretKey,
        scope = parentScope,
        onFrame = { type, bytes -> onIncomingFrame(type, bytes) },
        onClosed = { cleanupAll() }
    )

    fun notifyShutdown(reason: String = "เซิร์ฟเวอร์ปิดการทำงานแล้ว") {
        // Send out-of-band PKT_SERVER_SHUTDOWN first (immune to sequence ordering & PKT_CLOSE races)
        tunnel.sendServerShutdown(reason)
        // Also send control frame for backwards compatibility
        runCatching {
            val payload = CloudProtocol.json.encodeToString(
                TunnelControlMessage(type = "server_shutdown", message = reason)
            ).toByteArray(StandardCharsets.UTF_8)
            kotlinx.coroutines.runBlocking {
                withTimeoutOrNull(250L) {
                    tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, payload)
                }
            }
        }
    }

    private suspend fun onIncomingFrame(innerType: Byte, bytes: ByteArray) {
        if (innerType == EncryptedPubSubTunnel.INNER_BINARY) {
            if (bytes.size < 3 || bytes[0] != CloudProtocol.FRAME_REQ_CHUNK) return
            val idLen = bytes[1].toInt() and 0xFF
            if (bytes.size < 2 + idLen) return
            val id = String(bytes, 2, idLen, StandardCharsets.UTF_8)
            val stream = activeStreams[id] ?: return
            val payloadLen = bytes.size - (2 + idLen)
            if (payloadLen > 0) {
                stream.push(bytes.copyOfRange(2 + idLen, bytes.size))
            }
            return
        }

        if (innerType != EncryptedPubSubTunnel.INNER_CONTROL) return
        val msg = runCatching {
            CloudProtocol.json.decodeFromString<TunnelControlMessage>(String(bytes, StandardCharsets.UTF_8))
        }.getOrNull() ?: return

        when (msg.type) {
            "req_start" -> {
                val bodyStream = SimpleBodyQueueStream()
                activeStreams[msg.id] = bodyStream
                val job = parentScope.launch {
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
                            remoteAddress = "cloud-tunnel"
                        )
                        handler.handle(httpReq).use { resp ->
                            val outHeaders = linkedMapOf<String, String>()
                            outHeaders.putAll(resp.headers)
                            if (resp.contentLength >= 0) {
                                outHeaders["Content-Length"] = resp.contentLength.toString()
                            }
                            val startBytes = CloudProtocol.json.encodeToString(
                                TunnelControlMessage(
                                    type = "res_start",
                                    id = msg.id,
                                    status = resp.status,
                                    headers = outHeaders
                                )
                            ).toByteArray(StandardCharsets.UTF_8)
                            tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, startBytes)

                            val stream = resp.bodyStream
                            if (stream != null && !msg.method.equals("HEAD", ignoreCase = true)) {
                                val idBytes = msg.id.toByteArray(StandardCharsets.UTF_8)
                                val buf = ByteArray(48 * 1024)
                                var remaining = if (resp.bytesToSend >= 0) resp.bytesToSend else Long.MAX_VALUE
                                while (isActive && remaining > 0) {
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val read = stream.read(buf, 0, toRead)
                                    if (read <= 0) break

                                    val frame = ByteArray(2 + idBytes.size + read)
                                    frame[0] = CloudProtocol.FRAME_RES_CHUNK
                                    frame[1] = idBytes.size.toByte()
                                    System.arraycopy(idBytes, 0, frame, 2, idBytes.size)
                                    System.arraycopy(buf, 0, frame, 2 + idBytes.size, read)
                                    tunnel.send(EncryptedPubSubTunnel.INNER_BINARY, frame)

                                    if (remaining != Long.MAX_VALUE) {
                                        remaining -= read
                                    }
                                }
                            }
                            if (isActive) {
                                val endBytes = CloudProtocol.json.encodeToString(
                                    TunnelControlMessage(type = "res_end", id = msg.id)
                                ).toByteArray(StandardCharsets.UTF_8)
                                tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, endBytes)
                            }
                        }
                    } catch (e: Exception) {
                        val errBytes = CloudProtocol.json.encodeToString(
                            TunnelControlMessage(
                                type = "res_error",
                                id = msg.id,
                                message = e.message ?: "Handler error"
                            )
                        ).toByteArray(StandardCharsets.UTF_8)
                        runCatching { tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, errBytes) }
                    } finally {
                        activeStreams.remove(msg.id)?.finish()
                        activeJobs.remove(msg.id)
                    }
                }
                activeJobs[msg.id] = job
            }

            "req_end" -> {
                activeStreams.remove(msg.id)?.finish()
            }

            "req_cancel" -> {
                activeStreams.remove(msg.id)?.abort(IOException("Client cancelled request"))
                activeJobs.remove(msg.id)?.cancel()
            }
        }
    }

    private fun cleanupAll() {
        val err = IOException("Session closed")
        activeStreams.values.forEach { it.abort(err) }
        activeStreams.clear()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        onDispose()
    }

    override fun close() {
        tunnel.close()
        cleanupAll()
    }
}

/**
 * Connects PocketCloud Client to a Server using a 6-character Cloud ID + PIN.
 * Automatically races direct Wi-Fi/Hotspot/Tailscale URLs first, and transparently falls back
 * to a local 127.0.0.1 HTTP bridge over the AES-256-GCM encrypted Cloud Tunnel!
 */
object CloudClientConnector {

    suspend fun discoverSameWanServers(
        durationMs: Long = 3500L,
        brokerFactory: () -> List<CloudPubSubBroker> = {
            listOf(MqttWsClient(MqttWsClient.DEFAULT_BROKERS.first(), autoReconnect = false))
        },
        wanIpProvider: suspend () -> String? = { PublicIpResolver.resolvePublicIpv4() },
        onDiscovered: (WanPresenceBeacon) -> Unit
    ) = withContext(Dispatchers.IO) {
        val wanIp = runCatching { wanIpProvider() }.getOrNull() ?: return@withContext
        val wanHash = CloudCrypto.wanTopicHash(wanIp)
        val probeTopic = "pc/v1/wan/$wanHash/probe"
        val announceTopic = "pc/v1/wan/$wanHash/announce"

        val brokers = brokerFactory()
        try {
            val connected = brokers.filter { it.connect(4000L) }
            if (connected.isEmpty()) return@withContext
            for (b in connected) {
                b.subscribe(announceTopic) { _, raw ->
                    val beacon = runCatching {
                        CloudProtocol.json.decodeFromString<WanPresenceBeacon>(
                            String(raw, StandardCharsets.UTF_8)
                        )
                    }.getOrNull() ?: return@subscribe
                    if (beacon.app == "PocketCloud" && beacon.cloudCode.isNotBlank()) {
                        onDiscovered(beacon)
                    }
                }
                b.publish(probeTopic, "PROBE".toByteArray(StandardCharsets.UTF_8))
            }
            delay(durationMs)
        } finally {
            brokers.forEach { runCatching { it.close() } }
        }
    }

    suspend fun connect(
        cloudCode: String,
        pin: String,
        hintUrls: List<String> = emptyList(),
        pinnedTlsCertSha256: String = "",
        directUrlTester: suspend (url: String, pin: String) -> Boolean = { _, _ -> false },
        directUrlTesterWithPin: (suspend (url: String, pin: String, tlsCertSha256: String) -> Boolean)? = null,
        brokerFactory: () -> List<CloudPubSubBroker> = {
            MqttWsClient.DEFAULT_BROKERS.map { url -> MqttWsClient(url, autoReconnect = true) }
        }
    ): CloudResolvedConnection = withContext(Dispatchers.IO) {
        val cleanCode = CloudCrypto.normalizeCloudCode(cloudCode)
        if (cleanCode.isBlank()) {
            throw IOException("รหัส Cloud ID ไม่ถูกต้อง")
        }
        val cleanPinFp = TlsCertManager.normalizeFingerprint(pinnedTlsCertSha256)

        // Fast-path: If hintUrls (from QR code on normal Wi-Fi/Hotspot) already work directly, use immediately!
        if (hintUrls.isNotEmpty()) {
            val fastHit = raceDirectUrls(
                urls = hintUrls,
                pin = pin,
                tester = { u, p ->
                    if (directUrlTesterWithPin != null) directUrlTesterWithPin(u, p, cleanPinFp)
                    else directUrlTester(u, p)
                },
                timeoutMs = 1500L
            )
            if (fastHit != null) {
                val mode = if (fastHit.startsWith("https://", ignoreCase = true)) {
                    if (cleanPinFp.isNotBlank()) "Direct HTTPS (TLS Pinned)" else "Direct HTTPS (TLS)"
                } else {
                    "Direct Wi-Fi/LAN"
                }
                return@withContext CloudResolvedConnection(
                    httpBaseUrl = fastHit,
                    mode = mode,
                    bridge = null,
                    tlsCertSha256 = cleanPinFp
                )
            }
        }

        val brokers = brokerFactory()
        val connectedBrokers = mutableListOf<CloudPubSubBroker>()
        val connectJobs = brokers.map { b ->
            launch {
                if (b.connect(6000L)) {
                    synchronized(connectedBrokers) { connectedBrokers.add(b) }
                } else {
                    runCatching { b.close() }
                }
            }
        }
        connectJobs.forEach { it.join() }

        if (connectedBrokers.isEmpty()) {
            throw IOException("ไม่สามารถเชื่อมต่อเครือข่าย Cloud ได้ กรุณาตรวจสอบอินเทอร์เน็ต")
        }

        val clientId = UUID.randomUUID().toString().replace("-", "").take(16)
        val replyTopic = "pc/v1/c/$clientId/hello"
        val roomTopic = "pc/v1/r/${CloudCrypto.roomTopicHash(cleanCode)}/in"
        val authKey = CloudCrypto.deriveKey(cleanCode, pin)
        val clientEcdh = CloudCrypto.generateEcdhKeyPair()

        val handshakeDeferred = CompletableDeferred<Pair<CloudPubSubBroker, Result<ServerWelcomePayload>>>()

        for (b in connectedBrokers) {
            b.subscribe(replyTopic) { _, raw ->
                val env = runCatching {
                    CloudProtocol.json.decodeFromString<SignalingEnvelope>(String(raw, StandardCharsets.UTF_8))
                }.getOrNull() ?: return@subscribe

                if (env.type == "auth_error") {
                    handshakeDeferred.complete(
                        b to Result.failure(CloudAuthException(env.message.ifBlank { "รหัส PIN ไม่ถูกต้อง" }))
                    )
                } else if (env.type == "welcome" && env.payloadB64.isNotBlank()) {
                    val decoded = runCatching {
                        val plain = CloudCrypto.decryptAesGcm(authKey, CloudCrypto.fromBase64(env.payloadB64))
                        CloudProtocol.json.decodeFromString<ServerWelcomePayload>(String(plain, StandardCharsets.UTF_8))
                    }
                    if (decoded.isSuccess) {
                        handshakeDeferred.complete(b to decoded)
                    }
                }
            }
        }

        val helloBytes = CloudCrypto.encryptAesGcm(
            authKey,
            CloudProtocol.json.encodeToString(
                ClientHelloPayload(
                    clientId = clientId,
                    clientEcdhPubB64 = CloudCrypto.toBase64(clientEcdh.public.encoded)
                )
            ).toByteArray(StandardCharsets.UTF_8)
        )
        val helloEnvBytes = CloudProtocol.json.encodeToString(
            SignalingEnvelope(
                type = "hello",
                clientId = clientId,
                payloadB64 = CloudCrypto.toBase64(helloBytes)
            )
        ).toByteArray(StandardCharsets.UTF_8)

        // Send hello (with retry after 1.5s if Server hasn't replied yet)
        val retrySender = launch {
            repeat(3) {
                for (b in connectedBrokers) {
                    b.publish(roomTopic, helloEnvBytes)
                }
                delay(1500L)
            }
        }

        val outcome = withTimeoutOrNull(8000L) { handshakeDeferred.await() }
        retrySender.cancel()

        if (outcome == null) {
            connectedBrokers.forEach { runCatching { it.close() } }
            throw IOException("ไม่พบเครื่อง Server รหัส ${CloudCrypto.formatCloudCodeDisplay(cleanCode)} ออนไลน์อยู่")
        }

        val (winningBroker, welcomeResult) = outcome
        // Close unused backup brokers
        for (b in connectedBrokers) {
            b.unsubscribe(replyTopic)
            if (b !== winningBroker) {
                runCatching { b.close() }
            }
        }

        val welcome = welcomeResult.getOrElse { err ->
            runCatching { winningBroker.close() }
            throw err
        }

        // E2EE-authenticated TLS cert fingerprint from Server Welcome!
        val authenticatedFp = TlsCertManager.normalizeFingerprint(welcome.tlsCertSha256).ifBlank { cleanPinFp }

        // Race newly discovered Server directUrls (now pinned with the E2EE-authenticated TLS fingerprint!)
        val newCandidates = welcome.directUrls.filterNot { it in hintUrls }
        if (newCandidates.isNotEmpty()) {
            val directHit = raceDirectUrls(
                urls = newCandidates,
                pin = pin,
                tester = { u, p ->
                    if (directUrlTesterWithPin != null) directUrlTesterWithPin(u, p, authenticatedFp)
                    else directUrlTester(u, p)
                },
                timeoutMs = 1500L
            )
            if (directHit != null) {
                runCatching { winningBroker.close() }
                val mode = if (directHit.startsWith("https://", ignoreCase = true)) {
                    if (authenticatedFp.isNotBlank()) "Direct HTTPS (TLS Pinned)" else "Direct HTTPS (TLS)"
                } else {
                    "Direct Wi-Fi/LAN"
                }
                return@withContext CloudResolvedConnection(
                    httpBaseUrl = directHit,
                    mode = mode,
                    deviceName = welcome.deviceName,
                    bridge = null,
                    tlsCertSha256 = authenticatedFp
                )
            }
        }

        // Derive per-session Forward-Secret AES-256 key via Ephemeral ECDH P-256 + HKDF-SHA256
        val sessionKey = if (welcome.serverEcdhPubB64.isNotBlank()) {
            CloudCrypto.deriveEcdhSessionKey(
                ownPrivateKey = clientEcdh.private,
                peerPublicKeyDer = CloudCrypto.fromBase64(welcome.serverEcdhPubB64),
                authKey = authKey,
                sessionId = welcome.sessionId
            )
        } else {
            authKey
        }

        // Direct LAN is blocked (AP Isolation, Band Isolation, or 4G/5G CGNAT) -> Start LocalLoopbackHttpBridge!
        val bridge = LocalLoopbackHttpBridge(
            sessionId = welcome.sessionId,
            broker = winningBroker,
            secretKey = sessionKey
        )
        bridge.start()

        CloudResolvedConnection(
            httpBaseUrl = "http://127.0.0.1:${bridge.localPort}",
            mode = "Cloud Tunnel (E2EE + PFS)",
            deviceName = welcome.deviceName,
            bridge = bridge,
            tlsCertSha256 = authenticatedFp
        )
    }

    private suspend fun raceDirectUrls(
        urls: List<String>,
        pin: String,
        tester: suspend (String, String) -> Boolean,
        timeoutMs: Long
    ): String? = withContext(Dispatchers.IO) {
        val cleanUrls = urls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        if (cleanUrls.isEmpty()) return@withContext null

        val winner = CompletableDeferred<String?>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val jobs = cleanUrls.map { candidate ->
            scope.launch {
                val ok = runCatching { tester(candidate, pin) }.getOrDefault(false)
                if (ok) {
                    winner.complete(candidate)
                }
            }
        }
        scope.launch {
            jobs.forEach { it.join() }
            winner.complete(null)
        }
        val result = withTimeoutOrNull(timeoutMs) {
            select {
                winner.onAwait { it }
            }
        }
        scope.cancel()
        result
    }
}

/**
 * Local 127.0.0.1 HTTP/1.1 ServerSocket on the Client device that transparently tunnels
 * every CloudApiClient request through the E2EE Cloud Tunnel without changing any Client API code.
 */
internal class LocalLoopbackHttpBridge(
    sessionId: String,
    private val broker: CloudPubSubBroker,
    secretKey: SecretKey
) : CloudBridgeHandle {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private val closed = AtomicBoolean(false)

    private class PendingClientCall(
        val responseHeadersDeferred: CompletableDeferred<TunnelControlMessage> = CompletableDeferred(),
        val responseBody: SimpleBodyQueueStream = SimpleBodyQueueStream()
    )

    private val pendingCalls = ConcurrentHashMap<String, PendingClientCall>()
    private val shutdownFired = AtomicBoolean(false)
    @Volatile
    private var serverShutdownListener: ((String) -> Unit)? = null
    @Volatile
    private var serverShutdownReason: String? = null

    private val tunnel = EncryptedPubSubTunnel(
        broker = broker,
        txTopic = "pc/v1/s/$sessionId/c2s",
        rxTopic = "pc/v1/s/$sessionId/s2c",
        secretKey = secretKey,
        scope = scope,
        onFrame = { type, bytes -> handleServerFrame(type, bytes) },
        onClosed = { abortAllPending("Cloud tunnel disconnected") },
        onServerShutdown = { reason -> triggerServerShutdown(reason) }
    )

    private fun triggerServerShutdown(reason: String) {
        val cleanReason = reason.ifBlank { "เซิร์ฟเวอร์ปิดการทำงานแล้ว" }
        if (!shutdownFired.compareAndSet(false, true)) return
        serverShutdownReason = cleanReason
        abortAllPending(cleanReason)
        runCatching { serverShutdownListener?.invoke(cleanReason) }
        scope.launch { close() }
    }

    override val isAlive: Boolean
        get() = !closed.get() && !tunnel.isClosed && serverSocket?.isClosed == false

    override fun setOnServerShutdownListener(listener: ((String) -> Unit)?) {
        serverShutdownListener = listener
        val alreadyReason = serverShutdownReason
        if (alreadyReason != null && listener != null) {
            listener.invoke(alreadyReason)
        }
    }

    val localPort: Int
        get() = serverSocket?.localPort ?: 0

    fun start() {
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64)
        }
        serverSocket = ss
        scope.launch {
            while (isActive && !ss.isClosed) {
                val clientSock = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                scope.launch {
                    handleLocalSocket(clientSock)
                }
            }
        }
    }

    private suspend fun handleLocalSocket(socket: Socket) {
        val reqId = UUID.randomUUID().toString().replace("-", "").take(12)
        val call = PendingClientCall()
        pendingCalls[reqId] = call

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 90_000
            val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            val reqLine = EmbeddedHttpServer.readAsciiLine(input, 16 * 1024) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].trim()
            val fullTarget = parts[1].trim()
            val path = fullTarget.substringBefore('?')
            val query = fullTarget.substringAfter('?', "")

            val headers = linkedMapOf<String, String>()
            var headerCount = 0
            while (headerCount < 128) {
                val line = EmbeddedHttpServer.readAsciiLine(input, 16 * 1024) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (tunnel.isClosed) {
                val body = """{"ok":false,"message":"การเชื่อมต่อ Cloud Tunnel ขาดหาย กำลังเชื่อมต่อใหม่"}"""
                    .toByteArray(StandardCharsets.UTF_8)
                val hdr = "HTTP/1.1 503 Service Unavailable\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                output.write(body)
                output.flush()
                return
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }

            val startCtrl = CloudProtocol.json.encodeToString(
                TunnelControlMessage(
                    type = "req_start",
                    id = reqId,
                    method = method,
                    path = path,
                    query = query,
                    headers = headers
                )
            ).toByteArray(StandardCharsets.UTF_8)
            tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, startCtrl)

            // Stream request body if present
            val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
            if (isChunked || contentLength > 0L) {
                val idBytes = reqId.toByteArray(StandardCharsets.UTF_8)
                val buf = ByteArray(48 * 1024)
                if (isChunked) {
                    while (true) {
                        val sizeLine = EmbeddedHttpServer.readAsciiLine(input, 1024) ?: break
                        val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: break
                        if (chunkSize == 0L) {
                            while (true) {
                                val tr = EmbeddedHttpServer.readAsciiLine(input, 4096) ?: break
                                if (tr.isEmpty()) break
                            }
                            break
                        }
                        var rem = chunkSize
                        while (rem > 0) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                            if (n <= 0) throw IOException("Truncated chunked upload")
                            sendReqChunk(idBytes, buf, n)
                            rem -= n
                        }
                        EmbeddedHttpServer.readAsciiLine(input, 64)
                    }
                } else {
                    var rem = contentLength
                    while (rem > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) throw IOException("Truncated upload body")
                        sendReqChunk(idBytes, buf, n)
                        rem -= n
                    }
                }
            }

            val endCtrl = CloudProtocol.json.encodeToString(
                TunnelControlMessage(type = "req_end", id = reqId)
            ).toByteArray(StandardCharsets.UTF_8)
            tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, endCtrl)

            val resStart = withTimeoutOrNull(45_000L) {
                call.responseHeadersDeferred.await()
            } ?: throw IOException("หมดเวลารอการตอบกลับจากเครื่อง Server")

            val headerBlock = buildString {
                append("HTTP/1.1 ${resStart.status} OK\r\n")
                append("Connection: close\r\n")
                for ((k, v) in resStart.headers) {
                    if (!k.equals("connection", ignoreCase = true) &&
                        !k.equals("transfer-encoding", ignoreCase = true)
                    ) {
                        append("$k: $v\r\n")
                    }
                }
                append("\r\n")
            }
            output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))

            if (!method.equals("HEAD", ignoreCase = true)) {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = call.responseBody.read(buf, 0, buf.size)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                }
            }
            output.flush()
            runCatching { socket.shutdownOutput() }
        } catch (_: Exception) {
            val cancelCtrl = CloudProtocol.json.encodeToString(
                TunnelControlMessage(type = "req_cancel", id = reqId)
            ).toByteArray(StandardCharsets.UTF_8)
            runCatching { tunnel.send(EncryptedPubSubTunnel.INNER_CONTROL, cancelCtrl) }
        } finally {
            pendingCalls.remove(reqId)?.responseBody?.finish()
            runCatching { socket.close() }
        }
    }

    private suspend fun sendReqChunk(idBytes: ByteArray, buf: ByteArray, len: Int) {
        val frame = ByteArray(2 + idBytes.size + len)
        frame[0] = CloudProtocol.FRAME_REQ_CHUNK
        frame[1] = idBytes.size.toByte()
        System.arraycopy(idBytes, 0, frame, 2, idBytes.size)
        System.arraycopy(buf, 0, frame, 2 + idBytes.size, len)
        tunnel.send(EncryptedPubSubTunnel.INNER_BINARY, frame)
    }

    private fun handleServerFrame(innerType: Byte, bytes: ByteArray) {
        if (innerType == EncryptedPubSubTunnel.INNER_BINARY) {
            if (bytes.size < 3 || bytes[0] != CloudProtocol.FRAME_RES_CHUNK) return
            val idLen = bytes[1].toInt() and 0xFF
            if (bytes.size < 2 + idLen) return
            val id = String(bytes, 2, idLen, StandardCharsets.UTF_8)
            val call = pendingCalls[id] ?: return
            val payloadLen = bytes.size - (2 + idLen)
            if (payloadLen > 0) {
                call.responseBody.push(bytes.copyOfRange(2 + idLen, bytes.size))
            }
            return
        }

        if (innerType != EncryptedPubSubTunnel.INNER_CONTROL) return
        val msg = runCatching {
            CloudProtocol.json.decodeFromString<TunnelControlMessage>(String(bytes, StandardCharsets.UTF_8))
        }.getOrNull() ?: return

        if (msg.type == "server_shutdown") {
            triggerServerShutdown(msg.message)
            return
        }

        val call = pendingCalls[msg.id] ?: return
        when (msg.type) {
            "res_start" -> {
                call.responseHeadersDeferred.complete(msg)
            }

            "res_end" -> {
                call.responseBody.finish()
            }

            "res_error" -> {
                val err = IOException(msg.message.ifBlank { "Server tunnel error" })
                if (!call.responseHeadersDeferred.isCompleted) {
                    call.responseHeadersDeferred.completeExceptionally(err)
                }
                call.responseBody.abort(err)
            }
        }
    }

    private fun abortAllPending(reason: String) {
        val err = IOException(reason)
        for ((_, call) in pendingCalls) {
            if (!call.responseHeadersDeferred.isCompleted) {
                call.responseHeadersDeferred.completeExceptionally(err)
            }
            call.responseBody.abort(err)
        }
        pendingCalls.clear()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        tunnel.close()
        runCatching { broker.close() }
        abortAllPending("Bridge closed")
        scope.cancel()
    }
}

internal class SimpleBodyQueueStream : InputStream() {
    private val eofMarker = ByteArray(0)
    private val queue = LinkedBlockingQueue<ByteArray>(192)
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
                throw abortError ?: IOException("Interrupted")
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
        val toCopy = minOf(len, chunk.size - currentOffset)
        System.arraycopy(chunk, currentOffset, b, off, toCopy)
        currentOffset += toCopy
        return toCopy
    }
}
