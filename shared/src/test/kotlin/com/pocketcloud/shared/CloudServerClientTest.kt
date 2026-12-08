package com.pocketcloud.shared

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Inet4Address
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalDiskCloudStorage(private val rootDir: File) : CloudStorage {
    override fun getRootName(): String = rootDir.name

    private fun resolveFile(relativePath: String): File? {
        if (relativePath.isBlank()) return rootDir
        val target = File(rootDir, relativePath)
        val rootCanonical = rootDir.canonicalFile
        val targetCanonical = target.canonicalFile
        if (!targetCanonical.path.startsWith(rootCanonical.path)) return null
        return target
    }

    private fun toItem(file: File, parentPath: String): CloudItem {
        val path = if (parentPath.isBlank()) file.name else "$parentPath/${file.name}"
        return CloudItem(
            name = file.name,
            path = path,
            isDirectory = file.isDirectory,
            size = if (file.isDirectory) 0L else file.length(),
            lastModified = file.lastModified(),
            mimeType = if (file.isDirectory) "inode/directory" else CloudProtocol.guessMimeType(file.name)
        )
    }

    override fun listFiles(relativePath: String): List<CloudItem>? {
        val dir = resolveFile(relativePath) ?: return null
        if (!dir.exists() || !dir.isDirectory) return null
        return dir.listFiles()?.map { toItem(it, relativePath) } ?: emptyList()
    }

    override fun getItem(relativePath: String): CloudItem? {
        val f = resolveFile(relativePath) ?: return null
        if (!f.exists()) return null
        val parent = relativePath.substringBeforeLast('/', "").takeIf { relativePath.contains('/') } ?: ""
        return toItem(f, parent)
    }

    override fun openInputStream(relativePath: String): OpenFileResult? {
        val f = resolveFile(relativePath) ?: return null
        if (!f.exists() || f.isDirectory) return null
        val parent = relativePath.substringBeforeLast('/', "").takeIf { relativePath.contains('/') } ?: ""
        return OpenFileResult(toItem(f, parent), FileInputStream(f))
    }

    override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = null

    override fun createDirectory(parentRelativePath: String, name: String): CloudItem? {
        val parent = resolveFile(parentRelativePath) ?: return null
        val target = File(parent, name)
        if (!target.exists() && !target.mkdirs()) return null
        return toItem(target, parentRelativePath)
    }

    override fun saveFile(
        parentRelativePath: String,
        name: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): CloudItem? {
        val parent = resolveFile(parentRelativePath) ?: return null
        val target = File(parent, name)
        try {
            FileOutputStream(target).use { out -> writer(out) }
        } catch (t: Throwable) {
            target.delete()
            throw t
        }
        return toItem(target, parentRelativePath)
    }

    override fun delete(relativePath: String): Boolean {
        val f = resolveFile(relativePath) ?: return false
        return f.deleteRecursively()
    }

    override fun rename(relativePath: String, newName: String): CloudItem? {
        val src = resolveFile(relativePath) ?: return null
        if (!src.exists()) return null
        val parentPath = relativePath.substringBeforeLast('/', "").takeIf { relativePath.contains('/') } ?: ""
        val dst = File(src.parentFile, newName)
        if (dst.exists()) return null
        if (!src.renameTo(dst)) return null
        return toItem(dst, parentPath)
    }
}

class CloudServerClientTest {
    private lateinit var tempRoot: File
    private lateinit var server: EmbeddedHttpServer
    private val client = OkHttpClient()
    private var allowWrite = true
    private val pin = "654321"

    @BeforeTest
    fun setUp() {
        tempRoot = createTempDirectory("pocketcloud_test").toFile()
        val storage = LocalDiskCloudStorage(tempRoot)
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "PixelTestHost",
                    accessPin = pin,
                    allowWrite = allowWrite
                )
            }
        )
        server = EmbeddedHttpServer(port = 0, handler = handler)
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop()
        tempRoot.deleteRecursively()
    }

    private fun baseUrl() = "http://127.0.0.1:${server.actualPort}"

    @Test
    fun `full cloud workflow chunked upload thai plus filename suffix range head and port fallback`() {
        // 1. Ping & HEAD work without PIN
        client.newCall(Request.Builder().url("${baseUrl()}/api/ping").head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }

        // 2. Port fallback when preferred port is already occupied
        ServerSocket(0).use { occupied ->
            val dummyServer = EmbeddedHttpServer(
                port = occupied.localPort,
                handler = CloudRequestHandler({ null }, { CloudServerConfig("Dummy", "", false) })
            )
            dummyServer.start()
            try {
                assertTrue(dummyServer.actualPort > 0 && dummyServer.actualPort != occupied.localPort)
            } finally {
                dummyServer.stop()
            }
        }

        // 3. Create folder
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/mkdir?path=&name=Docs")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .post(ByteArray(0).toRequestBody(null))
                .build()
        ).execute().use { resp ->
            assertEquals(201, resp.code)
        }

        // 4. Upload using Transfer-Encoding: chunked (contentLength = -1L) AND Thai + '+' filename!
        val specialName = "ไฟล์+ทดสอบ C++ 1.bin"
        val encodedName = CloudProtocol.urlEncode(specialName)
        val samplePayload = ByteArray(120_000) { (it % 251).toByte() }
        val chunkedBody = object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = -1L
            override fun writeTo(sink: BufferedSink) {
                sink.write(samplePayload)
            }
        }

        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/upload?path=Docs&name=$encodedName")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .post(chunkedBody)
                .build()
        ).execute().use { resp ->
            assertEquals(201, resp.code)
            val item = CloudProtocol.json.decodeFromString<CloudItem>(resp.body!!.string())
            assertEquals("Docs/$specialName", item.path)
            assertEquals(samplePayload.size.toLong(), item.size)
        }

        // 5. Suffix Range download (bytes=-500 -> last 500 bytes of file)
        val encodedPath = CloudProtocol.urlEncode("Docs/$specialName")
        client.newCall(
            Request.Builder()
                .url("${baseUrl()}/api/download?path=$encodedPath")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .addHeader("Range", "bytes=-500")
                .build()
        ).execute().use { resp ->
            assertEquals(206, resp.code)
            assertContentEquals(
                samplePayload.copyOfRange(samplePayload.size - 500, samplePayload.size),
                resp.body!!.bytes()
            )
        }
    }

    @Test
    fun `zero-config E2EE Cloud ID tunnel and Same-WAN discovery defeat AP isolation and 4G CGNAT`() = runBlocking {
        val hub = InMemoryPubSubHub("test-cloud")
        val cloudCode = "K7M9P2"
        val storage = LocalDiskCloudStorage(tempRoot)
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "CondoIsolatedPhone",
                    accessPin = pin,
                    allowWrite = true
                )
            }
        )

        var cloudOnline = false
        val signalingServer = CloudSignalingServer(
            cloudCodeProvider = { cloudCode },
            pinProvider = { pin },
            deviceNameProvider = { "CondoIsolatedPhone" },
            directUrlsProvider = { emptyList() }, // Simulate 100% AP Isolation / 4G CGNAT (no direct LAN path!)
            handler = handler,
            brokerFactory = { listOf(hub.createClient()) },
            wanIpProvider = { "203.0.113.77" },
            onStatusChanged = { online, _ -> cloudOnline = online }
        )

        signalingServer.start()
        try {
            repeat(20) { if (!cloudOnline) kotlinx.coroutines.delay(50) }
            assertTrue(cloudOnline, "CloudSignalingServer should be online")

            // 1. Verify Same-Router WAN Auto-Discovery finds the AP-isolated phone!
            var discoveredBeacon: WanPresenceBeacon? = null
            CloudClientConnector.discoverSameWanServers(
                durationMs = 300L,
                brokerFactory = { listOf(hub.createClient()) },
                wanIpProvider = { "203.0.113.77" },
                onDiscovered = { discoveredBeacon = it }
            )
            assertNotNull(discoveredBeacon)
            assertEquals(cloudCode, discoveredBeacon!!.cloudCode)
            assertEquals("CondoIsolatedPhone", discoveredBeacon!!.deviceName)

            // 2. Verify wrong PIN is immediately rejected with CloudAuthException!
            assertFailsWith<CloudAuthException> {
                CloudClientConnector.connect(
                    cloudCode = cloudCode,
                    pin = "000000",
                    brokerFactory = { listOf(hub.createClient()) }
                )
            }

            // 3. Connect with valid PIN -> establishes E2EE tunnel + LocalLoopbackHttpBridge
            val resolved = CloudClientConnector.connect(
                cloudCode = "K7M-9P2",
                pin = pin,
                brokerFactory = { listOf(hub.createClient()) }
            )
            try {
                assertTrue(resolved.httpBaseUrl.startsWith("http://127.0.0.1:"))

                // Upload 260 KB multi-chunk binary file over E2EE Cloud Tunnel
                val bigPayload = ByteArray(260_000) { ((it * 13) % 256).toByte() }
                client.newCall(
                    Request.Builder()
                        .url("${resolved.httpBaseUrl}/api/upload?path=&name=tunnel_test.bin")
                        .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                        .post(bigPayload.toRequestBody("application/octet-stream".toMediaType()))
                        .build()
                ).execute().use { resp ->
                    assertEquals(201, resp.code)
                }

                // Download back over E2EE Cloud Tunnel and verify byte-for-byte integrity
                client.newCall(
                    Request.Builder()
                        .url("${resolved.httpBaseUrl}/api/download?path=tunnel_test.bin")
                        .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertContentEquals(bigPayload, resp.body!!.bytes())
                }
            } finally {
                resolved.bridge?.close()
            }
        } finally {
            signalingServer.stop()
        }
    }

    @Test
    fun `live internet WSS broker Cloud ID E2EE roundtrip test`() = runBlocking {
        val randomCode = CloudCrypto.generateCloudCode(8)
        val storage = LocalDiskCloudStorage(tempRoot)
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "Live4GServerPhone",
                    accessPin = pin,
                    allowWrite = true
                )
            }
        )

        var online = false
        val signalingServer = CloudSignalingServer(
            cloudCodeProvider = { randomCode },
            pinProvider = { pin },
            deviceNameProvider = { "Live4GServerPhone" },
            directUrlsProvider = { emptyList() },
            handler = handler,
            onStatusChanged = { isUp, _ -> online = isUp }
        )
        signalingServer.start()
        try {
            repeat(60) { if (!online) kotlinx.coroutines.delay(100) }
            if (!online) return@runBlocking // Skip gracefully if CI environment blocks outbound WSS

            val resolved = CloudClientConnector.connect(
                cloudCode = randomCode,
                pin = pin
            )
            try {
                client.newCall(
                    Request.Builder()
                        .url("${resolved.httpBaseUrl}/api/info")
                        .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val info = CloudProtocol.json.decodeFromString<ServerInfo>(resp.body!!.string())
                    assertEquals("Live4GServerPhone", info.deviceName)
                }
            } finally {
                resolved.bridge?.close()
            }
        } finally {
            signalingServer.stop()
        }
    }

    @Test
    fun `LanSubnetUtils handles slash-22 mesh routers and connection links with cloudId`() {
        val local = InetAddress.getByName("192.168.68.105") as Inet4Address
        val bcast = LanSubnetUtils.computeBroadcast(local, 22)
        assertNotNull(bcast)
        assertEquals("192.168.71.255", bcast.hostAddress)

        val targets = LanSubnetUtils.generateScanTargets(local, 22, priorityGateways = listOf("192.168.68.1"))
        assertEquals("192.168.68.1", targets.first())
        assertTrue("192.168.69.42" in targets, "Must include /22 peer across 3rd octet boundary")

        val link = CloudProtocol.buildConnectionLink("http://192.168.1.50:8080/", "123456", "My Phone", "K7M9P2")
        val parsed = CloudProtocol.parseConnectionLink(link)
        assertNotNull(parsed)
        assertEquals("http://192.168.1.50:8080", parsed.url)
        assertEquals("123456", parsed.pin)
        assertEquals("K7M9P2", parsed.cloudId)
    }

    @Test
    fun `relay tunnel end-to-end upload and download through node relay server`() {
        val relayScript = File("../relay-server/server.js").canonicalFile
        if (!relayScript.exists()) return

        val relayPort = 18789
        val proc = ProcessBuilder("node", relayScript.absolutePath)
            .apply {
                directory(relayScript.parentFile)
                environment()["PORT"] = relayPort.toString()
                redirectErrorStream(true)
            }
            .start()

        val storage = LocalDiskCloudStorage(tempRoot)
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "RelayTestHost",
                    accessPin = pin,
                    allowWrite = true
                )
            }
        )

        var connected = false
        val tunnel = RelayTunnelClient(
            relayBaseUrl = "http://127.0.0.1:$relayPort",
            roomId = "room-e2e",
            handler = handler,
            onStatusChanged = { status, _ ->
                if (status == RelayStatus.CONNECTED) connected = true
            }
        )

        try {
            var relayReady = false
            repeat(30) {
                if (!relayReady) {
                    runCatching {
                        client.newCall(Request.Builder().url("http://127.0.0.1:$relayPort/health").build())
                            .execute().use { if (it.code == 200) relayReady = true }
                    }
                    if (!relayReady) Thread.sleep(100)
                }
            }
            assertTrue(relayReady, "Relay server failed to start")

            tunnel.start()
            repeat(30) {
                if (!connected) Thread.sleep(100)
            }
            assertTrue(connected, "RelayTunnelClient failed to connect to relay server")

            val relayPublicBase = tunnel.publicClientUrl()
            val payload = ByteArray(150_000) { ((it * 7) % 256).toByte() }
            client.newCall(
                Request.Builder()
                    .url("$relayPublicBase/api/upload?path=&name=via_relay.bin")
                    .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                    .post(payload.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(201, resp.code)
            }

            client.newCall(
                Request.Builder()
                    .url("$relayPublicBase/api/download?path=via_relay.bin")
                    .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertContentEquals(payload, resp.body!!.bytes())
            }
        } finally {
            tunnel.stop()
            proc.destroyForcibly()
        }
    }

    @Test
    fun `rename file and folder via api rename endpoint`() {
        val baseUrl = "http://127.0.0.1:${server.actualPort}"
        File(tempRoot, "old_photo.jpg").writeText("jpgdata")

        // Rename file
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/rename?path=old_photo.jpg&name=renamed_photo.jpg")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .post(ByteArray(0).toRequestBody(null))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val item = CloudProtocol.json.decodeFromString<CloudItem>(resp.body!!.string())
            assertEquals("renamed_photo.jpg", item.name)
            assertEquals("renamed_photo.jpg", item.path)
            assertTrue(File(tempRoot, "renamed_photo.jpg").exists())
            assertTrue(!File(tempRoot, "old_photo.jpg").exists())
        }

        // Rename folder
        File(tempRoot, "OldDir").mkdirs()
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/rename?path=OldDir&name=NewDir")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .post(ByteArray(0).toRequestBody(null))
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val item = CloudProtocol.json.decodeFromString<CloudItem>(resp.body!!.string())
            assertEquals("NewDir", item.name)
            assertTrue(item.isDirectory)
            assertTrue(File(tempRoot, "NewDir").isDirectory)
        }

        // Read-only rejection
        allowWrite = false
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/rename?path=NewDir&name=Blocked")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .post(ByteArray(0).toRequestBody(null))
                .build()
        ).execute().use { resp ->
            assertEquals(403, resp.code)
        }
    }

    @Test
    fun `large folder listing uses GZIP compression and decodes all 1500 items`() {
        val bigDir = File(tempRoot, "BigFolder").apply { mkdirs() }
        for (i in 0 until 1500) {
            File(bigDir, "media_%04d.jpg".format(i)).createNewFile()
        }
        val baseUrl = baseUrl()

        // 1) Explicit Accept-Encoding: gzip (bypasses OkHttp auto-gunzip) → verify Content-Encoding: gzip & huge shrinkage
        var rawCompressedBytes = 0
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/files?path=BigFolder")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .addHeader("Accept-Encoding", "gzip")
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("gzip", resp.header("Content-Encoding"))
            rawCompressedBytes = resp.body!!.bytes().size
            assertTrue(rawCompressedBytes in 1..40_000, "Expected compact gzip payload, got $rawCompressedBytes bytes")
        }

        // 2) Normal OkHttp request (transparently sends Accept-Encoding: gzip and decompresses)
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/files?path=BigFolder")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val bodyStr = resp.body!!.string()
            assertTrue(bodyStr.length > rawCompressedBytes * 5, "GZIP should shrink JSON by >5x")
            val parsed = CloudProtocol.json.decodeFromString<FileListResponse>(bodyStr)
            assertEquals("BigFolder", parsed.path)
            assertEquals(1500, parsed.items.size)
            assertEquals(1500, parsed.total)
            assertEquals(false, parsed.hasMore)
        }

        // 3) Paginated request (Page 1 = 150 items, Page 2 = 300 items from server 30s RAM cache)
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/files?path=BigFolder&offset=0&limit=150")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val page1 = CloudProtocol.json.decodeFromString<FileListResponse>(resp.body!!.string())
            assertEquals(150, page1.items.size)
            assertEquals(1500, page1.total)
            assertEquals(0, page1.offset)
            assertTrue(page1.hasMore)
            assertEquals("media_0000.jpg", page1.items.first().name)
        }

        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/files?path=BigFolder&offset=150&limit=300")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val page2 = CloudProtocol.json.decodeFromString<FileListResponse>(resp.body!!.string())
            assertEquals(300, page2.items.size)
            assertEquals(1500, page2.total)
            assertEquals(150, page2.offset)
            assertTrue(page2.hasMore)
            assertEquals("media_0150.jpg", page2.items.first().name)
        }

        // 4) Server-side search across all 1500 items
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/files?path=BigFolder&offset=0&limit=50&q=1499")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            val found = CloudProtocol.json.decodeFromString<FileListResponse>(resp.body!!.string())
            assertEquals(1, found.items.size)
            assertEquals("media_1499.jpg", found.items.first().name)
            assertEquals(1, found.total)
            assertEquals(false, found.hasMore)
        }
    }

    @Test
    fun `direct HTTPS with SHA-256 certificate pinning succeeds and rejects MITM wrong pin`() {
        val identity = TlsCertManager.generateIdentity("SecureHost")
        assertEquals(64, identity.sha256Fingerprint.length)

        val storage = LocalDiskCloudStorage(tempRoot)
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "SecureHost",
                    accessPin = pin,
                    allowWrite = true,
                    tlsCertSha256 = identity.sha256Fingerprint
                )
            }
        )
        val tlsServer = EmbeddedHttpServer(
            port = 0,
            handler = handler,
            sslContext = TlsCertManager.createServerSslContext(identity)
        )
        tlsServer.start()
        try {
            val httpsBase = "https://127.0.0.1:${tlsServer.actualPort}"

            // 1. Pinned client with exact SHA-256 fingerprint -> 200 OK
            val pinnedTls = TlsCertManager.createClientTlsConfig(
                expectedSha256 = identity.sha256Fingerprint,
                allowTofuForPrivateHost = false
            )
            val pinnedClient = OkHttpClient.Builder()
                .sslSocketFactory(pinnedTls.sslSocketFactory, pinnedTls.trustManager)
                .hostnameVerifier(pinnedTls.hostnameVerifier)
                .build()

            pinnedClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/info")
                    .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("nosniff", resp.header("X-Content-Type-Options"))
                assertNull(resp.header("Access-Control-Allow-Origin"))
                val info = CloudProtocol.json.decodeFromString<ServerInfo>(resp.body!!.string())
                assertEquals("SecureHost", info.deviceName)
                assertEquals(identity.sha256Fingerprint, info.tlsCertSha256)
            }

            // 2. Client with WRONG SHA-256 fingerprint (simulated MITM cert swap) -> MUST FAIL!
            val wrongFp = "0".repeat(64)
            val mitmTls = TlsCertManager.createClientTlsConfig(
                expectedSha256 = wrongFp,
                allowTofuForPrivateHost = false
            )
            val mitmClient = OkHttpClient.Builder()
                .sslSocketFactory(mitmTls.sslSocketFactory, mitmTls.trustManager)
                .hostnameVerifier(mitmTls.hostnameVerifier)
                .build()

            assertFailsWith<javax.net.ssl.SSLException> {
                mitmClient.newCall(
                    Request.Builder().url("$httpsBase/api/ping").build()
                ).execute().use { }
            }

            // 3. Connection link preserves TLS fingerprint
            val link = CloudProtocol.buildConnectionLink(
                url = httpsBase,
                pin = pin,
                name = "SecureHost",
                cloudId = "A1B2C3",
                tlsCertSha256 = identity.sha256Fingerprint
            )
            val parsed = CloudProtocol.parseConnectionLink(link)
            assertNotNull(parsed)
            assertEquals(identity.sha256Fingerprint, parsed.tlsCertSha256)
        } finally {
            tlsServer.stop()
        }
    }

    @Test
    fun `brute-force PIN protection triggers HTTP 429 lockout after 5 wrong attempts`() {
        val baseUrl = "http://127.0.0.1:${server.actualPort}"
        repeat(5) {
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/info")
                    .addHeader(CloudProtocol.HEADER_TOKEN, "wrong-$it")
                    .build()
            ).execute().use { resp ->
                assertEquals(401, resp.code)
            }
        }
        // 6th attempt from same IP must be locked out with HTTP 429!
        client.newCall(
            Request.Builder()
                .url("$baseUrl/api/info")
                .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                .build()
        ).execute().use { resp ->
            assertEquals(429, resp.code)
        }
    }

    @Test
    fun `ECDH P-256 PFS session keys match across peers and AES-GCM AAD prevents topic reflection`() {
        val authKey = CloudCrypto.deriveKey("K7M9P2", "84920173")
        val clientKp = CloudCrypto.generateEcdhKeyPair()
        val serverKp = CloudCrypto.generateEcdhKeyPair()
        val session1 = "sess-001"
        val session2 = "sess-002"

        val clientKey1 = CloudCrypto.deriveEcdhSessionKey(clientKp.private, serverKp.public.encoded, authKey, session1)
        val serverKey1 = CloudCrypto.deriveEcdhSessionKey(serverKp.private, clientKp.public.encoded, authKey, session1)
        assertContentEquals(clientKey1.encoded, serverKey1.encoded)

        // Different sessionId -> different Forward-Secret key
        val clientKey2 = CloudCrypto.deriveEcdhSessionKey(clientKp.private, serverKp.public.encoded, authKey, session2)
        assertTrue(!clientKey1.encoded.contentEquals(clientKey2.encoded))

        // AES-GCM AAD mismatch must fail decryption
        val msg = "PocketCloud PFS Secret".toByteArray()
        val ct = CloudCrypto.encryptAesGcm(clientKey1, msg, "pc/v1/s/sess-001/c2s".toByteArray())
        assertContentEquals(msg, CloudCrypto.decryptAesGcm(serverKey1, ct, "pc/v1/s/sess-001/c2s".toByteArray()))
        assertFailsWith<Exception> {
            CloudCrypto.decryptAesGcm(serverKey1, ct, "pc/v1/s/sess-001/s2c".toByteArray())
        }
    }

    @Test
    fun `api files supports sort query parameter with directories first`() {
        val sortDir = File(tempRoot, "SortBox").apply { mkdirs() }
        File(sortDir, "z_folder").apply { mkdirs(); setLastModified(1_000_000L) }
        File(sortDir, "a_folder").apply { mkdirs(); setLastModified(2_000_000L) }
        File(sortDir, "alpha.txt").apply { writeBytes(ByteArray(100)); setLastModified(3_000_000L) }
        File(sortDir, "beta.txt").apply { writeBytes(ByteArray(500)); setLastModified(1_500_000L) }
        File(sortDir, "gamma.txt").apply { writeBytes(ByteArray(20)); setLastModified(5_000_000L) }

        fun listSorted(sort: String): List<String> {
            client.newCall(
                Request.Builder()
                    .url("${baseUrl()}/api/files?path=SortBox&sort=$sort")
                    .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val parsed = CloudProtocol.json.decodeFromString<FileListResponse>(resp.body!!.string())
                return parsed.items.map { it.name }
            }
        }

        assertEquals(listOf("a_folder", "z_folder", "alpha.txt", "beta.txt", "gamma.txt"), listSorted("name_asc"))
        assertEquals(listOf("z_folder", "a_folder", "gamma.txt", "beta.txt", "alpha.txt"), listSorted("name_desc"))
        assertEquals(listOf("a_folder", "z_folder", "gamma.txt", "alpha.txt", "beta.txt"), listSorted("date_desc"))
        assertEquals(listOf("z_folder", "a_folder", "beta.txt", "alpha.txt", "gamma.txt"), listSorted("date_asc"))
        assertEquals(listOf("a_folder", "z_folder", "beta.txt", "alpha.txt", "gamma.txt"), listSorted("size_desc"))
        assertEquals(listOf("a_folder", "z_folder", "gamma.txt", "alpha.txt", "beta.txt"), listSorted("size_asc"))
    }

    @Test
    fun `stopping server pushes shutdown signal to Direct SSE clients and Cloud Tunnel clients`() = runBlocking {
        // 1. Direct HTTP /api/events SSE shutdown signal
        val sseReceived = kotlinx.coroutines.CompletableDeferred<String>()
        val sseThread = Thread {
            runCatching {
                val req = Request.Builder()
                    .url("${baseUrl()}/api/events")
                    .addHeader(CloudProtocol.HEADER_TOKEN, pin)
                    .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val reader = resp.body!!.byteStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("data:")) {
                            val payload = line.substringAfter("data:").trim()
                            if (payload.contains("server_shutdown")) {
                                sseReceived.complete(payload)
                                break
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        kotlinx.coroutines.delay(150L)
        server.stop()
        val ssePayload = kotlinx.coroutines.withTimeout(3000L) { sseReceived.await() }
        assertTrue(ssePayload.contains("server_shutdown"))
        sseThread.join(1000L)

        // 2. Cloud ID E2EE Tunnel server_shutdown signal
        val hub = InMemoryPubSubHub("shutdown-cloud")
        val cloudCode = "S9H8U7"
        val storage = LocalDiskCloudStorage(tempRoot)
        val tunnelHandler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = { CloudServerConfig("ShutdownHost", pin, true) }
        )
        val signalingServer = CloudSignalingServer(
            cloudCodeProvider = { cloudCode },
            pinProvider = { pin },
            deviceNameProvider = { "ShutdownHost" },
            directUrlsProvider = { emptyList() },
            handler = tunnelHandler,
            brokerFactory = { listOf(hub.createClient()) },
            wanIpProvider = { null }
        )
        signalingServer.start()
        kotlinx.coroutines.delay(150L)
        val resolved = CloudClientConnector.connect(
            cloudCode = cloudCode,
            pin = pin,
            brokerFactory = { listOf(hub.createClient()) }
        )
        val bridge = resolved.bridge
        assertNotNull(bridge)
        val tunnelShutdown = kotlinx.coroutines.CompletableDeferred<String>()
        bridge.setOnServerShutdownListener { reason -> tunnelShutdown.complete(reason) }

        signalingServer.stop()
        val reason = kotlinx.coroutines.withTimeout(3000L) { tunnelShutdown.await() }
        assertTrue(reason.isNotBlank())
        bridge.close()
    }
}
