package com.pocketcloud.server

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.CloudRequestHandler
import com.pocketcloud.shared.CloudServerConfig
import com.pocketcloud.shared.CloudStorage
import com.pocketcloud.shared.DiscoveryBeacon
import com.pocketcloud.shared.EmbeddedHttpServer
import com.pocketcloud.shared.OpenFileResult
import com.pocketcloud.shared.PingResponse
import okhttp3.OkHttpClient
import okhttp3.Request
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

@RunWith(AndroidJUnit4::class)
class ServerEmulatorInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityRendersServerUiWithoutCrash() {
        composeRule.onNodeWithText("PocketCloud Server").assertIsDisplayed()
        composeRule.onNodeWithText("โฟลเดอร์ที่แชร์เป็นคลาวด์").assertIsDisplayed()
        composeRule.onNodeWithText("เลือกโฟลเดอร์เพื่อเริ่มใช้งาน").assertIsDisplayed()
    }

    @Test
    fun networkUtilsAndQrCodeWorkOnRealAndroidOs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val interfaces = NetworkUtils.getLocalLanInterfaces(context)
        assertNotNull(interfaces)

        val link = CloudProtocol.buildConnectionLink(
            url = "http://192.168.1.42:8080",
            pin = "123456",
            name = "EmulatorHost",
            cloudId = "K7M9P2"
        )
        val bmp = QrCodeGenerator.generate(link, 400)
        assertNotNull("QR Bitmap must render on Android", bmp)
        assertEquals(400, bmp!!.width)
        assertEquals(400, bmp.height)
    }

    @Test
    fun embeddedServerAndUdpBeaconWorkOnRealAndroidEmulator() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootDir = File(context.cacheDir, "emu_server_root").apply {
            deleteRecursively()
            mkdirs()
        }
        File(rootDir, "hello.txt").writeText("Hello from Android Emulator Server!")

        val storage = object : CloudStorage {
            override fun getRootName(): String = "EmuCloud"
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
            override fun createDirectory(parentRelativePath: String, name: String): CloudItem? = null
            override fun saveFile(
                parentRelativePath: String,
                name: String,
                mimeType: String,
                writer: (OutputStream) -> Long
            ): CloudItem? {
                val f = File(rootDir, name)
                val written = FileOutputStream(f).use { writer(it) }
                return CloudItem(name, name, false, written, f.lastModified(), mimeType)
            }
            override fun delete(relativePath: String): Boolean = File(rootDir, relativePath).delete()
        }

        val handler = CloudRequestHandler(
            storageProvider = { storage },
            configProvider = {
                CloudServerConfig(
                    deviceName = "EmuServer",
                    accessPin = "246810",
                    allowWrite = true
                )
            }
        )

        val tlsIdentity = com.pocketcloud.shared.TlsCertManager.generateIdentity("EmuServer")
        val server = EmbeddedHttpServer(
            port = 0,
            handler = handler,
            sslContext = com.pocketcloud.shared.TlsCertManager.createServerSslContext(tlsIdentity)
        )
        val beacon = LanDiscoveryBeacon(context) {}
        val code = CloudCrypto.generateCloudCode()

        try {
            server.start()
            beacon.start("EmuServer", server.actualPort, code, tlsIdentity.sha256Fingerprint)
            Thread.sleep(300)

            // 1. Verify pinned HTTPS /api/ping on Android loopback (cleartext is disabled in Manifest)
            val tlsConfig = com.pocketcloud.shared.TlsCertManager.createClientTlsConfig(
                expectedSha256 = tlsIdentity.sha256Fingerprint,
                allowTofuForPrivateHost = false
            )
            val okHttp = OkHttpClient.Builder()
                .sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
                .hostnameVerifier(tlsConfig.hostnameVerifier)
                .build()
            okHttp.newCall(
                Request.Builder().url("https://127.0.0.1:${server.actualPort}/api/ping").get().build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val ping = CloudProtocol.json.decodeFromString<PingResponse>(resp.body!!.string())
                assertTrue(ping.ok)
                assertEquals("EmuServer", ping.deviceName)
            }

            // 2. Verify UDP LAN Discovery Beacon responds on Android socket with TLS metadata!
            DatagramSocket().use { probe ->
                probe.soTimeout = 3000
                val probeBytes = CloudProtocol.DISCOVERY_PROBE_TEXT.toByteArray(Charsets.UTF_8)
                probe.send(
                    DatagramPacket(
                        probeBytes,
                        probeBytes.size,
                        InetAddress.getByName("127.0.0.1"),
                        CloudProtocol.DISCOVERY_UDP_PORT
                    )
                )
                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                probe.receive(reply)
                val decoded = CloudProtocol.json.decodeFromString<DiscoveryBeacon>(
                    String(reply.data, reply.offset, reply.length, Charsets.UTF_8)
                )
                assertEquals("PocketCloud", decoded.app)
                assertEquals(server.actualPort, decoded.port)
                assertEquals(code, decoded.cloudId)
                assertTrue(decoded.tls)
                assertEquals(tlsIdentity.sha256Fingerprint, decoded.tlsCertSha256)
            }
        } finally {
            beacon.stop()
            server.stop()
            rootDir.deleteRecursively()
        }
    }
}
