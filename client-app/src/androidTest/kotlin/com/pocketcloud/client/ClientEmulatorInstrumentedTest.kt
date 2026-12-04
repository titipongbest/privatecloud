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
}
