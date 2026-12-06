package com.pocketcloud.client

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.pocketcloud.shared.CloudClientConnector
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.CloudRequestHandler
import com.pocketcloud.shared.CloudServerConfig
import com.pocketcloud.shared.CloudSignalingServer
import com.pocketcloud.shared.CloudStorage
import com.pocketcloud.shared.EmbeddedHttpServer
import com.pocketcloud.shared.InMemoryPubSubHub
import com.pocketcloud.shared.OpenFileResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

@RunWith(AndroidJUnit4::class)
class ClientEmulatorInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityRendersConnectScreenWithQrAndCloudIdUi() {
        composeRule.onNodeWithText("PocketCloud Client").assertIsDisplayed()
        composeRule.onNodeWithText("สแกน QR").assertIsDisplayed()
        composeRule.onNodeWithText("เชื่อมต่อคลาวด์").assertIsDisplayed()
    }

    @Test
    fun qrCodeDecoderRoundTripWorksOnAndroidBitmap() {
        val link = CloudProtocol.buildConnectionLink(
            url = "http://192.168.1.55:8080",
            pin = "987654",
            name = "MyAndroidServer",
            cloudId = "A9B8C7"
        )
        val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 400, 400)
        val bmp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        for (y in 0 until 400) {
            for (x in 0 until 400) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        val decoded = QrCodeDecoder.decodeBitmap(bmp)
        bmp.recycle()
        assertEquals(link, decoded)

        val parsed = CloudProtocol.parseConnectionLink(decoded!!)
        assertNotNull(parsed)
        assertEquals("A9B8C7", parsed!!.cloudId)
        assertEquals("987654", parsed.pin)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun endToEndDirectAndCloudTunnelWithCloudApiClientOnAndroidEmulator() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootDir = File(context.cacheDir, "emu_client_e2e").apply {
            deleteRecursively()
            mkdirs()
        }
        File(rootDir, "readme.txt").writeText("สวัสดี PocketCloud Android Emulator!")

        val storage = object : CloudStorage {
            override fun getRootName(): String = "TestCloudFolder"
            override fun listFiles(relativePath: String): List<CloudItem>? {
                val dir = if (relativePath.isBlank()) rootDir else File(rootDir, relativePath)
                if (!dir.exists() || !dir.isDirectory) return null
                return dir.listFiles()?.map { f ->
                    CloudItem(
                        name = f.name,
                        path = if (relativePath.isBlank()) f.name else "$relativePath/${f.name}",
                        isDirectory = f.isDirectory,
                        size = if (f.isDirectory) 0L else f.length(),
                        lastModified = f.lastModified(),
                        mimeType = if (f.isDirectory) "inode/directory" else CloudProtocol.guessMimeType(f.name)
                    )
                } ?: emptyList()
            }
            override fun getItem(relativePath: String): CloudItem? = null
            override fun openInputStream(relativePath: String): OpenFileResult? {
                val f = File(rootDir, relativePath)
                if (!f.exists() || f.isDirectory) return null
                return OpenFileResult(
                    CloudItem(f.name, relativePath, false, f.length(), f.lastModified(), "text/plain"),
                    FileInputStream(f)
                )
            }
            override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = null
            override fun createDirectory(parentRelativePath: String, name: String): CloudItem? {
                val dir = File(if (parentRelativePath.isBlank()) rootDir else File(rootDir, parentRelativePath), name)
                if (!dir.exists() && !dir.mkdirs()) return null
                val path = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
                return CloudItem(name, path, true, 0L, dir.lastModified(), "inode/directory")
            }
            override fun saveFile(
                parentRelativePath: String,
                name: String,
                mimeType: String,
                writer: (OutputStream) -> Long
            ): CloudItem? {
                val target = File(if (parentRelativePath.isBlank()) rootDir else File(rootDir, parentRelativePath), name)
                val written = FileOutputStream(target).use { writer(it) }
                val path = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
                return CloudItem(name, path, false, written, target.lastModified(), mimeType)
            }
            override fun delete(relativePath: String): Boolean = File(rootDir, relativePath).deleteRecursively()
        }

        val pin = "778899"
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = { CloudServerConfig("EmulatorHost", pin, allowWrite = true) }
        )

        // Part 1: Direct HTTP via CloudApiClient + LanNetworkRouter SocketFactory on Android
        val httpServer = EmbeddedHttpServer(port = CloudProtocol.DEFAULT_PORT, handler = handler)
        val discovery = NsdDiscoveryManager(context)
        try {
            httpServer.start()
            val directClient = CloudApiClient("http://127.0.0.1:${httpServer.actualPort}", pin, context)
            val info = directClient.getServerInfo()
            assertEquals("EmulatorHost", info.deviceName)
            assertEquals("TestCloudFolder", info.rootFolderName)

            val createdDir = directClient.createFolder("", "Photos")
            assertEquals("Photos", createdDir.path)

            val list = directClient.listFiles("")
            assertTrue(list.items.any { it.name == "Photos" && it.isDirectory })
            assertTrue(list.items.any { it.name == "readme.txt" })

            val preview = directClient.fetchTextPreview("readme.txt")
            assertEquals("สวัสดี PocketCloud Android Emulator!", preview)

            // Verify buildStreamUrl + HTTP 206 Partial Content Range streaming with streamHttpClient & Media3 OkHttpDataSource
            val streamUrl = directClient.buildStreamUrl("readme.txt")
            val rangeReq = okhttp3.Request.Builder()
                .url(streamUrl)
                .header("Range", "bytes=0-15")
                .build()
            directClient.streamHttpClient.newCall(rangeReq).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes", resp.header("Accept-Ranges"))
                val chunk = resp.body?.bytes()
                assertNotNull(chunk)
                assertEquals(16, chunk!!.size)
            }
            val dataSourceFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(directClient.streamHttpClient)
                .setDefaultRequestProperties(directClient.defaultAuthHeaders())
            assertNotNull(dataSourceFactory.createDataSource())

            // Verify NsdDiscoveryManager finds the running server on port 8080/8081 on Android Emulator!
            discovery.startDiscovery()
            var discovered = false
            repeat(80) {
                if (discovery.servers.value.any { it.serviceName == "EmulatorHost" }) {
                    discovered = true
                    return@repeat
                }
                delay(150)
            }
            assertTrue("NsdDiscoveryManager must discover running server on Android Emulator", discovered)
        } finally {
            discovery.release()
            httpServer.stop()
        }

        // Part 2: E2EE Cloud ID Tunnel + LocalLoopbackHttpBridge + CloudApiClient on Android!
        val hub = InMemoryPubSubHub("emu-hub")
        val cloudCode = CloudCrypto.generateCloudCode()
        var cloudUp = false
        val signaling = CloudSignalingServer(
            cloudCodeProvider = { cloudCode },
            pinProvider = { pin },
            deviceNameProvider = { "EmulatorCloudHost" },
            directUrlsProvider = { emptyList() },
            handler = handler,
            brokerFactory = { listOf(hub.createClient()) },
            wanIpProvider = { "203.0.113.5" },
            onStatusChanged = { online, _ -> cloudUp = online }
        )
        signaling.start()
        try {
            repeat(20) { if (!cloudUp) delay(50) }
            assertTrue(cloudUp)

            val resolved = CloudClientConnector.connect(
                cloudCode = cloudCode,
                pin = pin,
                brokerFactory = { listOf(hub.createClient()) }
            )
            try {
                val tunnelClient = CloudApiClient(resolved.httpBaseUrl, pin, context)
                val info = tunnelClient.getServerInfo()
                assertEquals("EmulatorHost", info.deviceName)

                // Verify Range 206 streaming works over E2EE Cloud ID Tunnel too!
                val tunnelRangeReq = okhttp3.Request.Builder()
                    .url(tunnelClient.buildStreamUrl("readme.txt"))
                    .header("Range", "bytes=0-7")
                    .build()
                tunnelClient.streamHttpClient.newCall(tunnelRangeReq).execute().use { resp ->
                    assertEquals(206, resp.code)
                    assertEquals(8, resp.body?.bytes()?.size)
                }

                val cached = tunnelClient.downloadToCache(
                    context,
                    CloudItem("readme.txt", "readme.txt", false, 0L, 0L, "text/plain")
                )
                assertEquals("สวัสดี PocketCloud Android Emulator!", cached.readText())
            } finally {
                resolved.bridge?.close()
            }
        } finally {
            signaling.stop()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun documentsProviderFullSafReadWriteCreateDeleteWorksOnAndroidEmulator() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootDir = File(context.cacheDir, "emu_saf_provider_e2e").apply {
            deleteRecursively()
            mkdirs()
        }
        File(rootDir, "hello.txt").writeText("Hello from PocketCloud SAF Provider!")

        val storage = object : com.pocketcloud.shared.CloudStorage {
            override fun getRootName(): String = "SafCloudRoot"
            override fun listFiles(relativePath: String): List<CloudItem>? {
                val dir = if (relativePath.isBlank()) rootDir else File(rootDir, relativePath)
                if (!dir.exists() || !dir.isDirectory) return null
                return dir.listFiles()?.map { f ->
                    CloudItem(
                        name = f.name,
                        path = if (relativePath.isBlank()) f.name else "$relativePath/${f.name}",
                        isDirectory = f.isDirectory,
                        size = if (f.isDirectory) 0L else f.length(),
                        lastModified = f.lastModified(),
                        mimeType = if (f.isDirectory) "inode/directory" else CloudProtocol.guessMimeType(f.name)
                    )
                } ?: emptyList()
            }
            override fun getItem(relativePath: String): CloudItem? {
                val f = File(rootDir, relativePath)
                if (!f.exists()) return null
                return CloudItem(
                    name = f.name,
                    path = relativePath,
                    isDirectory = f.isDirectory,
                    size = if (f.isDirectory) 0L else f.length(),
                    lastModified = f.lastModified(),
                    mimeType = if (f.isDirectory) "inode/directory" else CloudProtocol.guessMimeType(f.name)
                )
            }
            override fun openInputStream(relativePath: String): OpenFileResult? {
                val f = File(rootDir, relativePath)
                if (!f.exists() || f.isDirectory) return null
                return OpenFileResult(
                    CloudItem(f.name, relativePath, false, f.length(), f.lastModified(), CloudProtocol.guessMimeType(f.name)),
                    FileInputStream(f)
                )
            }
            override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = null
            override fun createDirectory(parentRelativePath: String, name: String): CloudItem? {
                val dir = File(if (parentRelativePath.isBlank()) rootDir else File(rootDir, parentRelativePath), name)
                if (!dir.exists() && !dir.mkdirs()) return null
                val path = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
                return CloudItem(name, path, true, 0L, dir.lastModified(), "inode/directory")
            }
            override fun saveFile(
                parentRelativePath: String,
                name: String,
                mimeType: String,
                writer: (OutputStream) -> Long
            ): CloudItem? {
                val target = File(if (parentRelativePath.isBlank()) rootDir else File(rootDir, parentRelativePath), name)
                val written = FileOutputStream(target).use { writer(it) }
                val path = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
                return CloudItem(name, path, false, written, target.lastModified(), mimeType)
            }
            override fun delete(relativePath: String): Boolean = File(rootDir, relativePath).deleteRecursively()
        }

        val pin = "445566"
        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = { CloudServerConfig("SafEmuHost", pin, allowWrite = true) }
        )
        val httpServer = EmbeddedHttpServer(port = 0, handler = handler)
        val store = SavedServersStore(context)
        var savedAddr = ""
        try {
            httpServer.start()
            savedAddr = "http://127.0.0.1:${httpServer.actualPort}"
            val savedServer = SavedServer(
                address = savedAddr,
                pin = pin,
                deviceName = "SafEmuHost",
                rootFolderName = "SafCloudRoot"
            )
            store.save(savedServer)

            val provider = PocketCloudDocumentsProvider()
            val providerInfo = android.content.pm.ProviderInfo().apply {
                authority = PocketCloudDocumentsProvider.authority(context)
                exported = true
                grantUriPermissions = true
                readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            }
            provider.attachInfo(context, providerInfo)

            val expectedRootId = CloudSessionPool.rootIdFor(savedServer)
            val rootDocId = PocketCloudDocumentsProvider.encodeDocId(expectedRootId, "")

            // 0. Disconnected saved server must NOT appear in system Files queryRoots
            CloudSessionPool.unmountRoot(context, expectedRootId)
            provider.queryRoots(null).use { cursor ->
                val idIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Root.COLUMN_ROOT_ID)
                while (cursor.moveToNext()) {
                    assertTrue(
                        "Disconnected server must not appear in queryRoots",
                        cursor.getString(idIdx) != expectedRootId
                    )
                }
            }

            // 1. Connected/mounted server appears in queryRoots
            CloudSessionPool.markRootMounted(context, expectedRootId, exclusive = true)
            provider.queryRoots(null).use { cursor ->
                var foundRoot = false
                val idIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Root.COLUMN_ROOT_ID)
                while (cursor.moveToNext()) {
                    if (cursor.getString(idIdx) == expectedRootId) {
                        foundRoot = true
                        break
                    }
                }
                assertTrue("PocketCloud root must appear in queryRoots", foundRoot)
            }

            // 2. queryChildDocuments lists existing cloud files
            provider.queryChildDocuments(rootDocId, null, null as String?).use { cursor ->
                val names = mutableListOf<String>()
                val nameIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    names.add(cursor.getString(nameIdx))
                }
                assertTrue("Existing hello.txt must appear in SAF listing", "hello.txt" in names)
            }

            // 3. Streaming read via openDocument("r") -> StorageManager.openProxyFileDescriptor + HTTP 206 Range
            val helloDocId = PocketCloudDocumentsProvider.encodeDocId(expectedRootId, "hello.txt")
            provider.openDocument(helloDocId, "r", null).use { pfd ->
                val text = FileInputStream(pfd.fileDescriptor).bufferedReader().use { it.readText() }
                assertEquals("Hello from PocketCloud SAF Provider!", text)
            }

            // 4. Create subfolder + create file + write bytes + read back + delete
            val newDirId = provider.createDocument(
                rootDocId,
                android.provider.DocumentsContract.Document.MIME_TYPE_DIR,
                "DocsFromFiles"
            )
            assertTrue(provider.isChildDocument(rootDocId, newDirId))

            val newFileId = provider.createDocument(newDirId, "text/plain", "note.txt")
            val payload = "Saved directly via Android System Files SAF!"
            provider.openDocument(newFileId, "wt", null).use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }

            // Wait briefly for ParcelFileDescriptor close-listener upload to complete
            var uploadedOnServer = false
            repeat(30) {
                val f = File(rootDir, "DocsFromFiles/note.txt")
                if (f.exists() && f.readText() == payload) {
                    uploadedOnServer = true
                    return@repeat
                }
                delay(100)
            }
            assertTrue("Staged write must upload to server on close", uploadedOnServer)

            // Read back through streaming proxy descriptor
            provider.openDocument(newFileId, "r", null).use { pfd ->
                val readBack = FileInputStream(pfd.fileDescriptor).bufferedReader().use { it.readText() }
                assertEquals(payload, readBack)
            }

            // 5. Delete via SAF deleteDocument
            provider.deleteDocument(newFileId)
            assertTrue("Deleted file must be removed from server", !File(rootDir, "DocsFromFiles/note.txt").exists())

            provider.shutdown()
        } finally {
            if (savedAddr.isNotBlank()) store.remove(savedAddr)
            CloudSessionPool.closeAllPoolOwned()
            httpServer.stop()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun unifiedFileCacheSharesBetweenClientAndSafAndRespectsSizeLimit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        CloudFileCacheManager.clearAllCaches(context)
        try {
            // 1. Configure 2 MB cache limit and verify persistence
            CloudFileCacheManager.setMaxCacheMb(context, 2)
            assertEquals(2, CloudFileCacheManager.getMaxCacheMb(context))
            assertTrue(CloudFileCacheManager.isEnabled(context))

            val rootId = "cid_TESTCACHE"
            val sampleBytes = ByteArray(256 * 1024) { (it % 251).toByte() }
            val lm = 1_700_000_000_000L

            // 2. Store complete file (simulating Client preview / Open With) -> lookup hits identically
            val cached = CloudFileCacheManager.putCompleteBytes(
                context = context,
                rootId = rootId,
                relativePath = "Movies/demo.mp4",
                fileName = "demo.mp4",
                fileSize = sampleBytes.size.toLong(),
                lastModified = lm,
                bytes = sampleBytes
            )
            assertNotNull(cached)
            val hitExact = CloudFileCacheManager.getCompleteFile(context, rootId, "Movies/demo.mp4", sampleBytes.size.toLong(), lm)
            assertNotNull("Exact key lookup must hit cached file", hitExact)
            assertEquals(sampleBytes.size.toLong(), hitExact!!.length())

            // Cold SAF lookup without lastModified (lastModified = 0L) must STILL hit the exact same file!
            val hitColdSaf = CloudFileCacheManager.getCompleteFile(context, rootId, "Movies/demo.mp4", sampleBytes.size.toLong(), 0L)
            assertNotNull("Cold SAF lookup without lastModified must hit cached file", hitColdSaf)

            // 3. Block cache (512 KB aligned chunks shared by BestSpace/SAF and Media3 ExoPlayer)
            val blockKey = CloudFileCacheManager.buildKeyHash(rootId, "Videos/big.mkv", 2_000_000L, lm)
            val block0 = ByteArray(512 * 1024) { ((it * 3) % 256).toByte() }
            CloudFileCacheManager.writeBlock(context, blockKey, rootId, "Videos/big.mkv", 2_000_000L, 0L, block0)
            val readBack = CloudFileCacheManager.readBlock(context, blockKey, 0L)
            assertNotNull(readBack)
            assertEquals(block0.size, readBack!!.size)

            // 4. Shrinking cache limit to 1 MB must evict older entries below limit
            val block1 = ByteArray(512 * 1024) { ((it * 5) % 256).toByte() }
            val block2 = ByteArray(512 * 1024) { ((it * 7) % 256).toByte() }
            CloudFileCacheManager.writeBlock(context, blockKey, rootId, "Videos/big.mkv", 2_000_000L, 1L, block1)
            CloudFileCacheManager.writeBlock(context, blockKey, rootId, "Videos/big.mkv", 2_000_000L, 2L, block2)
            CloudFileCacheManager.setMaxCacheMb(context, 1)
            val statsAfterTrim = CloudFileCacheManager.getStats(context)
            assertTrue(
                "Cache usage (${statsAfterTrim.usedFileCacheBytes}) must be trimmed to <= 1 MB",
                statsAfterTrim.usedFileCacheBytes <= 1024L * 1024L
            )

            // 5. Setting limit to 0 MB disables and clears cache immediately
            CloudFileCacheManager.setMaxCacheMb(context, 0)
            assertEquals(0L, CloudFileCacheManager.getStats(context).usedFileCacheBytes)
        } finally {
            CloudFileCacheManager.setMaxCacheMb(context, CloudFileCacheManager.DEFAULT_MAX_CACHE_MB)
            CloudFileCacheManager.clearAllCaches(context)
        }
    }
}
