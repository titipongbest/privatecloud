package com.pocketcloud.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

@Serializable
data class ServerEventPayload(
    val type: String,
    val message: String = ""
)

data class CloudHttpRequest(
    val method: String,
    val path: String,
    val query: String,
    val headers: Map<String, String>, // lower-cased keys
    val contentLength: Long,
    val body: InputStream,
    val remoteAddress: String = ""
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

class CloudHttpResponse(
    val status: Int,
    val statusText: String,
    val headers: MutableMap<String, String> = linkedMapOf(),
    val contentLength: Long = 0L,
    val bodyStream: InputStream? = null,
    val bytesToSend: Long = contentLength
) : AutoCloseable {
    override fun close() {
        runCatching { bodyStream?.close() }
    }
}

data class CloudServerConfig(
    val deviceName: String,
    val accessPin: String,
    val allowWrite: Boolean,
    val startedAt: Long = System.currentTimeMillis(),
    val tlsCertSha256: String = ""
)

class CloudRequestHandler(
    private val storageProvider: () -> CloudStorage?,
    private val configProvider: () -> CloudServerConfig,
    private val onLog: (String) -> Unit = {},
    private val onBytesTransferred: (Long) -> Unit = {}
) {
    private class SseEventStream(
        private val onCloseCallback: (SseEventStream) -> Unit
    ) : InputStream() {
        private val eofMarker = ByteArray(0)
        private val keepaliveBytes = ": ping\n\n".toByteArray(StandardCharsets.UTF_8)
        private val queue = LinkedBlockingQueue<ByteArray>(16)
        private val closed = AtomicBoolean(false)
        private var current: ByteArray? = null
        private var offset = 0

        init {
            queue.offer(": connected\n\n".toByteArray(StandardCharsets.UTF_8))
        }

        fun push(bytes: ByteArray) {
            if (bytes.isEmpty() || closed.get()) return
            queue.offer(bytes)
        }

        fun finish() {
            if (closed.compareAndSet(false, true)) {
                queue.offer(eofMarker)
            }
        }

        override fun close() {
            finish()
            onCloseCallback(this)
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            while (current == null || offset >= current!!.size) {
                val next = try {
                    queue.poll(25, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    return -1
                }
                if (next == null) {
                    if (closed.get()) return -1
                    current = keepaliveBytes
                    offset = 0
                    break
                }
                if (next === eofMarker) {
                    queue.offer(eofMarker)
                    return -1
                }
                current = next
                offset = 0
            }
            val chunk = current!!
            val n = minOf(len, chunk.size - offset)
            System.arraycopy(chunk, offset, b, off, n)
            offset += n
            return n
        }
    }

    private data class CachedSortedDir(
        val storageId: Int,
        val items: List<CloudItem>,
        val cachedAtMs: Long
    )

    private val sortedDirCache = java.util.concurrent.ConcurrentHashMap<String, CachedSortedDir>()
    private val dirCacheTtlMs = 30_000L
    private val maxDirCacheEntries = 40
    private val eventSubscribers = CopyOnWriteArrayList<SseEventStream>()
    private val shutdownNotified = AtomicBoolean(false)
    @Volatile
    private var shutdownReason: String = "เซิร์ฟเวอร์ปิดการทำงานแล้ว"

    /**
     * Broadcasts an authenticated shutdown event to all connected Direct HTTPS / SSE clients
     * so they disconnect immediately without waiting for network timeouts.
     */
    fun notifyShutdown(reason: String = "เซิร์ฟเวอร์ปิดการทำงานแล้ว"): Int {
        shutdownReason = reason
        if (!shutdownNotified.compareAndSet(false, true)) return 0
        val subs = eventSubscribers.toList()
        if (subs.isEmpty()) return 0
        val jsonPayload = CloudProtocol.json.encodeToString(
            ServerEventPayload(type = "server_shutdown", message = reason)
        )
        val sseFrame = "event: shutdown\ndata: $jsonPayload\n\n".toByteArray(StandardCharsets.UTF_8)
        for (sub in subs) {
            sub.push(sseFrame)
            sub.finish()
        }
        eventSubscribers.clear()
        return subs.size
    }

    private fun invalidateDirCache(path: String) {
        val clean = path.trim('/')
        sortedDirCache.remove(clean)
        val parent = if (clean.contains('/')) clean.substringBeforeLast('/') else ""
        sortedDirCache.remove(parent)
        val prefix = if (clean.isEmpty()) "" else "$clean/"
        if (prefix.isNotEmpty()) {
            val iter = sortedDirCache.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().startsWith(prefix)) iter.remove()
            }
        }
    }

    private fun listSortedCached(storage: CloudStorage, safePath: String, forceRefresh: Boolean): List<CloudItem>? {
        val sid = System.identityHashCode(storage)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = sortedDirCache[safePath]
            if (cached != null && cached.storageId == sid && (now - cached.cachedAtMs) <= dirCacheTtlMs) {
                return cached.items
            }
        }
        val raw = storage.listFiles(safePath) ?: return null
        val keyed = ArrayList<Pair<CloudItem, String>>(raw.size)
        for (item in raw) {
            keyed.add(item to item.name.lowercase())
        }
        keyed.sortWith(
            Comparator { a, b ->
                val dirCmp = b.first.isDirectory.compareTo(a.first.isDirectory)
                if (dirCmp != 0) dirCmp else a.second.compareTo(b.second)
            }
        )
        val sorted = ArrayList<CloudItem>(keyed.size)
        for (pair in keyed) {
            sorted.add(pair.first)
        }
        if (sortedDirCache.size >= maxDirCacheEntries && !sortedDirCache.containsKey(safePath)) {
            sortedDirCache.clear()
        }
        sortedDirCache[safePath] = CachedSortedDir(sid, sorted, System.currentTimeMillis())
        return sorted
    }

    private fun applySortOrder(items: List<CloudItem>, sortKey: String): List<CloudItem> {
        if (sortKey.isBlank() || sortKey == "name_asc" || items.size <= 1) return items
        return when (sortKey) {
            "name_desc" -> items.sortedWith(
                compareByDescending<CloudItem> { it.isDirectory }
                    .thenByDescending { it.name.lowercase() }
            )
            "date_desc" -> items.sortedWith(
                compareByDescending<CloudItem> { it.isDirectory }
                    .thenByDescending { it.lastModified }
                    .thenBy { it.name.lowercase() }
            )
            "date_asc" -> items.sortedWith(
                compareByDescending<CloudItem> { it.isDirectory }
                    .thenBy { it.lastModified }
                    .thenBy { it.name.lowercase() }
            )
            "size_desc" -> items.sortedWith(
                compareByDescending<CloudItem> { it.isDirectory }
                    .thenByDescending { it.size }
                    .thenBy { it.name.lowercase() }
            )
            "size_asc" -> items.sortedWith(
                compareByDescending<CloudItem> { it.isDirectory }
                    .thenBy { it.size }
                    .thenBy { it.name.lowercase() }
            )
            else -> items
        }
    }

    private data class FailureTracker(
        var failCount: Int = 0,
        var windowStartMs: Long = 0L,
        var lockedUntilMs: Long = 0L
    )

    private val authFailures = java.util.concurrent.ConcurrentHashMap<String, FailureTracker>()
    private val maxAuthFailures = 5
    private val authLockoutMs = 60_000L

    private fun normalizeClientKey(remoteAddress: String): String {
        val raw = remoteAddress.trim().ifBlank { "unknown" }
        // Strip ephemeral port if formatted as /ip:port or ip:port
        return raw.removePrefix("/").substringBeforeLast(':').ifBlank { raw }
    }

    private fun remainingLockoutSec(clientKey: String): Long {
        val tracker = authFailures[clientKey] ?: return 0L
        val now = System.currentTimeMillis()
        synchronized(tracker) {
            return if (tracker.lockedUntilMs > now) {
                ((tracker.lockedUntilMs - now) + 999L) / 1000L
            } else {
                0L
            }
        }
    }

    private fun recordAuthFailure(clientKey: String): Boolean {
        val now = System.currentTimeMillis()
        if (authFailures.size > 512) {
            authFailures.entries.removeIf { now - it.value.windowStartMs > authLockoutMs * 2 }
        }
        val tracker = authFailures.computeIfAbsent(clientKey) { FailureTracker(0, now, 0L) }
        synchronized(tracker) {
            if (now - tracker.windowStartMs > authLockoutMs) {
                tracker.failCount = 0
                tracker.windowStartMs = now
            }
            tracker.failCount++
            if (tracker.failCount >= maxAuthFailures) {
                tracker.lockedUntilMs = now + authLockoutMs
                return true
            }
            return false
        }
    }

    private fun clearAuthFailures(clientKey: String) {
        authFailures.remove(clientKey)
    }

    fun handle(request: CloudHttpRequest): CloudHttpResponse {
        val rawMethod = request.method.uppercase()
        val isHead = rawMethod == "HEAD"
        val effectiveMethod = if (isHead) "GET" else rawMethod
        val path = request.path
        val config = configProvider()

        if (rawMethod == "OPTIONS") {
            return emptyResponse(204, "No Content")
        }

        return try {
            val queryParams = CloudProtocol.parseQueryParams(request.query)

            if (effectiveMethod == "GET" && path == "/api/ping") {
                val payload = PingResponse(ok = true, deviceName = config.deviceName)
                return jsonResponse(200, "OK", CloudProtocol.json.encodeToString(payload))
            }

            val clientKey = normalizeClientKey(request.remoteAddress)
            val lockSec = remainingLockoutSec(clientKey)
            if (lockSec > 0L) {
                return jsonResponse(
                    429,
                    "Too Many Requests",
                    CloudProtocol.json.encodeToString(
                        ApiMessage(false, "ใส่รหัส PIN ผิดหลายครั้งเกินไป กรุณารอ $lockSec วินาทีแล้วลองใหม่")
                    )
                )
            }

            if (!isAuthorized(request, queryParams, config.accessPin)) {
                val justLocked = recordAuthFailure(clientKey)
                val suffix = if (justLocked) " (ล็อกชั่วคราว 60 วินาทีเพื่อป้องกันการสุ่มรหัส)" else ""
                onLog("ปฏิเสธการเชื่อมต่อ (PIN ไม่ถูกต้อง) จาก $clientKey$suffix")
                return jsonResponse(
                    401,
                    "Unauthorized",
                    CloudProtocol.json.encodeToString(ApiMessage(false, "รหัส PIN ไม่ถูกต้อง"))
                )
            }
            clearAuthFailures(clientKey)

            val storage = storageProvider()
            if (storage == null) {
                return jsonResponse(
                    503,
                    "Service Unavailable",
                    CloudProtocol.json.encodeToString(ApiMessage(false, "ยังไม่ได้เลือกโฟลเดอร์ที่แชร์"))
                )
            }

            when {
                effectiveMethod == "GET" && path == "/api/info" -> {
                    val info = ServerInfo(
                        deviceName = config.deviceName,
                        rootFolderName = storage.getRootName(),
                        allowWrite = config.allowWrite,
                        startedAt = config.startedAt,
                        tlsCertSha256 = config.tlsCertSha256
                    )
                    onLog("เชื่อมต่อสำเร็จ: ${request.remoteAddress.ifBlank { "client" }}")
                    jsonResponse(200, "OK", CloudProtocol.json.encodeToString(info))
                }

                effectiveMethod == "GET" && path == "/api/events" -> {
                    if (shutdownNotified.get()) {
                        val jsonPayload = CloudProtocol.json.encodeToString(
                            ServerEventPayload(type = "server_shutdown", message = shutdownReason)
                        )
                        val bytes = "event: shutdown\ndata: $jsonPayload\n\n".toByteArray(StandardCharsets.UTF_8)
                        CloudHttpResponse(
                            status = 200,
                            statusText = "OK",
                            headers = linkedMapOf(
                                "Content-Type" to "text/event-stream; charset=utf-8",
                                "Cache-Control" to "no-cache, no-store",
                                "X-Accel-Buffering" to "no",
                                "X-Content-Type-Options" to "nosniff"
                            ),
                            contentLength = bytes.size.toLong(),
                            bodyStream = ByteArrayInputStream(bytes),
                            bytesToSend = bytes.size.toLong()
                        )
                    } else {
                        val stream = SseEventStream { sub -> eventSubscribers.remove(sub) }
                        eventSubscribers.add(stream)
                        CloudHttpResponse(
                            status = 200,
                            statusText = "OK",
                            headers = linkedMapOf(
                                "Content-Type" to "text/event-stream; charset=utf-8",
                                "Cache-Control" to "no-cache, no-store",
                                "X-Accel-Buffering" to "no",
                                "X-Content-Type-Options" to "nosniff"
                            ),
                            contentLength = -1L,
                            bodyStream = stream,
                            bytesToSend = -1L
                        )
                    }
                }

                effectiveMethod == "GET" && path == "/api/files" -> {
                    val safePath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางไฟล์ไม่ถูกต้อง")
                    val forceRefresh = queryParams["refresh"] == "1" || queryParams["refresh"] == "true"
                    val sorted = listSortedCached(storage, safePath, forceRefresh)
                        ?: return notFound("ไม่พบโฟลเดอร์: $safePath")
                    val q = queryParams["q"]?.trim().orEmpty()
                    val matched = if (q.isEmpty()) {
                        sorted
                    } else {
                        sorted.filter { it.name.contains(q, ignoreCase = true) }
                    }
                    val sortKey = queryParams["sort"]?.trim()?.lowercase().orEmpty()
                    val ordered = applySortOrder(matched, sortKey)
                    val total = ordered.size
                    val offset = (queryParams["offset"]?.toIntOrNull() ?: 0).coerceIn(0, total)
                    val limit = (queryParams["limit"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
                    val pageItems = if (limit > 0) {
                        val end = (offset + limit).coerceAtMost(total)
                        ordered.subList(offset, end)
                    } else if (offset > 0) {
                        ordered.subList(offset, total)
                    } else {
                        ordered
                    }
                    val hasMore = limit > 0 && (offset + pageItems.size) < total
                    val resp = FileListResponse(
                        path = safePath,
                        items = pageItems,
                        total = total,
                        offset = offset,
                        hasMore = hasMore
                    )
                    if (offset == 0) {
                        onLog("เปิดดูโฟลเดอร์ /${safePath} (${total} รายการ)")
                    }
                    val acceptsGzip = request.header("accept-encoding")?.contains("gzip", ignoreCase = true) == true
                    jsonResponse(200, "OK", CloudProtocol.json.encodeToString(resp), gzip = acceptsGzip)
                }

                effectiveMethod == "GET" && path == "/api/download" -> {
                    handleDownload(storage, queryParams, request, isHead)
                }

                effectiveMethod == "GET" && path == "/api/thumbnail" -> {
                    val safePath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางไฟล์ไม่ถูกต้อง")
                    val maxDim = queryParams["size"]?.toIntOrNull()?.coerceIn(128, 1920) ?: 320
                    val jpeg = storage.createThumbnailJpeg(safePath, maxDim)
                        ?: return notFound("ไม่สามารถสร้างรูปตัวอย่างได้")
                    onBytesTransferred(jpeg.size.toLong())
                    bytesResponse(200, "OK", "image/jpeg", jpeg, mapOf("Cache-Control" to "private, max-age=300"))
                }

                rawMethod == "POST" && path == "/api/mkdir" -> {
                    if (!config.allowWrite) {
                        return forbidden("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val parentPath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางโฟลเดอร์ไม่ถูกต้อง")
                    val folderName = queryParams["name"]?.trim()
                    if (!CloudProtocol.isSafeSingleName(folderName)) {
                        return badRequest("ชื่อโฟลเดอร์ไม่ถูกต้อง")
                    }
                    val created = storage.createDirectory(parentPath, folderName!!)
                        ?: return jsonResponse(
                            500,
                            "Internal Server Error",
                            CloudProtocol.json.encodeToString(ApiMessage(false, "สร้างโฟลเดอร์ไม่สำเร็จ"))
                        )
                    invalidateDirCache(parentPath)
                    onLog("สร้างโฟลเดอร์: ${created.path}")
                    jsonResponse(201, "Created", CloudProtocol.json.encodeToString(created))
                }

                (rawMethod == "POST" || rawMethod == "PUT") && path == "/api/upload" -> {
                    if (!config.allowWrite) {
                        return forbidden("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val parentPath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางโฟลเดอร์ไม่ถูกต้อง")
                    val fileName = queryParams["name"]?.trim()
                    if (!CloudProtocol.isSafeSingleName(fileName)) {
                        return badRequest("ชื่อไฟล์ไม่ถูกต้อง")
                    }
                    val mime = request.header("content-type")
                        ?.substringBefore(';')
                        ?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                        ?: CloudProtocol.guessMimeType(fileName!!)

                    var totalWritten = 0L
                    val saved = storage.saveFile(parentPath, fileName!!, mime) { output ->
                        val buffer = ByteArray(64 * 1024)
                        var remaining = if (request.contentLength >= 0) request.contentLength else Long.MAX_VALUE
                        while (remaining > 0) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = request.body.read(buffer, 0, toRead)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            totalWritten += read
                            onBytesTransferred(read.toLong())
                            if (remaining != Long.MAX_VALUE) {
                                remaining -= read
                            }
                        }
                        if (request.contentLength >= 0 && totalWritten != request.contentLength) {
                            throw EOFException("อัปโหลดไฟล์ไม่ครบ ($totalWritten / ${request.contentLength} bytes)")
                        }
                        output.flush()
                        totalWritten
                    } ?: return jsonResponse(
                        500,
                        "Internal Server Error",
                        CloudProtocol.json.encodeToString(ApiMessage(false, "บันทึกไฟล์ไม่สำเร็จ"))
                    )

                    invalidateDirCache(parentPath)
                    onLog("รับไฟล์อัปโหลด: ${saved.path} (${CloudProtocol.formatFileSize(totalWritten)})")
                    jsonResponse(201, "Created", CloudProtocol.json.encodeToString(saved))
                }

                rawMethod == "POST" && path == "/api/rename" -> {
                    if (!config.allowWrite) {
                        return forbidden("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val safePath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางไฟล์ไม่ถูกต้อง")
                    if (safePath.isEmpty()) {
                        return badRequest("ไม่สามารถเปลี่ยนชื่อโฟลเดอร์หลักได้")
                    }
                    val newName = queryParams["name"]?.trim()
                    if (!CloudProtocol.isSafeSingleName(newName)) {
                        return badRequest("ชื่อใหม่ไม่ถูกต้อง")
                    }
                    val renamed = storage.rename(safePath, newName!!)
                        ?: return jsonResponse(
                            500,
                            "Internal Server Error",
                            CloudProtocol.json.encodeToString(ApiMessage(false, "เปลี่ยนชื่อไม่สำเร็จ หรือมีชื่อซ้ำอยู่แล้ว"))
                        )
                    invalidateDirCache(safePath)
                    invalidateDirCache(renamed.path)
                    onLog("เปลี่ยนชื่อ: $safePath -> ${renamed.path}")
                    jsonResponse(200, "OK", CloudProtocol.json.encodeToString(renamed))
                }

                rawMethod == "DELETE" && path == "/api/file" -> {
                    if (!config.allowWrite) {
                        return forbidden("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val safePath = CloudProtocol.normalizeSafePath(queryParams["path"])
                        ?: return badRequest("เส้นทางไฟล์ไม่ถูกต้อง")
                    if (safePath.isEmpty()) {
                        return badRequest("ไม่สามารถลบโฟลเดอร์หลักได้")
                    }
                    val deleted = storage.delete(safePath)
                    if (!deleted) {
                        return notFound("ไม่พบไฟล์หรือลบไม่สำเร็จ: $safePath")
                    }
                    invalidateDirCache(safePath)
                    onLog("ลบรายการ: $safePath")
                    jsonResponse(200, "OK", CloudProtocol.json.encodeToString(ApiMessage(true, "ลบสำเร็จ")))
                }

                else -> notFound("ไม่พบเส้นทาง API: $path")
            }
        } catch (e: IllegalArgumentException) {
            badRequest("พารามิเตอร์ไม่ถูกต้อง: ${e.message}")
        } catch (e: Exception) {
            onLog("เกิดข้อผิดพลาดที่ $path: ${e.message}")
            jsonResponse(
                500,
                "Internal Server Error",
                CloudProtocol.json.encodeToString(ApiMessage(false, e.message ?: "Internal server error"))
            )
        }
    }

    private fun handleDownload(
        storage: CloudStorage,
        queryParams: Map<String, String>,
        request: CloudHttpRequest,
        isHead: Boolean
    ): CloudHttpResponse {
        val safePath = CloudProtocol.normalizeSafePath(queryParams["path"])
            ?: return badRequest("เส้นทางไฟล์ไม่ถูกต้อง")
        if (safePath.isEmpty()) return badRequest("กรุณาระบุชื่อไฟล์")

        val opened = storage.openInputStream(safePath)
            ?: return notFound("ไม่พบไฟล์: $safePath")

        val item = opened.item
        val totalSize = item.size
        val mime = item.mimeType.ifBlank { CloudProtocol.guessMimeType(item.name) }
        val encodedName = CloudProtocol.urlEncode(item.name)

        if (isHead) {
            runCatching { opened.inputStream.close() }
            val headers = baseHeaders().apply {
                put("Content-Type", mime)
                put("Accept-Ranges", "bytes")
                put("Content-Disposition", "inline; filename*=UTF-8''$encodedName")
            }
            return CloudHttpResponse(200, "OK", headers, totalSize.coerceAtLeast(0L), null, 0L)
        }

        val rangeHeader = request.header("range")
        if (!rangeHeader.isNullOrBlank() && totalSize > 0 && rangeHeader.startsWith("bytes=")) {
            val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dashIdx = rangeSpec.indexOf('-')
            if (dashIdx < 0) {
                opened.inputStream.close()
                return rangeNotSatisfiable(totalSize)
            }
            val startStr = rangeSpec.substring(0, dashIdx).trim()
            val endStr = rangeSpec.substring(dashIdx + 1).trim()

            val start: Long
            val end: Long
            if (startStr.isEmpty()) {
                // Suffix range: bytes=-500
                val suffixLen = endStr.toLongOrNull()
                if (suffixLen == null || suffixLen <= 0) {
                    opened.inputStream.close()
                    return rangeNotSatisfiable(totalSize)
                }
                start = (totalSize - suffixLen).coerceAtLeast(0L)
                end = totalSize - 1
            } else {
                val parsedStart = startStr.toLongOrNull()
                val parsedEnd = if (endStr.isEmpty()) totalSize - 1 else endStr.toLongOrNull()
                if (parsedStart == null || parsedEnd == null) {
                    opened.inputStream.close()
                    return rangeNotSatisfiable(totalSize)
                }
                start = parsedStart
                end = parsedEnd.coerceAtMost(totalSize - 1)
            }

            if (start < 0 || start >= totalSize || end < start) {
                opened.inputStream.close()
                return rangeNotSatisfiable(totalSize)
            }

            val skipped = skipFully(opened.inputStream, start)
            if (skipped < start) {
                opened.inputStream.close()
                return rangeNotSatisfiable(totalSize)
            }
            val length = end - start + 1
            onLog("สตรีมไฟล์ (Range): ${item.name} (${CloudProtocol.formatFileSize(length)})")
            val headers = baseHeaders().apply {
                put("Content-Type", mime)
                put("Accept-Ranges", "bytes")
                put("Content-Range", "bytes $start-$end/$totalSize")
                put("Content-Disposition", "inline; filename*=UTF-8''$encodedName")
            }
            return CloudHttpResponse(
                status = 206,
                statusText = "Partial Content",
                headers = headers,
                contentLength = length,
                bodyStream = CountingInputStream(opened.inputStream, onBytesTransferred),
                bytesToSend = length
            )
        }

        // Handle SAF virtual files where reported size is 0 but stream actually has data
        var effectiveContentLength = totalSize
        var effectiveBytesToSend = totalSize
        var streamToUse: InputStream = opened.inputStream
        if (totalSize <= 0L) {
            val pb = PushbackInputStream(opened.inputStream, 1)
            val firstByte = pb.read()
            if (firstByte == -1) {
                effectiveContentLength = 0L
                effectiveBytesToSend = 0L
                streamToUse = pb
            } else {
                pb.unread(firstByte)
                effectiveContentLength = -1L
                effectiveBytesToSend = -1L
                streamToUse = pb
            }
        }

        onLog("ดาวน์โหลดไฟล์: ${item.name} (${if (totalSize > 0) CloudProtocol.formatFileSize(totalSize) else "stream"})")
        val headers = baseHeaders().apply {
            put("Content-Type", mime)
            put("Accept-Ranges", "bytes")
            put("Content-Disposition", "attachment; filename*=UTF-8''$encodedName")
        }
        return CloudHttpResponse(
            status = 200,
            statusText = "OK",
            headers = headers,
            contentLength = effectiveContentLength,
            bodyStream = CountingInputStream(streamToUse, onBytesTransferred),
            bytesToSend = effectiveBytesToSend
        )
    }

    private fun rangeNotSatisfiable(totalSize: Long): CloudHttpResponse {
        val headers = baseHeaders().apply {
            put("Content-Range", "bytes */$totalSize")
        }
        return CloudHttpResponse(416, "Range Not Satisfiable", headers, 0L, null, 0L)
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long): Long {
        var remaining = bytesToSkip
        val skipBuf = ByteArray(8192)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
        return bytesToSkip - remaining
    }

    private class CountingInputStream(
        delegate: InputStream,
        private val onBytes: (Long) -> Unit
    ) : FilterInputStream(delegate) {
        override fun read(): Int {
            val b = super.read()
            if (b >= 0) onBytes(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) onBytes(n.toLong())
            return n
        }
    }

    private fun isAuthorized(
        request: CloudHttpRequest,
        queryParams: Map<String, String>,
        expectedPin: String
    ): Boolean {
        if (expectedPin.isBlank()) return true
        val rawHeader = request.header(CloudProtocol.HEADER_TOKEN)?.trim()
        val decodedHeader = rawHeader?.let { CloudProtocol.urlDecode(it) }
        val tokenQuery = queryParams["token"]?.trim()
        return CloudCrypto.constantTimeEquals(rawHeader, expectedPin) ||
            CloudCrypto.constantTimeEquals(decodedHeader, expectedPin) ||
            CloudCrypto.constantTimeEquals(tokenQuery, expectedPin)
    }

    private fun baseHeaders(): MutableMap<String, String> = linkedMapOf(
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer"
    )

    private fun jsonResponse(
        status: Int,
        statusText: String,
        jsonBody: String,
        gzip: Boolean = false
    ): CloudHttpResponse {
        val rawBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        if (gzip && rawBytes.size >= 1024) {
            val baos = ByteArrayOutputStream((rawBytes.size / 4).coerceAtLeast(256))
            GZIPOutputStream(baos).use { it.write(rawBytes) }
            val compressed = baos.toByteArray()
            if (compressed.size < rawBytes.size) {
                return bytesResponse(
                    status,
                    statusText,
                    "application/json; charset=utf-8",
                    compressed,
                    extraHeaders = mapOf(
                        "Content-Encoding" to "gzip",
                        "Vary" to "Accept-Encoding",
                        "Cache-Control" to "no-store"
                    )
                )
            }
        }
        return bytesResponse(
            status,
            statusText,
            "application/json; charset=utf-8",
            rawBytes,
            extraHeaders = mapOf("Cache-Control" to "no-store")
        )
    }

    private fun bytesResponse(
        status: Int,
        statusText: String,
        contentType: String,
        bytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ): CloudHttpResponse {
        val headers = baseHeaders().apply {
            put("Content-Type", contentType)
            putAll(extraHeaders)
        }
        return CloudHttpResponse(
            status = status,
            statusText = statusText,
            headers = headers,
            contentLength = bytes.size.toLong(),
            bodyStream = ByteArrayInputStream(bytes),
            bytesToSend = bytes.size.toLong()
        )
    }

    private fun emptyResponse(status: Int, statusText: String): CloudHttpResponse =
        CloudHttpResponse(status, statusText, baseHeaders(), 0L, null, 0L)

    private fun badRequest(msg: String) =
        jsonResponse(400, "Bad Request", CloudProtocol.json.encodeToString(ApiMessage(false, msg)))

    private fun forbidden(msg: String) =
        jsonResponse(403, "Forbidden", CloudProtocol.json.encodeToString(ApiMessage(false, msg)))

    private fun notFound(msg: String) =
        jsonResponse(404, "Not Found", CloudProtocol.json.encodeToString(ApiMessage(false, msg)))
}
