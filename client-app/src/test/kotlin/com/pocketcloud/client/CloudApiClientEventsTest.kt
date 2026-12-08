package com.pocketcloud.client

import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudRequestHandler
import com.pocketcloud.shared.CloudServerConfig
import com.pocketcloud.shared.CloudStorage
import com.pocketcloud.shared.EmbeddedHttpServer
import com.pocketcloud.shared.OpenFileResult
import com.pocketcloud.shared.TlsCertManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream

class CloudApiClientEventsTest {

    private class DummyStorage : CloudStorage {
        override fun getRootName(): String = "TestRoot"
        override fun listFiles(relativePath: String): List<CloudItem> = emptyList()
        override fun getItem(relativePath: String): CloudItem? = null
        override fun openInputStream(relativePath: String): OpenFileResult? = null
        override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = null
        override fun createDirectory(parentRelativePath: String, name: String): CloudItem? = null
        override fun saveFile(
            parentRelativePath: String,
            name: String,
            mimeType: String,
            writer: (OutputStream) -> Long
        ): CloudItem? = null
        override fun delete(relativePath: String): Boolean = false
        override fun rename(relativePath: String, newName: String): CloudItem? = null
    }

    @Test
    fun listenServerEventsReceivesShutdownImmediatelyOverPinnedHttps() = runBlocking {
        val pin = "84920173"
        val identity = TlsCertManager.generateIdentity("EventTestServer")
        val sslContext = TlsCertManager.createServerSslContext(identity)
        val handler = CloudRequestHandler(
            storageProvider = { DummyStorage() },
            configProvider = {
                CloudServerConfig(
                    deviceName = "EventTestServer",
                    accessPin = pin,
                    allowWrite = true,
                    tlsCertSha256 = identity.sha256Fingerprint
                )
            }
        )
        val server = EmbeddedHttpServer(port = 0, handler = handler, sslContext = sslContext)
        server.start()
        try {
            val apiClient = CloudApiClient(
                baseUrl = "https://127.0.0.1:${server.actualPort}",
                accessPin = pin,
                context = null,
                expectedTlsCertSha256 = identity.sha256Fingerprint
            )
            // Verify normal API call succeeds first
            val info = apiClient.getServerInfo()
            assertEquals("EventTestServer", info.deviceName)

            val receivedReason = CompletableDeferred<String>()
            val listenResult = CompletableDeferred<Boolean?>()
            val listenerJob = launch(Dispatchers.IO) {
                val res = apiClient.listenServerEvents { reason ->
                    receivedReason.complete(reason)
                }
                listenResult.complete(res)
            }

            delay(200L)
            server.stop()

            val reason = withTimeout(3000L) { receivedReason.await() }
            val result = withTimeout(3000L) { listenResult.await() }
            assertEquals(true, result)
            assertTrue(reason.isNotBlank())
            listenerJob.join()
        } finally {
            server.stop()
        }
    }
}
