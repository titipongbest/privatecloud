package com.pocketcloud.client

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.pocketcloud.shared.ApiMessage
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.FileListResponse
import com.pocketcloud.shared.LanSubnetUtils
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class CloudApiException(message: String, val code: Int = 0) : IOException(message)

class CloudApiClient(
    baseUrl: String,
    private val accessPin: String,
    context: Context? = null,
    connectTimeoutSec: Long = 10L,
    expectedTlsCertSha256: String = ""
) {
    val normalizedBaseUrl: String = normalizeBaseUrl(baseUrl)
    val expectedCertSha256: String = com.pocketcloud.shared.TlsCertManager.normalizeFingerprint(expectedTlsCertSha256)

    @Volatile
    var observedCertSha256: String = this.expectedCertSha256
        private set

    private val okHttp: OkHttpClient = run {
        val host = runCatching { java.net.URI(normalizedBaseUrl).host.orEmpty() }.getOrDefault("")
        val allowTofu = com.pocketcloud.shared.TlsCertManager.isPrivateOrLocalHost(host)
        val tlsConfig = com.pocketcloud.shared.TlsCertManager.createClientTlsConfig(
            expectedSha256 = expectedCertSha256,
            allowTofuForPrivateHost = allowTofu,
            onObservedFingerprint = { fp -> observedCertSha256 = fp }
        )
        OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 16
                    maxRequestsPerHost = 6
                }
            )
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .proxySelector(LanNetworkRouter.directLanProxySelector)
            .sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
            .hostnameVerifier(tlsConfig.hostnameVerifier)
            .apply {
                if (context != null) {
                    socketFactory(LanNetworkRouter.createSocketFactory(context))
                    dns(LanNetworkRouter.createWifiAwareDns(context))
                }
            }
            .build()
    }

    private val eventOkHttp: OkHttpClient by lazy {
        okHttp.newBuilder()
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Subscribes to Server-Sent Events (/api/events) on Direct HTTPS / LAN connections.
     * Returns true when server_shutdown was received, null if unsupported (404/401/405),
     * or false if the stream ended without a shutdown event (transient drop -> retry).
     */
    suspend fun listenServerEvents(onServerShutdown: (String) -> Unit): Boolean? = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/events")
            .header("Accept", "text/event-stream")
            .get()
            .build()
        val call = eventOkHttp.newCall(req)
        val completionHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            ?.invokeOnCompletion { call.cancel() }
        try {
            val resp = suspendCancellableCoroutine<Response> { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response)
                        } else {
                            response.close()
                        }
                    }
                })
            }
            resp.use { r ->
                if (r.code == 404 || r.code == 405 || r.code == 401 || r.code == 403) {
                    return@withContext null
                }
                if (!r.isSuccessful) {
                    throw CloudApiException("Event stream HTTP ${r.code}", r.code)
                }
                val body = r.body ?: return@withContext false
                val reader = body.byteStream().bufferedReader(Charsets.UTF_8)
                var currentEvent = ""
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> {
                            currentEvent = line.substringAfter("event:").trim()
                        }
                        line.startsWith("data:") -> {
                            val payload = line.substringAfter("data:").trim()
                            val parsed = runCatching {
                                CloudProtocol.json.decodeFromString<com.pocketcloud.shared.ServerEventPayload>(payload)
                            }.getOrNull()
                            if (parsed?.type == "server_shutdown" || currentEvent == "shutdown") {
                                onServerShutdown(
                                    parsed?.message?.ifBlank { "เซิร์ฟเวอร์ปิดการทำงานแล้ว" }
                                        ?: "เซิร์ฟเวอร์ปิดการทำงานแล้ว"
                                )
                                return@withContext true
                            }
                        }
                        line.isBlank() -> {
                            currentEvent = ""
                        }
                    }
                }
                false
            }
        } finally {
            completionHandle?.dispose()
            call.cancel()
        }
    }

    private suspend fun executeCancellable(client: OkHttpClient, req: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }

    companion object {
        fun normalizeBaseUrl(raw: String): String {
            var trimmed = raw.trim().trimEnd('/')
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed = "https://$trimmed"
            }
            // If user typed a bare IPv4 like "192.168.1.42" without :port or /path,
            // append default PocketCloud port 8080 so it doesn't hit port 443/80 Connection Refused!
            val scheme = if (trimmed.startsWith("https://", ignoreCase = true)) "https" else "http"
            val hostPart = trimmed.substring(scheme.length + 3)
            if (!hostPart.contains('/') && !hostPart.contains(':') && LanSubnetUtils.parseIpv4ToInt(hostPart) != null) {
                return "$scheme://$hostPart:${CloudProtocol.DEFAULT_PORT}"
            }
            return trimmed
        }
    }

    val streamHttpClient: OkHttpClient by lazy {
        okHttp.newBuilder()
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun buildStreamUrl(relativePath: String): String {
        val encodedPath = CloudProtocol.urlEncode(relativePath)
        val tokenSuffix = if (accessPin.isNotBlank()) {
            "&token=${CloudProtocol.urlEncode(accessPin)}"
        } else {
            ""
        }
        return "$normalizedBaseUrl/api/download?path=$encodedPath$tokenSuffix"
    }

    fun defaultAuthHeaders(): Map<String, String> =
        if (accessPin.isNotBlank()) {
            mapOf(CloudProtocol.HEADER_TOKEN to CloudProtocol.urlEncode(accessPin))
        } else {
            emptyMap()
        }

    private fun requestBuilder(endpoint: String): Request.Builder {
        val builder = Request.Builder().url("$normalizedBaseUrl$endpoint")
        if (accessPin.isNotBlank()) {
            builder.addHeader(CloudProtocol.HEADER_TOKEN, CloudProtocol.urlEncode(accessPin))
        }
        return builder
    }

    private fun parseError(code: Int, body: String?): CloudApiException {
        val msg = body?.let {
            runCatching { CloudProtocol.json.decodeFromString<ApiMessage>(it).message }.getOrNull()
        } ?: when (code) {
            401 -> "รหัส PIN ไม่ถูกต้อง"
            403 -> "เซิร์ฟเวอร์ไม่อนุญาตให้แก้ไขไฟล์ (โหมดอ่านอย่างเดียว)"
            404 -> "ไม่พบไฟล์หรือโฟลเดอร์"
            429 -> "ใส่รหัส PIN ผิดหลายครั้งเกินไป กรุณารอ 60 วินาทีแล้วลองใหม่"
            502, 503, 504 -> "เซิร์ฟเวอร์ปลายทางออฟไลน์หรือไม่ตอบสนอง"
            else -> "เกิดข้อผิดพลาดจากเซิร์ฟเวอร์ (HTTP $code)"
        }
        return CloudApiException(msg, code)
    }

    suspend fun getServerInfo(): ServerInfo = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/info").get().build()
        executeCancellable(okHttp, req).use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun listFiles(
        relativePath: String,
        offset: Int = 0,
        limit: Int = 0,
        query: String = "",
        sort: String = "",
        forceRefresh: Boolean = false
    ): FileListResponse = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(relativePath)
        val url = buildString {
            append("/api/files?path=").append(encoded)
            if (offset > 0) append("&offset=").append(offset)
            if (limit > 0) append("&limit=").append(limit)
            if (query.isNotBlank()) append("&q=").append(CloudProtocol.urlEncode(query.trim()))
            if (sort.isNotBlank() && sort != "name_asc") append("&sort=").append(CloudProtocol.urlEncode(sort))
            if (forceRefresh) append("&refresh=1")
        }
        val req = requestBuilder(url).get().build()
        executeCancellable(okHttp, req).use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) {
                throw parseError(resp.code, body?.string())
            }
            body.byteStream().buffered(32 * 1024).use { stream ->
                CloudProtocol.json.decodeFromStream<FileListResponse>(stream)
            }
        }
    }

    private val thumbnailHttpClient: OkHttpClient by lazy {
        okHttp.newBuilder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 8
                    maxRequestsPerHost = 3
                }
            )
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    /** ยกเลิกคำขอรูปย่อที่ค้างอยู่ทั้งหมดทันทีเมื่อผู้ใช้กดเปลี่ยนโฟลเดอร์ เพื่อไม่ให้แย่งแบนด์วิดท์กับ /api/files */
    fun cancelPendingThumbnails() {
        runCatching { thumbnailHttpClient.dispatcher.cancelAll() }
    }

    suspend fun fetchThumbnailBytes(relativePath: String, maxDim: Int = 160): ByteArray? = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/thumbnail?path=$encoded&size=$maxDim").get().build()
        val client = if (maxDim <= 360) thumbnailHttpClient else okHttp
        executeCancellable(client, req).use { resp ->
            if (resp.code == 404 || resp.code == 415 || resp.code == 400) {
                return@use null
            }
            if (!resp.isSuccessful) {
                throw parseError(resp.code, resp.body?.string())
            }
            resp.body?.bytes()
        }
    }

    suspend fun fetchThumbnail(relativePath: String, maxDim: Int = 160): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = fetchThumbnailBytes(relativePath, maxDim) ?: return@withContext null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    suspend fun headFileSize(relativePath: String): Long? = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/download?path=$encoded").head().build()
        okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw parseError(resp.code, resp.body?.string())
            }
            resp.header("Content-Length")?.toLongOrNull()
        }
    }

    suspend fun readRange(relativePath: String, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        if (length <= 0) return@withContext ByteArray(0)
        val safeOffset = offset.coerceAtLeast(0L)
        val end = safeOffset + length.toLong() - 1L
        val encoded = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/download?path=$encoded")
            .addHeader("Range", "bytes=$safeOffset-$end")
            .get()
            .build()
        okHttp.newCall(req).execute().use { resp ->
            if (resp.code == 416) {
                return@use ByteArray(0)
            }
            if (!resp.isSuccessful && resp.code != 206) {
                throw parseError(resp.code, resp.body?.string())
            }
            val bytes = resp.body?.bytes() ?: return@use ByteArray(0)
            if (resp.code == 206) {
                bytes
            } else {
                // Server returned 200 OK full body: slice requested window safely
                if (safeOffset >= bytes.size) return@use ByteArray(0)
                val startIdx = safeOffset.toInt()
                val endIdx = minOf(bytes.size, startIdx + length)
                bytes.copyOfRange(startIdx, endIdx)
            }
        }
    }

    suspend fun downloadToFile(relativePath: String, destFile: File): Long = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/download?path=$encoded").get().build()
        okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw parseError(resp.code, resp.body?.string())
            }
            val body = resp.body ?: throw CloudApiException("ไม่พบข้อมูลไฟล์")
            var written = 0L
            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        written += read
                    }
                    output.flush()
                }
            }
            written
        }
    }

    suspend fun uploadFile(
        parentPath: String,
        fileName: String,
        mimeType: String,
        sourceFile: File
    ): CloudItem = withContext(Dispatchers.IO) {
        val safeName = CloudProtocol.sanitizeFileName(fileName)
        val effectiveMime = mimeType.ifBlank { CloudProtocol.guessMimeType(safeName) }
        val encodedPath = CloudProtocol.urlEncode(parentPath)
        val encodedName = CloudProtocol.urlEncode(safeName)
        val fileLen = sourceFile.length()

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = effectiveMime.toMediaTypeOrNull()
            override fun contentLength(): Long = fileLen
            override fun writeTo(sink: BufferedSink) {
                sourceFile.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        sink.write(buf, 0, read)
                    }
                    sink.flush()
                }
            }
        }

        val req = requestBuilder("/api/upload?path=$encodedPath&name=$encodedName")
            .post(streamingBody)
            .build()
        okHttp.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }

    suspend fun uploadBytes(
        parentPath: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): CloudItem = withContext(Dispatchers.IO) {
        val safeName = CloudProtocol.sanitizeFileName(fileName)
        val effectiveMime = mimeType.ifBlank { CloudProtocol.guessMimeType(safeName) }
        val encodedPath = CloudProtocol.urlEncode(parentPath)
        val encodedName = CloudProtocol.urlEncode(safeName)

        val body = bytes.toRequestBody(effectiveMime.toMediaTypeOrNull())
        val req = requestBuilder("/api/upload?path=$encodedPath&name=$encodedName")
            .post(body)
            .build()
        okHttp.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }

    suspend fun fetchTextPreview(relativePath: String, maxBytes: Int = 256 * 1024): String =
        withContext(Dispatchers.IO) {
            val encoded = CloudProtocol.urlEncode(relativePath)
            val req = requestBuilder("/api/download?path=$encoded")
                .addHeader("Range", "bytes=0-${maxBytes - 1}")
                .get()
                .build()
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    throw parseError(resp.code, resp.body?.string())
                }
                val stream = resp.body?.byteStream() ?: return@use ""
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var remaining = maxBytes
                while (remaining > 0) {
                    val read = stream.read(buf, 0, minOf(buf.size, remaining))
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
                out.toByteArray().toString(Charsets.UTF_8)
            }
        }

    suspend fun fetchImagePreviewBytes(relativePath: String): Pair<ByteArray, Boolean>? = withContext(Dispatchers.IO) {
        // Request server-downsampled 1440px JPEG preview first (fast over Wi-Fi & 4G/5G Tunnel).
        val thumbBytes = fetchThumbnailBytes(relativePath, maxDim = 1440)
        if (thumbBytes != null && thumbBytes.isNotEmpty()) {
            return@withContext thumbBytes to false
        }
        val encoded = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/download?path=$encoded").get().build()
        okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw parseError(resp.code, resp.body?.string())
            }
            val bytes = resp.body?.bytes() ?: return@use null
            bytes to true
        }
    }

    suspend fun fetchImagePreview(relativePath: String): Bitmap? = withContext(Dispatchers.IO) {
        val pair = fetchImagePreviewBytes(relativePath) ?: return@withContext null
        decodeSampledBitmap(pair.first, maxDim = 1920)
    }

    fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int = 1920): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun decodeSampledBitmapFromFile(file: File, maxDim: Int = 1920): Bitmap? {
        if (!file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    suspend fun downloadToCache(
        context: Context,
        item: CloudItem,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(item.path)
        val req = requestBuilder("/api/download?path=$encoded").get().build()
        val cacheDir = File(context.cacheDir, "cloud_downloads").apply { mkdirs() }
        val safeName = CloudProtocol.sanitizeFileName(item.name)
        val destFile = File(cacheDir, safeName)

        try {
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw parseError(resp.code, resp.body?.string())
                }
                val body = resp.body ?: throw CloudApiException("ไม่พบข้อมูลไฟล์")
                val total = body.contentLength().takeIf { it > 0 } ?: item.size
                body.byteStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var downloaded = 0L
                        var lastReport = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 100L) {
                                lastReport = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.flush()
                        onProgress(downloaded, total)
                    }
                }
            }
            destFile
        } catch (t: Throwable) {
            runCatching { destFile.delete() }
            throw t
        }
    }

    suspend fun downloadToPublicDownloads(
        context: Context,
        item: CloudItem,
        relativeSubDir: String = "",
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): String = withContext(Dispatchers.IO) {
        val encoded = CloudProtocol.urlEncode(item.path)
        val req = requestBuilder("/api/download?path=$encoded").get().build()
        val safeDisplayName = CloudProtocol.sanitizeFileName(item.name)
        val cleanSubDir = relativeSubDir
            .split('/')
            .map { CloudProtocol.sanitizeFileName(it) }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")

        okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw parseError(resp.code, resp.body?.string())
            }
            val body = resp.body ?: throw CloudApiException("ไม่พบข้อมูลไฟล์")
            val total = body.contentLength().takeIf { it > 0 } ?: item.size
            val mime = item.mimeType.ifBlank { CloudProtocol.guessMimeType(item.name) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relDir = if (cleanSubDir.isEmpty()) {
                    "${Environment.DIRECTORY_DOWNLOADS}/PocketCloud"
                } else {
                    "${Environment.DIRECTORY_DOWNLOADS}/PocketCloud/$cleanSubDir"
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeDisplayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, relDir)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw CloudApiException("ไม่สามารถสร้างไฟล์ในโฟลเดอร์ Downloads ได้")
                try {
                    resolver.openOutputStream(uri)?.use { output ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var downloaded = 0L
                            var lastReport = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= 100L) {
                                    lastReport = now
                                    onProgress(downloaded, total)
                                }
                            }
                            output.flush()
                            onProgress(downloaded, total)
                        }
                    } ?: throw CloudApiException("ไม่สามารถเขียนไฟล์ได้")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                if (cleanSubDir.isEmpty()) "Downloads/PocketCloud/$safeDisplayName"
                else "Downloads/PocketCloud/$cleanSubDir/$safeDisplayName"
            } else {
                @Suppress("DEPRECATION")
                val baseDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "PocketCloud"
                )
                val dir = if (cleanSubDir.isEmpty()) baseDir else File(baseDir, cleanSubDir)
                dir.mkdirs()
                val outFile = File(dir, safeDisplayName)
                try {
                    FileOutputStream(outFile).use { output ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var downloaded = 0L
                            var lastReport = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= 100L) {
                                    lastReport = now
                                    onProgress(downloaded, total)
                                }
                            }
                            output.flush()
                            onProgress(downloaded, total)
                        }
                    }
                    MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mime), null)
                } catch (e: Exception) {
                    runCatching { outFile.delete() }
                    throw e
                }
                outFile.absolutePath
            }
        }
    }

    suspend fun createFolder(parentPath: String, name: String): CloudItem =
        withContext(Dispatchers.IO) {
            val encodedPath = CloudProtocol.urlEncode(parentPath)
            val encodedName = CloudProtocol.urlEncode(name)
            val req = requestBuilder("/api/mkdir?path=$encodedPath&name=$encodedName")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            okHttp.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string()
                if (!resp.isSuccessful || bodyStr == null) {
                    throw parseError(resp.code, bodyStr)
                }
                CloudProtocol.json.decodeFromString(bodyStr)
            }
        }

    suspend fun uploadUri(
        context: Context,
        parentPath: String,
        sourceUri: Uri,
        overrideName: String? = null,
        overrideSize: Long = -1L,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): CloudItem = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var fileName = overrideName?.takeIf { it.isNotBlank() } ?: "upload_${System.currentTimeMillis()}"
        var fileSize = overrideSize

        if (overrideName.isNullOrBlank() || fileSize < 0L) {
            runCatching {
                resolver.query(sourceUri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (overrideName.isNullOrBlank() && nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                            }
                            if (fileSize < 0L && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                fileSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
            }
        }

        if (fileSize < 0L) {
            runCatching {
                resolver.openAssetFileDescriptor(sourceUri, "r")?.use { afd ->
                    if (afd.length >= 0L) fileSize = afd.length
                }
            }
        }

        val safeName = CloudProtocol.sanitizeFileName(fileName)
        val mime = resolver.getType(sourceUri) ?: CloudProtocol.guessMimeType(safeName)
        val encodedPath = CloudProtocol.urlEncode(parentPath)
        val encodedName = CloudProtocol.urlEncode(safeName)

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
            override fun contentLength(): Long = fileSize
            override fun writeTo(sink: BufferedSink) {
                val input = resolver.openInputStream(sourceUri)
                    ?: throw IOException("ไม่สามารถเปิดไฟล์ที่เลือกได้")
                input.use { stream ->
                    val buf = ByteArray(64 * 1024)
                    var uploaded = 0L
                    var lastReport = 0L
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        sink.write(buf, 0, read)
                        uploaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 100L) {
                            lastReport = now
                            onProgress(uploaded, fileSize)
                        }
                    }
                    sink.flush()
                    onProgress(uploaded, fileSize)
                }
            }
        }

        val req = requestBuilder("/api/upload?path=$encodedPath&name=$encodedName")
            .post(streamingBody)
            .build()

        okHttp.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }

    suspend fun deleteItem(relativePath: String): ApiMessage = withContext(Dispatchers.IO) {
        val encodedPath = CloudProtocol.urlEncode(relativePath)
        val req = requestBuilder("/api/file?path=$encodedPath").delete().build()
        okHttp.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }

    suspend fun renameItem(relativePath: String, newName: String): CloudItem = withContext(Dispatchers.IO) {
        val encodedPath = CloudProtocol.urlEncode(relativePath)
        val encodedName = CloudProtocol.urlEncode(newName)
        val req = requestBuilder("/api/rename?path=$encodedPath&name=$encodedName")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        okHttp.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string()
            if (!resp.isSuccessful || bodyStr == null) {
                throw parseError(resp.code, bodyStr)
            }
            CloudProtocol.json.decodeFromString(bodyStr)
        }
    }
}
